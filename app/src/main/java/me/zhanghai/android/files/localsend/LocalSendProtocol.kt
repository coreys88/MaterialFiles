/*
 * Files+: the LocalSend protocol, https://github.com/localsend/protocol
 *
 * Nothing in LocalSendProtocol, LocalSendIdentity, LocalSendClient, LocalSendServer and
 * LocalSendDiscovery needs Android, so that they can be tested on a PC.
 */

package me.zhanghai.android.files.localsend

import org.json.JSONException
import org.json.JSONObject
import java.io.InputStream
import java.net.InetAddress

object LocalSendProtocol {
    const val VERSION = "2.1"
    const val PORT = 53317
    const val MULTICAST_ADDRESS = "224.0.0.167"
    const val PATH = "/api/localsend/v2/"

    const val MAX_JSON_SIZE = 8 * 1024 * 1024
    const val MAX_FILES = 20000
    private const val MAX_ALIAS_LENGTH = 60

    /** Names come from other devices, so keep them short and on one line. */
    fun cleanLabel(text: String?): String =
        text.orEmpty().filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
            .trim().take(MAX_ALIAS_LENGTH)

    @Throws(JSONException::class)
    fun parseJson(bytes: ByteArray): JSONObject =
        try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (e: StackOverflowError) {
            // Android's parser has no limit for how deep objects are nested.
            throw JSONException("Nested too deeply")
        }
}

/** What a device tells about itself. */
data class LocalSendInfo(
    val alias: String,
    val deviceModel: String?,
    val deviceType: String?,
    val fingerprint: String,
    val port: Int,
    val isHttps: Boolean
) {
    fun toJson(announce: Boolean? = null): JSONObject =
        JSONObject().apply {
            put("alias", alias)
            put("version", LocalSendProtocol.VERSION)
            put("deviceModel", deviceModel ?: JSONObject.NULL)
            put("deviceType", deviceType ?: JSONObject.NULL)
            put("fingerprint", fingerprint)
            put("port", port)
            put("protocol", if (isHttps) "https" else "http")
            put("download", false)
            if (announce != null) {
                put("announce", announce)
            }
        }

    companion object {
        @Throws(JSONException::class)
        fun fromJson(json: JSONObject, defaultPort: Int = LocalSendProtocol.PORT): LocalSendInfo {
            val port = json.optInt("port", defaultPort)
            return LocalSendInfo(
                LocalSendProtocol.cleanLabel(json.getString("alias")).ifEmpty { "?" },
                LocalSendProtocol.cleanLabel(json.optStringOrNull("deviceModel"))
                    .ifEmpty { null },
                json.optStringOrNull("deviceType"),
                json.optString("fingerprint").take(128),
                if (port in 1..65535) port else defaultPort,
                json.optString("protocol", "https") != "http"
            )
        }
    }
}

/** A device that can be sent to. [LocalSendInfo.fingerprint] is checked when connecting. */
data class LocalSendDevice(val address: InetAddress, val info: LocalSendInfo)

/** A file offered by another device. Everything in here is untrusted. */
data class LocalSendFile(
    val id: String,
    val name: String,
    val size: Long,
    val type: String,
    val sha256: String?,
    val modified: String?
) {
    companion object {
        @Throws(JSONException::class)
        fun fromJson(id: String, json: JSONObject): LocalSendFile {
            val size = json.getLong("size")
            if (size < 0) {
                throw JSONException("Negative size")
            }
            return LocalSendFile(
                id, json.getString("fileName"), size, json.optString("fileType"),
                json.optStringOrNull("sha256")?.ifEmpty { null },
                json.optJSONObject("metadata")?.optStringOrNull("modified")
            )
        }
    }
}

/** A file to send. [name] may contain folders, separated by "/". */
class OutgoingFile(
    val name: String,
    val size: Long,
    val type: String,
    val open: () -> InputStream
)

internal fun JSONObject.optStringOrNull(key: String): String? =
    if (isNull(key)) null else optString(key)
