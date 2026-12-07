package com.music.spotui.data.api

import android.content.Context
import android.net.Uri
import com.music.spotui.data.local.ImportedPlaylists
import com.music.spotui.data.local.LocalMetadata
import com.music.spotui.data.local.LocalPlaylists
import com.music.spotui.data.local.LocalTrack
import com.music.spotui.data.preferences.YoutubeConverterPref
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * The v48 cut clock's policy, on the series the converter's WebM actually
 * carries (measured off the fixture: first frame at −6,500 µs, ~20 ms
 * steps, 9,979 frames): a negative first time is the Opus pre-skip, never
 * the end of the song.
 */
class YoutubeCutClockTest {

    @Test
    fun aNegativeFirstFrameIsThePreSkipNotTheEnd() {
        val clock = YoutubeSplit.CutClock(200_000_000L)
        var previous = -1L
        var first = -1L
        var last = -1L
        for (i in 0 until 9_979) {
            val pts = -6_500L + i * 20_000L
            val out = clock.offer(pts)
            assertTrue("frame $i at $pts was refused", out != null)
            if (i == 0) first = out!!
            assertTrue("output went backwards at frame $i", out!! >= previous)
            previous = out
            last = out
        }
        assertEquals(0L, first)
        assertEquals(199_560_000L, last)
    }

    @Test
    fun aFrameAtTheEndStopsTheCut() {
        val clock = YoutubeSplit.CutClock(100_000L)
        assertEquals(0L, clock.offer(-6_500L))
        assertEquals(26_500L, clock.offer(20_000L))
        assertEquals(null, clock.offer(100_000L))
        assertEquals(null, clock.offer(120_000L))
    }
}

/**
 * The one-song session's save outcomes (v48), end to end through the
 * production session with the converter stood in for by the fixture server
 * serving the converter's real WebM bytes: the song lands as a published
 * file when the catalog has no match, as the real song when it does, and a
 * refused save ends the import as an honest failure — never as silence,
 * never wearing the cut's name.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, shadows = [WebmFileExtractorShadow::class])
class YoutubeOneSongSaveTest {

    private fun fixtureBytes(): ByteArray =
        javaClass.getResourceAsStream("/youtube/american-wedding.webm")!!.readBytes()

    private fun savedTrack(seg: YtSegment, album: String) = LocalTrack(
        id = 9L, uri = Uri.parse("content://media/external_primary/audio/media/9"),
        title = seg.title, artist = seg.artist, album = album,
        durationMs = seg.durationMs, artUri = Uri.EMPTY,
    )

    private fun oneSongSession(context: Context): YoutubeImportSession {
        val session = YoutubeImportSession(context, "vid", "https://youtu.be/vid")
        session.infoReader = { _, _ ->
            YtPlayerInfo(
                title = "Frank Ocean - American Wedding (Lyrics)", channel = "Lyrica Drift",
                durationMs = 200_000, description = "", audio = null,
                playability = "OK", cipherOnly = false, hasVideoDetails = true,
            )
        }
        session.chaptersReader = { _, _ -> emptyList() }
        return session
    }

    private fun awaitState(
        session: YoutubeImportSession,
        timeoutMs: Long = 30_000,
        pick: (YoutubeImportState) -> Boolean,
    ): YoutubeImportState {
        val deadline = System.currentTimeMillis() + timeoutMs
        var state = session.state.value
        while (System.currentTimeMillis() < deadline) {
            state = session.state.value
            if (pick(state)) break
            Thread.sleep(25)
        }
        return state
    }

    private fun withConverterServer(context: Context, block: () -> Unit) {
        val server = YoutubeConverterTestFixtures.serverWebm(fixtureBytes())
        try {
            YoutubeConverterPref.setBase(context, server.base)
            YoutubeConverterPref.setKey(context, "secret")
            block()
        } finally {
            server.close()
            YoutubeConverterPref.setBase(context, "")
            YoutubeConverterPref.setKey(context, "")
        }
    }

    @Test
    fun aOneSongSaveWithNoCatalogMatchLandsAsAFileInThePlaylist() {
        val context = RuntimeEnvironment.getApplication()
        LocalPlaylists.init(context)
        ImportedPlaylists.init(context)
        withConverterServer(context) {
            val session = oneSongSession(context)
            session.completer = { songs -> songs }
            session.publishOne = { _, seg, album, _, _ -> YoutubeSplit.PublishOutcome.Saved(savedTrack(seg, album)) }
            val scope = CoroutineScope(Dispatchers.Default)
            session.start(scope)
            val end = awaitState(session) { it is YoutubeImportState.Done || it is YoutubeImportState.Failed }
            val done = end as? YoutubeImportState.Done
            assertTrue("expected Done, was $end", done != null)
            assertEquals(1, done!!.total)
            assertEquals(1, done.made)
            assertEquals(0, done.foundReal)
            assertEquals(1, done.savedLocal)
            assertTrue(done.unsavedTitles.isEmpty())
            assertTrue(
                "readout: ${session.readout.saveOutcome}",
                session.readout.saveOutcome.contains("1 saved as files from the video"),
            )
            assertTrue(
                "the playlist holds the song",
                LocalPlaylists.list().any { p ->
                    p.items.any { it.title == "Frank Ocean - American Wedding (Lyrics)" }
                },
            )
            scope.coroutineContext[Job]?.cancel()
        }
    }

    @Test
    fun aOneSongSaveWithACatalogMatchSavesTheRealSongAndNeverPublishes() {
        val context = RuntimeEnvironment.getApplication()
        LocalPlaylists.init(context)
        ImportedPlaylists.init(context)
        withConverterServer(context) {
            val session = oneSongSession(context)
            session.completer = { songs -> songs.map { it.copy(catalogKey = "deezer:test") } }
            session.catalogRow = { match ->
                LocalTrack(
                    id = 7L, uri = Uri.parse("content://catalog/7"),
                    title = match.title, artist = match.artist, album = match.album,
                    durationMs = match.durationMs, artUri = Uri.EMPTY,
                )
            }
            val publishes = AtomicInteger(0)
            session.publishOne = { _, seg, album, _, _ ->
                publishes.incrementAndGet()
                YoutubeSplit.PublishOutcome.Saved(savedTrack(seg, album))
            }
            val scope = CoroutineScope(Dispatchers.Default)
            session.start(scope)
            val end = awaitState(session) { it is YoutubeImportState.Done || it is YoutubeImportState.Failed }
            val done = end as? YoutubeImportState.Done
            assertTrue("expected Done, was $end", done != null)
            assertEquals(1, done!!.foundReal)
            assertEquals(0, done.savedLocal)
            assertEquals(0, publishes.get())
            assertTrue(session.readout.saveOutcome.contains("1 saved as real songs"))
            scope.coroutineContext[Job]?.cancel()
        }
    }

    @Test
    fun aRefusedSaveEndsTheImportAsAHonestFailureWithTheReason() {
        val context = RuntimeEnvironment.getApplication()
        LocalPlaylists.init(context)
        ImportedPlaylists.init(context)
        withConverterServer(context) {
            val session = oneSongSession(context)
            session.completer = { songs -> songs }
            session.publishOne = { _, _, _, _, _ ->
                YoutubeSplit.PublishOutcome.Refused(
                    "the phone's music library wouldn't take the song",
                    "insert threw java.lang.IllegalArgumentException: Unsupported MIME type audio/webm",
                )
            }
            val scope = CoroutineScope(Dispatchers.Default)
            session.start(scope)
            val end = awaitState(session) { it is YoutubeImportState.Done || it is YoutubeImportState.Failed }
            val failed = end as? YoutubeImportState.Failed
            assertTrue("expected Failed, was $end", failed != null)
            val failure = failed!!.failure
            assertTrue("expected SaveFailed, was $failure", failure is YoutubeFailure.SaveFailed)
            assertTrue(
                (failure as YoutubeFailure.SaveFailed).detail.contains("music library wouldn't take the song"),
            )
            // The person gets the plain words; the raw diagnostic is for
            // the readout, not the failure screen (v49).
            assertFalse(
                "the failure screen stays plain",
                (failure as YoutubeFailure.SaveFailed).detail.contains("IllegalArgumentException"),
            )
            assertFalse("the failure must not wear the cut's name", failure is YoutubeFailure.NothingCut)
            assertTrue(
                "readout: ${session.readout.text()}",
                session.readout.text().contains("save:") &&
                    session.readout.text().contains("couldn't be saved"),
            )
            assertTrue(
                "the readout carries the raw refusal beneath the plain reason: ${session.readout.text()}",
                session.readout.text().contains("[raw: insert threw java.lang.IllegalArgumentException: " +
                    "Unsupported MIME type audio/webm]"),
            )
            scope.coroutineContext[Job]?.cancel()
        }
    }

    /**
     * The whole v49 claim, end to end (v49): the converter's real WebM
     * bytes flow through the production session with the production
     * publish — nothing stubbed at the save — against the hardened
     * stand-in provider, and the song lands in the playlist as an
     * audio/ogg row.
     */
    @Test
    fun aOneSongSaveThroughTheRealPublishLandsInThePlaylist() {
        val context = RuntimeEnvironment.getApplication()
        LocalPlaylists.init(context)
        ImportedPlaylists.init(context)
        val provider = FakeMediaStoreProvider()
        val info = android.content.pm.ProviderInfo().apply {
            authority = "media"
            packageName = context.packageName
            name = FakeMediaStoreProvider::class.java.name
            exported = true
            grantUriPermissions = true
        }
        provider.attachInfo(context, info)
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal("media", provider)
        LocalMetadata.init(context)
        withConverterServer(context) {
            val session = oneSongSession(context)
            session.completer = { songs -> songs }
            // publishOne is NOT stood in for: YoutubeSplit.publish runs.
            val scope = CoroutineScope(Dispatchers.Default)
            session.start(scope)
            val end = awaitState(session) { it is YoutubeImportState.Done || it is YoutubeImportState.Failed }
            val done = end as? YoutubeImportState.Done
            assertTrue("expected Done, was $end (${session.readout.text()})", done != null)
            assertEquals(1, done!!.savedLocal)
            assertTrue(done.unsavedTitles.isEmpty())
            val stored = provider.stored.values.single()
            assertEquals(
                "audio/ogg",
                stored.values.getAsString(android.provider.MediaStore.MediaColumns.MIME_TYPE),
            )
            assertTrue(
                "the playlist holds the song",
                LocalPlaylists.list().any { p ->
                    p.items.any { it.title == "Frank Ocean - American Wedding (Lyrics)" }
                },
            )
            scope.coroutineContext[Job]?.cancel()
        }
    }

    @Test
    fun aPlaylistImportNamesTheSongItCouldNotSave() {
        val context = RuntimeEnvironment.getApplication()
        LocalPlaylists.init(context)
        ImportedPlaylists.init(context)
        withConverterServer(context) {
            val session = YoutubeImportSession(context, "vid", "https://youtu.be/vid")
            session.infoReader = { _, _ ->
                YtPlayerInfo(
                    title = "Two Song Video", channel = "Someone",
                    durationMs = 200_000,
                    description = "0:00 - First Song | Artist One\n1:40 - Second Song | Artist Two",
                    audio = null, playability = "OK", cipherOnly = false, hasVideoDetails = true,
                )
            }
            session.chaptersReader = { _, _ ->
                listOf(
                    YtRawChapter(0, 100_000, "First Song | Artist One"),
                    YtRawChapter(100_000, 200_000, "Second Song | Artist Two"),
                )
            }
            session.completer = { songs -> songs }
            val calls = AtomicInteger(0)
            session.publishOne = { _, seg, album, _, _ ->
                if (calls.incrementAndGet() == 1) YoutubeSplit.PublishOutcome.Saved(savedTrack(seg, album))
                else YoutubeSplit.PublishOutcome.Refused("the phone's music library wouldn't take the song")
            }
            val scope = CoroutineScope(Dispatchers.Default)
            session.start(scope)
            val end = awaitState(session) { it is YoutubeImportState.Done || it is YoutubeImportState.Failed }
            val done = end as? YoutubeImportState.Done
            assertTrue("expected Done, was $end", done != null)
            assertEquals(2, done!!.total)
            assertEquals(1, done.made)
            assertEquals(listOf("Second Song"), done.unsavedTitles)
            assertTrue(
                "readout: ${session.readout.saveOutcome}",
                session.readout.saveOutcome.contains("Second Song"),
            )
            scope.coroutineContext[Job]?.cancel()
        }
    }
}
