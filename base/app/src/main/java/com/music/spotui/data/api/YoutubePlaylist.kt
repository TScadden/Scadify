package com.music.spotui.data.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** One video of a YouTube playlist, as the playlist's own page lists it. */
data class YtPlaylistEntry(
    val videoId: String,
    val title: String,
    /** The channel that posted the video, when the page states one. */
    val channel: String,
    /** The video's length as the page states it; 0 when it states none (a deleted or private entry). */
    val durationMs: Long,
)

/**
 * What a playlist page yielded: its title, the videos its first page lists
 * (in page order), the total the page states for the playlist when it
 * states one, and whether the listing is only the first page of a longer
 * list — stated, never dressed up as the whole.
 */
data class YtPlaylistRead(
    val title: String,
    val entries: List<YtPlaylistEntry>,
    val declaredTotal: Int?,
    val truncated: Boolean,
)

/**
 * The facts of one playlist import, kept the way [YoutubeReadout] keeps a
 * video read's: what the page legs answered, what the page listed, and a
 * line per song saying how it ended — the real catalog song, a file saved
 * from the video, or skipped with its plain reason (and the raw diagnostic
 * beneath a refusal, the v49 discipline). The import dialog's Read details
 * shows this; a short haul is diagnosed from it, not guessed at.
 */
class YoutubePlaylistReadout(val listId: String) {
    val legs = ArrayList<YoutubeLeg>()

    var playlistTitle: String = ""
    var enumerated: Int = 0
    var declaredTotal: Int? = null
    var truncated: Boolean = false

    /** One song's ending: its title, its outcome in plain words, and its converter job's history when it had one. */
    data class SongLine(val title: String, val outcome: String, val converterHistory: String = "")

    val songs = ArrayList<SongLine>()

    /** The totals line, in the video read's `save:` shape (see [YoutubeReadout.saveOutcome]). */
    var saveTotals: String = ""

    fun text(): String = buildString {
        appendLine("YOUTUBE PLAYLIST READ")
        appendLine("playlist: $listId")
        legs.forEach { leg ->
            appendLine(
                "${leg.label}: ${leg.url} -> http ${leg.http?.toString() ?: "none"}, " +
                    "${leg.bytes} bytes — ${leg.facts}",
            )
        }
        appendLine("title: ${playlistTitle.ifBlank { "(none)" }}")
        appendLine(
            "songs listed: $enumerated" +
                (declaredTotal?.let { " of $it stated" } ?: "") +
                if (truncated) " — the page showed the first page only" else "",
        )
        songs.forEachIndexed { i, song ->
            appendLine("song ${i + 1}: ${song.title} — ${song.outcome}")
            if (song.converterHistory.isNotBlank()) appendLine("  converter: ${song.converterHistory}")
        }
        if (saveTotals.isNotBlank()) appendLine("save: $saveTotals")
    }.trimEnd()
}

/**
 * Reading a YouTube playlist's own page for its video list, with no account:
 * the page's initial data names the playlist, states its size, and lists
 * its first page of videos. Two item shapes are accepted, because the page
 * has carried both: the current `lockupViewModel` (the video's id as its
 * contentId, its title and channel in its metadata, its length as the
 * thumbnail's badge text) and the older `playlistVideoRenderer` (id, title,
 * channel and length as its own fields). The walk is scoped to the page's
 * `contents` — the sidebar's recommendations are not the playlist.
 *
 * A long playlist's page lists only its first page (30 videos on the page
 * captured from Boston's list, of 50 stated) and carries a continuation
 * marker for the rest. The import takes what the page gave and says so —
 * [YtPlaylistRead.truncated], from the continuation marker or from the
 * stated total outrunning the list — rather than pretending the first
 * page was the whole list. The parser's fixtures are raw captures of this
 * fetch's own answers (the v38 rule), Boston's playlist among them.
 *
 * The page is asked for as a desktop browser first (the variant proven to
 * carry the full initial data), then as a mobile one, mirroring
 * [YoutubeWatchPage]'s chapter fetch.
 */
object YoutubePlaylistPage {
    private val http by lazy { OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build() }
    private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"
    private const val MOBILE_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36"

    private val VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")
    private val STATED_TOTAL = Regex("""^([\d,]+)\s+(videos|songs)$""")
    private val TIMESTAMP = Regex("""^\d{1,3}:\d{2}(:\d{2})?$""")

    private data class Page(val html: String, val status: Int, val bytes: Int, val finalUrl: String)

    private fun fetch(listId: String, ua: String): Page? = runCatching {
        val req = Request.Builder().url("https://www.youtube.com/playlist?list=$listId")
            .header("User-Agent", ua).header("Accept-Language", "en-US").build()
        http.newCall(req).execute().use { r ->
            val text = r.body.string()
            Page(text, r.code, text.toByteArray(Charsets.UTF_8).size, r.request.url.toString())
        }
    }.getOrNull()

    /**
     * The playlist's read, or null when neither page variant answered with
     * one. Every page asked for is recorded in [readout] when one is given.
     */
    suspend fun fetch(listId: String, readout: YoutubePlaylistReadout? = null): YtPlaylistRead? =
        withContext(Dispatchers.IO) {
            var firstRead: YtPlaylistRead? = null
            for ((tag, ua) in listOf("desktop" to DESKTOP_UA, "mobile" to MOBILE_UA)) {
                val page = fetch(listId, ua)
                val read = page?.let { fromHtml(it.html) }
                readout?.legs?.add(
                    YoutubeLeg(
                        label = "playlist page ($tag)",
                        url = "youtube.com/playlist?list=$listId",
                        http = page?.status,
                        bytes = page?.bytes ?: 0,
                        facts = when {
                            page == null -> "no answer (connection)"
                            read == null -> "final url ${page.finalUrl}, no playlist data in the page"
                            else -> "final url ${page.finalUrl}, title \"${read.title}\", " +
                                "${read.entries.size} songs listed" +
                                (read.declaredTotal?.let { ", the page states $it in the playlist" } ?: "") +
                                if (read.truncated) ", first page only" else ""
                        },
                    ),
                )
                if (read != null) {
                    if (read.entries.isNotEmpty()) return@withContext read
                    if (firstRead == null) firstRead = read
                }
            }
            firstRead
        }

    /**
     * A page's HTML → its playlist read: the `ytInitialData` object is
     * lifted out of the page text (balanced braces, as the chapter walk
     * lifts its renderers) and parsed. Every occurrence is tried — the
     * first text that mentions the name is not always the assignment.
     */
    fun fromHtml(html: String): YtPlaylistRead? {
        var from = 0
        while (true) {
            val key = html.indexOf("ytInitialData", from)
            if (key < 0) return null
            from = key + 1
            val obj = YoutubeWatchPage.extractJsonObject(html, key) ?: continue
            val root = runCatching { JSONObject(obj) }.getOrNull() ?: continue
            if (!root.has("contents")) continue
            parseInitialData(root)?.let { return it }
        }
    }

    /**
     * The page's initial data → the playlist read. Pure: driven by tests
     * against the captured page data. Null when the data names neither a
     * title nor a single video — an error page's data, not a playlist's.
     */
    fun parseInitialData(root: JSONObject): YtPlaylistRead? {
        val contents = root.optJSONObject("contents") ?: return null
        val entries = ArrayList<YtPlaylistEntry>()
        var continuation = false
        fun walk(node: Any?) {
            when (node) {
                is JSONObject -> {
                    if (node.has("continuationItemRenderer") || node.has("continuationItemViewModel")) {
                        continuation = true
                    }
                    node.optJSONObject("lockupViewModel")?.let { lockupEntry(it) }?.let { entries += it }
                    node.optJSONObject("playlistVideoRenderer")?.let { legacyEntry(it) }?.let { entries += it }
                    val keys = node.keys()
                    while (keys.hasNext()) walk(node.opt(keys.next()))
                }
                is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i))
            }
        }
        walk(contents)
        val title = root.optJSONObject("metadata")?.optJSONObject("playlistMetadataRenderer")
            ?.optString("title")?.takeIf { it.isNotBlank() }
            ?: root.optJSONObject("microformat")?.optJSONObject("microformatDataRenderer")
                ?.optString("title")?.takeIf { it.isNotBlank() }
            ?: root.optJSONObject("header")?.let { header ->
                header.optJSONObject("pageHeaderRenderer")?.optString("pageTitle")?.takeIf { it.isNotBlank() }
                    ?: header.optJSONObject("playlistHeaderRenderer")?.let { textOf(it.opt("title")) }
            }
            ?: ""
        val declaredTotal = root.optJSONObject("header")?.let { statedTotal(it) }
        if (entries.isEmpty() && title.isBlank()) return null
        return YtPlaylistRead(
            title = title,
            entries = entries,
            declaredTotal = declaredTotal,
            truncated = continuation || (declaredTotal != null && declaredTotal > entries.size),
        )
    }

    /** The total the page's header states for the playlist ("50 videos"), or null when it states none. */
    private fun statedTotal(header: JSONObject): Int? {
        var found: Int? = null
        fun walk(node: Any?) {
            if (found != null) return
            when (node) {
                is String -> STATED_TOTAL.matchEntire(node.trim())?.let {
                    found = it.groupValues[1].replace(",", "").toIntOrNull()
                }
                is JSONObject -> {
                    val keys = node.keys()
                    while (keys.hasNext()) walk(node.opt(keys.next()))
                }
                is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i))
            }
        }
        walk(header)
        return found
    }

    /** A `lockupViewModel` → its entry, or null when it is not a video with an id and a title. */
    private fun lockupEntry(lockup: JSONObject): YtPlaylistEntry? {
        val type = lockup.optString("contentType")
        if (type.isNotBlank() && type != "LOCKUP_CONTENT_TYPE_VIDEO") return null
        val id = lockup.optString("contentId")
        if (!VIDEO_ID.matches(id)) return null
        val meta = lockup.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
            ?: return null
        val title = textOf(meta.opt("title")) ?: return null
        val rows = meta.optJSONObject("metadata")?.optJSONObject("contentMetadataViewModel")
            ?.optJSONArray("metadataRows")
        val channel = rows?.optJSONObject(0)?.optJSONArray("metadataParts")?.let { parts ->
            (0 until parts.length()).joinToString("") { i ->
                textOf(parts.optJSONObject(i)?.opt("text")) ?: ""
            }
        }?.trim().orEmpty()
        // The length rides as the thumbnail's badge text ("4:13") — the
        // only timestamp-shaped badge on the item.
        var durationMs = 0L
        val overlays = lockup.optJSONObject("contentImage")?.optJSONObject("thumbnailViewModel")
            ?.optJSONArray("overlays")
        if (overlays != null) {
            outer@ for (i in 0 until overlays.length()) {
                val badges = overlays.optJSONObject(i)?.optJSONObject("thumbnailBottomOverlayViewModel")
                    ?.optJSONArray("badges") ?: continue
                for (j in 0 until badges.length()) {
                    val text = badges.optJSONObject(j)?.optJSONObject("thumbnailBadgeViewModel")
                        ?.optString("text")?.trim().orEmpty()
                    if (TIMESTAMP.matches(text)) {
                        durationMs = YoutubeWatchPage.timestampTextMs(text) ?: 0L
                        break@outer
                    }
                }
            }
        }
        return YtPlaylistEntry(id, title, channel, durationMs)
    }

    /** A `playlistVideoRenderer` → its entry (the page's older item shape). */
    private fun legacyEntry(renderer: JSONObject): YtPlaylistEntry? {
        val id = renderer.optString("videoId")
        if (!VIDEO_ID.matches(id)) return null
        val title = textOf(renderer.opt("title")) ?: return null
        val channel = textOf(renderer.opt("shortBylineText")).orEmpty()
        val durationMs = renderer.optString("lengthSeconds").toLongOrNull()?.times(1000)
            ?: textOf(renderer.opt("lengthText"))?.let { YoutubeWatchPage.timestampTextMs(it) }
            ?: 0L
        return YtPlaylistEntry(id, title, channel, durationMs)
    }

    /** A {simpleText} / {runs} / {content} node → its text, or null when it carries none. */
    private fun textOf(node: Any?): String? = when (node) {
        is String -> node
        is JSONObject -> node.optString("content").ifBlank {
            node.optString("simpleText")
        }.ifBlank {
            node.optJSONArray("runs")?.let { runs ->
                (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
            }.orEmpty()
        }.ifBlank { null }
        else -> null
    }
}
