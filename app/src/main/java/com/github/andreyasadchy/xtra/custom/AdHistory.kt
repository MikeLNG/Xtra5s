package com.github.andreyasadchy.xtra.custom

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import com.github.andreyasadchy.xtra.BuildConfig
import com.github.andreyasadchy.xtra.util.prefs
import java.io.File
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Xtra5s custom: the always-on ad log. One text file per channel, added to each time the
 * channel is watched; lines older than 7 days are dropped when the channel is opened again, and
 * files of channels not watched for 7 days are deleted.
 *
 * The lines are the same as Chatterino5's Watch ad log (tagged X5s instead of C5), so the two
 * files can be compared side by side. AdLog decides what to write; this object keeps the file.
 * Where: Download/Xtra5s ad logs/<channel>.txt (Companion: Xtra5s Companion ad logs). On
 * Android 9 and older (no shared Download access without a permission):
 * Android/data/<package>/files/Xtra5s ad logs/.
 * Never logged: your IP address, login, user / device IDs, token signatures.
 */
object AdHistory {

    const val PREF = "xtra5s_ad_history"
    const val KEEP_DAYS = 7
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private const val MAX_VALUE = 80
    private const val WRITE_DELAY_MS = 2000L
    private const val TIME_FORMAT = "yyyy-MM-dd HH:mm:ss.SSS"

    enum class Display { SHOWN, HIDDEN, BACKUP }

    // ---- Shared line format (the same in Chatterino5's AdHistory.cpp) ----

    /** "2026-12-18 14:03:22.123  X5s  text" */
    internal fun line(whenMs: Long, text: String): String =
        SimpleDateFormat(TIME_FORMAT, Locale.US).format(Date(whenMs)) + "  X5s  " + text.replace("\n", " / ")

    /** Drops lines written before cutoffMs (a line without a time stays with the one before it). */
    internal fun prune(contents: String, cutoffMs: Long): String {
        val format = SimpleDateFormat(TIME_FORMAT, Locale.US).apply { isLenient = false }
        val out = StringBuilder()
        var keep = true
        val lines = contents.split('\n')
        lines.forEachIndexed { i, line ->
            if (i == lines.lastIndex && line.isEmpty()) return@forEachIndexed
            val time = if (line.length >= 23) format.parse(line.substring(0, 23), ParsePosition(0))?.time else null
            if (time != null) keep = time >= cutoffMs
            if (keep) out.append(line).append('\n')
        }
        return out.toString()
    }

    /** "1:02:03" (or "2:03" under an hour). */
    internal fun duration(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds / 60) % 60
        val s = seconds % 60
        return if (h > 0) "%d:%02d:%02d".format(Locale.US, h, m, s) else "%d:%02d".format(Locale.US, m, s)
    }

    /** "3 ad breaks · ads 75 s (on a backup 40 s · hidden 35 s · shown 0 s)" or "no ad breaks". */
    internal fun totals(breaks: Int, adMs: Long, backupMs: Long, hiddenMs: Long, shownMs: Long): String {
        if (breaks <= 0) return "no ad breaks"
        fun secs(ms: Long) = (ms + 500) / 1000
        return "$breaks ad break${if (breaks == 1) "" else "s"} · ads ${secs(adMs)} s (on a backup ${secs(backupMs)} s · " +
            "hidden ${secs(hiddenMs)} s · shown ${secs(shownMs)} s)"
    }

    internal fun short(value: String): String = if (value.length > MAX_VALUE) value.take(MAX_VALUE) + "…(${value.length})" else value

    /** ms as seconds with 1 or 3 decimals, rounded half up in whole numbers (as Chatterino5 does). */
    internal fun decimal(ms: Long, decimals: Int): String {
        val abs = kotlin.math.abs(ms)
        val digits = if (decimals == 1) {
            val tenths = (abs + 50) / 100
            "${tenths / 10}.${tenths % 10}"
        } else {
            "${abs / 1000}.${(abs % 1000).toString().padStart(3, '0')}"
        }
        return if (ms < 0) "-$digits" else digits
    }

    /** Local time of day, "14:03:22.123". */
    internal fun clock(ms: Long): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(ms))

    /** A number attribute as written in the playlist ("30", not "30.0"). */
    internal fun number(value: Double): String =
        if (value == kotlin.math.floor(value) && kotlin.math.abs(value) < 1e15) value.toLong().toString() else value.toString()

    /**
     * An ad marker (EXT-X-DATERANGE) as "ID=… CLASS=… START=14:03:22.123 LENGTH=30.000s
     * X-TV-TWITCH-AD-…=…", the X- attributes sorted.
     */
    internal fun markerText(id: String, cls: String?, startMs: Long?, endMs: Long?, attributes: List<Pair<String, String>>): String {
        val parts = arrayListOf("ID=${short(id)}")
        if (!cls.isNullOrEmpty()) parts.add("CLASS=${short(cls)}")
        parts.add("START=${startMs?.let { clock(it) } ?: "?"}")
        parts.add("LENGTH=${if (startMs != null && endMs != null) decimal(endMs - startMs, 3) + "s" else "?"}")
        attributes.filter { it.first.startsWith("X-") }.sortedBy { it.first }.forEach { (k, v) -> parts.add("$k=${short(v)}") }
        return parts.joinToString(" ")
    }

    /** "(starts 4.0 s after the newest segment)" (or "before"), or null without both times. */
    internal fun markerLead(newestSegmentMs: Long?, startMs: Long?): String? {
        if (newestSegmentMs == null || startMs == null) return null
        val ms = startMs - newestSegmentMs
        return "(starts ${decimal(kotlin.math.abs(ms), 1)} s ${if (ms >= 0) "after" else "before"} the newest segment)"
    }

    /** What counted as an ad: 'segment title "Amazon|…"' or "segment at 14:03:22.123 is inside ID=…". */
    internal fun titleReason(title: String) = "segment title \"$title\""
    internal fun rangeReason(segmentMs: Long, id: String) = "segment at ${clock(segmentMs)} is inside ID=$id"

    /**
     * Where a stream comes from, by its playlist address: "direct" from Twitch (usher), the proxy's
     * host otherwise. A media playlist picked directly (a quality change) keeps the previous source.
     */
    internal fun source(url: String?, previous: String?): String {
        val host = url?.substringAfter("://", "")?.substringBefore('/')?.substringBefore('?')?.substringAfter('@')
            ?.substringBefore(':')?.lowercase()?.takeIf { it.isNotEmpty() } ?: return previous ?: "?"
        return when {
            host == "usher.ttvnw.net" -> "direct"
            host.endsWith(".ttvnw.net") -> previous ?: host
            else -> host
        }
    }

    /** "Ad settings: player=web/site · hide ads=on · video swap=on (1 backup) · sources: …". */
    internal fun settingsLine(player: String, hideAds: Boolean, videoSwap: Boolean, backups: Int?, swapUsed: Boolean, sources: List<String>): String {
        val swap = when {
            !videoSwap -> "off"
            !swapUsed -> "on (not used with a proxy)"
            else -> "on (${backups ?: "?"} backup${if (backups == 1) "" else "s"})"
        }
        return "Ad settings: player=$player · hide ads=${if (hideAds) "on" else "off"} · video swap=$swap · sources: ${sources.joinToString(", ")}"
    }

    // ---- The log ----

    private val io = Executors.newSingleThreadExecutor { Thread(it, "Xtra5s ad log").apply { isDaemon = true } }
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var session: Session? = null
    private var oldFilesChecked = false

    private class Session(val context: Context, val channel: String) {
        val opened = SystemClock.elapsedRealtime()
        val lines = ArrayList<String>()
        /** The file's older lines (read and pruned on the I/O thread). */
        @Volatile var earlier = ""
        var uri: Uri? = null
        var file: File? = null
        var breaks = 0
        var adMs = 0L
        var backupMs = 0L
        var hiddenMs = 0L
        var shownMs = 0L
    }

    fun enabled(context: Context): Boolean = context.prefs().getBoolean(PREF, true)

    fun channel(): String? = session?.channel

    /** Starts a session for channel (ends any other one first). */
    fun open(context: Context, channel: String, appLabel: String) {
        close()
        val s = Session(context.applicationContext, channel.lowercase())
        session = s
        io.execute {
            removeOldFiles(s.context)
            load(s)
        }
        event("=== Opened ${s.channel} · $appLabel ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
    }

    /** Ends the session: writes "=== Closed … after h:mm:ss · ad totals". */
    fun close() {
        val s = session ?: return
        event("=== Closed ${s.channel} after ${duration((SystemClock.elapsedRealtime() - s.opened) / 1000)} · ${totals(s.breaks, s.adMs, s.backupMs, s.hiddenMs, s.shownMs)}")
        session = null
        handler.removeCallbacks(writeSoon)
        write(s)
    }

    fun event(text: String) {
        val s = session ?: return
        synchronized(s.lines) { s.lines.add(line(System.currentTimeMillis(), text)) }
        handler.removeCallbacks(writeSoon)
        handler.postDelayed(writeSoon, WRITE_DELAY_MS)
    }

    fun breakStarted() {
        session?.let { it.breaks++ }
    }

    /** Time spent with an ad in the stream, by how it was shown (for the closing totals). */
    fun addAdTime(ms: Long, display: Display) {
        val s = session ?: return
        s.adMs += ms
        when (display) {
            Display.BACKUP -> s.backupMs += ms
            Display.HIDDEN -> s.hiddenMs += ms
            Display.SHOWN -> s.shownMs += ms
        }
    }

    private val writeSoon = Runnable { session?.let { write(it) } }

    private fun write(s: Session) {
        val text = synchronized(s.lines) { s.lines.joinToString("") { "$it\n" } }
        io.execute {
            val all = s.earlier + text
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val resolver = s.context.contentResolver
                    val uri = s.uri ?: resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "${s.channel}.txt")
                        put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath(s.context))
                    })?.also { s.uri = it } ?: return@execute
                    resolver.openOutputStream(uri, "wt")?.use { it.write(all.toByteArray()) }
                } else {
                    val file = s.file ?: File(legacyFolder(s.context), "${s.channel}.txt").also { s.file = it }
                    file.parentFile?.mkdirs()
                    file.writeText(all)
                }
            } catch (_: Exception) {}
        }
    }

    private fun folderName(context: Context) = if (CompanionApp.isCompanion(context)) "Xtra5s Companion ad logs" else "Xtra5s ad logs"

    private fun relativePath(context: Context) = Environment.DIRECTORY_DOWNLOADS + "/" + folderName(context) + "/"

    private fun legacyFolder(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, folderName(context))

    /** Where the files go, for the settings summary. */
    fun location(context: Context): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        relativePath(context)
    } else {
        legacyFolder(context).absolutePath
    }

    /** Finds the channel's file (this app's own) and keeps its last 7 days. I/O thread. */
    private fun load(s: Session) {
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * DAY_MS
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = s.context.contentResolver
                resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                    arrayOf(relativePath(s.context), "${s.channel}.txt"), null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) s.uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                }
                s.uri?.let { uri ->
                    s.earlier = prune(resolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "", cutoff)
                }
            } else {
                val file = File(legacyFolder(s.context), "${s.channel}.txt")
                s.file = file
                if (file.exists()) s.earlier = prune(file.readText(), cutoff)
            }
        } catch (_: Exception) {}
    }

    /** Deletes this app's ad logs with nothing from the last 7 days (once per run). I/O thread. */
    private fun removeOldFiles(context: Context) {
        if (oldFilesChecked) return
        oldFilesChecked = true
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * DAY_MS
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val old = ArrayList<Uri>()
                resolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(relativePath(context)), null,
                )?.use { cursor ->
                    while (cursor.moveToNext()) {
                        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cursor.getLong(0))
                        val text = try { resolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) } } catch (_: Exception) { null }
                        if (text != null && prune(text, cutoff).isEmpty()) old.add(uri)
                    }
                }
                old.forEach { try { resolver.delete(it, null, null) } catch (_: Exception) {} }
            } else {
                legacyFolder(context).listFiles { f -> f.name.endsWith(".txt") }?.forEach { f ->
                    if (f.lastModified() < cutoff) f.delete()
                }
            }
        } catch (_: Exception) {}
    }
}
