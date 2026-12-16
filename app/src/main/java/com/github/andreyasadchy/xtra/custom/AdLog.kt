package com.github.andreyasadchy.xtra.custom

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import androidx.media3.common.C as MediaC
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.hls.HlsManifest
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import com.github.andreyasadchy.xtra.BuildConfig
import com.github.andreyasadchy.xtra.ui.player.BasePlaybackService
import com.github.andreyasadchy.xtra.ui.player.ExoPlayerService
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.prefs
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Xtra5s custom: ad diagnostics for live streams, to find out why ads get through. Same events
 * and wording as Chatterino5's Watch diagnostics, so the two logs can be compared.
 *
 * The player's ● REC button starts / stops a recording (long-press while recording: ⚑ MARK).
 * Each recording is one text file in Download/Xtra5s diagnostics/ (<channel>_<date-time>.txt),
 * one timestamped event per line:
 *  - the ad settings, and for every stream request: why it was made, the source and playlist
 *    host, Twitch's playback token ad flags (show_ads, server_ads, hide_ads, subscriber, turbo...),
 *    and Twitch's server info (country, cluster, node...);
 *  - every ad marker as it first appears (all its X-TV-TWITCH-AD-* fields, and how long before
 *    playback reaches it), stream breaks (DISCONTINUITY) and prefetch segments;
 *  - ad breaks (what counted as an ad), each backup (stream proxy / video swap) and why it was
 *    skipped, hiding / showing the stream, the streamer's own ad breaks (from Twitch's live
 *    events), buffering, quality changes, failures; and a summary when it stops.
 * Never logged: your IP address, login, user / device IDs, token signatures, proxy addresses
 * (host names only).
 * Upstream hooks: ExoPlayerService (main and backup players created; why a stream is requested)
 * and PubSubUtils.parsePlaybackMessage (the streamer's ad breaks).
 */
object AdLog {

    const val PREF_BUTTON = "xtra5s_adlog_button"
    private const val FLUSH_MS = 3000L
    private const val MAX_VALUE = 80

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile var recording = false
        private set
    private var lines = ArrayList<String>()
    private var fileName: String? = null
    private var fileUri: Uri? = null
    private var appContext: Context? = null
    private var service: WeakReference<ExoPlayerService>? = null

    // ---- Pure helpers (tested) ----

    /** Twitch's playback token flags worth logging (never user / device IDs or the IP). */
    internal val TOKEN_KEYS = listOf(
        "show_ads", "server_ads", "hide_ads", "adblock", "subscriber", "turbo", "role", "partner",
        "privileged", "platform", "player_type", "geoblock_reason", "ci_gb", "mature", "game",
    )

    /** "show_ads=false · server_ads=true · ..." from a usher playlist URL's token, or null. */
    internal fun tokenFlags(url: String?): String? {
        val raw = url?.substringAfter("token=", "")?.substringBefore('&')?.takeIf { it.isNotEmpty() } ?: return null
        val json = try {
            kotlinx.serialization.json.Json.parseToJsonElement(URLDecoder.decode(raw, "UTF-8")) as? kotlinx.serialization.json.JsonObject
        } catch (_: Exception) { null } ?: return null
        fun text(e: kotlinx.serialization.json.JsonElement?) = when (e) {
            is kotlinx.serialization.json.JsonPrimitive -> e.content
            null -> "null"
            else -> e.toString()
        }
        val parts = TOKEN_KEYS.filter { json.containsKey(it) }.map { "$it=${text(json[it])}" }.toMutableList()
        ((json["chansub"] as? kotlinx.serialization.json.JsonObject)?.get("restricted_bitrates") as? kotlinx.serialization.json.JsonArray)
            ?.let { if (it.isNotEmpty()) parts.add("restricted_bitrates=$it") }
        return parts.joinToString(" · ").takeIf { it.isNotEmpty() }
    }

    /** Twitch's EXT-X-TWITCH-INFO line, without the IP address and session / serving IDs. */
    internal fun twitchInfo(tags: List<String>): String? {
        val line = tags.firstOrNull { it.startsWith("#EXT-X-TWITCH-INFO:") } ?: return null
        val drop = setOf("USER-IP", "VIDEO-SESSION-ID", "SERVING-ID", "SESSION-ID")
        return attributes(line.substringAfter(':')).filter { (k, _) -> k !in drop }
            .joinToString(" · ") { (k, v) -> "$k=${short(v)}" }.takeIf { it.isNotEmpty() }
    }

    /** KEY=VALUE,KEY="quoted, value" attribute list of an HLS tag. */
    internal fun attributes(text: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        Regex("""([A-Z0-9-]+)=("([^"]*)"|[^,]*)""").findAll(text).forEach { m ->
            out.add(m.groupValues[1] to (m.groupValues[3].ifEmpty { m.groupValues[2] }))
        }
        return out
    }

    internal fun short(value: String): String = if (value.length > MAX_VALUE) value.take(MAX_VALUE) + "…(${value.length})" else value

    internal fun host(url: String?): String = url?.let { Uri.parse(it).host } ?: "?"

    internal fun isAdTitle(title: String) = title.substringBefore('|').let { it == "Amazon" || it == "Adform" || it == "DCM" }

    // ---- Recording ----

    fun toggle(context: Context): String? = if (recording) stop() else { start(context); null }

    fun start(context: Context) {
        if (recording) return
        appContext = context.applicationContext
        val svc = service?.get()
        val channel = svc?.channelLogin ?: "stream"
        lines = ArrayList()
        fileName = "${channel}_${SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())}.txt"
        fileUri = null
        resetStream()
        stats = Stats()
        recording = true
        val app = appContext!!
        val prefs = app.prefs()
        write("${appName(app)} diagnostics: $channel")
        write("Started ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())} · ${appName(app)} ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE} · ${Build.MANUFACTURER} ${Build.MODEL}")
        write("Ad settings: player type=${prefs.getString(C.TOKEN_PLAYER_TYPE, "site")} · platform=${prefs.getString(C.TOKEN_PLATFORM, "web")}" +
            " · codecs=${prefs.getString(C.TOKEN_SUPPORTED_CODECS, "av1,h265,h264")} · login token on stream=${prefs.getBoolean(C.TOKEN_INCLUDE_TOKEN_STREAM, true)}" +
            " · hide ads=${prefs.getBoolean(C.PLAYER_HIDE_ADS, false)} · stream proxy=${prefs.getBoolean(C.PLAYER_USE_STREAM_PROXY, false)} (${count(svc, "streamProxyList")})" +
            " · video swap=${prefs.getBoolean(C.PLAYER_USE_VIDEO_SWAP, false)} (${count(svc, "videoSwapList")})" +
            " · custom token proxy=${prefs.getBoolean(C.PLAYER_USE_CUSTOM_PROXY, true) && prefs.getBoolean(C.PROXY_PLAYBACK_ACCESS_TOKEN, false)}")
        write("")
        svc?.player?.let { player -> if (svc.type == BasePlaybackService.STREAM) checkMain(svc, player, initial = true) }
        handler.removeCallbacks(flush)
        handler.postDelayed(flush, FLUSH_MS)
    }

    /** Stops; returns where the file is (for the message), or null. */
    fun stop(): String? {
        if (!recording) return null
        endBreak()
        event("Recording stopped")
        write("")
        write("Summary: ${stats.breaks} ad break(s) · ads ${secs(stats.adMs)} s · on a backup ${secs(stats.backupMs)} s · hidden ${secs(stats.hiddenMs)} s · shown ${secs(stats.shownMs)} s · streamer ad breaks ${stats.streamerBreaks} · stream requests ${stats.requests} · marks ${stats.marks}")
        recording = false
        handler.removeCallbacks(flush)
        writeFile()
        return fileName?.let { "Download/${folder()}/$it" }
    }

    fun mark() {
        if (!recording) return
        stats.marks++
        event("⚑ MARK (you saw an ad or a problem here)")
    }

    fun summaryNow(): String = "${stats.breaks} ad break(s) · ads ${secs(stats.adMs)} s · backup ${secs(stats.backupMs)} s · hidden ${secs(stats.hiddenMs)} s · shown ${secs(stats.shownMs)} s"

    fun file(): Uri? = fileUri

    private fun appName(context: Context) = if (CompanionApp.isCompanion(context)) CompanionApp.NAME else "Xtra5s"
    private fun folder() = appContext?.let { if (CompanionApp.isCompanion(it)) "Xtra5s Companion diagnostics" else "Xtra5s diagnostics" } ?: "Xtra5s diagnostics"
    private fun secs(ms: Long) = ms / 1000

    private fun count(svc: ExoPlayerService?, field: String): String = try {
        val f = ExoPlayerService::class.java.getDeclaredField(field)
        f.isAccessible = true
        val list = f.get(svc) as? List<*>
        if (list == null) "not loaded" else "${list.size} entries"
    } catch (_: Exception) { "?" }

    private fun write(line: String) {
        synchronized(lines) { lines.add(line) }
    }

    fun event(text: String) {
        if (!recording) return
        write("${time.format(Date())}  $text")
    }

    private val flush = object : Runnable {
        override fun run() {
            if (!recording) return
            tick()
            writeFile()
            handler.postDelayed(this, FLUSH_MS)
        }
    }

    private fun writeFile() {
        val context = appContext ?: return
        val name = fileName ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val text = synchronized(lines) { lines.joinToString("\n") } + "\n"
        try {
            val resolver = context.contentResolver
            val uri = fileUri ?: resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + folder() + "/")
            })?.also { fileUri = it } ?: return
            resolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray()) }
        } catch (_: Exception) {}
    }

    // ---- Stream state ----

    private class Stats {
        var breaks = 0
        var adMs = 0L
        var backupMs = 0L
        var hiddenMs = 0L
        var shownMs = 0L
        var streamerBreaks = 0
        var requests = 0
        var marks = 0
    }

    private var stats = Stats()
    private var lastUri: String? = null
    private var pendingReason: String? = null
    private val markersSeen = HashSet<String>()
    private var lastDiscontinuity = -1
    private var lastPrefetch = -1
    private var inBreak = false
    private var breakStarted = 0L
    private var lastTick = 0L
    private var hidden = false
    private var backupLabel: String? = null
    private var lastQuality: String? = null
    private var buffering = false

    private fun resetStream() {
        lastUri = null
        markersSeen.clear()
        lastDiscontinuity = -1
        lastPrefetch = -1
        inBreak = false
        lastTick = 0L
        lastQuality = null
    }

    /** Called from the service before it asks Twitch for the stream (or a new quality). */
    fun reason(text: String) {
        pendingReason = text
    }

    /** Called from the service when its main player is created. */
    fun watchMain(svc: ExoPlayerService, player: ExoPlayer) {
        service = WeakReference(svc)
        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (recording && svc.type == BasePlaybackService.STREAM) checkMain(svc, player)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!recording || svc.type != BasePlaybackService.STREAM) return
                if (playbackState == Player.STATE_BUFFERING && !buffering) { buffering = true; event("Buffering started") }
                else if (playbackState == Player.STATE_READY && buffering) { buffering = false; event("Buffering ended") }
                else if (playbackState == Player.STATE_ENDED) event("Stream ended (offline or proxy cut off)")
            }

            override fun onPlayerError(error: PlaybackException) {
                if (recording && svc.type == BasePlaybackService.STREAM) event("Playback failed: ${error.errorCodeName}: ${short(error.message ?: "")}")
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (!recording || svc.type != BasePlaybackService.STREAM) return
                val format = player.videoFormat
                val quality = when {
                    format != null && format.height > 0 -> "${format.height}p${format.frameRate.takeIf { it > 0 }?.let { r -> r.toInt().takeIf { it != 30 }?.toString() ?: "" } ?: ""}"
                    tracks.groups.none { it.type == MediaC.TRACK_TYPE_VIDEO } -> "audio only"
                    else -> null
                }
                if (quality != null && quality != lastQuality) { lastQuality = quality; event("Quality → $quality") }
            }

            override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) {
                if (!recording || svc.type != BasePlaybackService.STREAM) return
                val nowHidden = parameters.disabledTrackTypes.contains(MediaC.TRACK_TYPE_VIDEO) && player.volume == 0f
                if (nowHidden != hidden) {
                    tick()
                    hidden = nowHidden
                    if (svc.secondaryPlayer == null) event(if (nowHidden) "Ad: hiding the stream until it's over" else "Ad: showing the stream again")
                }
            }
        })
    }

    /** Called from the service when a backup player (stream proxy or video swap) is created. */
    fun watchSecondary(svc: ExoPlayerService, player: ExoPlayer, proxyHost: String?, swap: String?) {
        if (!recording) return
        val label = when {
            proxyHost != null -> "stream proxy $proxyHost"
            swap != null -> "video swap $swap"
            else -> "backup"
        }
        tick()
        backupLabel = label
        event("Ad: playing $label")
        var reported = false
        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (!recording) return
                val playlist = (player.currentManifest as? HlsManifest)?.mediaPlaylist ?: return
                if (!reported) {
                    reported = true
                    val url = player.currentMediaItem?.localConfiguration?.uri?.toString()
                    event("$label: playlist from ${host(url)}${tokenFlags(url)?.let { " · token: $it" } ?: ""}")
                    (player.currentManifest as? HlsManifest)?.multivariantPlaylist?.tags?.let { tags -> twitchInfo(tags)?.let { event("$label: Twitch info: $it") } }
                }
                val reasonText = adReason(playlist)
                if (reasonText != null) event("Ad: $label has ads too ($reasonText)")
            }

            override fun onPlayerError(error: PlaybackException) {
                if (recording) event("Ad: $label failed: ${error.errorCodeName}: ${short(error.message ?: "")}")
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onPlayerReleased(eventTime: AnalyticsListener.EventTime) {
                if (!recording) return
                tick()
                if (backupLabel == label) {
                    backupLabel = null
                    event("Ad: back to the stream")
                }
            }
        })
    }

    /** Twitch live events (from PubSubUtils): the streamer's own ad breaks. */
    fun onPubSub(message: JSONObject) {
        if (!recording) return
        if (message.optString("type") == "commercial") {
            stats.streamerBreaks++
            val length = message.optInt("length", -1)
            val scheduled = message.optBoolean("scheduled", false)
            event("Streamer ad break: ${if (length > 0) "$length s" else "length unknown"}${if (scheduled) " (scheduled)" else ""}")
        }
    }

    /** What counted as an ad on the newest segment, or null (same rules as the player's own check). */
    private fun adReason(playlist: HlsMediaPlaylist): String? {
        val segment = playlist.segments.lastOrNull() ?: return null
        if (isAdTitle(segment.title)) return "segment title \"${segment.title}\""
        val segmentStart = playlist.startTimeUs + segment.relativeStartTimeUs
        playlist.interstitials.forEach { dateRange ->
            if (isAdMarker(dateRange)) {
                val start = dateRange.startDateUnixUs
                val end = endOf(dateRange)
                if (end != null && segmentStart in start..<end) return "segment at ${clock(segmentStart / 1000)} is inside ${describe(dateRange)}"
            }
        }
        return null
    }

    private fun isAdMarker(d: HlsMediaPlaylist.Interstitial) = d.id.startsWith("stitched-ad-") ||
        attr(d, "CLASS") == "twitch-stitched-ad" || d.clientDefinedAttributes.any { it.name.startsWith("X-TV-TWITCH-AD-") }

    private fun endOf(d: HlsMediaPlaylist.Interstitial): Long? {
        val start = d.startDateUnixUs
        return d.endDateUnixUs.takeIf { it != MediaC.TIME_UNSET }
            ?: d.durationUs.takeIf { it != MediaC.TIME_UNSET }?.let { start + it }
            ?: d.plannedDurationUs.takeIf { it != MediaC.TIME_UNSET }?.let { start + it }
    }

    private fun attr(d: HlsMediaPlaylist.Interstitial, name: String): String? = d.clientDefinedAttributes.firstOrNull { it.name == name }?.let { value(it) }

    private fun value(a: HlsMediaPlaylist.ClientDefinedAttribute): String = try { a.textValue } catch (_: Exception) {
        try { a.doubleValue.toString() } catch (_: Exception) { "?" }
    }

    private fun describe(d: HlsMediaPlaylist.Interstitial): String {
        val length = endOf(d)?.let { "${(it - d.startDateUnixUs) / 1_000_000.0}s" } ?: "?"
        val attrs = d.clientDefinedAttributes.joinToString(" ") { "${it.name}=${short(value(it))}" }
        return "DATERANGE ID=${short(d.id)} START=${clock(d.startDateUnixUs / 1000)} LENGTH=$length $attrs".trim()
    }

    private fun clock(ms: Long) = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(ms))

    private fun checkMain(svc: ExoPlayerService, player: ExoPlayer, initial: Boolean = false) {
        val manifest = player.currentManifest as? HlsManifest ?: return
        val url = player.currentMediaItem?.localConfiguration?.uri?.toString()
        // A new stream request (or the first look at this one).
        if (url != lastUri) {
            lastUri = url
            stats.requests++
            val why = pendingReason ?: if (initial) "already playing when recording started" else "unknown (Twitch or the player reloaded it)"
            pendingReason = null
            event("Stream request ($why): ${svc.channelLogin ?: "?"} · quality ${svc.quality?.name ?: "?"}")
            event("Playback started via ${if (svc.secondaryPlayer != null) backupLabel ?: "backup" else "direct"} (playlist from ${host(url)})")
            event("Token: ${tokenFlags(url) ?: "not in the playlist address (proxied or audio only)"}")
            twitchInfo(manifest.multivariantPlaylist.tags)?.let { event("Twitch info: $it") }
            markersSeen.clear()
        }
        val playlist = manifest.mediaPlaylist
        val window = player.currentTimeline.takeIf { !it.isEmpty }?.getWindow(player.currentMediaItemIndex, Timeline.Window())
        val playbackWallMs = window?.windowStartTimeMs?.takeIf { it != MediaC.TIME_UNSET }?.let { it + player.currentPosition }
        // Every ad marker as it first appears, and how long before playback reaches it.
        playlist.interstitials.filter { isAdMarker(it) }.forEach { d ->
            if (markersSeen.add(d.id)) {
                val lead = playbackWallMs?.let { (d.startDateUnixUs / 1000 - it) / 1000.0 }
                event("Ad marker appeared${lead?.let { " (starts ${"%.1f".format(Locale.US, it)} s ${if (it >= 0) "after" else "before"} what's playing)" } ?: ""}: ${describe(d)}")
            }
        }
        // Stream breaks and prefetch segments (early signs of a stitched ad).
        val discontinuity = playlist.discontinuitySequence + (playlist.segments.lastOrNull()?.relativeDiscontinuitySequence ?: 0)
        if (lastDiscontinuity >= 0 && discontinuity != lastDiscontinuity) event("Stream break (DISCONTINUITY) in the playlist")
        lastDiscontinuity = discontinuity
        val prefetch = playlist.tags.count { it.startsWith("#EXT-X-TWITCH-PREFETCH") }
        if (prefetch != lastPrefetch && (lastPrefetch < 0 || inBreak)) event("Prefetch segments: $prefetch")
        lastPrefetch = prefetch
        // Ad breaks.
        val reasonText = adReason(playlist)
        tick()
        if (reasonText != null && !inBreak) {
            inBreak = true
            breakStarted = SystemClock.elapsedRealtime()
            stats.breaks++
            event("Ad break started on ${backupLabel ?: "direct"} (playlist from ${host(url)}): $reasonText")
            val prefs = svc.prefs()
            if (!prefs.getBoolean(C.PLAYER_USE_STREAM_PROXY, false) && !prefs.getBoolean(C.PLAYER_USE_VIDEO_SWAP, false)) {
                event(if (prefs.getBoolean(C.PLAYER_HIDE_ADS, false)) "Ad: hiding the stream until it's over" else "Ad: playing it (hiding ads is off)")
            }
        } else if (reasonText == null && inBreak) {
            endBreak()
        }
    }

    private fun endBreak() {
        if (!inBreak) return
        tick()
        inBreak = false
        event("Ad break over (${(SystemClock.elapsedRealtime() - breakStarted) / 1000} s)")
    }

    /** Adds the time since the last tick to the ad totals. */
    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        if (inBreak && lastTick > 0) {
            val ms = now - lastTick
            stats.adMs += ms
            when {
                service?.get()?.secondaryPlayer != null -> stats.backupMs += ms
                hidden -> stats.hiddenMs += ms
                else -> stats.shownMs += ms
            }
        }
        lastTick = now
    }
}
