/*
 * Files+: tells the user when the original Material Files publishes a newer release.
 */

package me.zhanghai.android.files.upstream

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import me.zhanghai.android.files.BuildConfig
import me.zhanghai.android.files.R
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Checks once a day whether zhanghai/MaterialFiles has a newer release than the one Files+ is
 * built on, and notifies once per new version. Only talks to api.github.com and sends nothing
 * about the user.
 */
object UpstreamUpdateChecker {
    private const val JOB_ID = 7302
    private const val CHANNEL_ID = "upstream_updates"
    private const val NOTIFICATION_ID = 7302
    private const val API_URL = "https://api.github.com/repos/zhanghai/MaterialFiles/releases/latest"
    const val RELEASES_URL = "https://github.com/zhanghai/MaterialFiles/releases"

    private const val PREFS = "upstream_update"
    const val KEY_ENABLED = "upstream_check_enabled"
    private const val KEY_LATEST = "latest_version"
    private const val KEY_LATEST_URL = "latest_url"
    private const val KEY_LAST_CHECK = "last_check"
    private const val KEY_NOTIFIED = "notified_version"

    /** Material Files version this build is based on, e.g. "1.7.5" from "1.7.5-plus1". */
    val baseVersion: String get() = BuildConfig.VERSION_NAME.substringBefore("-")

    data class Release(val version: String, val url: String)

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context) = prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_ENABLED, enabled) }
        schedule(context)
    }

    fun latestVersion(context: Context): String? = prefs(context).getString(KEY_LATEST, null)
    fun lastCheck(context: Context): Long = prefs(context).getLong(KEY_LAST_CHECK, 0)

    /** Daily job while enabled; cancelled when disabled. Safe to call on every start. */
    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        if (!isEnabled(context)) {
            scheduler.cancel(JOB_ID)
            return
        }
        // Replace a job from an older build that wasn't kept across reboots.
        if (scheduler.getPendingJob(JOB_ID)?.isPersisted == true) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, CheckJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(TimeUnit.DAYS.toMillis(1))
            .setPersisted(true) // keep the daily check across reboots
            .build()
        scheduler.schedule(job)
    }

    /** Network call; run off the main thread. Returns null if the check failed. */
    fun fetchLatest(): Release? = try {
        val conn = URL(API_URL).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "Files-Plus-update-check")
        try {
            if (conn.responseCode != 200) null else {
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                val tag = json.optString("tag_name").trim().removePrefix("v").removePrefix("V")
                if (tag.isEmpty()) null
                else Release(tag, json.optString("html_url").ifEmpty { RELEASES_URL })
            }
        } finally {
            conn.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    /** True if [a] is a higher version number than [b] (compares 1.7.5 style numbers). */
    fun isNewer(a: String, b: String): Boolean {
        val pa = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val pb = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Runs a check, records the result and notifies once per new version. Off the main thread. */
    fun check(context: Context, notify: Boolean): Release? {
        val latest = fetchLatest() ?: return null
        val prefs = prefs(context)
        prefs.edit {
            putString(KEY_LATEST, latest.version)
            putString(KEY_LATEST_URL, latest.url)
            putLong(KEY_LAST_CHECK, System.currentTimeMillis())
        }
        if (notify && isNewer(latest.version, baseVersion)
            && prefs.getString(KEY_NOTIFIED, null) != latest.version) {
            showNotification(context, latest)
            prefs.edit { putString(KEY_NOTIFIED, latest.version) }
        }
        return latest
    }

    fun openReleasePage(context: Context) {
        val url = prefs(context).getString(KEY_LATEST_URL, null) ?: RELEASES_URL
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    private fun showNotification(context: Context, release: Release) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, context.getString(R.string.upstream_channel),
                    NotificationManager.IMPORTANCE_DEFAULT
                )
            )
        }
        val open = PendingIntent.getActivity(
            context, NOTIFICATION_ID, Intent(Intent.ACTION_VIEW, Uri.parse(release.url)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = context.getString(R.string.upstream_notification_text, release.version, baseVersion)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.notification_icon)
            .setContentTitle(context.getString(R.string.upstream_notification_title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
        }
    }

    class CheckJob : JobService() {
        override fun onStartJob(params: JobParameters): Boolean {
            if (!isEnabled(this)) return false
            Thread {
                check(applicationContext, notify = true)
                jobFinished(params, false)
            }.start()
            return true
        }

        override fun onStopJob(params: JobParameters) = true
    }
}
