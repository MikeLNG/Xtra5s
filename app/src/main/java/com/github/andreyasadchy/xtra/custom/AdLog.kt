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
import com.github.andreyasadchy.xtra.model.ui.CustomProxy
import com.github.andreyasadchy.xtra.model.ui.StreamProxy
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
 * Xtra5s custom: follows ads on live streams, for two logs with the same wording as
 * Chatterino5's, so the apps can be compared:
 *  - the always-on ad log (AdHistory): one file per channel, kept for 7 days;
 *  - ad diagnostics recordings: the player's ● REC button starts / stops one (long-press while
 *    recording: ⚑ MARK), one text file in Download/Xtra5s diagnostics/ (<channel>_<date-time>.txt)
 *    with everything below plus buffering, stream breaks (DISCONTINUITY), prefetch segments, the
 *    streamer's own ad breaks (from Twitch's live events) and marks.
 * Both get: the ad settings, every stream request (why it was made, the source, quality, playlist
 * host, Twitch's playback token ad flags and server info), every ad marker as it first appears,
 * ad breaks (what counted as an ad), each backup (stream proxy / video swap) and why it was
 * skipped, hiding / showing the stream, quality changes and failures.
 * Never logged: your IP address, login, user / device IDs, token signatures, proxy addresses
 * (host names only).
 * Upstream hooks: ExoPlayerService (main and backup players created; why a stream is requested)
 * and PubSubUtils.parsePlaybackMessage (the streamer's ad breaks).
 */
object AdLog {

    const val PREF_BUTTON = "xtra5s_adlog_button"
    private const val FLUSH_MS = 3000L
    private const val MAX_VALUE = 80
    private const val CHECK_DELAY_MS = 500L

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
        // The stream as it is now (the ad log may already have its request; this file starts here).
        svc?.player?.let { player ->
            val manifest = player.currentManifest as? HlsManifest
            if (svc.type == BasePlaybackService.STREAM && manifest != null) {
                val url = player.currentMediaItem?.localConfiguration?.uri?.toString()
                if (lastUri == null) {
                    lastUri = url
                    requestPending = false
                    mainSource = AdHistory.source(url, mainSource)
                }
                requestLines(svc, manifest, url, "already playing when recording started").forEach { event(it) }
            }
        }
        handler.removeCallbacks(flush)
        handler.postDelayed(flush, FLUSH_MS)
    }

    /** Stops; returns where the file is (for the message), or null. */
    fun stop(): String? {
        if (!recording) return null
        tick()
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

    private fun count(svc: ExoPlayerService?, name: String): String {
        val list = svc?.let { field(it, name) } as? List<*>
        return if (list == null) "not loaded" else "${list.size} entries"
    }

    private fun write(line: String) {
        synchronized(lines) { lines.add(line) }
    }

    /** A line for the diagnostics recording only (if recording). */
    fun event(text: String) {
        if (!recording) return
        write("${time.format(Date())}  $text")
    }

    /** A line for both the ad log and the diagnostics recording. */
    private fun ad(text: String) {
        event(text)
        AdHistory.event(text)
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

    // ---- Following the stream (for both logs) ----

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
    private var requestPending = false
    private var pendingReason: String? = null
    /** Where the main stream comes from: "direct" or a proxy's host. */
    private var mainSource: String? = null
    private val markersSeen = HashSet<String>()
    private var lastDiscontinuity = -1
    private var lastPrefetch = -1
    private var inBreak = false
    private var breakStarted = 0L
    private var noBackupLogged = false
    private var lastTick = 0L
    private var hidden = false
    /** The backup player playing in place of the stream (once its playlist had no ad). */
    private var backupPlayer: WeakReference<ExoPlayer>? = null
    private var lastQuality: String? = null
    private var buffering = false

    private fun resetStream() {
        lastUri = null
        mainSource = null
        markersSeen.clear()
        lastDiscontinuity = -1
        lastPrefetch = -1
        inBreak = false
        lastTick = 0L
        lastQuality = null
    }

    /** Either log wants the events: a recording, or the ad log (Settings, on by default). */
    private fun tracking(context: Context) = recording || AdHistory.enabled(context)

    /** The service's own state (private there; names are kept in release builds: -dontobfuscate). */
    private fun field(svc: ExoPlayerService, name: String): Any? = try {
        ExoPlayerService::class.java.getDeclaredField(name).apply { isAccessible = true }.get(svc)
    } catch (_: Exception) { null }

    private fun flag(svc: ExoPlayerService, name: String) = field(svc, name) as? Boolean ?: false

    /** A backup is (being) played in place of the stream. */
    private fun backupActive(svc: ExoPlayerService) =
        svc.secondaryPlayer != null || flag(svc, "videoSwapActive") || flag(svc, "proxyMediaPlaylist")

    /** Called from the service before it asks Twitch for the stream (or a new quality). */
    fun reason(text: String) {
        when {
            // The generic reasons loadStream gives don't replace a more specific one.
            text == "opening the stream" -> if (pendingReason == null) pendingReason = "opening"
            text == "restart" -> if (pendingReason == null) pendingReason = "restart"
            text == "retry (refreshStream)" -> pendingReason = "retry"
            text.startsWith("quality change to ") -> {
                pendingReason = text
                service?.get()?.let { svc ->
                    if (tracking(svc) && svc.type == BasePlaybackService.STREAM) ad("Quality → ${text.removePrefix("quality change to ")}")
                }
            }
            else -> pendingReason = text
        }
    }

    /** Opens the ad log for the channel playing (closing another channel's). */
    private fun ensureSession(svc: ExoPlayerService) {
        val channel = svc.channelLogin?.lowercase() ?: return
        if (!AdHistory.enabled(svc)) {
            AdHistory.close()
            return
        }
        if (AdHistory.channel() == channel) return
        if (AdHistory.channel() != null) endSession()
        AdHistory.open(svc, channel, appName(svc))
        AdHistory.event(settingsLine(svc))
        if (pendingReason == null) pendingReason = "opening"
    }

    private fun endSession() {
        endBreak()
        AdHistory.close()
        resetStream()
    }

    private fun settingsLine(svc: ExoPlayerService): String {
        val prefs = svc.prefs()
        val sources = ArrayList<String>()
        if (svc.useCustomProxy) {
            (field(svc, "customProxyList") as? List<*>)?.forEach { p ->
                (p as? CustomProxy)?.url?.let { url -> sources.add(AdHistory.source(if (url.contains("://")) url else "https://$url", null)) }
            }
        }
        if (svc.useStreamProxy) {
            (field(svc, "streamProxyList") as? List<*>)?.forEach { p -> (p as? StreamProxy)?.host?.let { sources.add(it) } }
        }
        sources.add("direct")
        return AdHistory.settingsLine(
            player = "${prefs.getString(C.TOKEN_PLATFORM, "web")}/${prefs.getString(C.TOKEN_PLAYER_TYPE, "site")}",
            hideAds = prefs.getBoolean(C.PLAYER_HIDE_ADS, false),
            videoSwap = prefs.getBoolean(C.PLAYER_USE_VIDEO_SWAP, false),
            backups = (field(svc, "videoSwapList") as? List<*>)?.size,
            swapUsed = flag(svc, "useVideoSwap"),
            sources = sources,
        )
    }

    /** "Stream request (why): via … · quality … · playlist from …", the token's ad flags, Twitch's info. */
    private fun requestLines(svc: ExoPlayerService, manifest: HlsManifest, url: String?, why: String): List<String> {
        val out = arrayListOf(
            "Stream request ($why): via ${mainSource ?: "?"} · quality ${svc.quality?.name ?: "?"} · playlist from ${host(manifest.mediaPlaylist.baseUri)}",
            "Token: ${tokenFlags(url) ?: if (mainSource == "direct") "not in the playlist address" else "not in the playlist address (proxy)"}",
        )
        twitchInfo(manifest.multivariantPlaylist.tags)?.let { out.add("Twitch info: $it") }
        return out
    }

    /** Called from the service when its main player is created. */
    fun watchMain(svc: ExoPlayerService, player: ExoPlayer) {
        service = WeakReference(svc)
        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (!tracking(svc)) {
                    AdHistory.close()
                    return
                }
                if (svc.type != BasePlaybackService.STREAM || timeline.isEmpty) {
                    if (AdHistory.channel() != null) endSession()
                    return
                }
                ensureSession(svc)
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) requestPending = true
                checkMain(svc, player)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (!tracking(svc) || svc.type != BasePlaybackService.STREAM) return
                if (playbackState == Player.STATE_BUFFERING && !buffering) { buffering = true; event("Buffering started") }
                else if (playbackState == Player.STATE_READY && buffering) { buffering = false; event("Buffering ended") }
                else if (playbackState == Player.STATE_ENDED) ad("Stream ended (offline or proxy cut off)")
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!tracking(svc) || svc.type != BasePlaybackService.STREAM) return
                ensureSession(svc)
                ad("Playback failed: ${error.errorCodeName}: ${short(error.message ?: "")}")
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (!recording || svc.type != BasePlaybackService.STREAM) return
                val format = player.videoFormat
                val quality = when {
                    format != null && format.height > 0 -> "${format.height}p${format.frameRate.takeIf { it > 0 }?.let { r -> r.toInt().takeIf { it != 30 }?.toString() ?: "" } ?: ""}"
                    tracks.groups.none { it.type == MediaC.TRACK_TYPE_VIDEO } -> "audio only"
                    else -> null
                }
                if (quality != null && quality != lastQuality) { lastQuality = quality; event("Playing $quality") }
            }

            override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) = updateHidden(svc, player)

            override fun onVolumeChanged(volume: Float) = updateHidden(svc, player)
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onPlayerReleased(eventTime: AnalyticsListener.EventTime) {
                if (AdHistory.channel() != null) endSession()
            }
        })
    }

    /** Hiding during ads: the service turns the video off and the volume to 0. */
    private fun updateHidden(svc: ExoPlayerService, player: ExoPlayer) {
        if (!tracking(svc) || svc.type != BasePlaybackService.STREAM) return
        val nowHidden = player.trackSelectionParameters.disabledTrackTypes.contains(MediaC.TRACK_TYPE_VIDEO) && player.volume == 0f
        if (nowHidden == hidden) return
        tick()
        hidden = nowHidden
        // For a backup the stream is hidden too, and the backup is created a moment later.
        handler.postDelayed({
            if (hidden == nowHidden && !backupActive(svc)) {
                ad(if (nowHidden) "Hiding the stream until the ad is over" else "Showing the stream again")
            }
        }, CHECK_DELAY_MS)
    }

    /** Called from the service when a backup player (stream proxy or video swap) is created. */
    fun watchSecondary(svc: ExoPlayerService, player: ExoPlayer, proxyHost: String?, swap: String?) {
        if (!tracking(svc)) return
        val label = when {
            proxyHost != null -> "Backup stream proxy $proxyHost"
            swap != null -> "Backup video swap $swap"
            else -> "Backup"
        }
        tick()
        var reported = false
        var hadAds = false
        var failed = false
        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                val manifest = player.currentManifest as? HlsManifest ?: return
                val reasonText = adReason(manifest.mediaPlaylist)
                if (!reported) {
                    reported = true
                    val url = player.currentMediaItem?.localConfiguration?.uri?.toString()
                    event("$label: playlist from ${host(manifest.mediaPlaylist.baseUri)}${tokenFlags(url)?.let { " · token: $it" } ?: ""}")
                    twitchInfo(manifest.multivariantPlaylist.tags)?.let { event("$label: Twitch info: $it") }
                    if (reasonText == null) {
                        tick()
                        backupPlayer = WeakReference(player)
                        ad("$label: playing")
                    }
                }
                if (reasonText != null && !hadAds) {
                    hadAds = true
                    ad("$label: has ads too ($reasonText)")
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (failed) return
                failed = true
                ad("$label: failed (${error.errorCodeName}: ${short(error.message ?: "")})")
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onPlayerReleased(eventTime: AnalyticsListener.EventTime) {
                tick()
                if (backupPlayer?.get() === player) {
                    backupPlayer = null
                    ad("Back to the stream")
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
        if (isAdTitle(segment.title)) return AdHistory.titleReason(segment.title)
        val segmentStart = playlist.startTimeUs + segment.relativeStartTimeUs
        playlist.interstitials.forEach { dateRange ->
            if (isAdMarker(dateRange)) {
                val end = endOf(dateRange)
                if (end != null && segmentStart in dateRange.startDateUnixUs..<end) return AdHistory.rangeReason(segmentStart / 1000, dateRange.id)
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
        try { AdHistory.number(a.doubleValue) } catch (_: Exception) { "?" }
    }

    /** The marker as Chatterino5 writes it: "ID=… CLASS=… START=… LENGTH=…s X-…". */
    private fun describe(d: HlsMediaPlaylist.Interstitial): String = AdHistory.markerText(
        d.id, attr(d, "CLASS"), d.startDateUnixUs.takeIf { it != MediaC.TIME_UNSET }?.let { it / 1000 },
        endOf(d)?.let { it / 1000 }, d.clientDefinedAttributes.map { it.name to value(it) },
    )

    private fun checkMain(svc: ExoPlayerService, player: ExoPlayer) {
        val manifest = player.currentManifest as? HlsManifest ?: return
        val url = player.currentMediaItem?.localConfiguration?.uri?.toString()
        // A new stream request (Xtra loaded a playlist).
        if (requestPending || url != lastUri) {
            requestPending = false
            lastUri = url
            if (recording) stats.requests++
            val why = pendingReason ?: "unknown (Twitch or the player reloaded it)"
            pendingReason = null
            mainSource = AdHistory.source(url, mainSource)
            requestLines(svc, manifest, url, why).forEach { ad(it) }
            markersSeen.clear()
        }
        val playlist = manifest.mediaPlaylist
        val newestSegmentMs = playlist.segments.lastOrNull()?.takeIf { playlist.hasProgramDateTime }
            ?.let { (playlist.startTimeUs + it.relativeStartTimeUs) / 1000 }
        // Every ad marker as it first appears, and how far from the newest segment it starts.
        playlist.interstitials.filter { isAdMarker(it) }.forEach { d ->
            if (markersSeen.add(d.id)) {
                val lead = AdHistory.markerLead(newestSegmentMs, d.startDateUnixUs.takeIf { it != MediaC.TIME_UNSET }?.let { it / 1000 })
                ad("Ad marker appeared${lead?.let { " $it" } ?: ""}: ${describe(d)}")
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
            noBackupLogged = false
            if (recording) stats.breaks++
            AdHistory.breakStarted()
            ad("Ad break started: via ${mainSource ?: "?"} · playlist from ${host(playlist.baseUri)} · $reasonText")
            // Same choice as the service: a backup, else hiding (if on), else the ad plays.
            val backupNext = (flag(svc, "useVideoSwap") && !flag(svc, "stopVideoSwap")) || (svc.useStreamProxy && !flag(svc, "stopProxy"))
            if (!backupNext && !svc.prefs().getBoolean(C.PLAYER_HIDE_ADS, false)) ad("Playing the ad (hiding ads is off)")
        } else if (reasonText == null && inBreak) {
            endBreak()
        }
        // Every backup had ads too (Xtra then shows the ad for the rest of the stream).
        if (inBreak && !noBackupLogged && (flag(svc, "stopVideoSwap") || flag(svc, "stopProxy"))) {
            noBackupLogged = true
            ad("No ad-free backup")
        }
    }

    private fun endBreak() {
        if (!inBreak) return
        tick()
        inBreak = false
        ad("Ad break over (${(SystemClock.elapsedRealtime() - breakStarted + 500) / 1000} s)")
    }

    /** Adds the time since the last tick to the ad totals (both logs). */
    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        if (inBreak && lastTick > 0) {
            val ms = now - lastTick
            val svc = service?.get()
            val display = when {
                svc != null && backupActive(svc) -> AdHistory.Display.BACKUP
                hidden -> AdHistory.Display.HIDDEN
                else -> AdHistory.Display.SHOWN
            }
            if (recording) {
                stats.adMs += ms
                when (display) {
                    AdHistory.Display.BACKUP -> stats.backupMs += ms
                    AdHistory.Display.HIDDEN -> stats.hiddenMs += ms
                    AdHistory.Display.SHOWN -> stats.shownMs += ms
                }
            }
            AdHistory.addAdTime(ms, display)
        }
        lastTick = now
    }
}
