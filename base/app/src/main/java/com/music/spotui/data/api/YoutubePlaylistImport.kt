package com.music.spotui.data.api

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** One song the import skipped, named with its plain reason. */
data class YtSkippedSong(val title: String, val reason: String)

/** Where a YouTube playlist import stands; the dialog shows exactly this. */
sealed interface YoutubePlaylistImportState {
    /** Reading the playlist's own page for its video list. */
    data object ReadingList : YoutubePlaylistImportState

    /**
     * No converter is configured: a playlist import fetches every song
     * through the user's converter, so there is nothing to start. The
     * dialog says so and points at Settings — no request was made.
     */
    data object NoConverter : YoutubePlaylistImportState

    /**
     * Working on song [index] (1-based) of [total]: its title, and the
     * step it is in, in the single-video import's own states (the hunt's
     * converter phases, the cut, the match).
     */
    data class Working(
        val index: Int,
        val total: Int,
        val title: String,
        val phase: YoutubeImportState,
    ) : YoutubePlaylistImportState

    /**
     * The import ended with a playlist: [made] of [total] listed songs are
     * in it ([foundReal] real catalog songs, [savedLocal] files saved from
     * the videos); [skipped] names the rest with their reasons.
     * [firstPageOnly] says the page listed only the first page of a longer
     * list ([declaredTotal] its stated size, when stated). [cancelled]
     * says the user stopped it — the songs already saved stayed.
     */
    data class Done(
        val playlistId: String,
        val name: String,
        val made: Int,
        val total: Int,
        val foundReal: Int,
        val savedLocal: Int,
        val skipped: List<YtSkippedSong>,
        val firstPageOnly: Boolean,
        val declaredTotal: Int?,
        val cancelled: Boolean,
    ) : YoutubePlaylistImportState

    data class Failed(val failure: YoutubePlaylistFailure) : YoutubePlaylistImportState
}

/** Why a playlist import stopped before any playlist landed, in terms the dialog can say plainly. */
sealed interface YoutubePlaylistFailure {
    /** The playlist's page never answered with a playlist read — a connection problem, or not a playlist. */
    data object Unreachable : YoutubePlaylistFailure

    /** The page read as a playlist but listed no songs at all. */
    data object EmptyList : YoutubePlaylistFailure

    /** Every listed song was skipped (each reason is in the readout); nothing landed to keep. */
    data object NothingSaved : YoutubePlaylistFailure

    /** The user stopped it before any song had landed; nothing was kept. */
    data object Cancelled : YoutubePlaylistFailure
}

/**
 * One YouTube PLAYLIST import's work (v50): paste a playlist link, and the
 * app reads the playlist's own page for its video list (see
 * [YoutubePlaylistPage]), then walks the list song by song. Each video
 * runs the existing one-song whole-video flow end to end — its own
 * converter hunt with its own budget (see [YoutubeAudioHunt]), the one
 * strict catalog-match attempt with the isCatalogMatch guard, and the
 * v49 publish for an unmatched song (see [YoutubeSongRows]) — and the
 * songs land, in playlist order, in ONE new local playlist named after
 * the YouTube playlist.
 *
 * The converter is required, by design: the hunt for each song is the
 * converter's alone. Fifty ladder walks or fifty WebView players is not
 * an import, and a configured converter is how this app fetches a video's
 * audio at all (v46). With none configured the session refuses up front,
 * before any request, and the dialog points at Settings.
 *
 * A song that fails at any step — the video is unavailable, the converter
 * errors, the save is refused — is skipped, named with its plain reason
 * in the completion and the readout, and never fails the batch. The
 * playlist is created when the first song lands and songs are added as
 * they land, so a cancel keeps what already saved; re-importing the same
 * link starts a fresh playlist (the single-video import's naming rule
 * keeps the two apart).
 */
class YoutubePlaylistImportSession(
    private val context: Context,
    private val listId: String,
    /** The link as pasted (kept for the record; the reads build their own addresses). */
    private val pageUrl: String = "https://www.youtube.com/playlist?list=$listId",
) {
    val state = MutableStateFlow<YoutubePlaylistImportState>(YoutubePlaylistImportState.ReadingList)

    /** What the import actually met, page leg by page leg and song by song — the dialog's Read details. */
    val readout = YoutubePlaylistReadout(listId)

    private val cancelled = AtomicBoolean(false)
    private var job: Job? = null

    /** The playlist page read, named so a test can stand in for it (production: the real page). */
    internal var listReader: suspend (String, YoutubePlaylistReadout) -> YtPlaylistRead? =
        { id, ro -> YoutubePlaylistPage.fetch(id, ro) }

    /** The configured converter, read when the import starts (production: the stored preference). */
    internal var converterConfigProvider: () -> YoutubeConverterConfig? =
        { com.music.spotui.data.preferences.YoutubeConverterPref.config(context) }

    /** The catalog lookup the match runs (a test can stand in for the live chain). */
    internal var completer: suspend (List<com.music.spotui.data.local.ImportedSong>) -> List<com.music.spotui.data.local.ImportedSong> =
        { songs -> CatalogCompletion.completeFromCatalog(songs) }

    /** The playlist row a matched song becomes (a test can stand in for the graph). */
    internal var catalogRow: (com.music.spotui.data.local.ImportedSong) -> com.music.spotui.data.local.LocalTrack =
        { match ->
            com.music.spotui.extensions.ExtensionAudio.localTrack(
                com.music.spotui.di.Graph.api.importedSongOf(match),
            )
        }

    /** The publish of one cut song (a test can stand in for MediaStore). */
    internal var publishOne: (File, YtSegment, String, Int, String) -> YoutubeSplit.PublishOutcome =
        { file, seg, album, trackNo, mime -> YoutubeSplit.publish(context, file, seg, album, trackNo, mime) }

    /**
     * One video's converter hunt, built per song (a test can stand in for
     * it). Production: the real hunt, converter-only — a converter failure
     * is the song's failure, never a reason to start a built-in hunt.
     */
    internal var huntFactory: (
        videoId: String,
        videoUrl: String,
        videoReadout: YoutubeReadout,
        config: YoutubeConverterConfig,
        onPhase: (YoutubeImportState) -> Unit,
    ) -> YoutubeAudioHunt = { videoId, videoUrl, videoReadout, config, onPhase ->
        YoutubeAudioHunt(
            context = context,
            videoId = videoId,
            pageUrl = videoUrl,
            readout = videoReadout,
            cancelled = cancelled,
            converterConfig = config,
            onState = onPhase,
            onWebSession = {},
            converterOnly = true,
        )
    }

    fun start(scope: CoroutineScope) {
        job?.cancel()
        job = scope.launch { run() }
    }

    /**
     * Stops the import: the in-flight song's converter call closes (that
     * song is skipped as cancelled) and no further song starts. Songs
     * already saved stay in the created playlist.
     */
    fun cancel() {
        cancelled.set(true)
        YoutubeConverter.activeCall.get()?.cancel()
    }

    /** How one song ended: its row landed (as the real song or as a saved file), or it was skipped. */
    private sealed interface SongResult {
        data class Landed(val row: com.music.spotui.data.local.LocalTrack, val real: Boolean) : SongResult

        /** [reason] is the plain words the completion shows; [detail] is the raw diagnostic, readout-only (v49). */
        data class Skipped(val reason: String, val detail: String = "") : SongResult
    }

    private suspend fun run() {
        // The converter is the import's engine: with none configured there
        // is nothing to start, and the refusal comes before any request.
        val config = converterConfigProvider()
        if (config == null) {
            state.value = YoutubePlaylistImportState.NoConverter
            return
        }
        val read = listReader(listId, readout)
        if (cancelled.get()) {
            state.value = YoutubePlaylistImportState.Failed(YoutubePlaylistFailure.Cancelled)
            return
        }
        if (read == null) {
            state.value = YoutubePlaylistImportState.Failed(YoutubePlaylistFailure.Unreachable)
            return
        }
        readout.playlistTitle = read.title
        readout.enumerated = read.entries.size
        readout.declaredTotal = read.declaredTotal
        readout.truncated = read.truncated
        if (read.entries.isEmpty()) {
            state.value = YoutubePlaylistImportState.Failed(YoutubePlaylistFailure.EmptyList)
            return
        }
        val album = read.title.ifBlank { "YouTube playlist" }
        val dir = File(context.cacheDir, "youtube-import").apply { mkdirs() }
        val existing = com.music.spotui.data.local.LocalPlaylists.list().map { it.name } +
            com.music.spotui.data.local.ImportedPlaylists.list().map { it.name }
        val dateLabel = SimpleDateFormat("MMM d", Locale.US).format(Date())
        var playlist: com.music.spotui.data.local.LocalPlaylist? = null
        var foundReal = 0
        var savedLocal = 0
        val skipped = ArrayList<YtSkippedSong>()
        for ((index, entry) in read.entries.withIndex()) {
            if (cancelled.get()) break
            when (val result = runOne(config, dir, index, read.entries.size, entry, album)) {
                is SongResult.Landed -> {
                    // The playlist is created by the first song that lands
                    // and filled as songs land, so what is saved is kept
                    // whatever stops the import later.
                    val target = playlist ?: run {
                        val created = com.music.spotui.data.local.LocalPlaylists.create(
                            YoutubeNames.unique(existing, album, dateLabel),
                        )
                        playlist = created
                        created
                    }
                    com.music.spotui.data.local.LocalPlaylists.add(target.id, result.row)
                    if (result.real) foundReal++ else savedLocal++
                }
                is SongResult.Skipped -> skipped += YtSkippedSong(entry.title, result.reason)
            }
        }
        com.music.spotui.data.local.LocalMusic.invalidate()
        readout.saveTotals = buildString {
            append("$foundReal saved as real songs, $savedLocal saved as files from the video")
            if (skipped.isNotEmpty()) {
                append("; ${skipped.size} skipped: ")
                append(skipped.joinToString("; ") { "${it.title} (${it.reason})" })
            }
        }
        val made = foundReal + savedLocal
        val target = playlist
        state.value = when {
            target == null && cancelled.get() ->
                YoutubePlaylistImportState.Failed(YoutubePlaylistFailure.Cancelled)
            target == null ->
                YoutubePlaylistImportState.Failed(YoutubePlaylistFailure.NothingSaved)
            else -> YoutubePlaylistImportState.Done(
                playlistId = target.id,
                name = target.name,
                made = made,
                total = read.entries.size,
                foundReal = foundReal,
                savedLocal = savedLocal,
                skipped = skipped,
                firstPageOnly = read.truncated,
                declaredTotal = read.declaredTotal,
                cancelled = cancelled.get(),
            )
        }
    }

    /**
     * One listed video through the one-song whole-video flow: its own
     * converter hunt (its own budget), the cut/match/save path with the
     * video as one whole segment, its place in the playlist as its track
     * number. The song's readout line is written here, whatever its ending.
     */
    private suspend fun runOne(
        config: YoutubeConverterConfig,
        dir: File,
        index: Int,
        total: Int,
        entry: YtPlaylistEntry,
        album: String,
    ): SongResult {
        fun working(phase: YoutubeImportState) {
            state.value = YoutubePlaylistImportState.Working(index + 1, total, entry.title, phase)
        }
        working(YoutubeImportState.ConverterAsking)
        val videoReadout = YoutubeReadout(entry.videoId)
        val hunt = huntFactory(
            entry.videoId,
            "https://www.youtube.com/watch?v=${entry.videoId}",
            videoReadout,
            config,
        ) { phase -> working(phase) }
        val segment = YoutubeMode.wholeSegment(entry.title, entry.channel, entry.durationMs)
        val result: SongResult = when (val outcome = hunt.hunt(null, dir)) {
            is YoutubeAudioHunt.Outcome.Failed -> SongResult.Skipped(
                when (outcome.failure) {
                    YoutubeFailure.Cancelled -> "cancelled"
                    is YoutubeFailure.AudioUnavailable ->
                        if (hunt.lastConverterFailure.isNotBlank()) {
                            "the converter couldn't fetch it (${hunt.lastConverterFailure})"
                        } else {
                            "the converter couldn't fetch it"
                        }
                    else -> "the audio couldn't be fetched"
                },
            )
            is YoutubeAudioHunt.Outcome.Got -> {
                val built = YoutubeSongRows(cancelled, completer, catalogRow, publishOne).build(
                    videoId = entry.videoId,
                    dir = dir,
                    source = outcome.file,
                    sourceMime = outcome.mimeType,
                    segments = listOf(segment),
                    album = album,
                    trackNoBase = index,
                    onCutting = { done, count, currentTitle ->
                        working(YoutubeImportState.Cutting(done, count, currentTitle))
                    },
                    onMatching = { working(YoutubeImportState.Matching) },
                )
                when {
                    built.rows.isNotEmpty() ->
                        SongResult.Landed(built.rows.first(), real = built.foundReal == 1)
                    built.unsaved.isNotEmpty() -> SongResult.Skipped(
                        reason = "couldn't be saved: ${built.unsavedReasons[entry.title] ?: "the save was refused"}",
                        detail = built.unsavedDetails[entry.title].orEmpty(),
                    )
                    else -> SongResult.Skipped("couldn't be cut from the video's audio")
                }
            }
        }
        readout.songs += YoutubePlaylistReadout.SongLine(
            title = entry.title,
            outcome = when (result) {
                is SongResult.Landed -> if (result.real) "the real song" else "saved as a file from the video"
                is SongResult.Skipped ->
                    "skipped — ${result.reason}" +
                        if (result.detail.isNotBlank()) " [raw: ${result.detail}]" else ""
            },
            converterHistory = videoReadout.converterHistory,
        )
        return result
    }
}
