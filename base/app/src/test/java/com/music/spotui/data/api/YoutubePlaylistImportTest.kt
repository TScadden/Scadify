package com.music.spotui.data.api

import android.content.Context
import android.net.Uri
import com.music.spotui.data.local.ImportedPlaylists
import com.music.spotui.data.local.LocalPlaylists
import com.music.spotui.data.local.LocalTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The playlist page parser (v50), pinned against raw captures of the app's
 * own fetch of Boston's playlist — the page's actual initial data, byte for
 * byte (the v38 rule: never yt-dlp's normalised extraction). The page lists
 * the first 30 of the 50 videos it states, and the read says exactly that.
 */
class YoutubePlaylistParseTest {

    private fun resourceText(name: String): String =
        javaClass.getResourceAsStream("/youtube/$name")!!.readBytes().toString(Charsets.UTF_8)

    @Test
    fun bostonsPlaylistParsesFromThePagesOwnData() {
        val read = YoutubePlaylistPage.parseInitialData(
            JSONObject(resourceText("playlist-boston-initial-data.json")),
        ) ?: throw AssertionError("the captured page data did not parse")
        assertEquals("Frank Ocean unreleased songs", read.title)
        // The page lists its first page only: 30 of the 50 it states, and
        // the read carries that honestly instead of dressing 30 up as all.
        assertEquals(30, read.entries.size)
        assertEquals(50, read.declaredTotal)
        assertTrue(read.truncated)
        val first = read.entries.first()
        assertEquals("94rTIxrEf5o", first.videoId)
        assertEquals("Analog 2 (feat. Tyler The Creator) - Frank Ocean", first.title)
        assertEquals("Christian Franklyn", first.channel)
        assertEquals(253_000L, first.durationMs)
        val second = read.entries[1]
        assertEquals("sX02CiINEy0", second.videoId)
        assertEquals("Frank Ocean-Ally Avatar(unreleased track) ( 2014)", second.title)
        assertEquals(115_000L, second.durationMs)
        val last = read.entries.last()
        assertEquals("lnewzOTfmhY", last.videoId)
        assertEquals("Frank Ocean - Nights (Demo)", last.title)
        assertEquals("Averagecouchgamer", last.channel)
        assertEquals(373_000L, last.durationMs)
    }

    @Test
    fun theReadIsFoundInThePagesOwnHtml() {
        val read = YoutubePlaylistPage.fromHtml(resourceText("playlist-boston-page-slice.html"))
            ?: throw AssertionError("the captured page slice did not yield its playlist")
        assertEquals("Frank Ocean unreleased songs", read.title)
        assertEquals(30, read.entries.size)
        assertEquals(50, read.declaredTotal)
        assertTrue(read.truncated)
        assertEquals("94rTIxrEf5o", read.entries.first().videoId)
    }

    /** One video lockup in the page's current shape, built node by node. */
    private fun lockup(id: String, title: String, duration: String, channel: String): JSONObject {
        val channelRow = JSONObject().put(
            "metadataParts",
            org.json.JSONArray().put(JSONObject().put("text", JSONObject().put("content", channel))),
        )
        val badge = JSONObject().put(
            "thumbnailBadgeViewModel",
            JSONObject().put("text", duration),
        )
        val overlay = JSONObject().put(
            "thumbnailBottomOverlayViewModel",
            JSONObject().put("badges", org.json.JSONArray().put(badge)),
        )
        val meta = JSONObject()
            .put("title", JSONObject().put("content", title))
            .put(
                "metadata",
                JSONObject().put(
                    "contentMetadataViewModel",
                    JSONObject().put("metadataRows", org.json.JSONArray().put(channelRow)),
                ),
            )
        val lockupMeta = JSONObject().put("lockupMetadataViewModel", meta)
        val image = JSONObject().put(
            "thumbnailViewModel",
            JSONObject().put("overlays", org.json.JSONArray().put(overlay)),
        )
        return JSONObject().put(
            "lockupViewModel",
            JSONObject()
                .put("contentId", id)
                .put("contentType", "LOCKUP_CONTENT_TYPE_VIDEO")
                .put("metadata", lockupMeta)
                .put("contentImage", image),
        )
    }

    private fun pageWith(entries: List<JSONObject>, statedTotal: String?, continuation: Boolean): JSONObject {
        val contents = JSONObject()
        val items = org.json.JSONArray()
        entries.forEach { items.put(it) }
        if (continuation) {
            items.put(JSONObject("""{"continuationItemViewModel":{"trigger":"CONTINUATION_TRIGGER_ON_ITEM_SHOWN"}}"""))
        }
        contents.put(
            "twoColumnBrowseResultsRenderer",
            JSONObject().put(
                "tabs",
                org.json.JSONArray().put(
                    JSONObject().put(
                        "tabRenderer",
                        JSONObject().put(
                            "content",
                            JSONObject().put(
                                "sectionListRenderer",
                                JSONObject().put(
                                    "contents",
                                    org.json.JSONArray().put(
                                        JSONObject().put(
                                            "itemSectionRenderer",
                                            JSONObject().put("contents", items),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val root = JSONObject()
        root.put("contents", contents)
        root.put("metadata", JSONObject().put("playlistMetadataRenderer", JSONObject().put("title", "Synthetic List")))
        if (statedTotal != null) {
            // The header subtree, built node by node: a channel part and the
            // stated-total part ("150 videos") the parser reads its total from.
            val parts = org.json.JSONArray()
            parts.put(JSONObject().put("text", JSONObject().put("content", "A Channel")))
            parts.put(JSONObject().put("text", JSONObject().put("content", statedTotal)))
            val header = JSONObject().put(
                "pageHeaderRenderer",
                JSONObject()
                    .put("pageTitle", "Synthetic List")
                    .put(
                        "content",
                        JSONObject().put(
                            "pageHeaderViewModel",
                            JSONObject().put(
                                "metadata",
                                JSONObject().put(
                                    "contentMetadataViewModel",
                                    JSONObject().put(
                                        "metadataRows",
                                        org.json.JSONArray().put(JSONObject().put("metadataParts", parts)),
                                    ),
                                ),
                            ),
                        ),
                    ),
            )
            root.put("header", header)
        }
        return root
    }

    @Test
    fun aFirstPageOfALongerListStatesItself() {
        val three = listOf(
            lockup("video000001", "One", "1:00", "Chan"),
            lockup("video000002", "Two", "2:00", "Chan"),
            lockup("video000003", "Three", "3:00", "Chan"),
        )
        // Stated total outruns the page, and a continuation marker rides
        // along: the read is the first page, and says so.
        val partial = YoutubePlaylistPage.parseInitialData(pageWith(three, "150 videos", continuation = true))
            ?: throw AssertionError("no read")
        assertEquals(3, partial.entries.size)
        assertEquals(150, partial.declaredTotal)
        assertTrue(partial.truncated)
        // The stated total alone convicts too (a page shape without the marker).
        val byTotal = YoutubePlaylistPage.parseInitialData(pageWith(three, "150 videos", continuation = false))
            ?: throw AssertionError("no read")
        assertTrue(byTotal.truncated)
        // A page that lists everything its header states is whole.
        val whole = YoutubePlaylistPage.parseInitialData(pageWith(three, "3 videos", continuation = false))
            ?: throw AssertionError("no read")
        assertEquals(3, whole.entries.size)
        assertEquals(3, whole.declaredTotal)
        assertFalse(whole.truncated)
    }

    @Test
    fun theOlderRendererShapeParsesToo() {
        val root = JSONObject(
            """{"contents":{"browse":{"playlistVideoListRenderer":{"contents":[
              {"playlistVideoRenderer":{"videoId":"94rTIxrEf5o",
                "title":{"runs":[{"text":"Song One"}]},
                "shortBylineText":{"runs":[{"text":"Chan"}]},
                "lengthText":{"simpleText":"4:13"},"lengthSeconds":"253"}},
              {"playlistVideoRenderer":{"videoId":"sX02CiINEy0",
                "title":{"simpleText":"Song Two"},"lengthSeconds":"115"}}
            ]}}},
            "metadata":{"playlistMetadataRenderer":{"title":"Legacy List"}}}""",
        )
        val read = YoutubePlaylistPage.parseInitialData(root) ?: throw AssertionError("no read")
        assertEquals("Legacy List", read.title)
        assertEquals(2, read.entries.size)
        assertEquals("Song One", read.entries[0].title)
        assertEquals("Chan", read.entries[0].channel)
        assertEquals(253_000L, read.entries[0].durationMs)
        assertEquals("Song Two", read.entries[1].title)
        assertEquals(115_000L, read.entries[1].durationMs)
        assertEquals(null, read.declaredTotal)
        assertFalse(read.truncated)
    }
}

/**
 * The playlist import session (v50) against stood-in seams: a fake
 * converter hunt serving the converter's real WebM fixture (or failing,
 * per video), the page read stood in for, and the publish stood in for —
 * the production session, its order, its skips and its assembly are
 * what's pinned. The end-to-end proof is the paste against the real Pi.
 * Each test names its playlist distinctly: the local playlist store
 * persists across this class's methods, and a shared name would hand a
 * test an earlier test's playlist.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class YoutubePlaylistImportSessionTest {

    private fun fixtureBytes(): ByteArray =
        javaClass.getResourceAsStream("/youtube/american-wedding.webm")!!.readBytes()

    private fun entries(vararg titles: String): List<YtPlaylistEntry> =
        titles.mapIndexed { i, title ->
            YtPlaylistEntry("video00000${i + 1}", title, "Some Channel", 200_000L)
        }

    private fun savedTrack(id: Long, seg: YtSegment) = LocalTrack(
        id = id, uri = Uri.parse("content://media/external_primary/audio/media/$id"),
        title = seg.title, artist = seg.artist, album = "Test List",
        durationMs = seg.durationMs, artUri = Uri.EMPTY,
    )

    private fun awaitState(
        session: YoutubePlaylistImportSession,
        timeoutMs: Long = 30_000,
        pick: (YoutubePlaylistImportState) -> Boolean,
    ): YoutubePlaylistImportState {
        val deadline = System.currentTimeMillis() + timeoutMs
        var state = session.state.value
        while (System.currentTimeMillis() < deadline) {
            state = session.state.value
            if (pick(state)) break
            Thread.sleep(25)
        }
        return state
    }

    /**
     * A session whose hunts are the production hunt with its converter
     * stood in for: [failing] video ids get a converter error, the rest
     * get the fixture's bytes. A WebView session opening fails the test —
     * a playlist hunt never reaches for one.
     */
    private fun session(
        context: Context,
        read: YtPlaylistRead?,
        failing: Set<String> = emptySet(),
        listReads: AtomicInteger? = null,
    ): YoutubePlaylistImportSession {
        val session = YoutubePlaylistImportSession(context, "PLtestlist50", "https://youtube.com/playlist?list=PLtestlist50")
        session.listReader = { _, _ -> listReads?.incrementAndGet(); read }
        session.converterConfigProvider = { YoutubeConverterConfig("http://127.0.0.1:9", "key") }
        session.huntFactory = { videoId, videoUrl, videoReadout, config, onPhase ->
            YoutubeAudioHunt(
                context = context,
                videoId = videoId,
                pageUrl = videoUrl,
                readout = videoReadout,
                cancelled = AtomicBoolean(false),
                converterConfig = config,
                onState = onPhase,
                onWebSession = { throw AssertionError("a playlist hunt never opens a WebView") },
                converterFetch = { dest, _ ->
                    if (videoId in failing) {
                        YoutubeConverter.Result.Failed("converter error: yt-dlp found nothing")
                    } else {
                        dest.writeBytes(fixtureBytes())
                        YoutubeConverter.Result.Ok(dest, "audio/webm")
                    }
                },
                converterOnly = true,
            )
        }
        return session
    }

    @Test
    fun aThreeVideoPlaylistLandsAllThreeInOrderInOneNewPlaylist() {
        val context = RuntimeEnvironment.getApplication()
        LocalPlaylists.init(context)
        ImportedPlaylists.init(context)
        val read = YtPlaylistRead("Test List Order", entries("Song One", "Song Two", "Song Three"), 3, truncated = false)
        val session = session(context, read)
        session.completer = { songs -> songs }
        val ids = AtomicInteger(100)
        session.publishOne = { _, seg, _, _, _ ->
            YoutubeSplit.PublishOutcome.Saved(savedTrack(ids.incrementAndGet().toLong(), seg))
        }
        val scope = CoroutineScope(Dispatchers.Default)
        session.start(scope)
        val end = awaitState(session) {
            it is YoutubePlaylistImportState.Done || it is YoutubePlaylistImportState.Failed
        }
        val done = end as? YoutubePlaylistImportState.Done
        assertTrue("expected Done, was $end (${session.readout.text()})", done != null)
        assertEquals(3, done!!.made)
        assertEquals(3, done.total)
        assertEquals(0, done.foundReal)
        assertEquals(3, done.savedLocal)
        assertTrue(done.skipped.isEmpty())
        assertFalse(done.cancelled)
        val playlist = LocalPlaylists.list().single { it.name == "Test List Order" }
        assertEquals(
            listOf("Song One", "Song Two", "Song Three"),
            playlist.items.map { it.title },
        )
        assertTrue(
            "readout: ${session.readout.text()}",
            session.readout.text().contains("song 2: Song Two — saved as a file from the video"),
        )
        assertTrue(session.readout.text().contains("save: 0 saved as real songs, 3 saved as files from the video"))
        scope.coroutineContext[Job]?.cancel()
    }

    @Test
    fun aMiddleVideoTheConverterErrorsOnIsSkippedAndNamed() {
        val context = RuntimeEnvironment.getApplication()
        LocalPlaylists.init(context)
        ImportedPlaylists.init(context)
        val read = YtPlaylistRead("Test List Skip", entries("Song One", "Song Two", "Song Three"), 3, truncated = false)
        val session = session(context, read, failing = setOf("video000002"))
        session.completer = { songs -> songs }
        val ids = AtomicInteger(200)
        session.publishOne = { _, seg, _, _, _ ->
            YoutubeSplit.PublishOutcome.Saved(savedTrack(ids.incrementAndGet().toLong(), seg))
        }
        val scope = CoroutineScope(Dispatchers.Default)
        session.start(scope)
        val end = awaitState(session) {
            it is YoutubePlaylistImportState.Done || it is YoutubePlaylistImportState.Failed
        }
        val done = end as? YoutubePlaylistImportState.Done
        assertTrue("expected Done, was $end (${session.readout.text()})", done != null)
        assertEquals(2, done!!.made)
        assertEquals(1, done.skipped.size)
        assertEquals("Song Two", done.skipped[0].title)
        assertTrue(
            "skip reason: ${done.skipped[0].reason}",
            done.skipped[0].reason.contains("the converter couldn't fetch it"),
        )
        val playlist = LocalPlaylists.list().single { it.name == "Test List Skip" }
        assertEquals(listOf("Song One", "Song Three"), playlist.items.map { it.title })
        assertTrue(
            "readout: ${session.readout.text()}",
            session.readout.text().contains("song 2: Song Two — skipped"),
        )
        scope.coroutineContext[Job]?.cancel()
    }

    @Test
    fun aVideoWhoseSongTheCatalogKnowsLandsAsTheRealSong() {
        val context = RuntimeEnvironment.getApplication()
        LocalPlaylists.init(context)
        ImportedPlaylists.init(context)
        val read = YtPlaylistRead("Test List Match", entries("Song One", "Song Two", "Song Three"), 3, truncated = false)
        val session = session(context, read)
        session.completer = { songs ->
            songs.map { if (it.title == "Song Two") it.copy(catalogKey = "deezer:test") else it }
        }
        session.catalogRow = { match ->
            LocalTrack(
                id = 7L, uri = Uri.parse("content://catalog/7"),
                title = match.title, artist = match.artist, album = match.album,
                durationMs = match.durationMs, artUri = Uri.EMPTY,
            )
        }
        val publishes = AtomicInteger(0)
        val ids = AtomicInteger(300)
        session.publishOne = { _, seg, _, _, _ ->
            publishes.incrementAndGet()
            YoutubeSplit.PublishOutcome.Saved(savedTrack(ids.incrementAndGet().toLong(), seg))
        }
        val scope = CoroutineScope(Dispatchers.Default)
        session.start(scope)
        val end = awaitState(session) {
            it is YoutubePlaylistImportState.Done || it is YoutubePlaylistImportState.Failed
        }
        val done = end as? YoutubePlaylistImportState.Done
        assertTrue("expected Done, was $end (${session.readout.text()})", done != null)
        assertEquals(3, done!!.made)
        assertEquals(1, done.foundReal)
        assertEquals(2, done.savedLocal)
        assertEquals("the matched song is never published", 2, publishes.get())
        val playlist = LocalPlaylists.list().single { it.name == "Test List Match" }
        assertEquals(
            listOf("Song One", "Song Two", "Song Three"),
            playlist.items.map { it.title },
        )
        scope.coroutineContext[Job]?.cancel()
    }

    @Test
    fun withNoConverterConfiguredTheImportRefusesBeforeAnyRequest() {
        val context = RuntimeEnvironment.getApplication()
        LocalPlaylists.init(context)
        ImportedPlaylists.init(context)
        val listReads = AtomicInteger(0)
        val hunts = AtomicInteger(0)
        val read = YtPlaylistRead("Test List None", entries("Song One"), 1, truncated = false)
        val session = YoutubePlaylistImportSession(context, "PLtestlist50")
        session.listReader = { _, _ -> listReads.incrementAndGet(); read }
        session.converterConfigProvider = { null }
        session.huntFactory = { _, _, _, _, _ ->
            hunts.incrementAndGet()
            throw AssertionError("no hunt may be built without a converter")
        }
        val scope = CoroutineScope(Dispatchers.Default)
        session.start(scope)
        val end = awaitState(session) { it == YoutubePlaylistImportState.NoConverter }
        assertEquals(YoutubePlaylistImportState.NoConverter, end)
        assertEquals("the playlist page is never even read", 0, listReads.get())
        assertEquals(0, hunts.get())
        assertTrue(LocalPlaylists.list().none { it.name == "Test List None" })
        scope.coroutineContext[Job]?.cancel()
    }

    @Test
    fun aCancelAfterTheFirstSongKeepsItAndStops() {
        val context = RuntimeEnvironment.getApplication()
        LocalPlaylists.init(context)
        ImportedPlaylists.init(context)
        val read = YtPlaylistRead("Test List Cancel", entries("Song One", "Song Two", "Song Three"), 3, truncated = false)
        val session = session(context, read)
        session.completer = { songs -> songs }
        val ids = AtomicInteger(400)
        session.publishOne = { _, seg, _, _, _ ->
            // The user cancels while the first song is being saved: the
            // song lands, and no further song starts.
            session.cancel()
            YoutubeSplit.PublishOutcome.Saved(savedTrack(ids.incrementAndGet().toLong(), seg))
        }
        val scope = CoroutineScope(Dispatchers.Default)
        session.start(scope)
        val end = awaitState(session) {
            it is YoutubePlaylistImportState.Done || it is YoutubePlaylistImportState.Failed
        }
        val done = end as? YoutubePlaylistImportState.Done
        assertTrue("expected Done, was $end (${session.readout.text()})", done != null)
        assertTrue(done!!.cancelled)
        assertEquals(1, done.made)
        val playlist = LocalPlaylists.list().single { it.name == "Test List Cancel" }
        assertEquals(listOf("Song One"), playlist.items.map { it.title })
        scope.coroutineContext[Job]?.cancel()
    }
}
