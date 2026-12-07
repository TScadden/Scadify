package com.music.spotui.data.api

import android.media.MediaExtractor
import android.media.MediaFormat
import com.music.spotui.data.local.LocalMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.nio.ByteBuffer

/**
 * The v48 reproduction: the one-song save path after the hunt, driven with
 * the converter's actual output.
 *
 * The fixture (resources/youtube/american-wedding.webm) is the file Tyson's
 * own converter served his phone for "Frank Ocean - American Wedding
 * (Lyrics)" (youtu.be/5AeUfdewu8Y) on 2026-12-04: yt-dlp format 251,
 * 3,363,562 bytes — the Pi's journal records the served job at exactly that
 * size, and these bytes are the same file fetched the same way. On v47 the
 * import downloaded it, reached "Cutting the songs... 1 of 1", and the song
 * never appeared in the library.
 *
 * The file's shape is the suspect: an Opus track in WebM whose track carries
 * CodecDelay 6,500,000 ns, so the first frame's presentation time is
 * −6,500 µs (the Opus pre-skip: presentation = encoded − CodecDelay; ffmpeg
 * reads the same file's first packet at −0.007 s). Robolectric's own
 * MediaExtractor shadow cannot reproduce that (its getSampleTime is
 * unimplemented), so [WebmFileExtractorShadow] stands in for the platform
 * extractor: it parses the real EBML out of the fixture file and serves its
 * real samples at their real presentation times. Everything downstream of
 * it — [YoutubeSplit.cut], [YoutubeSplit.publish] — is production code.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, shadows = [WebmFileExtractorShadow::class])
class YoutubeSaveReproductionTest {

    private fun fixtureFile(): File {
        val bytes = javaClass.getResourceAsStream("/youtube/american-wedding.webm")!!.readBytes()
        assertEquals("the fixture is the converter's served file, byte for byte", 3_363_562, bytes.size)
        val file = File.createTempFile("american-wedding", ".webm")
        file.writeBytes(bytes)
        file.deleteOnExit()
        return file
    }

    private fun wholeSegment() =
        YoutubeMode.wholeSegment("Frank Ocean - American Wedding (Lyrics)", "Lyrica Drift", 200_000)

    @Test
    fun theFixtureParsesAsTheConvertersFile() {
        val extractor = MediaExtractor()
        extractor.setDataSource(fixtureFile().absolutePath)
        assertEquals(1, extractor.trackCount)
        assertEquals("audio/opus", extractor.getTrackFormat(0).getString(MediaFormat.KEY_MIME))
        extractor.selectTrack(0)
        // The first frame sits at the Opus pre-skip: a negative time.
        assertEquals(-6_500L, extractor.sampleTime)
        val buffer = ByteBuffer.allocate(512 * 1024)
        var samples = 0
        var lastTime = 0L
        while (true) {
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            lastTime = extractor.sampleTime
            samples++
            if (!extractor.advance()) break
        }
        assertTrue("expected the file's ~9,980 frames, got $samples", samples in 9_900..10_000)
        assertTrue("last frame at $lastTime", lastTime in 199_500_000..199_650_000)
        extractor.release()
    }

    @Test
    fun cuttingTheWholeSongFromAConverterWebmKeepsTheSong() {
        val source = fixtureFile()
        val dest = File.createTempFile("american-wedding-cut", ".webm")
        val ok = YoutubeSplit.cut(source, wholeSegment(), "audio/webm", dest)
        assertTrue("the cut refused the converter's WebM — the song dies here", ok)
        assertTrue(
            "the cut holds ${dest.length()} of the source's ${source.length()} bytes",
            dest.length() > 3_000_000,
        )
    }

    private fun registerProvider(context: android.content.Context): FakeMediaStoreProvider {
        // Robolectric ships no media provider; register the file-backed
        // stand-in so the production publish runs its real
        // insert/stream/update calls against the real provider's rules.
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
        return provider
    }

    @Test
    fun publishingAWebmSongLandsItInTheMusicLibrary() {
        val context = RuntimeEnvironment.getApplication()
        val provider = registerProvider(context)
        LocalMetadata.init(context)
        val outcome = YoutubeSplit.publish(
            context, fixtureFile(), wholeSegment(),
            "Frank Ocean - American Wedding (Lyrics)", 1, "audio/webm",
        )
        val saved = outcome as? YoutubeSplit.PublishOutcome.Saved
        assertNotNull("publish saved nothing: $outcome", saved)
        assertEquals("Frank Ocean - American Wedding (Lyrics)", saved!!.track.title)
        assertEquals("Lyrica Drift", saved.track.artist)
        // The song must land in a form the real library accepts as music:
        // one stored row, declared audio/ogg under an .ogg name (v49).
        val stored = provider.stored.values.single()
        assertEquals("audio/ogg", stored.values.getAsString(android.provider.MediaStore.MediaColumns.MIME_TYPE))
        val displayName = stored.values.getAsString(android.provider.MediaStore.MediaColumns.DISPLAY_NAME)
        assertTrue("display name: $displayName", displayName!!.endsWith(".ogg"))
        val bytes = stored.file.readBytes()
        assertTrue("the stored file is an Ogg stream", bytes.copyOfRange(0, 4).contentEquals("OggS".toByteArray()))
        assertTrue("the stored file carries the Opus head", String(bytes, Charsets.ISO_8859_1).contains("OpusHead"))
        // And it is a COMPLETE stream: every page checksummed, the two
        // header packets, then all 9,980 frames of the converter's file
        // (the independent count; the extractor's read drops the 3-byte
        // end-of-stream packet and says 9,979), tagged in the file itself.
        val ogg = parseOgg(bytes)
        assertTrue("every page's CRC validates", ogg.pages.all { it.crcOk })
        assertEquals(9_980 + 2, ogg.packets.size)
        val tags = String(ogg.packets[1], Charsets.UTF_8)
        assertTrue(tags.contains("TITLE=Frank Ocean - American Wedding (Lyrics)"))
        assertTrue(tags.contains("ARTIST=Lyrica Drift"))
    }

    @Test
    fun publishingTwoSongsOfOnePlaylistLandsBoth() {
        val context = RuntimeEnvironment.getApplication()
        val provider = registerProvider(context)
        LocalMetadata.init(context)
        val album = "Frank Ocean - American Wedding (Lyrics)"
        val first = YoutubeSplit.publish(context, fixtureFile(), wholeSegment(), album, 1, "audio/webm")
        val secondSegment = YtSegment(0, 200_000, "Second Song", "Someone")
        val second = YoutubeSplit.publish(context, fixtureFile(), secondSegment, album, 2, "audio/webm")
        assertTrue("first song: $first", first is YoutubeSplit.PublishOutcome.Saved)
        assertTrue("second song: $second", second is YoutubeSplit.PublishOutcome.Saved)
        val names = provider.stored.values.map {
            it.values.getAsString(android.provider.MediaStore.MediaColumns.DISPLAY_NAME)
        }
        assertEquals(2, names.size)
        assertTrue("names: $names", names.any { it!!.startsWith("01 - ") && it.endsWith(".ogg") })
        assertTrue("names: $names", names.any { it!!.startsWith("02 - Second Song") && it.endsWith(".ogg") })
    }

    /**
     * The stand-in's fidelity, pinned directly: it must refuse exactly what
     * the real MediaProvider refuses (the v48 insert, and a video type in
     * the audio collection) and accept the types the library takes as music.
     * If this test ever passes against an accept-anything provider, the
     * publish tests above mean nothing again.
     */
    @Test
    fun theStandInRefusesWhatTheRealProviderRefuses() {
        val context = RuntimeEnvironment.getApplication()
        registerProvider(context)
        val resolver = context.contentResolver
        val collection = android.provider.MediaStore.Audio.Media.getContentUri(
            android.provider.MediaStore.VOLUME_EXTERNAL,
        )
        fun values(mime: String, name: String) = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(android.provider.MediaStore.Audio.Media.MIME_TYPE, mime)
            put(android.provider.MediaStore.Audio.Media.RELATIVE_PATH, com.music.spotui.share.ShareImport.RECEIVE_PATH)
            put(android.provider.MediaStore.Audio.Media.IS_PENDING, 1)
        }
        // The v48 insert, verbatim: audio/webm under a .webm name.
        val webmRefusal = try {
            resolver.insert(collection, values("audio/webm", "01 - Song.webm"))
            null
        } catch (e: IllegalArgumentException) {
            e
        }
        assertNotNull("the real provider refuses audio/webm; the stand-in must too", webmRefusal)
        assertEquals("Unsupported MIME type audio/webm", webmRefusal!!.message)
        // A known type of the wrong family is refused by the second gate.
        val videoRefusal = try {
            resolver.insert(collection, values("video/webm", "01 - Song.webm"))
            null
        } catch (e: IllegalArgumentException) {
            e
        }
        assertNotNull("a video type in the audio collection must be refused", videoRefusal)
        assertTrue(videoRefusal!!.message!!.contains("cannot be inserted into"))
        // The music types are accepted.
        assertNotNull(resolver.insert(collection, values("audio/ogg", "01 - Song.ogg")))
        assertNotNull(resolver.insert(collection, values("audio/mp4", "02 - Song.m4a")))
    }
}

/**
 * A MediaExtractor that serves a real WebM file's samples at their real
 * presentation times, for [YoutubeSaveReproductionTest]: a compact EBML
 * walk of the actual bytes (Segment → Info/Tracks/Cluster), one sample per
 * SimpleBlock (the converter's files are unlaced), each sample timed
 * (cluster timestamp + block timecode) × the timestamp scale − CodecDelay —
 * the Matroska presentation rule, which is what puts an Opus track's first
 * frame at a negative time. Every block is a keyframe, as Opus frames are.
 */
@Implements(MediaExtractor::class)
class WebmFileExtractorShadow {

    private class Parsed(
        val format: MediaFormat,
        val bytes: ByteArray,
        val timesUs: LongArray,
        val offsets: IntArray,
        val sizes: IntArray,
    )

    private var parsed: Parsed? = null
    private var selected = -1
    private var cursor = 0

    @Implementation
    fun setDataSource(path: String) {
        parsed = parseWebm(File(path).readBytes())
    }

    @Implementation
    fun getTrackCount(): Int = if (parsed != null) 1 else 0

    @Implementation
    fun getTrackFormat(index: Int): MediaFormat = parsed!!.format

    @Implementation
    fun selectTrack(index: Int) {
        selected = index
        cursor = 0
    }

    @Implementation
    fun seekTo(timeUs: Long, mode: Int) {
        val p = parsed ?: return
        var idx = 0
        for (i in p.timesUs.indices) {
            if (p.timesUs[i] <= timeUs) idx = i else break
        }
        cursor = idx
    }

    @Implementation
    fun readSampleData(buffer: ByteBuffer, offset: Int): Int {
        val p = parsed ?: return -1
        if (selected < 0 || cursor >= p.sizes.size) return -1
        val size = p.sizes[cursor]
        // The real extractor writes each sample at the caller's offset, not
        // wherever a reused buffer's position happens to sit.
        buffer.position(offset)
        buffer.put(p.bytes, p.offsets[cursor], size)
        buffer.position(offset)
        return size
    }

    @Implementation
    fun getSampleTime(): Long {
        val p = parsed ?: return -1
        return if (cursor < p.timesUs.size) p.timesUs[cursor] else -1
    }

    @Implementation
    fun getSampleFlags(): Int = MediaExtractor.SAMPLE_FLAG_SYNC

    @Implementation
    fun advance(): Boolean {
        val p = parsed ?: return false
        cursor++
        return cursor < p.sizes.size
    }

    @Implementation
    fun release() {}

    // -- The EBML walk -------------------------------------------------------

    private fun parseWebm(bytes: ByteArray): Parsed {
        val state = WalkState()
        walk(bytes, 0, bytes.size, state)
        val mime = when (state.codecId) {
            "A_OPUS" -> "audio/opus"
            "A_VORBIS" -> "audio/vorbis"
            "A_AAC" -> "audio/mp4a-latm"
            else -> "audio/unknown"
        }
        val format = MediaFormat.createAudioFormat(mime, state.sampleRate, state.channels)
        state.codecPrivate?.let { format.setByteBuffer("csd-0", ByteBuffer.wrap(it)) }
        return Parsed(
            format, bytes,
            state.timesUs.toLongArray(), state.offsets.toIntArray(), state.sizes.toIntArray(),
        )
    }

    private class WalkState {
        var codecDelayNs = 0L
        var timestampScaleNs = 1_000_000L
        var codecId = ""
        var codecPrivate: ByteArray? = null
        var sampleRate = 48_000
        var channels = 2
        var clusterTsMs = 0L
        val timesUs = ArrayList<Long>()
        val offsets = ArrayList<Int>()
        val sizes = ArrayList<Int>()
    }

    /** An element id (marker bits kept) and its byte length at [pos]. */
    private fun readId(b: ByteArray, pos: Int): Pair<Long, Int> {
        val first = b[pos].toInt() and 0xFF
        val len = when {
            first and 0x80 != 0 -> 1
            first and 0x40 != 0 -> 2
            first and 0x20 != 0 -> 3
            else -> 4
        }
        var value = 0L
        for (k in 0 until len) value = (value shl 8) or (b[pos + k].toLong() and 0xFF)
        return value to len
    }

    /** An element size (marker bit stripped; −1 = unknown) and its byte length at [pos]. */
    private fun readSize(b: ByteArray, pos: Int): Pair<Long, Int> {
        val first = b[pos].toInt() and 0xFF
        var len = 1
        var mask = 0x80
        while (len <= 8 && first and mask == 0) {
            len++
            mask = mask shr 1
        }
        var value = (first and (mask - 1)).toLong()
        for (k in 1 until len) value = (value shl 8) or (b[pos + k].toLong() and 0xFF)
        val unknown = value == (1L shl (7 * len)) - 1
        return (if (unknown) -1L else value) to len
    }

    private fun uint(b: ByteArray, pos: Int, size: Int): Long {
        var value = 0L
        for (k in 0 until size) value = (value shl 8) or (b[pos + k].toLong() and 0xFF)
        return value
    }

    private fun walk(b: ByteArray, start: Int, end: Int, state: WalkState) {
        var i = start
        while (i < end) {
            val (id, idLen) = readId(b, i)
            val (size, sizeLen) = readSize(b, i + idLen)
            val body = i + idLen + sizeLen
            val bodyEnd = if (size < 0) end else minOf(end, body + size.toInt())
            when (id) {
                // Segment, Info, Tracks, TrackEntry, Audio, Cluster: containers.
                0x18538067L, 0x1549A966L, 0x1654AE6BL, 0xAEL, 0xE1L, 0x1F43B675L ->
                    walk(b, body, bodyEnd, state)
                0x2AD7B1L -> state.timestampScaleNs = uint(b, body, size.toInt()) // TimestampScale
                0x56AAL -> state.codecDelayNs = uint(b, body, size.toInt()) // CodecDelay
                0x86L -> state.codecId = String(b, body, size.toInt(), Charsets.US_ASCII) // CodecID
                0x63A2L -> state.codecPrivate = b.copyOfRange(body, bodyEnd) // CodecPrivate
                0xB5L -> state.sampleRate = when (size.toInt()) { // SamplingFrequency
                    4 -> ByteBuffer.wrap(b, body, 4).float.toInt()
                    else -> ByteBuffer.wrap(b, body, 8).double.toInt()
                }
                0x9FL -> state.channels = uint(b, body, size.toInt()).toInt() // Channels
                0xE7L -> state.clusterTsMs = uint(b, body, size.toInt()) // Cluster Timestamp
                0xA3L -> { // SimpleBlock
                    var p = body
                    val (_, trackLen) = readSize(b, p)
                    p += trackLen
                    val tc = ((b[p].toInt() and 0xFF) shl 8 or (b[p + 1].toInt() and 0xFF))
                        .toShort().toLong()
                    p += 3 // timecode (2) + flags (1)
                    val timeUs = (state.clusterTsMs + tc) * state.timestampScaleNs / 1000 -
                        state.codecDelayNs / 1000
                    state.timesUs += timeUs
                    state.offsets += p
                    state.sizes += bodyEnd - p
                }
            }
            if (size < 0 && id != 0x18538067L) break
            i = bodyEnd
        }
    }
}

/**
 * A file-backed stand-in for the media provider, so the production
 * publish's real ContentResolver calls (insert, openOutputStream, update)
 * have somewhere real to land under Robolectric, which ships no provider
 * for the "media" authority.
 *
 * The stand-in is HARDENED (v49): its insert enforces the real provider's
 * MIME gates, because the v48 round proved an accept-anything stand-in is
 * worse than none — it cleared a publish the real library refused, and the
 * refusal shipped. The gates are a miniature of
 * MediaProvider.ensureFileColumns (AOSP, packages/modules/MediaProvider,
 * MediaProvider.java), which every Audio-collection insert passes through:
 *
 *  1. If the MIME type has no extension in the platform's table
 *     (MimeTypeMap.getExtensionFromMimeType == null), the only rescue is
 *     the display name's extension resolving to a type of the collection's
 *     own family; failing that, a modern-target app gets
 *     IllegalArgumentException("Unsupported MIME type …"). "audio/webm"
 *     has no table entry at all — WebM is registered only as "video/webm"
 *     (MediaFile FILE_TYPE_WEBM, in the video range) — and the ".webm"
 *     name resolves to that video type, so the rescue fails too.
 *  2. A type whose family (MimeUtils.resolveMediaType is prefix-based:
 *     audio/…, video/…, image/…) is not the collection's is refused with
 *     "MIME type … cannot be inserted into …".
 *
 * The tables below carry only the types these tests exercise, transcribed
 * from the same AOSP tables.
 */
class FakeMediaStoreProvider : android.content.ContentProvider() {

    /** One accepted row: the values it was inserted with and its file. */
    class Stored(val values: android.content.ContentValues, val file: File)

    val stored = LinkedHashMap<String, Stored>()
    private var nextId = 1000L

    override fun onCreate(): Boolean = true

    override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri {
        enforceAudioMimeGates(values)
        val id = nextId++
        val out = android.net.Uri.parse("content://media/external_primary/audio/media/$id")
        val file = File.createTempFile("fake-media-$id", ".bin")
        stored[out.toString()] = Stored(android.content.ContentValues(values), file)
        return out
    }

    private fun enforceAudioMimeGates(values: android.content.ContentValues?) {
        val mime = values?.getAsString(android.provider.MediaStore.MediaColumns.MIME_TYPE) ?: return
        val displayName = values.getAsString(android.provider.MediaStore.MediaColumns.DISPLAY_NAME)
        // android.webkit.MimeTypeMap, transcribed for the exercised types:
        // note the absence of "audio/webm" — the convicted gap.
        val extensionForMime = mapOf(
            "audio/mpeg" to "mp3", "audio/mp4" to "m4a", "audio/ogg" to "ogg",
            "audio/flac" to "flac", "video/webm" to "webm", "video/mp4" to "mp4",
        )
        val mimeForExtension = mapOf(
            "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "ogg" to "audio/ogg",
            "flac" to "audio/flac", "webm" to "video/webm", "mp4" to "video/mp4",
        )
        // MimeUtils.resolveMediaType: prefix-based family resolution.
        fun familyOf(m: String): Int = when {
            m.startsWith("audio/") -> 2 // FileColumns.MEDIA_TYPE_AUDIO
            m.startsWith("video/") -> 3 // FileColumns.MEDIA_TYPE_VIDEO
            m.startsWith("image/") -> 1 // FileColumns.MEDIA_TYPE_IMAGE
            else -> 0
        }
        var effectiveMime = mime
        if (extensionForMime[mime] == null) {
            val ext = displayName?.substringAfterLast('.', "")?.lowercase()
            val fromExt = ext?.let { mimeForExtension[it] }
            if (fromExt != null && familyOf(fromExt) == 2) {
                effectiveMime = fromExt // the provider substitutes and carries on
            } else {
                throw IllegalArgumentException("Unsupported MIME type $mime")
            }
        }
        if (familyOf(effectiveMime) != 2) {
            throw IllegalArgumentException(
                "MIME type $effectiveMime cannot be inserted into " +
                    "content://media/external/audio/media; expected MIME type under audio/*",
            )
        }
    }

    override fun openFile(uri: android.net.Uri, mode: String): android.os.ParcelFileDescriptor {
        val file = stored[uri.toString()]?.file ?: throw java.io.FileNotFoundException(uri.toString())
        return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_WRITE)
    }

    override fun update(
        uri: android.net.Uri, values: android.content.ContentValues?,
        selection: String?, selectionArgs: Array<String>?,
    ): Int = 1

    override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<String>?): Int = 1

    override fun query(
        uri: android.net.Uri, projection: Array<String>?, selection: String?,
        selectionArgs: Array<String>?, sortOrder: String?,
    ): android.database.Cursor? = null

    override fun getType(uri: android.net.Uri): String? = null
}
