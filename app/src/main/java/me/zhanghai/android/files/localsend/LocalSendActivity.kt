/*
 * Files+: sends files to nearby LocalSend devices, or receives them while the screen is open.
 */

package me.zhanghai.android.files.localsend

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.util.Patterns
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java8.nio.file.Path
import java8.nio.file.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.zhanghai.android.files.R
import me.zhanghai.android.files.app.AppActivity
import me.zhanghai.android.files.databinding.LocalSendActivityBinding
import me.zhanghai.android.files.databinding.LocalSendDeviceItemBinding
import me.zhanghai.android.files.file.asFileSize
import me.zhanghai.android.files.filelist.FileListActivity
import me.zhanghai.android.files.util.createIntent
import me.zhanghai.android.files.util.dpToDimensionPixelSize
import me.zhanghai.android.files.util.layoutInflater
import me.zhanghai.android.files.util.showToast
import me.zhanghai.android.files.util.startActivitySafe
import me.zhanghai.android.files.util.valueCompat
import java.net.InetAddress

class LocalSendActivity : AppActivity() {
    private lateinit var binding: LocalSendActivityBinding

    private var isSending = false
    private var paths: List<Path> = emptyList()

    private var shownDevices: List<LocalSendDevice>? = null
    private var pinDevice: LocalSendDevice? = null

    private var shownRequest: LocalSendManager.Request? = null
    private var requestDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = LocalSendActivityBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar!!.setDisplayHomeAsUpEnabled(true)
        binding.cancelButton.setOnClickListener { LocalSendManager.cancelTransfer() }
        binding.openButton.setOnClickListener {
            startActivitySafe(
                FileListActivity.createViewIntent(
                    Paths.get(LocalSendManager.downloadDirectory.path)
                )
            )
        }
        // Receiving only works while this is open, so don't let the screen turn off.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        applyIntent()
        if (savedInstanceState == null) {
            LocalSendManager.clearFinishedTransfer()
        }
        LocalSendManager.stateLiveData.observe(this) { onStateChanged(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)

        val wasSending = isSending
        setIntent(intent)
        applyIntent()
        if (wasSending != isSending) {
            recreate()
        }
    }

    private fun applyIntent() {
        isSending = intent.getBooleanExtra(EXTRA_SEND, false)
        paths = if (isSending) pathsToSend else emptyList()
        setTitle(if (isSending) R.string.local_send_send else R.string.local_send_receive)
        binding.headerText.text = if (isSending) {
            paths.singleOrNull()?.fileName?.toString()
                ?: resources.getQuantityString(
                    R.plurals.local_send_items, paths.size, paths.size
                )
        } else {
            LocalSendManager.deviceName
        }
        binding.devicesLayout.isVisible = isSending
    }

    override fun onStart() {
        super.onStart()

        if (isSending) {
            LocalSendManager.startDiscovery()
        } else {
            LocalSendManager.startReceiving()
        }
    }

    override fun onStop() {
        super.onStop()

        // Not when the phone is only being turned.
        if (!isChangingConfigurations) {
            if (isSending) {
                LocalSendManager.stopDiscovery()
            } else {
                LocalSendManager.stopReceiving()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()

        requestDialog?.dismiss()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (isSending) {
            menu.add(Menu.NONE, MENU_REFRESH, 0, R.string.refresh)
            menu.add(Menu.NONE, MENU_ADDRESS, 1, R.string.local_send_enter_address)
        }
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean =
        when (item.itemId) {
            MENU_REFRESH -> {
                LocalSendManager.refreshDiscovery()
                true
            }
            MENU_ADDRESS -> {
                showAddressDialog()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }

    private fun onStateChanged(state: LocalSendManager.State) {
        val transfer = state.transfer?.takeIf { it.isSending == isSending }
        val isActive = transfer?.isActive == true
        binding.statusText.text = when {
            isSending -> getString(R.string.local_send_send_hint)
            state.receiveError != null -> state.receiveError
            state.isReceiving -> {
                val addresses = LocalSendDiscovery.getLocalAddresses()
                    .joinToString { it.second.hostAddress.orEmpty() }
                if (addresses.isEmpty()) {
                    getString(R.string.local_send_no_network)
                } else {
                    getString(R.string.local_send_ready, addresses)
                }
            }
            else -> getString(R.string.local_send_starting)
        }
        if (isSending) {
            bindDevices(state.devices, !isActive)
        }
        binding.transferLayout.isVisible = transfer != null
        if (transfer != null) {
            binding.transferTitleText.text = transfer.getTitle(this)
            binding.transferDetailText.text = transfer.getDetail(this)
            binding.transferProgress.isVisible = isActive
            binding.transferProgress.isIndeterminate =
                transfer.status != LocalSendManager.Status.RUNNING
            binding.transferProgress.progress = transfer.permille
            binding.cancelButton.isVisible = isActive
            binding.openButton.isVisible = !isSending &&
                transfer.status == LocalSendManager.Status.DONE
            if (transfer.status == LocalSendManager.Status.PIN) {
                pinDevice?.let { showPinDialog(it) }
                LocalSendManager.clearFinishedTransfer()
            }
        }
        if (!isSending) {
            bindRequest(state.request)
        }
    }

    private fun bindDevices(devices: List<LocalSendDevice>, isEnabled: Boolean) {
        binding.searchingText.setText(
            if (devices.isEmpty()) R.string.local_send_searching else R.string.local_send_nearby
        )
        if (shownDevices != devices) {
            shownDevices = devices
            binding.deviceList.removeAllViews()
            for (device in devices) {
                val itemBinding = LocalSendDeviceItemBinding.inflate(
                    layoutInflater, binding.deviceList, true
                )
                itemBinding.nameText.text = device.info.alias
                itemBinding.descriptionText.text =
                    listOfNotNull(device.info.deviceModel, device.address.hostAddress)
                        .joinToString(" · ")
                itemBinding.root.setOnClickListener { send(device, null) }
            }
        }
        for (index in 0..<binding.deviceList.childCount) {
            binding.deviceList.getChildAt(index).apply {
                this.isEnabled = isEnabled
                alpha = if (isEnabled) 1f else 0.5f
            }
        }
    }

    private fun send(device: LocalSendDevice, pin: String?) {
        if (paths.isEmpty()) {
            // The app was closed in the meantime and no longer knows what to send.
            showToast(R.string.local_send_no_files)
            finish()
            return
        }
        pinDevice = device
        LocalSendManager.send(device, paths, pin)
    }

    private fun bindRequest(request: LocalSendManager.Request?) {
        if (shownRequest === request) {
            return
        }
        shownRequest = request
        requestDialog?.dismiss()
        requestDialog = null
        if (request == null) {
            return
        }
        val names = request.files.take(SHOWN_FILES)
            .joinToString("\n") { "• " + LocalSendProtocol.cleanLabel(it.name) }
        val more = request.files.size - SHOWN_FILES
        val size = request.files.sumOf { it.size }.asFileSize().formatHumanReadable(this)
        val message = resources.getQuantityString(
            R.plurals.local_send_request_message, request.files.size, request.files.size, size,
            request.address.hostAddress
        ) + "\n\n" + names +
            if (more > 0) "\n" + getString(R.string.local_send_more, more) else ""
        requestDialog = MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.local_send_request_title, request.sender.alias))
            .setMessage(message)
            .setPositiveButton(R.string.local_send_accept) { _, _ -> request.answer(true) }
            .setNegativeButton(R.string.local_send_decline) { _, _ -> request.answer(false) }
            // A tap next to it shouldn't decide anything.
            .setCancelable(false)
            .show()
    }

    private fun showPinDialog(device: LocalSendDevice) {
        showInputDialog(
            R.string.local_send_pin,
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        ) { send(device, it) }
    }

    private fun showAddressDialog() {
        showInputDialog(
            R.string.local_send_enter_address,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        ) { text ->
            val host = text.substringBefore(':')
            val port = if (':' in text) {
                text.substringAfter(':').toIntOrNull()
            } else {
                LocalSendProtocol.PORT
            }
            @Suppress("DEPRECATION")
            val address = if (Patterns.IP_ADDRESS.matcher(host).matches()) {
                InetAddress.getByName(host)
            } else {
                null
            }
            if (address == null || port == null || port !in 1..65535 ||
                !LocalSendServer.isLocalAddress(address)) {
                showToast(R.string.local_send_invalid_address)
                return@showInputDialog
            }
            lifecycleScope.launch {
                try {
                    withContext(Dispatchers.IO) { LocalSendManager.addDevice(address, port) }
                } catch (e: Exception) {
                    showToast(getString(R.string.local_send_not_found, text))
                }
            }
        }
    }

    private fun showInputDialog(@StringRes titleRes: Int, type: Int, onInput: (String) -> Unit) {
        val editText = EditText(this).apply {
            inputType = type
            isSingleLine = true
        }
        val margin = dpToDimensionPixelSize(20)
        val layout = FrameLayout(this).apply {
            setPadding(margin, 0, margin, 0)
            addView(editText)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(titleRes)
            .setView(layout)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                editText.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onInput)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        editText.requestFocus()
    }

    companion object {
        const val EXTRA_SEND = "me.zhanghai.android.files.extra.LOCAL_SEND_SEND"

        private const val MENU_REFRESH = 1
        private const val MENU_ADDRESS = 2
        private const val SHOWN_FILES = 6

        // Can be thousands of files, which is too much for an intent.
        private var pathsToSend: List<Path> = emptyList()

        fun createSendIntent(paths: List<Path>): Intent {
            pathsToSend = paths
            return LocalSendActivity::class.createIntent().putExtra(EXTRA_SEND, true)
        }
    }
}

val LocalSendManager.Transfer.permille: Int
    get() = if (totalBytes > 0) (bytes * 1000 / totalBytes).toInt().coerceIn(0, 1000) else 0

fun LocalSendManager.Transfer.getTitle(context: Context): String {
    val titleRes = when (status) {
        LocalSendManager.Status.PREPARING -> R.string.local_send_status_preparing
        LocalSendManager.Status.WAITING -> R.string.local_send_status_waiting
        LocalSendManager.Status.RUNNING ->
            if (isSending) R.string.local_send_status_sending
            else R.string.local_send_status_receiving
        LocalSendManager.Status.PIN -> R.string.local_send_status_pin
        LocalSendManager.Status.DONE ->
            if (isSending) R.string.local_send_status_sent else R.string.local_send_status_received
        LocalSendManager.Status.DECLINED -> R.string.local_send_status_declined
        LocalSendManager.Status.BUSY -> R.string.local_send_status_busy
        LocalSendManager.Status.CANCELLED -> R.string.local_send_status_cancelled
        LocalSendManager.Status.FAILED -> R.string.local_send_status_failed
    }
    return context.getString(titleRes, peer)
}

private fun LocalSendManager.Transfer.getDetail(context: Context): String {
    val total = totalBytes.asFileSize().formatHumanReadable(context)
    val files = context.resources.getQuantityString(
        R.plurals.local_send_files, fileCount, fileCount, total
    )
    return when (status) {
        LocalSendManager.Status.RUNNING ->
            "$fileName\n" + bytes.asFileSize().formatHumanReadable(context) + " / $total"
        LocalSendManager.Status.WAITING, LocalSendManager.Status.DONE -> files
        LocalSendManager.Status.FAILED -> error.orEmpty()
        else -> ""
    }
}
