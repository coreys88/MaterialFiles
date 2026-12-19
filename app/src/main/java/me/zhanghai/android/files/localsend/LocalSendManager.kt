/*
 * Files+: keeps track of nearby devices and the current transfer, for the screen and the service.
 */

package me.zhanghai.android.files.localsend

import android.content.Context
import android.media.MediaScannerConnection
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import java8.nio.file.FileVisitResult
import java8.nio.file.Files
import java8.nio.file.Path
import java8.nio.file.SimpleFileVisitor
import java8.nio.file.attribute.BasicFileAttributes
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.file.MimeType
import me.zhanghai.android.files.file.guessFromPath
import me.zhanghai.android.files.provider.common.newInputStream
import java.io.File
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object LocalSendManager {
    enum class Status { PREPARING, WAITING, RUNNING, PIN, DONE, DECLINED, BUSY, CANCELLED, FAILED }

    data class Transfer(
        val isSending: Boolean,
        val peer: String,
        val status: Status,
        val fileCount: Int = 0,
        val totalBytes: Long = 0,
        val bytes: Long = 0,
        val fileName: String = "",
        val error: String? = null
    ) {
        val isActive: Boolean
            get() = status == Status.PREPARING || status == Status.WAITING ||
                status == Status.RUNNING
    }

    /** Another device wants to send something. */
    class Request(
        val sender: LocalSendInfo,
        val address: InetAddress,
        val files: List<LocalSendFile>
    ) {
        private val latch = CountDownLatch(1)

        @Volatile
        private var isAccepted = false

        fun answer(accept: Boolean) {
            isAccepted = accept
            latch.countDown()
            update { if (it.request === this) it.copy(request = null) else it }
        }

        internal fun await(): Boolean {
            if (!latch.await(REQUEST_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                answer(false)
            }
            return isAccepted
        }
    }

    data class State(
        val isReceiving: Boolean = false,
        val receiveError: String? = null,
        val devices: List<LocalSendDevice> = emptyList(),
        val request: Request? = null,
        val transfer: Transfer? = null
    )

    private const val REQUEST_TIMEOUT_SECONDS = 120L
    private const val PROGRESS_INTERVAL_MILLIS = 150

    val downloadDirectory: File
        @Suppress("DEPRECATION")
        get() = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

    val deviceName: String
        get() = application.getString(R.string.local_send_device_name, Build.MODEL)

    @Volatile
    private var state = State()
    private val _stateLiveData = MutableLiveData(state)
    val stateLiveData: LiveData<State>
        get() = _stateLiveData

    // Starting and stopping happen one after another on this thread.
    private val executor = Executors.newSingleThreadExecutor()

    private val identity by lazy {
        LocalSendIdentity.loadOrCreate(File(application.noBackupFilesDir, "local_send_identity"))
    }
    private val client by lazy { LocalSendClient(identity) }
    private val self by lazy {
        LocalSendInfo(
            deviceName, Build.MANUFACTURER.replaceFirstChar { it.uppercase() }, "mobile",
            identity.fingerprint, LocalSendProtocol.PORT, true
        )
    }

    private var server: LocalSendServer? = null
    private var discovery: LocalSendDiscovery? = null

    @Volatile
    private var shouldReceive = false
    @Volatile
    private var outgoingTransfer: LocalSendClient.Transfer? = null
    @Volatile
    private var isSendCancelled = false

    private val multicastLock by lazy {
        val wifiManager =
            application.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifiManager.createMulticastLock("LocalSend").apply { setReferenceCounted(false) }
    }

    private fun update(transform: (State) -> State) {
        synchronized(this) {
            state = transform(state)
            _stateLiveData.postValue(state)
        }
    }

    private fun updateTransfer(transform: (Transfer) -> Transfer) {
        update { state -> state.copy(transfer = state.transfer?.let(transform)) }
    }

    fun clearFinishedTransfer() {
        update { if (it.transfer?.isActive == true) it else it.copy(transfer = null) }
    }

    // Looking for devices to send to

    fun startDiscovery() {
        executor.execute {
            if (discovery == null && server == null) {
                update { it.copy(devices = emptyList()) }
                startDiscovery(false)
            }
        }
    }

    fun refreshDiscovery() {
        executor.execute { discovery?.refresh() }
    }

    fun stopDiscovery() {
        executor.execute {
            if (server == null) {
                doStopDiscovery()
            }
        }
    }

    private fun startDiscovery(isReceiving: Boolean) {
        multicastLock.acquire()
        discovery = LocalSendDiscovery(client, self, isReceiving, ::onDevice).apply { start() }
    }

    private fun doStopDiscovery() {
        discovery?.close()
        discovery = null
        if (multicastLock.isHeld) {
            multicastLock.release()
        }
    }

    private fun onDevice(device: LocalSendDevice) {
        update { state ->
            val index = state.devices.indexOfFirst {
                it.info.fingerprint.equals(device.info.fingerprint, true)
            }
            when {
                index == -1 && state.devices.size >= 100 -> state
                index == -1 -> state.copy(devices = state.devices + device)
                state.devices[index] == device -> state
                else -> state.copy(
                    devices = state.devices.toMutableList().apply { this[index] = device }
                )
            }
        }
    }

    /** Looks for a device at an address typed by the user. Blocks. */
    @Throws(IOException::class)
    fun addDevice(address: InetAddress, port: Int): LocalSendDevice =
        client.register(address, port, self).also { onDevice(it) }

    // Receiving

    fun startReceiving() {
        shouldReceive = true
        executor.execute {
            if (!shouldReceive || server != null) {
                return@execute
            }
            doStopDiscovery()
            try {
                server = LocalSendServer(identity, self, downloadDirectory, ServerListener())
                startDiscovery(true)
                update { it.copy(isReceiving = true, receiveError = null) }
            } catch (e: Exception) {
                e.printStackTrace()
                val error = if (e is BindException) {
                    application.getString(R.string.local_send_port_in_use)
                } else {
                    e.toString()
                }
                update { it.copy(isReceiving = false, receiveError = error) }
            }
        }
    }

    /** Stops once the files that are already arriving are complete. */
    fun stopReceiving() {
        shouldReceive = false
        state.request?.answer(false)
        executor.execute { stopServerIfUnused() }
    }

    private fun stopServerIfUnused() {
        val server = server ?: return
        if (shouldReceive || server.isBusy) {
            return
        }
        server.close()
        this.server = null
        doStopDiscovery()
        update { it.copy(isReceiving = false) }
    }

    private class ServerListener : LocalSendServer.Listener {
        private val receivedFiles = mutableListOf<File>()
        private var lastProgressMillis = 0L

        override fun onDevice(device: LocalSendDevice) {
            LocalSendManager.onDevice(device)
        }

        override fun onRequest(
            sender: LocalSendInfo,
            address: InetAddress,
            files: List<LocalSendFile>
        ): Boolean {
            if (!shouldReceive || state.transfer?.isActive == true) {
                return false
            }
            val request = Request(sender, address, files)
            update { it.copy(request = request, transfer = null) }
            if (!request.await()) {
                return false
            }
            synchronized(receivedFiles) { receivedFiles.clear() }
            update {
                it.copy(
                    transfer = Transfer(
                        false, sender.alias, Status.RUNNING, files.size, files.sumOf { it.size }
                    )
                )
            }
            LocalSendService.start()
            return true
        }

        override fun onRequestCancelled() {
            state.request?.answer(false)
            // It may have been accepted at the same moment.
            updateTransfer {
                if (!it.isSending && it.isActive) it.copy(status = Status.CANCELLED) else it
            }
        }

        override fun onProgress(fileName: String, bytes: Long) {
            val millis = SystemClock.elapsedRealtime()
            if (millis - lastProgressMillis < PROGRESS_INTERVAL_MILLIS) {
                return
            }
            lastProgressMillis = millis
            updateTransfer { it.copy(fileName = fileName, bytes = bytes) }
        }

        override fun onFileReceived(file: File) {
            synchronized(receivedFiles) { receivedFiles += file }
        }

        override fun onFinished(error: String?) {
            val files = synchronized(receivedFiles) { receivedFiles.toList() }
            if (files.isNotEmpty()) {
                // Makes pictures show up in the gallery.
                MediaScannerConnection.scanFile(
                    application, files.map { it.path }.toTypedArray(), null, null
                )
            }
            updateTransfer {
                if (error == null) {
                    it.copy(status = Status.DONE, bytes = it.totalBytes)
                } else {
                    it.copy(status = Status.FAILED, error = error)
                }
            }
            executor.execute { stopServerIfUnused() }
        }
    }

    // Sending

    fun send(device: LocalSendDevice, paths: List<Path>, pin: String? = null) {
        synchronized(this) {
            if (state.transfer?.isActive == true) {
                return
            }
            isSendCancelled = false
            update { it.copy(transfer = Transfer(true, device.info.alias, Status.PREPARING)) }
        }
        LocalSendService.start()
        Thread({ doSend(device, paths, pin) }, "LocalSend sending").start()
    }

    private fun doSend(device: LocalSendDevice, paths: List<Path>, pin: String?) {
        try {
            if (!device.info.isHttps) {
                throw IOException(application.getString(R.string.local_send_not_encrypted))
            }
            val files = paths.flatMap { collectFiles(it) }
            if (files.isEmpty()) {
                throw IOException(application.getString(R.string.local_send_no_files))
            }
            updateTransfer {
                it.copy(
                    status = Status.WAITING, fileCount = files.size,
                    totalBytes = files.sumOf { it.size }
                )
            }
            val transfer = client.Transfer(device, files, self)
            outgoingTransfer = transfer
            if (isSendCancelled) {
                transfer.cancel()
            }
            var lastProgressMillis = 0L
            transfer.send(pin) { index, bytes ->
                val millis = SystemClock.elapsedRealtime()
                if (millis - lastProgressMillis >= PROGRESS_INTERVAL_MILLIS) {
                    lastProgressMillis = millis
                    updateTransfer {
                        it.copy(
                            status = Status.RUNNING, fileName = files[index].name, bytes = bytes
                        )
                    }
                }
            }
            updateTransfer { it.copy(status = Status.DONE, bytes = it.totalBytes) }
        } catch (e: Exception) {
            e.printStackTrace()
            val code = (e as? LocalSendHttpException)?.code
            updateTransfer {
                when {
                    isSendCancelled -> it.copy(status = Status.CANCELLED)
                    code == 401 -> it.copy(status = Status.PIN)
                    code == 403 && it.status == Status.WAITING -> it.copy(status = Status.DECLINED)
                    code == 409 -> it.copy(status = Status.BUSY)
                    else -> it.copy(
                        status = Status.FAILED, error = e.localizedMessage ?: e.toString()
                    )
                }
            }
        } finally {
            outgoingTransfer = null
        }
    }

    /** Folders are sent with everything in them; links to other folders aren't followed. */
    private fun collectFiles(path: Path): List<OutgoingFile> {
        val files = mutableListOf<OutgoingFile>()
        val rootName = path.fileName?.toString() ?: "files"
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                if (isSendCancelled) {
                    throw IOException("Cancelled")
                }
                val fileAttributes = if (attributes.isSymbolicLink) {
                    try {
                        Files.readAttributes(file, BasicFileAttributes::class.java)
                    } catch (e: IOException) {
                        // A broken link.
                        return FileVisitResult.CONTINUE
                    }
                } else {
                    attributes
                }
                if (!fileAttributes.isRegularFile) {
                    return FileVisitResult.CONTINUE
                }
                if (files.size >= LocalSendProtocol.MAX_FILES) {
                    throw IOException(application.getString(R.string.local_send_too_many_files))
                }
                val name = if (file == path) {
                    rootName
                } else {
                    // These paths can't be iterated over.
                    val relativePath = path.relativize(file)
                    "$rootName/" + (0..<relativePath.nameCount)
                        .joinToString("/") { relativePath.getName(it).toString() }
                }
                files += OutgoingFile(
                    name, fileAttributes.size(), MimeType.guessFromPath(name).value
                ) { file.newInputStream() }
                return FileVisitResult.CONTINUE
            }
        })
        return files
    }

    fun cancelTransfer() {
        val transfer = state.transfer ?: return
        if (!transfer.isActive) {
            return
        }
        if (transfer.isSending) {
            isSendCancelled = true
            // Closing the connection isn't allowed on the main thread.
            Thread { outgoingTransfer?.cancel() }.start()
        } else {
            executor.execute { server?.cancelSession() }
        }
    }
}
