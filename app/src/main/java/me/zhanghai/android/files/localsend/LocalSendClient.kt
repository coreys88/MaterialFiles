/*
 * Files+: asks other LocalSend devices for their information and sends files to them.
 */

package me.zhanghai.android.files.localsend

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

class LocalSendHttpException(val code: Int) : IOException("The other device answered $code")

class LocalSendClient(private val identity: LocalSendIdentity) {
    /** Tells a device about us and returns what it says about itself. */
    @Throws(IOException::class)
    fun register(
        address: InetAddress,
        port: Int,
        self: LocalSendInfo,
        expectedFingerprint: String? = null,
        timeoutMillis: Int = 3000
    ): LocalSendDevice {
        val trustManager = FingerprintTrustManager(expectedFingerprint)
        val body = request(
            address, port, "register", trustManager, self.toJson(), timeoutMillis, timeoutMillis
        )
        try {
            val info = LocalSendInfo.fromJson(LocalSendProtocol.parseJson(body), port)
            // From now on only this certificate is accepted.
            return LocalSendDevice(
                address,
                info.copy(
                    fingerprint = trustManager.actualFingerprint!!, port = port, isHttps = true
                )
            )
        } catch (e: org.json.JSONException) {
            throw IOException(e)
        }
    }

    /**
     * One transfer to a device. [send] blocks, [cancel] may be called from another thread.
     */
    inner class Transfer(
        private val device: LocalSendDevice,
        private val files: List<OutgoingFile>,
        private val self: LocalSendInfo
    ) {
        @Volatile
        private var isCancelled = false
        @Volatile
        private var sessionId: String? = null
        @Volatile
        private var connection: HttpURLConnection? = null

        /**
         * @param onProgress called with the index of the file and the bytes sent of all files.
         * @return how many files the other device took.
         */
        @Throws(IOException::class)
        fun send(pin: String?, onProgress: (Int, Long) -> Unit): Int {
            val filesJson = JSONObject()
            files.forEachIndexed { index, file ->
                filesJson.put(
                    index.toString(), JSONObject().apply {
                        put("id", index.toString())
                        put("fileName", file.name)
                        put("size", file.size)
                        put("fileType", file.type)
                    }
                )
            }
            val requestJson = JSONObject().put("info", self.toJson()).put("files", filesJson)
            val query = pin?.let { "?pin=" + URLEncoder.encode(it, "UTF-8") }.orEmpty()
            val body = request(
                device.address, device.info.port, "prepare-upload$query",
                FingerprintTrustManager(device.info.fingerprint), requestJson, CONNECT_TIMEOUT,
                ANSWER_TIMEOUT
            ) { connection = it; throwIfCancelled() }
            throwIfCancelled()
            if (body.isEmpty()) {
                // 204: nothing needs to be transferred.
                return 0
            }
            val tokens: JSONObject
            try {
                val responseJson = LocalSendProtocol.parseJson(body)
                sessionId = responseJson.getString("sessionId")
                tokens = responseJson.getJSONObject("files")
            } catch (e: org.json.JSONException) {
                throw IOException(e)
            }
            var sent = 0L
            var count = 0
            try {
                files.forEachIndexed { index, file ->
                    throwIfCancelled()
                    val token = tokens.optStringOrNull(index.toString())
                    if (token != null) {
                        onProgress(index, sent)
                        upload(index, file, token) { onProgress(index, sent + it) }
                        ++count
                    }
                    sent += file.size
                }
            } catch (e: Exception) {
                // Otherwise the other device would keep waiting for the rest.
                postCancel()
                throw e
            }
            onProgress(files.lastIndex, sent)
            return count
        }

        fun cancel() {
            isCancelled = true
            connection?.disconnect()
        }

        private fun throwIfCancelled() {
            if (isCancelled) {
                throw IOException("Cancelled")
            }
        }

        private fun upload(
            index: Int,
            file: OutgoingFile,
            token: String,
            onProgress: (Long) -> Unit
        ) {
            val query = "?sessionId=${URLEncoder.encode(sessionId, "UTF-8")}&fileId=$index" +
                "&token=${URLEncoder.encode(token, "UTF-8")}"
            val connection = open(
                device.address, device.info.port, "upload$query",
                FingerprintTrustManager(device.info.fingerprint), CONNECT_TIMEOUT, UPLOAD_TIMEOUT
            )
            this.connection = connection
            throwIfCancelled()
            try {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(file.size)
                connection.setRequestProperty("Content-Type", file.type)
                file.open().use { input ->
                    connection.outputStream.use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var sent = 0L
                        while (sent < file.size) {
                            val size = input.read(
                                buffer, 0, minOf(buffer.size.toLong(), file.size - sent).toInt()
                            )
                            if (size == -1) {
                                throw IOException("${file.name} became shorter while sending")
                            }
                            output.write(buffer, 0, size)
                            sent += size
                            onProgress(sent)
                            throwIfCancelled()
                        }
                    }
                }
                val code = connection.responseCode
                if (code !in 200..299) {
                    throw LocalSendHttpException(code)
                }
            } finally {
                connection.disconnect()
            }
        }

        private fun postCancel() {
            try {
                request(
                    device.address, device.info.port,
                    "cancel?sessionId=${URLEncoder.encode(sessionId, "UTF-8")}",
                    FingerprintTrustManager(device.info.fingerprint), null, 3000, 3000
                )
            } catch (e: Exception) {
                // It may be gone.
            }
        }
    }

    private fun open(
        address: InetAddress,
        port: Int,
        path: String,
        trustManager: FingerprintTrustManager,
        connectTimeoutMillis: Int,
        readTimeoutMillis: Int
    ): HttpsURLConnection {
        val url = URL("https", address.hostAddress, port, LocalSendProtocol.PATH + path)
        return (url.openConnection(Proxy.NO_PROXY) as HttpsURLConnection).apply {
            sslSocketFactory = identity.createSslContext(trustManager).socketFactory
            // The fingerprint is checked instead; there are no names on a local network.
            setHostnameVerifier { _, _ -> true }
            requestMethod = "POST"
            instanceFollowRedirects = false
            useCaches = false
            connectTimeout = connectTimeoutMillis
            readTimeout = readTimeoutMillis
            setRequestProperty("Connection", "close")
        }
    }

    private fun request(
        address: InetAddress,
        port: Int,
        path: String,
        trustManager: FingerprintTrustManager,
        json: JSONObject?,
        connectTimeoutMillis: Int,
        readTimeoutMillis: Int,
        onOpen: (HttpURLConnection) -> Unit = {}
    ): ByteArray {
        val connection = open(
            address, port, path, trustManager, connectTimeoutMillis, readTimeoutMillis
        )
        onOpen(connection)
        try {
            val body = json?.toString()?.toByteArray() ?: ByteArray(0)
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val code = connection.responseCode
            if (code !in 200..299) {
                throw LocalSendHttpException(code)
            }
            return if (code == 204) ByteArray(0) else connection.inputStream.use {
                it.readAtMost(LocalSendProtocol.MAX_JSON_SIZE)
            }
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT = 5000
        // The user of the other device has to accept.
        private const val ANSWER_TIMEOUT = 5 * 60 * 1000
        private const val UPLOAD_TIMEOUT = 60 * 1000
    }
}

@Throws(IOException::class)
internal fun InputStream.readAtMost(maxSize: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val size = read(buffer)
        if (size == -1) {
            return output.toByteArray()
        }
        output.write(buffer, 0, size)
        if (output.size() > maxSize) {
            throw IOException("Message is too big")
        }
    }
}
