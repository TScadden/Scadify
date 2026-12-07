package com.music.spotui.data.api

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * WebM/Opus → Ogg/Opus: the same audio, re-homed into the container the
 * phone's music library accepts.
 *
 * Why this exists (v49): the converter's files are Opus in WebM, and the
 * platform's media library will not take a WebM into the audio collection.
 * MediaProvider's insert validation (ensureFileColumns) rejects the
 * "audio/webm" insert outright — WebM is registered on the platform only
 * as a video type ("video/webm", MediaFile's FILE_TYPE_WEBM sits in the
 * video range), "audio/webm" has no entry in the MIME table at all, and
 * the one rescue the provider offers (guessing the type from the ".webm"
 * name) resolves to that video type, which the audio collection then
 * refuses. Tyson's phone said so on 2026-12-07: the converter fetched,
 * the cut ran, and the save died at the insert. Ogg is the Opus codec's
 * first-class music container — "audio/ogg" is a registered audio type —
 * so the publish remuxes into it.
 *
 * The remux is a sample copy, like the cut: Opus packets are lifted out
 * of the Matroska blocks untouched and re-framed as Ogg pages with an
 * OpusHead header (the WebM CodecPrivate IS the OpusHead packet) and an
 * OpusTags header carrying the song's names, so the file describes itself
 * the way a music file should. Nothing is decoded or re-encoded. All of
 * it is plain byte work — no platform codecs — so the unit tests exercise
 * the real thing against the converter's real output.
 */
object OggOpus {

    /** How a remux went: the packet/sample counts, or why it refused. */
    sealed interface Remux {
        data class Done(val packets: Int, val samples: Long) : Remux
        data class Refused(val why: String) : Remux
    }

    /**
     * Rewrites the Opus audio of the WebM file [source] as an Ogg/Opus
     * stream at [dest], tagged with the song's names. [dest] is written
     * only on success; a refusal leaves no file behind.
     */
    fun remuxToOgg(
        source: File,
        dest: File,
        title: String,
        artist: String,
        album: String,
        trackNo: Int,
    ): Remux {
        val bytes = try {
            source.readBytes()
        } catch (e: Exception) {
            return Remux.Refused("the downloaded file couldn't be read (${e.javaClass.simpleName})")
        }
        val parsed = try {
            readWebmOpus(bytes)
        } catch (e: IllegalArgumentException) {
            return Remux.Refused(e.message ?: "the WebM couldn't be read")
        }
        val head = parsed.head
        if (head.size < 19 || !head.copyOfRange(0, 8).contentEquals(OPUS_HEAD_MAGIC)) {
            return Remux.Refused("the WebM's Opus header is not an OpusHead")
        }
        if (parsed.packets.isEmpty()) {
            return Remux.Refused("the WebM holds no audio frames")
        }
        val preSkip = (head[10].toInt() and 0xFF) or ((head[11].toInt() and 0xFF) shl 8)
        val tags = opusTags(title, artist, album, trackNo)
        var samples = 0L
        try {
            FileOutputStream(dest).buffered().use { out ->
                val writer = OggPageWriter(out, SERIAL)
                writer.packet(head, granuleOnComplete = 0)
                writer.flushPage()
                writer.packet(tags, granuleOnComplete = 0)
                writer.flushPage()
                var granule = preSkip.toLong()
                for (packet in parsed.packets) {
                    val count = opusPacketSamples(packet)
                    samples += count
                    granule += count
                    writer.packet(packet, granuleOnComplete = granule)
                }
                writer.finish(granule)
            }
        } catch (e: Exception) {
            dest.delete()
            return Remux.Refused("the Ogg couldn't be written (${e.javaClass.simpleName}: ${e.message})")
        }
        return Remux.Done(parsed.packets.size, samples)
    }

    private val OPUS_HEAD_MAGIC = "OpusHead".toByteArray(Charsets.US_ASCII)
    private const val SERIAL = 0x53434144 // "SCAD" — any stable serial serves a one-stream file.

    /** The OpusTags header packet: the song's names, in the file itself. */
    private fun opusTags(title: String, artist: String, album: String, trackNo: Int): ByteArray {
        val comments = ArrayList<String>()
        if (title.isNotBlank()) comments += "TITLE=$title"
        if (artist.isNotBlank()) comments += "ARTIST=$artist"
        if (album.isNotBlank()) comments += "ALBUM=$album"
        if (trackNo > 0) comments += "TRACKNUMBER=$trackNo"
        val vendor = "Scadify".toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        out.write("OpusTags".toByteArray(Charsets.US_ASCII))
        writeLe32(out, vendor.size)
        out.write(vendor)
        writeLe32(out, comments.size)
        for (comment in comments) {
            val b = comment.toByteArray(Charsets.UTF_8)
            writeLe32(out, b.size)
            out.write(b)
        }
        return out.toByteArray()
    }

    /**
     * How many 48 kHz samples one Opus packet decodes to, from its TOC
     * byte (RFC 6716 §3.1): the configuration fixes the frame duration,
     * the frame-count code fixes how many frames ride in the packet. The
     * Ogg granule positions are built from these counts, so they must be
     * the decoder's own arithmetic, not a guess from file timings.
     */
    internal fun opusPacketSamples(packet: ByteArray): Int {
        if (packet.isEmpty()) return 0
        val toc = packet[0].toInt() and 0xFF
        val config = toc shr 3
        val frameSamples = when {
            config < 12 -> intArrayOf(480, 960, 1920, 2880)[config % 4] // SILK: 10/20/40/60 ms
            config < 16 -> intArrayOf(480, 960)[config % 2] // Hybrid: 10/20 ms
            else -> intArrayOf(120, 240, 480, 960)[config % 4] // CELT: 2.5/5/10/20 ms
        }
        val frames = when (toc and 0x3) {
            0 -> 1
            1, 2 -> 2
            else -> if (packet.size > 1) packet[1].toInt() and 0x3F else 0
        }
        return frameSamples * frames
    }

    // -- Ogg paging ----------------------------------------------------------

    private val CRC_TABLE = IntArray(256) { i ->
        var r = i shl 24
        repeat(8) {
            r = if (r and Int.MIN_VALUE != 0) (r shl 1) xor 0x04C11DB7 else r shl 1
        }
        r
    }

    /** The Ogg CRC (polynomial 0x04c11db7, MSB-first, no reflection, no final XOR). */
    internal fun oggCrc(bytes: ByteArray): Int {
        var crc = 0
        for (b in bytes) {
            crc = (crc shl 8) xor CRC_TABLE[((crc ushr 24) xor (b.toInt() and 0xFF)) and 0xFF]
        }
        return crc
    }

    /**
     * Writes Ogg pages for one logical stream. Packets are packed onto
     * pages as they come; a packet larger than a page is spanned with the
     * continuation flag, and a page's granule is always the position of
     * the last packet COMPLETED on it (−1 while none has), per RFC 3533.
     */
    private class OggPageWriter(private val out: OutputStream, private val serial: Int) {
        private var seq = 0
        private var firstPage = true
        private val segments = ArrayList<Int>()
        private val payload = ByteArrayOutputStream()
        private var pageGranule = -1L
        private var pageContinued = false

        fun packet(data: ByteArray, granuleOnComplete: Long) {
            val sizes = ArrayList<Int>()
            var rest = data.size
            while (rest >= 255) {
                sizes += 255
                rest -= 255
            }
            sizes += rest
            var offset = 0
            for ((index, seg) in sizes.withIndex()) {
                if (segments.size == 255) {
                    writePage()
                    pageContinued = true
                }
                segments += seg
                payload.write(data, offset, seg)
                offset += seg
                if (index == sizes.lastIndex) pageGranule = granuleOnComplete
            }
            if (segments.size >= 200 || payload.size() >= 32768) writePage()
        }

        fun flushPage() {
            if (segments.isNotEmpty()) writePage()
        }

        /** Closes the stream: the last page carries the end-of-stream flag. */
        fun finish(lastGranule: Long) {
            if (segments.isEmpty()) {
                // Everything already flushed; a bare closing page keeps the
                // stream's end marked, with the final position on it.
                pageGranule = lastGranule
                writePage(eos = true)
            } else {
                writePage(eos = true)
            }
        }

        private fun writePage(eos: Boolean = false) {
            var flags = 0
            if (pageContinued) flags = flags or 0x01
            if (firstPage) flags = flags or 0x02
            if (eos) flags = flags or 0x04
            val body = payload.toByteArray()
            val page = ByteArrayOutputStream(27 + segments.size + body.size)
            page.write("OggS".toByteArray(Charsets.US_ASCII))
            page.write(0)
            page.write(flags)
            writeLe64(page, pageGranule)
            writeLe32(page, serial)
            writeLe32(page, seq++)
            writeLe32(page, 0) // CRC placeholder; patched below
            page.write(segments.size)
            for (seg in segments) page.write(seg)
            page.write(body)
            val bytes = page.toByteArray()
            val crc = oggCrc(bytes)
            bytes[22] = (crc and 0xFF).toByte()
            bytes[23] = ((crc ushr 8) and 0xFF).toByte()
            bytes[24] = ((crc ushr 16) and 0xFF).toByte()
            bytes[25] = ((crc ushr 24) and 0xFF).toByte()
            out.write(bytes)
            firstPage = false
            segments.clear()
            payload.reset()
            pageGranule = -1
            pageContinued = false
        }
    }

    private fun writeLe32(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeLe64(out: ByteArrayOutputStream, value: Long) {
        for (i in 0 until 8) out.write(((value ushr (8 * i)) and 0xFF).toInt())
    }

    // -- The WebM read ---------------------------------------------------------

    private class ParsedWebm(val head: ByteArray, val packets: List<ByteArray>)

    /**
     * Lifts the Opus track out of a WebM file's bytes: its CodecPrivate
     * (the OpusHead packet) and its audio frames in order, lace-split.
     * Throws IllegalArgumentException with a plain reason when the file is
     * not the Opus WebM the remux serves.
     */
    private fun readWebmOpus(bytes: ByteArray): ParsedWebm {
        val walk = EbmlWalk(bytes)
        walk.run()
        val opusTrack = walk.tracks.firstOrNull { it.codecId == "A_OPUS" }
            ?: throw IllegalArgumentException(
                if (walk.tracks.isEmpty()) {
                    "the WebM holds no track the remux can read"
                } else {
                    "the WebM's audio is ${walk.tracks.first().codecId}, not Opus"
                },
            )
        val head = opusTrack.codecPrivate
            ?: throw IllegalArgumentException("the WebM's Opus track carries no header")
        val packets = walk.blocks.filter { it.track == opusTrack.number }.map { it.data }
        return ParsedWebm(head, packets)
    }

    private class TrackInfo(val number: Int, val codecId: String, val codecPrivate: ByteArray?)

    private class BlockData(val track: Int, val data: ByteArray)

    /**
     * A compact EBML walk (Segment → Tracks/Cluster), collecting track
     * identities and block payloads. Unknown elements are skipped by
     * their stated size; unknown-size containers run to their parent's
     * end, as the Matroska spec provides.
     */
    private class EbmlWalk(private val b: ByteArray) {
        val tracks = ArrayList<TrackInfo>()
        val blocks = ArrayList<BlockData>()

        // The track entry currently being read.
        private var trackNumber = -1
        private var trackCodec: String? = null
        private var trackPrivate: ByteArray? = null

        fun run() {
            walk(0, b.size, inTracks = false)
        }

        private fun walk(start: Int, end: Int, inTracks: Boolean) {
            var i = start
            while (i < end) {
                val (id, idLen) = readId(i)
                val (size, sizeLen) = readSize(i + idLen)
                val body = i + idLen + sizeLen
                val bodyEnd = if (size < 0) end else minOf(end, body + size.toInt())
                if (body > end || bodyEnd < body) {
                    throw IllegalArgumentException("the WebM's structure runs past its end")
                }
                when (id) {
                    // Segment, Info, Tracks, Cluster, BlockGroup: containers.
                    ID_SEGMENT, ID_INFO, ID_CLUSTER, ID_BLOCK_GROUP ->
                        walk(body, bodyEnd, inTracks)
                    ID_TRACKS -> walk(body, bodyEnd, inTracks = true)
                    ID_TRACK_ENTRY -> {
                        trackNumber = -1
                        trackCodec = null
                        trackPrivate = null
                        walk(body, bodyEnd, inTracks = true)
                        val codec = trackCodec
                        if (inTracks && trackNumber >= 0 && codec != null) {
                            tracks += TrackInfo(trackNumber, codec, trackPrivate)
                        }
                    }
                    ID_TRACK_NUMBER -> trackNumber = uint(body, size.toInt()).toInt()
                    ID_CODEC_ID -> trackCodec = String(b, body, size.toInt(), Charsets.US_ASCII)
                    ID_CODEC_PRIVATE -> trackPrivate = b.copyOfRange(body, bodyEnd)
                    ID_SIMPLE_BLOCK -> parseBlock(body, bodyEnd)
                    ID_BLOCK -> parseBlock(body, bodyEnd)
                    else -> Unit // anything else is skipped by its size
                }
                if (size < 0 && id != ID_SEGMENT) break
                i = bodyEnd
            }
        }

        /** Splits one block into its frames (Matroska lacing) and keeps them. */
        private fun parseBlock(body: Int, end: Int) {
            var p = body
            val (track, trackLen) = readSize(p) // block track numbers are vints too
            p += trackLen
            if (p + 3 > end) throw IllegalArgumentException("a WebM block is cut short")
            p += 2 // the block's timecode; Ogg granules are counted from the packets instead
            val flags = b[p].toInt() and 0xFF
            p += 1
            val frames = ArrayList<ByteArray>()
            when ((flags shr 1) and 0x3) {
                0 -> frames += b.copyOfRange(p, end)
                1 -> { // Xiph lacing
                    val count = (b[p].toInt() and 0xFF) + 1
                    p += 1
                    val sizes = ArrayList<Int>()
                    for (k in 0 until count - 1) {
                        var s = 0
                        var v: Int
                        do {
                            v = b[p].toInt() and 0xFF
                            p += 1
                            s += v
                        } while (v == 255)
                        sizes += s
                    }
                    for (s in sizes) {
                        frames += b.copyOfRange(p, p + s)
                        p += s
                    }
                    frames += b.copyOfRange(p, end)
                }
                2 -> { // fixed-size lacing
                    val count = (b[p].toInt() and 0xFF) + 1
                    p += 1
                    val each = (end - p) / count
                    for (k in 0 until count) {
                        frames += b.copyOfRange(p + k * each, p + (k + 1) * each)
                    }
                }
                else -> { // EBML lacing
                    val count = (b[p].toInt() and 0xFF) + 1
                    p += 1
                    val sizes = ArrayList<Int>()
                    var previous = 0L
                    for (k in 0 until count - 1) {
                        val (raw, len) = readSize(p)
                        p += len
                        val value = if (k == 0) {
                            raw
                        } else {
                            val bias = (1L shl (7 * len - 1)) - 1
                            previous + (raw - bias)
                        }
                        sizes += value.toInt()
                        previous = value
                    }
                    for (s in sizes) {
                        frames += b.copyOfRange(p, p + s)
                        p += s
                    }
                    frames += b.copyOfRange(p, end)
                }
            }
            for (frame in frames) blocks += BlockData(track.toInt(), frame)
        }

        private fun readId(pos: Int): Pair<Long, Int> {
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

        /** A data-size vint (marker bit stripped); −1 when the size is "unknown". */
        private fun readSize(pos: Int): Pair<Long, Int> {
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

        private fun uint(pos: Int, size: Int): Long {
            var value = 0L
            for (k in 0 until size) value = (value shl 8) or (b[pos + k].toLong() and 0xFF)
            return value
        }

        private companion object {
            const val ID_SEGMENT = 0x18538067L
            const val ID_INFO = 0x1549A966L
            const val ID_TRACKS = 0x1654AE6BL
            const val ID_TRACK_ENTRY = 0xAEL
            const val ID_CLUSTER = 0x1F43B675L
            const val ID_BLOCK_GROUP = 0xA0L
            const val ID_TRACK_NUMBER = 0xD7L
            const val ID_CODEC_ID = 0x86L
            const val ID_CODEC_PRIVATE = 0x63A2L
            const val ID_SIMPLE_BLOCK = 0xA3L
            const val ID_BLOCK = 0xA1L
        }
    }
}
