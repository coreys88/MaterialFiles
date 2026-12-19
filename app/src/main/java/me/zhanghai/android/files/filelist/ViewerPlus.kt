/*
 * Files+: lets Viewer+ swipe to the other images of a folder.
 */

package me.zhanghai.android.files.filelist

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java8.nio.file.Path
import me.zhanghai.android.files.app.application
import me.zhanghai.android.files.app.packageManager
import me.zhanghai.android.files.file.fileProviderUri
import kotlin.math.abs

object ViewerPlus {
    private const val PACKAGE_NAME = "com.example.viewer"
    private const val CERTIFICATE_SHA256 =
        "1f351606b71223e06336e2fabb787cb666d83f71c2458886779e3797d0f12cfc"
    private const val EXTRA_IMAGE_URIS = "com.example.viewer.extra.IMAGE_URIS"

    // All of it has to fit in an intent.
    private const val MAX_IMAGES = 600

    /**
     * Adds the images in the order of the list. Only Viewer+ may read them, other apps still get
     * nothing but the one that was opened.
     */
    fun putImages(intent: Intent, paths: List<Path>, position: Int) {
        if (paths.size < 2 || !isInstalled()) {
            return
        }
        val start = (position - MAX_IMAGES / 2).coerceIn(0, maxOf(0, paths.size - MAX_IMAGES))
        val uris = paths.subList(start, minOf(start + MAX_IMAGES, paths.size))
            .map { it.fileProviderUri }
        intent.putExtra(EXTRA_IMAGE_URIS, uris.map { it.toString() }.toTypedArray())
        val openedIndex = position - start
        Thread {
            // The closest ones first, as they're needed first.
            for (index in uris.indices.sortedBy { abs(it - openedIndex) }) {
                try {
                    application.grantUriPermission(
                        PACKAGE_NAME, uris[index], Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (e: SecurityException) {
                    // Some belong to other apps. Viewer+ skips what it can't read.
                }
            }
        }.start()
    }

    /** Anyone could make an app with the same package name, but not with the same key. */
    private fun isInstalled(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return false
        }
        val certificate = CERTIFICATE_SHA256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        return packageManager.hasSigningCertificate(
            PACKAGE_NAME, certificate, PackageManager.CERT_INPUT_SHA256
        )
    }
}
