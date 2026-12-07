package com.music.spotui.data.api

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import com.music.spotui.data.local.LocalMetadata
import com.music.spotui.data.local.LocalTrack
import com.music.spotui.share.ShareImport
import java.io.File
import java.nio.ByteBuffer

/**
 * The converter's second half: cutting a downloaded video-audio file into its
 * songs and landing each one in MediaStore as a real local file.
 *
 * What "convert" means here, stated plainly: YouTube serves no MP3, and this
 * phone has no MP3 encoder, so the file that lands is the audio exactly as
 * acquired — AAC in an .m4a for the usual best-audio answer, Opus when that is
 * what was offered — sample-copied out of the whole track with
 * [MediaExtractor]/[MediaMuxer], never decoded and re-encoded, so nothing is
 * lost on the way. One container changes at the door (v49): an Opus song is
 * published as an .ogg, its packets re-framed by [OggOpus], because the
 * phone's music library refuses WebM in the audio collection (the platform
 * registers WebM only as a video type; the v48 build's songs died at that
 * insert after cutting cleanly). The tags (title, artist, album, track
 * number) are written as the file's MediaStore metadata, the same way a
 * shared playlist's songs land ([ShareImport]) — and, for the Ogg, in the
 * file's own OpusTags as well — and the song is a normal local file
 * everywhere after: Local Files, its album page under the video's title,
 * play counting.
 *
 * The codec work itself is device-bound — there is no extractor or muxer off
 * a phone — and is not claimed as proven by the unit tests; the boundary math
 * and naming it follows are ([YoutubeTracklist]).
 */
object YoutubeSplit {

    /** The file extension a downloaded audio mime lands as; "" when it is not a cuttable container. */
    fun extForMime(mimeType: String): String = when {
        mimeType.startsWith("audio/mp4") -> "m4a"
        mimeType.startsWith("audio/webm") -> "webm"
        else -> ""
    }

    private fun muxerFormatFor(mimeType: String): Int? = when {
        mimeType.startsWith("audio/mp4") -> MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        mimeType.startsWith("audio/webm") -> MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
        else -> null
    }

    /**
     * Where one sample lands in a cut, decided from its presentation time:
     * the rebased timestamp to write it at, or null when the copy is over.
     *
     * The one rule that matters, learned the hard way (v48): a NEGATIVE
     * sample time is not the end of the stream. An Opus track in a WebM —
     * the converter's usual output — carries a CodecDelay (YouTube's files:
     * 6.5 ms of pre-skip), and presentation time is encoded time minus that
     * delay, so the track's first frame presents at −6,500 µs. Before v48
     * the copy loop read any negative time as "no sample" and stopped
     * before writing a single frame: every WebM cut came out empty, and a
     * one-song import whose audio the converter had fetched and served
     * ended with no song and a message blaming the cut. Here the negative
     * frame is simply the stream's start: it is written, and the rebase
     * (every sample minus the first sample's time) puts it at zero.
     *
     * The copy ends only at the segment's end or when the extractor runs
     * out of samples. Written times are clamped non-decreasing — the muxer
     * requires it — so a repeated or out-of-order stamp can never reach it.
     */
    internal class CutClock(private val endUs: Long) {
        private var started = false
        private var firstPtsUs = 0L
        private var lastOutUs = 0L

        /** The timestamp to write a sample presenting at [ptsUs] at, or null when the cut is over. */
        fun offer(ptsUs: Long): Long? {
            if (ptsUs >= endUs) return null
            if (!started) {
                started = true
                firstPtsUs = ptsUs
            }
            val out = maxOf(lastOutUs, ptsUs - firstPtsUs)
            lastOutUs = out
            return out
        }
    }

    /**
     * Cuts [segment]'s span out of [source] into [dest] by copying samples,
     * starting at the sync sample at or before the segment's start (for AAC a
     * frame, a few tens of milliseconds at most) and stopping at its end.
     * Timestamps are rebased to zero (see [CutClock]). True when a non-empty
     * file came out.
     */
    fun cut(source: File, segment: YtSegment, mimeType: String, dest: File): Boolean {
        val format = muxerFormatFor(mimeType) ?: return false
        if (!source.exists() || source.length() == 0L) return false
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(source.absolutePath)
            var track = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio") == true) {
                    track = i; trackFormat = f; break
                }
            }
            if (track < 0 || trackFormat == null) return false
            extractor.selectTrack(track)
            muxer = MediaMuxer(dest.absolutePath, format)
            val outTrack = muxer.addTrack(trackFormat)
            muxer.start()
            val startUs = segment.startMs * 1000
            val endUs = segment.endMs * 1000
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val buffer = ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()
            val clock = CutClock(endUs)
            var wrote = false
            while (true) {
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) break
                val outPts = clock.offer(extractor.sampleTime) ?: break
                info.offset = 0
                info.size = size
                info.presentationTimeUs = outPts
                info.flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else 0
                muxer.writeSampleData(outTrack, buffer, info)
                wrote = true
                if (!extractor.advance()) break
            }
            muxer.stop()
            wrote && dest.exists() && dest.length() > 0
        } catch (e: Exception) {
            dest.delete()
            false
        } finally {
            runCatching { muxer?.release() }
            extractor.release()
        }
    }

    /**
     * How one publish went: the saved row, or the refusal — in plain words
     * for the person, and with the raw diagnostic ([PublishOutcome.Refused.detail])
     * recorded beneath it for whoever reads the import's Read details sheet.
     * The v48 attempt's readout could not convict its own refusal because
     * only the plain words were kept; from v49 the raw fact (the exception
     * the provider threw, or that the insert returned null) travels with it.
     */
    sealed interface PublishOutcome {
        data class Saved(val track: LocalTrack) : PublishOutcome
        data class Refused(val reason: String, val detail: String = "") : PublishOutcome
    }

    /**
     * Lands one cut song in MediaStore under Music/Scadify/ — a pending row,
     * the bytes streamed in, then published — with its names as the row's
     * metadata and the app's own override agreeing ([LocalMetadata], as the
     * share import does). A refusal says why, in plain words: before v48 a
     * failed publish came back as a bare null and the import counted the
     * song as "couldn't be cut", so a save failure wore the cut's name and
     * no one could tell the two apart.
     *
     * A WebM song is re-framed as an Ogg before the insert (v49, [OggOpus]):
     * the library's insert validation refuses "audio/webm" in the audio
     * collection, so the WebM form never reaches the provider. If the
     * remux itself refuses (a WebM whose audio is not Opus), the insert is
     * still attempted in the source's form — some libraries take it — and
     * the remux's reason rides along in the refusal's detail either way.
     */
    fun publish(
        context: Context,
        file: File,
        segment: YtSegment,
        album: String,
        trackNo: Int,
        mimeType: String,
    ): PublishOutcome {
        if (!file.exists() || file.length() == 0L) {
            return PublishOutcome.Refused(
                "the cut file came out empty",
                "the cut file is missing or holds no bytes",
            )
        }
        val resolver = context.contentResolver
        var insertFile = file
        var mediaMime = when {
            mimeType.startsWith("audio/mp4") -> "audio/mp4"
            mimeType.startsWith("audio/webm") -> "audio/webm"
            else -> mimeType
        }
        var insertExt = extForMime(mimeType)
        var remuxNote = ""
        var oggFile: File? = null
        if (mimeType.startsWith("audio/webm")) {
            val dest = File(context.cacheDir, "scadify-publish-${System.nanoTime()}.ogg")
            when (val remux = OggOpus.remuxToOgg(file, dest, segment.title, segment.artist, album, trackNo)) {
                is OggOpus.Remux.Done -> {
                    oggFile = dest
                    insertFile = dest
                    mediaMime = "audio/ogg"
                    insertExt = "ogg"
                }
                is OggOpus.Remux.Refused -> remuxNote = "ogg remux refused: ${remux.why}; "
            }
        }
        try {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, YoutubeNames.segmentFileName(trackNo - 1, segment.title, insertExt))
                put(MediaStore.Audio.Media.MIME_TYPE, mediaMime)
                put(MediaStore.Audio.Media.RELATIVE_PATH, ShareImport.RECEIVE_PATH)
                put(MediaStore.Audio.Media.TITLE, segment.title)
                put(MediaStore.Audio.Media.ARTIST, segment.artist)
                put(MediaStore.Audio.Media.ALBUM, album)
                put(MediaStore.Audio.Media.TRACK, trackNo)
                if (segment.durationMs > 0) put(MediaStore.Audio.Media.DURATION, segment.durationMs)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            var insertThrown: Exception? = null
            val uri = try {
                resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), values)
            } catch (e: Exception) {
                insertThrown = e
                null
            }
            if (uri == null) {
                return PublishOutcome.Refused(
                    "the phone's music library wouldn't take the song",
                    remuxNote + (insertThrown?.let {
                        "insert threw ${it.javaClass.name}: ${it.message}"
                    } ?: "insert returned null"),
                )
            }
            var writeDetail = ""
            val ok = runCatching {
                resolver.openOutputStream(uri, "w")!!.use { out ->
                    insertFile.inputStream().buffered().use { it.copyTo(out) }
                }
                val updated = resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) },
                    null,
                    null,
                )
                if (updated <= 0) {
                    writeDetail = "the un-pending update matched no row"
                    throw IllegalStateException(writeDetail)
                }
            }.onFailure { e ->
                if (writeDetail.isEmpty()) {
                    writeDetail = "write threw ${e.javaClass.name}: ${e.message}"
                }
            }.isSuccess
            if (!ok) {
                runCatching { resolver.delete(uri, null, null) }
                return PublishOutcome.Refused(
                    "the song's file couldn't be finished writing",
                    remuxNote + writeDetail,
                )
            }
            if (segment.title.isNotBlank()) LocalMetadata.edit(uri.toString(), segment.title, segment.artist, album)
            return PublishOutcome.Saved(
                LocalTrack(
                    id = runCatching { ContentUris.parseId(uri) }.getOrDefault(0L),
                    uri = uri, title = segment.title, artist = segment.artist, album = album,
                    durationMs = segment.durationMs, artUri = albumArtUri(context, uri), folder = ShareImport.RECEIVE_PATH,
                ),
            )
        } finally {
            oggFile?.delete()
        }
    }

    private fun albumArtUri(context: Context, uri: Uri): Uri {
        val albumId = runCatching {
            context.contentResolver.query(uri, arrayOf(MediaStore.Audio.Media.ALBUM_ID), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        }.getOrNull() ?: 0L
        return ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), albumId)
    }
}
