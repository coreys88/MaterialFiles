/*
 * Files+: receives files from other LocalSend devices. Everything read here is untrusted.
 */

package me.zhanghai.android.files.localsend

import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Semaphore
import javax.net.ssl.SSLServerSocket

class LocalSendServer(
    private val identity: LocalSendIdentity,
    private val self: LocalSendInfo,
    private val directory: File,
    private val listener: Listener
) : Closeable {
    interface Listener {
        fun onDevice(device: LocalSendDevice)

        /** Asks the user; blocks until there's an answer. May be interrupted by [onRequestEnd]. */
        fun onRequest(sender: LocalSendInfo, address: InetAddress, files: List<LocalSendFile>): Boolean

        /** The sender gave up before there was an answer. */
        fun onRequestCancelled()

        /** @param bytes received bytes of all files. */
        fun onProgress(fileName: String, bytes: Long)

        fun onFileReceived(file: File)

        /** @param error null if everything arrived. */
        fun onFinished(error: String?)
    }

    private class Session(val address: InetAddress, val files: Map<String, LocalSendFile>) {
        val id = randomToken()
        val tokens = files.keys.associateWith { randomToken() }
        val started = mutableSetOf<String>()
        val finished = mutableSetOf<String>()
        var bytes = 0L
        var isAccepted = false
        var lastActivity = System.nanoTime()
    }

    private class HttpError(val code: Int) : IOException()

    private class ChecksumException : IOException("It arrived damaged")

    private class Request(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: InputStream
    )

    private val lock = Any()
    private var session: Session? = null

    private val connectionSlots = Semaphore(MAX_CONNECTIONS)
    private val sockets = mutableSetOf<Socket>()

    @Volatile
    private var isClosed = false
    private val serverSocket: SSLServerSocket

    val port: Int
        get() = serverSocket.localPort

    init {
        val context = identity.createSslContext(FingerprintTrustManager(null))
        serverSocket = (context.serverSocketFactory.createServerSocket() as SSLServerSocket)
        try {
            serverSocket.reuseAddress = true
            serverSocket.bind(InetSocketAddress(self.port))
        } catch (e: IOException) {
            serverSocket.close()
            throw e
        }
        Thread(::acceptConnections, "LocalSend server").apply { isDaemon = true }.start()
        Thread(::watchSession, "LocalSend session").apply { isDaemon = true }.start()
    }

    /** Whether files are being received, or the user is being asked. */
    val isBusy: Boolean
        get() = synchronized(lock) { session != null }

    fun cancelSession() {
        endSession(null, "Cancelled")
    }

    override fun close() {
        isClosed = true
        serverSocket.close()
        endSession(null, "Cancelled")
        synchronized(sockets) { sockets.toList() }.forEach { it.closeQuietly() }
    }

    private fun acceptConnections() {
        while (!isClosed) {
            val socket = try {
                serverSocket.accept()
            } catch (e: IOException) {
                if (isClosed) {
                    return
                }
                Thread.sleep(100)
                continue
            }
            // Only for devices nearby, not for the internet.
            if (!isLocalAddress(socket.inetAddress) || !connectionSlots.tryAcquire()) {
                socket.closeQuietly()
                continue
            }
            synchronized(sockets) { sockets += socket }
            Thread({
                try {
                    socket.soTimeout = SOCKET_TIMEOUT
                    handleConnection(socket)
                } catch (e: Exception) {
                    // A broken connection only matters if it was an upload, which is handled there.
                } finally {
                    socket.closeQuietly()
                    synchronized(sockets) { sockets -= socket }
                    connectionSlots.release()
                }
            }, "LocalSend connection").apply { isDaemon = true }.start()
        }
    }

    /** Frees the server for others if a sender disappears. */
    private fun watchSession() {
        while (!isClosed) {
            Thread.sleep(1000)
            val stale = synchronized(lock) {
                session?.takeIf {
                    it.isAccepted && System.nanoTime() - it.lastActivity > SESSION_TIMEOUT_NANOS
                }
            }
            stale?.let { endSession(it, "The other device stopped sending") }
        }
    }

    private fun handleConnection(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream(), 64 * 1024)
        val output = socket.getOutputStream()
        val request = readRequest(input, output)
        var code = 200
        var json: JSONObject? = null
        try {
            json = handleRequest(request, socket.inetAddress)
        } catch (e: HttpError) {
            code = e.code
        } catch (e: JSONException) {
            code = 400
        }
        if (code != 200) {
            // Read a bit of what's left, or closing may drop our answer on the way.
            try {
                var left = 256 * 1024L
                while (left > 0) {
                    val size = request.body.read(ByteArray(16 * 1024))
                    if (size <= 0) {
                        break
                    }
                    left -= size
                }
            } catch (e: IOException) {
                // Answer anyway.
            }
        }
        val body = json?.toString()?.toByteArray() ?: ByteArray(0)
        output.write(
            ("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
                "Content-Type: application/json\r\nContent-Length: ${body.size}\r\n" +
                "Connection: close\r\n\r\n").toByteArray()
        )
        output.write(body)
        output.flush()
    }

    private fun handleRequest(request: Request, address: InetAddress): JSONObject? {
        if (request.method == "GET" && request.path == "info") {
            return self.toJson()
        }
        if (request.method != "POST") {
            throw HttpError(404)
        }
        return when (request.path) {
            "register" -> {
                val info = LocalSendInfo.fromJson(readJson(request))
                if (!info.fingerprint.equals(self.fingerprint, true)) {
                    listener.onDevice(LocalSendDevice(address, info))
                }
                self.toJson()
            }
            "prepare-upload" -> prepareUpload(readJson(request), address)
            "upload" -> {
                upload(request, address)
                null
            }
            "cancel" -> {
                val session = synchronized(lock) { session }
                val id = request.query["sessionId"]
                if (session != null && session.address == address &&
                    (id == session.id || (id == null && !session.isAccepted))) {
                    endSession(session, "The other device cancelled")
                }
                null
            }
            else -> throw HttpError(404)
        }
    }

    private fun readJson(request: Request): JSONObject =
        LocalSendProtocol.parseJson(request.body.readAtMost(LocalSendProtocol.MAX_JSON_SIZE))

    private fun prepareUpload(json: JSONObject, address: InetAddress): JSONObject {
        val sender = LocalSendInfo.fromJson(json.getJSONObject("info"))
        val filesJson = json.getJSONObject("files")
        if (filesJson.length() == 0 || filesJson.length() > LocalSendProtocol.MAX_FILES) {
            throw HttpError(400)
        }
        val files = linkedMapOf<String, LocalSendFile>()
        for (id in filesJson.keys()) {
            files[id] = LocalSendFile.fromJson(id, filesJson.getJSONObject(id))
        }
        val session = Session(address, files)
        synchronized(lock) {
            if (isClosed || this.session != null) {
                throw HttpError(409)
            }
            this.session = session
        }
        val accepted = try {
            listener.onRequest(sender, address, files.values.toList())
        } catch (e: Exception) {
            false
        }
        synchronized(lock) {
            if (this.session !== session) {
                // Cancelled in the meantime.
                throw HttpError(403)
            }
            if (!accepted) {
                this.session = null
                throw HttpError(403)
            }
            session.isAccepted = true
            session.lastActivity = System.nanoTime()
        }
        return JSONObject()
            .put("sessionId", session.id)
            .put("files", JSONObject(session.tokens as Map<*, *>))
    }

    private fun upload(request: Request, address: InetAddress) {
        val id = request.query["fileId"] ?: throw HttpError(400)
        val token = request.query["token"] ?: throw HttpError(400)
        val sessionId = request.query["sessionId"] ?: throw HttpError(400)
        val session: Session
        synchronized(lock) {
            session = this.session ?: throw HttpError(409)
            if (session.address != address || !session.isAccepted || session.id != sessionId ||
                session.tokens[id] != token) {
                throw HttpError(403)
            }
            // Every file can be sent once.
            if (!session.started.add(id)) {
                throw HttpError(409)
            }
        }
        val file = session.files.getValue(id)
        try {
            val savedFile = save(session, file, request.body)
            listener.onFileReceived(savedFile)
        } catch (e: Exception) {
            endSession(session, "${LocalSendProtocol.cleanLabel(file.name)}: ${e.message}")
            throw HttpError(if (e is ChecksumException) 422 else 500)
        }
        val isFinished = synchronized(lock) {
            session.finished += id
            session.finished.size == session.files.size
        }
        if (isFinished) {
            endSession(session, null)
        }
    }

    private fun save(session: Session, file: LocalSendFile, input: InputStream): File {
        val target = resolveFileName(directory, file.name)
        val parent = target.parentFile!!
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("Can't create the folder")
        }
        if (parent.usableSpace < file.size) {
            throw IOException("Not enough space")
        }
        val temporaryFile = File(parent, ".localsend-${randomToken().take(12)}.part")
        val digest = file.sha256?.let { MessageDigest.getInstance("SHA-256") }
        try {
            var size = 0L
            temporaryFile.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read == -1) {
                        break
                    }
                    size += read
                    if (size > file.size) {
                        throw IOException("It is bigger than announced")
                    }
                    output.write(buffer, 0, read)
                    digest?.update(buffer, 0, read)
                    val total = synchronized(lock) {
                        if (this.session !== session) {
                            throw IOException("Cancelled")
                        }
                        session.lastActivity = System.nanoTime()
                        session.bytes += read
                        session.bytes
                    }
                    listener.onProgress(target.name, total)
                }
            }
            if (size != file.size) {
                throw IOException("It arrived incomplete")
            }
            if (digest != null && !digest.digest().toHexString().equals(file.sha256, true)) {
                throw ChecksumException()
            }
            parseTime(file.modified)?.let { temporaryFile.setLastModified(it) }
            return moveToFreeName(temporaryFile, target)
        } finally {
            temporaryFile.delete()
        }
    }

    private fun endSession(expected: Session?, error: String?) {
        val ended = synchronized(lock) {
            val session = session ?: return
            if (expected != null && session !== expected) {
                return
            }
            this.session = null
            session
        }
        if (ended.isAccepted) {
            listener.onFinished(error)
        } else {
            listener.onRequestCancelled()
        }
    }

    companion object {
        private const val MAX_CONNECTIONS = 24
        private const val SOCKET_TIMEOUT = 30 * 1000
        private const val SESSION_TIMEOUT_NANOS = 60L * 1000 * 1000 * 1000
        private const val MAX_LINE_SIZE = 16 * 1024
        private const val MAX_HEADERS = 100
        private const val MAX_NAME_BYTES = 200
        private const val MAX_FOLDERS = 32

        private val random = SecureRandom()

        private fun randomToken(): String =
            ByteArray(24).also { random.nextBytes(it) }.toHexString()

        fun isLocalAddress(address: InetAddress): Boolean =
            address.isSiteLocalAddress || address.isLinkLocalAddress || address.isLoopbackAddress ||
                // IPv6 unique local addresses
                (address.address.size == 16 && (address.address[0].toInt() and 0xFE) == 0xFC)

        private fun readRequest(input: InputStream, output: OutputStream): Request {
            val requestLine = readLine(input).split(' ')
            if (requestLine.size != 3) {
                throw IOException("Not HTTP")
            }
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) {
                    break
                }
                if (headers.size >= MAX_HEADERS) {
                    throw IOException("Too many headers")
                }
                headers[line.substringBefore(':').trim().lowercase()] =
                    line.substringAfter(':', "").trim()
            }
            val (method, target) = requestLine
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
                .associate {
                    fun decode(text: String) = try {
                        URLDecoder.decode(text, "UTF-8")
                    } catch (e: IllegalArgumentException) {
                        ""
                    }
                    decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
                }
            if (headers["expect"].equals("100-continue", true)) {
                output.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray())
                output.flush()
            }
            val body = if (headers["transfer-encoding"].equals("chunked", true)) {
                ChunkedInputStream(input)
            } else {
                val size = headers["content-length"]?.let {
                    it.toLongOrNull()?.takeIf { it >= 0 } ?: throw IOException("Invalid length")
                } ?: 0
                FixedInputStream(input, size)
            }
            val prefix = LocalSendProtocol.PATH
            return Request(
                method, if (path.startsWith(prefix)) path.removePrefix(prefix) else "", query,
                headers, body
            )
        }

        private fun readLine(input: InputStream): String {
            val line = java.io.ByteArrayOutputStream()
            while (true) {
                when (val byte = input.read()) {
                    -1 -> throw IOException("Connection closed")
                    '\n'.code -> return line.toString("UTF-8").trimEnd('\r')
                    else -> line.write(byte)
                }
                if (line.size() > MAX_LINE_SIZE) {
                    throw IOException("Line is too long")
                }
            }
        }

        /**
         * Turns a name from another device into a file inside [directory]. It may contain folders,
         * but can't lead anywhere else.
         */
        internal fun resolveFileName(directory: File, name: String): File {
            val segments = name.split('/', '\\').map { cleanFileName(it) }
                .filter { it.isNotEmpty() }
            var file = directory
            for (segment in segments.dropLast(1).take(MAX_FOLDERS)) {
                file = File(file, segment)
            }
            file = File(file, segments.lastOrNull() ?: "file")
            if (!file.canonicalPath.startsWith(directory.canonicalPath + File.separator)) {
                throw IOException("Invalid name")
            }
            return file
        }

        private fun cleanFileName(name: String): String {
            val cleaned = name
                .map { if (it.isISOControl() || it in ":*?\"<>|") '_' else it }
                .filterNot { it.category == CharCategory.FORMAT }
                .joinToString("").trim().trimEnd('.', ' ')
            if (cleaned.toByteArray().size <= MAX_NAME_BYTES) {
                return cleaned
            }
            val extension = cleaned.substringAfterLast('.', "").takeIf { it.length in 1..16 }
                ?.let { ".$it" }.orEmpty()
            var base = cleaned.removeSuffix(extension)
            while ((base + extension).toByteArray().size > MAX_NAME_BYTES) {
                // Don't cut an emoji in half.
                base = base.dropLast(
                    if (base.last().isLowSurrogate() && base.length > 1) 2 else 1
                )
            }
            return base + extension
        }

        /** Never overwrites: a second "a.jpg" becomes "a (1).jpg". */
        private fun moveToFreeName(source: File, target: File): File {
            val name = target.name
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            var file = target
            var number = 0
            // Creating the file first reserves the name.
            while (!file.createNewFile()) {
                ++number
                if (number > 10000) {
                    throw IOException("Can't find a free name")
                }
                file = File(
                    target.parentFile, "${name.substring(0, dot)} ($number)${name.substring(dot)}"
                )
            }
            if (!source.renameTo(file)) {
                file.delete()
                throw IOException("Can't save the file")
            }
            return file
        }

        private fun parseTime(text: String?): Long? =
            text?.let {
                try {
                    java.time.OffsetDateTime.parse(it).toInstant().toEpochMilli()
                        .takeIf { it in 1..System.currentTimeMillis() + 86400000 }
                } catch (e: Exception) {
                    null
                } catch (e: LinkageError) {
                    // Before Android 8
                    null
                }
            }
    }

    private class FixedInputStream(
        private val input: InputStream,
        private var left: Long
    ) : InputStream() {
        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) == -1) -1 else byte[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (left == 0L) {
                return -1
            }
            val size = input.read(buffer, offset, minOf(length.toLong(), left).toInt())
            if (size == -1) {
                throw IOException("Connection closed")
            }
            left -= size
            return size
        }
    }

    private class ChunkedInputStream(private val input: InputStream) : InputStream() {
        private var left = 0L
        private var isFirst = true
        private var isEnd = false

        override fun read(): Int {
            val byte = ByteArray(1)
            return if (read(byte, 0, 1) == -1) -1 else byte[0].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (isEnd) {
                return -1
            }
            if (left == 0L) {
                if (!isFirst) {
                    readLine(input)
                }
                isFirst = false
                left = readLine(input).substringBefore(';').trim().toLongOrNull(16)
                    ?.takeIf { it >= 0 } ?: throw IOException("Invalid chunk")
                if (left == 0L) {
                    while (readLine(input).isNotEmpty()) {
                        // Skip what comes after the last chunk.
                    }
                    isEnd = true
                    return -1
                }
            }
            val size = input.read(buffer, offset, minOf(length.toLong(), left).toInt())
            if (size == -1) {
                throw IOException("Connection closed")
            }
            left -= size
            return size
        }
    }
}

internal fun Closeable.closeQuietly() {
    try {
        close()
    } catch (e: IOException) {
        // Nothing to do about it.
    }
}
