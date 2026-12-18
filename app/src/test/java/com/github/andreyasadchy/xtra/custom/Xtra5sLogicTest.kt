package com.github.andreyasadchy.xtra.custom

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

/**
 * Xtra5s custom: checks the logic behind the custom features, so an official Xtra update that
 * breaks them is held back by the release workflow instead of being published.
 */
class Xtra5sLogicTest {

    // ---- Volume curve (Side-By-Side and the normal player) ----

    @Test
    fun volumeCurveEnds() {
        assertEquals(0f, SoloVolume.gain(0f), 0.0001f)
        assertEquals(1f, SoloVolume.gain(1f), 0.0001f)
        assertEquals(0f, SoloVolume.gain(-1f), 0.0001f)
        assertEquals(1f, SoloVolume.gain(2f), 0.0001f)
    }

    @Test
    fun volumeNumberMatchesLoudness() {
        // Heard loudness ~ level^0.6: the slider number should be what you hear.
        for (percent in listOf(10, 30, 50, 70, 90)) {
            val heard = SoloVolume.gain(percent / 100f).toDouble().pow(0.6) * 100
            assertEquals("$percent%", percent.toDouble(), heard, 0.5)
        }
    }

    @Test
    fun volumeReadBackUndoesCurve() {
        for (percent in 0..100 step 5) {
            val level = percent / 100f
            assertEquals(level, SoloVolume.level(SoloVolume.gain(level)), 0.001f)
        }
    }

    // ---- Side-By-Side ----

    @Test
    fun channelNamesAreCleaned() {
        assertEquals("name", SideBySide.cleanLogin("@Name"))
        assertEquals("xqc", SideBySide.cleanLogin("  xQc  "))
        assertEquals("some_one", SideBySide.cleanLogin("https://www.twitch.tv/Some_One?ref=abc"))
        assertEquals("abc", SideBySide.cleanLogin("twitch.tv/abc/videos"))
        assertEquals("", SideBySide.cleanLogin("   "))
    }

    @Test
    fun qualities() {
        assertEquals("720p", SideBySide.DEFAULT_QUALITY)
        assertTrue(SideBySide.QUALITIES.contains(SideBySide.DEFAULT_QUALITY))
        assertFalse(SideBySide.QUALITIES.any { it.contains("Audio", true) })
        assertEquals(Int.MAX_VALUE, SideBySide.targetHeight(SideBySide.SOURCE))
        assertEquals(1080, SideBySide.targetHeight("1080p"))
        assertEquals(720, SideBySide.targetHeight("720p"))
        assertEquals(160, SideBySide.targetHeight("160p"))
    }

    @Test
    fun recentPairsIgnoreOrder() {
        // The same two channels swapped round are one entry: the newest order wins, at the top.
        var list = SideBySide.withRecent(emptyList(), "a", "b")
        list = SideBySide.withRecent(list, "c", "d")
        list = SideBySide.withRecent(list, "b", "a")
        assertEquals(listOf("b" to "a", "c" to "d"), list)
        // Older saved lists with both orders are merged (newest kept).
        assertEquals(listOf("x" to "y", "p" to "q"), SideBySide.parseRecent("x,y\np,q\ny,x\nbroken\n,z"))
        // At most 8 kept.
        var many = emptyList<Pair<String, String>>()
        for (i in 1..12) many = SideBySide.withRecent(many, "s$i", "t$i")
        assertEquals(8, many.size)
        assertEquals("s12" to "t12", many.first())
    }

    // ---- Split-screen Dual Stream (Companion) ----

    @Test
    fun qualityOncePicksClosest() {
        val q = { name: String, h: Int?, fps: Float? -> com.github.andreyasadchy.xtra.model.VideoQuality(name, h, fps) }
        val list = listOf(q("auto", null, null), q("1080p60", 1080, 60f), q("720p60", 720, 60f), q("720p", 720, 30f), q("480p", 480, 30f), q("160p", 160, 30f), q("audio_only", null, null))
        assertEquals("720p60", AudioOnlyOnce.choose(list, "720p")?.name)
        assertEquals("1080p60", AudioOnlyOnce.choose(list, SideBySide.SOURCE)?.name)
        assertEquals("480p", AudioOnlyOnce.choose(list, "600p")?.name) // nothing exact: next lower
        assertEquals("160p", AudioOnlyOnce.choose(list, "100p")?.name) // nothing lower: the lowest
        assertEquals("audio_only", AudioOnlyOnce.choose(list, null)?.name)
    }

    @Test
    fun eachAppUpdatesItsOwnApk() {
        assertTrue(CompanionApp.isMyUpdate(false, "Xtra5s-1.9.0.apk"))
        assertFalse(CompanionApp.isMyUpdate(false, "Xtra5s-Companion-1.9.0.apk"))
        assertTrue(CompanionApp.isMyUpdate(true, "Xtra5s-Companion-1.9.0.apk"))
        assertFalse(CompanionApp.isMyUpdate(true, "Xtra5s-1.9.0.apk"))
    }

    // ---- VOD chapters menu ----

    @Test
    fun chapterTimes() {
        assertEquals("00:00", VodChapters.startText(0))
        assertEquals("03:12:03", VodChapters.startText(3 * 3600 + 12 * 60 + 3))
        assertEquals("12:05", VodChapters.startText(12 * 60 + 5))
        assertEquals("3hr 12m 02s", VodChapters.lengthText(3 * 3600 + 12 * 60 + 2))
        assertEquals("1hr 20m 56s", VodChapters.lengthText(3600 + 20 * 60 + 56))
        assertEquals("1hr 05m 00s", VodChapters.lengthText(3900))
        assertEquals("8m 40s", VodChapters.lengthText(8 * 60 + 40))
    }

    // ---- Chat commands (bots' public lists) ----

    @Test
    fun botCommandsParsed() {
        val nightbot = """{"_total":3,"status":200,"commands":[
            {"name":"!specs","message":"13900k | 4090","userLevel":"everyone","count":5},
            {"name":"!modonly","message":"secret","userLevel":"moderator"},
            {"name":"xd","message":"moon2M [user] [[count]]","userLevel":"everyone"}]}"""
        val nb = BotCommands.parseNightbot(nightbot)
        assertEquals(listOf("!specs", "xd"), nb.map { it.name })

        val se = """[
            {"command":"pc","aliases":["specs","rig"],"reply":"5800X3D, 32GB","enabled":true,"hidden":false,"accessLevel":100,"enabledOnline":true,"enabledOffline":true},
            {"command":"old","reply":"gone","enabled":false,"hidden":false,"accessLevel":100},
            {"command":"hide","reply":"x","enabled":true,"hidden":true,"accessLevel":100},
            {"command":"subs","reply":"x","enabled":true,"hidden":false,"accessLevel":250},
            {"command":"offlineonly","reply":"x","enabled":true,"hidden":false,"accessLevel":100,"enabledOnline":false,"enabledOffline":true}]"""
        assertEquals(listOf("!pc"), BotCommands.parseStreamElements(se, live = true).map { it.name })
        assertEquals(listOf("!pc", "!offlineonly"), BotCommands.parseStreamElements(se, live = false).map { it.name })
        assertEquals(listOf("!specs", "!rig"), BotCommands.parseStreamElements(se, live = true)[0].aliases)

        val fossa = """{"roles":[],"commands":[
            {"name":"cat","response":"meow","aliases":["kitty"],"role_ids":[],"enabled_online":true,"enabled_offline":true},
            {"name":"mods","response":"x","aliases":[],"role_ids":["CAEQERoCNzc"],"enabled_online":true,"enabled_offline":true},
            {"name":"weather","response":"$(weather)","aliases":[],"role_ids":[],"enabled_online":false,"enabled_offline":true},
            {"name":"empty","response":"","aliases":[],"role_ids":[],"enabled_online":true,"enabled_offline":true}]}"""
        assertEquals(listOf("!cat"), BotCommands.parseFossabot(fossa, live = true).map { it.name })
        assertEquals(listOf("!cat", "!weather"), BotCommands.parseFossabot(fossa, live = false).map { it.name })
    }

    @Test
    fun botCommandsMergedAndSearched() {
        val c = { name: String, reply: String, bot: String -> BotCommands.Command(name, emptyList(), reply, bot) }
        val merged = BotCommands.merge(listOf(
            listOf(c("!pc", "fossa pc", "F"), c("!Zoo", "z", "F")),
            listOf(c("!PC", "se pc", "S"), c("!cat", "meow", "S")),
            listOf(c("xd", "lol", "N")),
        ))
        // One row per name (earlier bots win), A-Z ignoring "!".
        assertEquals(listOf("!cat", "!pc", "xd", "!Zoo"), merged.map { it.name })
        assertEquals("fossa pc", merged[1].reply)
        assertEquals(listOf("!cat"), BotCommands.search(merged, "MEOW").map { it.name })
        assertEquals(listOf("!pc"), BotCommands.search(merged, "pc").map { it.name })
        assertEquals(merged, BotCommands.search(merged, "  "))
    }

    @Test
    fun botPlaceholdersFound() {
        val text = "Hi $(user), uptime [twitch [channel]] count \${count} [1/2]"
        val found = BotCommands.placeholders(text).map { text.substring(it) }
        assertEquals(listOf("$(user)", "[twitch [channel]]", "\${count}"), found)
    }

    // ---- Emotes in the commands table ----

    @Test
    fun botEmoteWordsFound() {
        val emotes = mapOf("moon2E" to 1, "Kappa" to 2, "peepoHas" to 3)
        val text = "moon2E I have annoyed my human Kappa  kappa peepoHas!"
        assertEquals(listOf("moon2E", "Kappa"), BotEmotes.find(text, emotes).map { text.substring(it) })
        assertEquals(listOf("peepoHas"), BotEmotes.find("🤘 peepoHas", emotes).map { "🤘 peepoHas".substring(it) })
        assertTrue(BotEmotes.find("nothing here", emptyMap<String, Int>()).isEmpty())
    }

    @Test
    fun botEmotesFirstSourceWins() {
        val map = BotEmotes.byName(listOf(listOf("a" to "twitch"), listOf("a" to "7tv", "b" to "7tv"), listOf("b" to "bttv", "" to "x"))) { it.first }
        assertEquals(mapOf("a" to ("a" to "twitch"), "b" to ("b" to "7tv")), map)
    }

    @Test
    fun twitchEmotesFromGraphQL() {
        val body = """{"data":{"user":{"subscriptionProducts":[{"emotes":[{"id":"301","token":"moon2E"},{"id":"302","token":"moon2M"}]},{"emotes":[]}]}}}"""
        val emotes = BotEmotes.parseTwitchEmotes(body)
        assertEquals(listOf("moon2E", "moon2M"), emotes.map { it.name })
        assertEquals("https://static-cdn.jtvnw.net/emoticons/v2/301/default/dark/3.0", emotes[0].url4x)
        assertTrue(BotEmotes.parseTwitchEmotes("""{"data":{"user":null}}""").isEmpty())
    }

    // ---- Automatic refresh switches ----

    @Test
    fun autoRefreshSwitches() {
        val keys = AutoRefreshSettings.items.map { it.key }
        assertEquals(keys.size, keys.toSet().size) // one switch per behaviour
        assertEquals("All on", AutoRefreshSettings.summary(13, 13))
        assertEquals("All off", AutoRefreshSettings.summary(0, 13))
        assertEquals("11 of 13 on", AutoRefreshSettings.summary(11, 13))
    }

    // ---- Hold-and-drag seek (VODs) ----

    @Test
    fun holdSeekSteps() {
        val long = 100_000L // far from both ends
        val step = 60f // 3% of a 2000 px wide screen
        val dead = 40f
        fun j(dx: Float, edge: Boolean = false) = HoldSeek.jumpFor(dx, step, dead, edge, long, long)
        assertEquals(0L, j(0f))
        assertEquals(0L, j(-30f)) // back near the start = cancel
        assertEquals(-2L, j(-45f))
        assertEquals(5L, j(100f)) // each step 60 px: 40 + 60
        assertEquals(10L, j(160f))
        assertEquals(-60L, j(-400f)) // 1m after 6 steps
        assertEquals(1200L, j(40f + 14 * 60f)) // 20m after 14 steps (about 45% of the screen)
        assertEquals(3600L, j(40f + 17 * 60f))
        assertEquals(long, j(300f, edge = true)) // at the edge: End
        assertEquals(-long, j(-300f, edge = true)) // Start
        // Longer drags never jump less, and every step that fits can be reached in order.
        val jumps = (0..4000).map { j(it.toFloat()) }
        assertEquals(jumps, jumps.sorted())
        assertEquals(HoldSeek.STEPS.filter { it < long }.toList(), jumps.filter { it > 0 }.distinct())
        // Near the start of the VOD: it stays at the biggest step that fits.
        assertEquals(-30L, HoldSeek.jumpFor(-1500f, step, dead, false, 40, long))
        assertEquals(-40L, HoldSeek.jumpFor(-1500f, step, dead, true, 40, long))
        assertEquals(0L, HoldSeek.jumpFor(-500f, step, dead, false, 0, long)) // nothing to rewind
        // Start / End: on in the last 200 px, off only 60 px back out (no flicker), never when
        // the drag started in that zone, and only on the side you're dragging to.
        val w = 2000f
        assertFalse(HoldSeek.edgeShowing(250f, 900f, -650f, w, false))
        assertTrue(HoldSeek.edgeShowing(190f, 900f, -710f, w, false))
        assertTrue(HoldSeek.edgeShowing(240f, 900f, -660f, w, true)) // wobbled out a little: stays
        assertFalse(HoldSeek.edgeShowing(270f, 900f, -630f, w, true)) // clearly back out
        assertFalse(HoldSeek.edgeShowing(50f, 150f, -100f, w, false)) // started in the zone
        assertTrue(HoldSeek.edgeShowing(1850f, 900f, 950f, w, false)) // End side
        assertFalse(HoldSeek.edgeShowing(190f, 900f, 50f, w, false)) // dragging right: not Start
        assertEquals(1f, HoldSeek.fill(-40, 40))
        assertTrue(HoldSeek.fill(2, long) < HoldSeek.fill(10, long))
        assertEquals("2s", HoldSeek.label(-2))
        assertEquals("1m 30s", HoldSeek.label(90))
        assertEquals("1h 30m", HoldSeek.label(5400))
    }

    // ---- Muted parts (VODs) ----

    @Test
    fun mutedPartsMerged() {
        // Twitch splits muted parts into 3-minute pieces: touching ones become one part.
        val body = """{"data":{"video":{"muteInfo":{"mutedSegmentConnection":{"nodes":[
            {"duration":180,"offset":360},{"duration":180,"offset":0},{"duration":180,"offset":180},
            {"duration":182,"offset":2522},{"duration":180,"offset":3785}]}}}}}"""
        val parts = MutedParts.parse(body)
        assertEquals(listOf(0L until 540_000L, 2_522_000L until 2_704_000L, 3_785_000L until 3_965_000L), parts)
        assertEquals(0L until 540_000L, MutedParts.partAt(parts, 200_000))
        assertNull(MutedParts.partAt(parts, 600_000))
        assertEquals(540_000L, MutedParts.partAt(parts, 539_999)!!.last + 1) // skip lands where the sound returns
        assertTrue(MutedParts.parse("""{"data":{"video":{"muteInfo":null}}}""").isEmpty())
    }

    // ---- Double-tap seek (VODs) ----

    @Test
    fun doubleTapZones() {
        assertEquals(-1, DoubleTapSeek.side(100f, 1000f)) // left 40%
        assertEquals(-1, DoubleTapSeek.side(399f, 1000f))
        assertEquals(0, DoubleTapSeek.side(500f, 1000f)) // middle: the official double-tap
        assertEquals(1, DoubleTapSeek.side(601f, 1000f)) // right 40%
        assertEquals(0, DoubleTapSeek.side(10f, 0f))
        assertEquals("10 seconds", DoubleTapSeek.total(10))
        assertEquals("1 minute", DoubleTapSeek.total(60))
        assertEquals("1 minute 30 seconds", DoubleTapSeek.total(90))
        assertEquals("2 minutes 10 seconds", DoubleTapSeek.total(130))
    }

    // ---- Battery label position ----

    @Test
    fun batteryPlaceInRow() {
        // Row's right edge at 1000, buttons 40 wide, label 50 wide in a 62 wide gap.
        assertEquals(944, BatteryMove.labelLeft(1000, emptyList(), 62, 50)) // far right (no buttons to its right)
        assertEquals(904, BatteryMove.labelLeft(1000, listOf(40), 62, 50)) // left of the ⋮ menu
        assertEquals(824, BatteryMove.labelLeft(1000, listOf(40, 40, 40), 62, 50))
    }

    // ---- Seek bar: fixed-width time labels ----

    @Test
    fun timeLabelsWidestText() {
        assertEquals("−8:88:88 / 8:88:88", ProgressOverlay.widest("−7:48:09 / 7:48:09", '8'))
        assertEquals("00:00", ProgressOverlay.widest("44:31", '0'))
    }

    // ---- Persistent viewer count / uptime ----

    @Test
    fun streamInfoLine() {
        assertEquals("03:12", StreamInfoOverlay.uptime((3 * 60 + 12) * 60_000L + 59_000))
        assertEquals("00:05", StreamInfoOverlay.uptime(5 * 60_000L))
        assertEquals("👁 12,345   ·   ⏱ 03:12", StreamInfoOverlay.line("12,345", "03:12"))
        assertEquals("👁 1.2K", StreamInfoOverlay.line("1.2K", null))
        assertEquals("⏱ 03:12", StreamInfoOverlay.line(null, "03:12"))
        assertNull(StreamInfoOverlay.line(null, null))
    }

    // ---- Ad diagnostics ----

    @Test
    fun adLogTokenAndInfo() {
        val token = java.net.URLEncoder.encode("""{"adblock":false,"show_ads":true,"server_ads":true,"hide_ads":false,"subscriber":false,"turbo":false,"user_id":123,"user_ip":"1.2.3.4","device_id":"abc","player_type":"site","platform":"web","chansub":{"restricted_bitrates":[]}}""", "UTF-8")
        val flags = AdLog.tokenFlags("https://usher.ttvnw.net/api/channel/hls/x.m3u8?allow_source=true&sig=SECRET&token=$token&p=1")!!
        assertTrue(flags.contains("show_ads=true"))
        assertTrue(flags.contains("server_ads=true"))
        assertTrue(flags.contains("player_type=site"))
        assertFalse(flags.contains("123")) // never the user ID
        assertFalse(flags.contains("1.2.3.4")) // never the IP
        assertFalse(flags.contains("abc")) // never the device ID
        assertFalse(flags.contains("SECRET"))
        assertNull(AdLog.tokenFlags("https://example.com/playlist.m3u8"))

        val info = AdLog.twitchInfo(listOf("#EXTM3U", """#EXT-X-TWITCH-INFO:NODE="video-edge-1",MANIFEST-NODE="video-weaver.fra05",CLUSTER="fra05",USER-IP="1.2.3.4",SERVING-ID="sid",USER-COUNTRY="DE",VIDEO-SESSION-ID="vsid",BROADCAST-ID="42",STREAM-TIME="123.4",ORIGIN="s3""""))!!
        assertTrue(info.contains("USER-COUNTRY=DE"))
        assertTrue(info.contains("CLUSTER=fra05"))
        assertTrue(info.contains("BROADCAST-ID=42"))
        assertFalse(info.contains("1.2.3.4")) // never the IP
        assertFalse(info.contains("sid")) // no session / serving IDs
        assertNull(AdLog.twitchInfo(listOf("#EXTM3U")))

        assertTrue(AdLog.isAdTitle("Amazon|123"))
        assertTrue(AdLog.isAdTitle("DCM"))
        assertFalse(AdLog.isAdTitle("live"))
        assertEquals("a".repeat(80) + "…(100)", AdLog.short("a".repeat(100)))
    }

    // ---- Ad log (the same lines as Chatterino5's: these match its test output) ----

    private fun local(text: String): Long =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US).parse(text)!!.time

    @Test
    fun adHistoryLinesAndPruning() {
        val now = local("2026-12-18 14:03:22.123")
        assertEquals("2026-12-18 14:03:22.123  X5s  Ad break over (31 s) / x", AdHistory.line(now, "Ad break over (31 s)\nx"))
        val day = 24L * 60 * 60 * 1000
        val file = AdHistory.line(now - 9 * day, "=== Opened a") + "\n" +
            AdHistory.line(now - 9 * day, "old") + "\n" +
            "continuation of old\n" +
            AdHistory.line(now - 6 * day, "=== Opened b") + "\n" +
            "continuation of new\n" +
            AdHistory.line(now, "newest") + "\n"
        assertEquals(
            "2026-12-12 14:03:22.123  X5s  === Opened b\ncontinuation of new\n2026-12-18 14:03:22.123  X5s  newest\n",
            AdHistory.prune(file, now - 7 * day),
        )
        assertEquals("", AdHistory.prune("", now))
        assertEquals("no newline at end\n", AdHistory.prune("no newline at end", now))
        // A Chatterino5 line prunes the same way.
        assertEquals("", AdHistory.prune("2026-12-01 10:00:00.000  C5   old\n", now - 7 * day))
    }

    @Test
    fun adHistoryTotals() {
        assertEquals("0:42", AdHistory.duration(42))
        assertEquals("2:05", AdHistory.duration(125))
        assertEquals("2:01:01", AdHistory.duration(3600 * 2 + 61))
        assertEquals("no ad breaks", AdHistory.totals(0, 0, 0, 0, 0))
        assertEquals("1 ad break · ads 30 s (on a backup 0 s · hidden 30 s · shown 0 s)", AdHistory.totals(1, 30400, 0, 30400, 0))
        assertEquals("3 ad breaks · ads 75 s (on a backup 40 s · hidden 35 s · shown 0 s)", AdHistory.totals(3, 75000, 40200, 34800, 0))
    }

    @Test
    fun adHistoryMarkers() {
        val start = local("2026-12-18 14:00:10.000")
        assertEquals(
            "ID=stitched-ad-1734-30 CLASS=twitch-stitched-ad START=14:00:10.000 LENGTH=30.000s X-TV-TWITCH-AD-LINE-ITEM-ID=12345 " +
                "X-TV-TWITCH-AD-POD-LENGTH=1 X-TV-TWITCH-AD-ROLL-TYPE=MIDROLL",
            AdHistory.markerText(
                "stitched-ad-1734-30", "twitch-stitched-ad", start, start + 30000,
                listOf("X-TV-TWITCH-AD-ROLL-TYPE" to "MIDROLL", "X-TV-TWITCH-AD-POD-LENGTH" to "1", "X-TV-TWITCH-AD-LINE-ITEM-ID" to "12345", "CLASS" to "twitch-stitched-ad"),
            ),
        )
        val long = "a".repeat(90)
        assertEquals("ID=x START=14:00:10.000 LENGTH=30.500s X-A=${"a".repeat(80)}…(90) X-B=2",
            AdHistory.markerText("x", null, start, start + 30500, listOf("X-B" to "2", "X-A" to long)))
        assertEquals("ID=x START=? LENGTH=? X-A=${"a".repeat(80)}…(90) X-B=2",
            AdHistory.markerText("x", "", null, null, listOf("X-B" to "2", "X-A" to long)))
        assertEquals("ID=y START=14:00:10.000 LENGTH=30.050s", AdHistory.markerText("y", null, start, start + 30050, emptyList()))
        assertEquals("(starts 8.0 s after the newest segment)", AdHistory.markerLead(start - 8000, start))
        assertEquals("(starts 0.3 s after the newest segment)", AdHistory.markerLead(start, start + 250))
        assertEquals("(starts 1.9 s before the newest segment)", AdHistory.markerLead(start, start - 1949))
        assertEquals("(starts 2.0 s before the newest segment)", AdHistory.markerLead(start, start - 1950))
        assertNull(AdHistory.markerLead(null, start))
        assertEquals("segment at 14:00:12.000 is inside ID=stitched-ad-1734-30", AdHistory.rangeReason(start + 2000, "stitched-ad-1734-30"))
        assertEquals("segment title \"Amazon|123\"", AdHistory.titleReason("Amazon|123"))
        assertEquals("30", AdHistory.number(30.0))
        assertEquals("2.5", AdHistory.number(2.5))
    }

    @Test
    fun adHistorySourcesAndSettings() {
        assertEquals("direct", AdHistory.source("https://usher.ttvnw.net/api/channel/hls/x.m3u8?token=t", null))
        assertEquals("eu.luminous.dev", AdHistory.source("https://eu.luminous.dev/live/x?allow_source=true", null))
        assertEquals("eu.luminous.dev", AdHistory.source("https://euc13.playlist.ttvnw.net/v1/playlist/abc.m3u8", "eu.luminous.dev"))
        assertEquals("euc13.playlist.ttvnw.net", AdHistory.source("https://euc13.playlist.ttvnw.net/v1/playlist/abc.m3u8", null))
        assertEquals("direct", AdHistory.source(null, "direct"))
        assertEquals("?", AdHistory.source(null, null))
        assertEquals(
            "Ad settings: player=web/site · hide ads=on · video swap=on (1 backup) · sources: eu.luminous.dev, as.luminous.dev, direct",
            AdHistory.settingsLine("web/site", true, true, 1, true, listOf("eu.luminous.dev", "as.luminous.dev", "direct")),
        )
        assertEquals(
            "Ad settings: player=web/site · hide ads=off · video swap=on (not used with a proxy) · sources: eu.luminous.dev, direct",
            AdHistory.settingsLine("web/site", false, true, null, false, listOf("eu.luminous.dev", "direct")),
        )
        assertEquals(
            "Ad settings: player=web/site · hide ads=off · video swap=off · sources: direct",
            AdHistory.settingsLine("web/site", false, false, null, false, listOf("direct")),
        )
    }

    // ---- Update check ----

    @Test
    fun updateComparesVersions() {
        assertEquals(listOf(1, 66, 0), UpdateCheck.parse("xtra5s-v1.66.0"))
        assertNull(UpdateCheck.parse("latest"))
        assertEquals(true, UpdateCheck.isNewer("xtra5s-v1.66.0", "1.65.0"))
        assertEquals(false, UpdateCheck.isNewer("xtra5s-v1.65.0", "1.65.0")) // same version: no reinstall
        assertEquals(false, UpdateCheck.isNewer("xtra5s-v1.14.0", "1.64.0")) // old numbering is older
        assertEquals(true, UpdateCheck.isNewer("xtra5s-v1.66.1", "1.66.0"))
        assertEquals(true, UpdateCheck.isNewer("xtra5s-v2.0.0", "1.99.9"))
        assertNull(UpdateCheck.isNewer("latest", "1.66.0"))
    }

    // ---- Cheer highlight ----

    @Test
    fun bitsCounted() {
        val names = listOf("Cheer", "Kappa", "supertfCheer")
        assertEquals(200, SpecialMessages.bitsIn(200, "anything", names)) // Twitch's own count wins
        assertEquals(200, SpecialMessages.bitsIn(0, "Cheer100 Cheer100 my boss texted me", names)) // replay: add them up
        assertEquals(1500, SpecialMessages.bitsIn(null, "cheer1000 Kappa500", names))
        assertEquals(5000, SpecialMessages.bitsIn(null, "supertfCheer5000 hi", names))
        assertEquals(0, SpecialMessages.bitsIn(null, "room101 Cheer 100 2024", names)) // not cheers
        assertEquals(0, SpecialMessages.bitsIn(null, "Cheer100", emptyList()))
    }

    // ---- Crash log ----

    @Test
    fun crashLogNewestFirstAndTrimmed() {
        var log = CrashLog.withEntry(null, "one\nerror A")
        log = CrashLog.withEntry(log, "two\nerror B\n")
        assertEquals("${CrashLog.SEPARATOR}\ntwo\nerror B\n${CrashLog.SEPARATOR}\none\nerror A\n", log)
        for (i in 1..30) log = CrashLog.withEntry(log, "crash $i")
        assertEquals(CrashLog.MAX_ENTRIES, log.split("${CrashLog.SEPARATOR}\n").count { it.isNotBlank() })
        assertTrue(log.startsWith("${CrashLog.SEPARATOR}\ncrash 30\n"))
    }

    // ---- Highlights ----

    @Test
    fun highlightColors() {
        assertEquals(0x59112233, UserHighlights.parseColor("#112233")) // default transparency
        assertEquals(0x80112233.toInt(), UserHighlights.parseColor("#80112233"))
        assertEquals(0xFFFF0000.toInt(), UserHighlights.parseColor(" #FFFF0000 "))
        assertNull(UserHighlights.parseColor("#12345"))
        assertNull(UserHighlights.parseColor("nothex"))
        assertNull(UserHighlights.parseColor(null))
        assertEquals("#80112233", UserHighlights.toHex(0x80112233.toInt()))
    }

    @Test
    fun highlightUserList() {
        val entries = UserHighlights.parseEntries("@Foo#FFFF0000, bar  baz;foo\nQux")
        assertEquals(listOf("Foo", "bar", "baz", "Qux"), entries.map { it.first })
        assertEquals(0xFFFF0000.toInt(), entries[0].second)
        assertNull(entries[1].second)
        val again = UserHighlights.parseEntries(UserHighlights.serializeEntries(entries))
        assertEquals(entries, again)
    }

    @Test
    fun highlightGroupsRoundTrip() {
        val groups = listOf(
            UserHighlights.Group("Mods | team", 0xFF00FF00.toInt(), mutableListOf("a", "b_c")),
            UserHighlights.Group("Friends", 0x59112233, mutableListOf()),
        )
        val parsed = UserHighlights.parseGroups(UserHighlights.serializeGroups(groups))
        assertEquals(groups.map { it.name }, parsed.map { it.name })
        assertEquals(groups.map { it.color }, parsed.map { it.color })
        assertEquals(groups.map { it.members }, parsed.map { it.members })
        assertTrue(UserHighlights.parseGroups(null).isEmpty())
        assertTrue(UserHighlights.parseGroups("broken line").isEmpty())
    }
}
