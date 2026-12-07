package com.music.spotui.data.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * The v49 remux ([OggOpus]), pinned three ways: the Ogg CRC against
 * known answers computed outside this codebase, the Opus TOC sample
 * arithmetic against RFC 6716's table, and a full remux of the
 * converter's real file (the v48 fixture) whose output is walked page by
 * page — headers, tags, packet count, byte total, granule span — by the
 * independent little parser below.
 */
class OggOpusTest {

    @Test
    fun oggCrcMatchesKnownAnswers() {
        // Computed with an independent implementation (the Ogg polynomial
        // 0x04c11db7, MSB-first) over the same inputs.
        assertEquals(0x5FB0A94FL, OggOpus.oggCrc("OggS".toByteArray(Charsets.US_ASCII)).toLong() and 0xFFFFFFFFL)
        assertEquals(0xAC148725L, OggOpus.oggCrc(ByteArray(256) { it.toByte() }).toLong() and 0xFFFFFFFFL)
        assertEquals(0, OggOpus.oggCrc(ByteArray(0)))
    }

    @Test
    fun opusPacketSamplesReadsTheToc() {
        // CELT full-band 20 ms, one frame (the converter's frames: TOC 0xfc).
        assertEquals(960, OggOpus.opusPacketSamples(byteArrayOf(0xFC.toByte(), 1, 2, 3)))
        // SILK wide-band 60 ms, one frame (config 3, code 0).
        assertEquals(2880, OggOpus.opusPacketSamples(byteArrayOf(0x18, 1)))
        // The same, two frames per packet (code 1).
        assertEquals(5760, OggOpus.opusPacketSamples(byteArrayOf(0x19, 1)))
        // CELT narrow-band 2.5 ms (config 16, code 0).
        assertEquals(120, OggOpus.opusPacketSamples(byteArrayOf(0x80.toByte(), 1)))
        // Code 3: the second byte counts the frames — five 20 ms frames.
        assertEquals(4800, OggOpus.opusPacketSamples(byteArrayOf(0xFB.toByte(), 5, 1)))
        assertEquals(0, OggOpus.opusPacketSamples(ByteArray(0)))
    }

    @Test
    fun remuxingTheConvertersFileProducesAValidOgg() {
        val bytes = javaClass.getResourceAsStream("/youtube/american-wedding.webm")!!.readBytes()
        val source = File.createTempFile("american-wedding", ".webm").apply { writeBytes(bytes) }
        val dest = File.createTempFile("american-wedding", ".ogg")
        val outcome = OggOpus.remuxToOgg(
            source, dest,
            "Frank Ocean - American Wedding (Lyrics)", "Lyrica Drift",
            "Frank Ocean - American Wedding (Lyrics)", 1,
        )
        val done = outcome as? OggOpus.Remux.Done
        assertTrue("the remux refused the converter's file: $outcome", done != null)
        // 9,980 packets, counted by an independent EBML parse of the
        // fixture. The platform extractor's read of the same file reports
        // 9,979 — it never surfaces the final 3-byte end-of-stream packet —
        // which is why the first version of this test, built on that count,
        // failed against a correct remux.
        assertEquals(9_980, done!!.packets)

        val ogg = parseOgg(dest.readBytes())
        assertTrue("every page's CRC validates", ogg.pages.all { it.crcOk })
        assertEquals("pages are in sequence", ogg.pages.indices.toList(), ogg.pages.map { it.seq })
        assertTrue("the first page is the stream's beginning", ogg.pages.first().flags and 0x02 != 0)
        assertTrue("the last page ends the stream", ogg.pages.last().flags and 0x04 != 0)

        // Headers: the OpusHead first (the WebM's own CodecPrivate), then
        // the OpusTags carrying the song's names.
        val head = ogg.packets[0]
        assertEquals(19, head.size)
        assertEquals("OpusHead", String(head.copyOfRange(0, 8), Charsets.US_ASCII))
        assertEquals(312, (head[10].toInt() and 0xFF) or ((head[11].toInt() and 0xFF) shl 8))
        val tags = String(ogg.packets[1], Charsets.UTF_8)
        assertTrue(tags.startsWith("OpusTags"))
        assertTrue(tags.contains("TITLE=Frank Ocean - American Wedding (Lyrics)"))
        assertTrue(tags.contains("ARTIST=Lyrica Drift"))
        assertTrue(tags.contains("ALBUM=Frank Ocean - American Wedding (Lyrics)"))
        assertTrue(tags.contains("TRACKNUMBER=1"))

        // The audio: every frame of the WebM, byte for byte in total, and
        // the granule span matches the song's length plus the pre-skip.
        val audio = ogg.packets.drop(2)
        assertEquals(9_980, audio.size)
        assertEquals(3_292_889, audio.sumOf { it.size })
        val expectedGranule = 312L + audio.sumOf { OggOpus.opusPacketSamples(it).toLong() }
        assertEquals(expectedGranule, ogg.packetGranules.last())
        assertTrue(
            "granule $expectedGranule is the 200-second song's span",
            expectedGranule in 9_500_000..9_650_000,
        )
        source.delete()
        dest.delete()
    }

    @Test
    fun remuxingRefusesWhatIsNotOpus() {
        // A minimal WebM whose only track is Vorbis, built element by
        // element; and a file that is not a WebM at all.
        val vorbis = buildWebmWithCodec("A_VORBIS")
        val source = File.createTempFile("vorbis", ".webm").apply { writeBytes(vorbis) }
        val dest = File.createTempFile("vorbis", ".ogg")
        val outcome = OggOpus.remuxToOgg(source, dest, "T", "A", "AL", 1)
        assertTrue("expected a refusal, was $outcome", outcome is OggOpus.Remux.Refused)
        assertTrue(
            (outcome as OggOpus.Remux.Refused).why,
            outcome.why.contains("A_VORBIS"),
        )
        val notWebm = File.createTempFile("junk", ".webm").apply { writeBytes("OggS is not EBML".toByteArray()) }
        val junkOutcome = OggOpus.remuxToOgg(notWebm, dest, "T", "A", "AL", 1)
        assertTrue("expected a refusal, was $junkOutcome", junkOutcome is OggOpus.Remux.Refused)
        source.delete()
        notWebm.delete()
        dest.delete()
    }

    /** A minimal EBML file: header, one segment, one track of [codec]. */
    private fun buildWebmWithCodec(codec: String): ByteArray {
        fun sizeOf(n: Int) = byteArrayOf((0x80 or n).toByte())
        fun element(id: ByteArray, body: ByteArray) = id + sizeOf(body.size) + body
        val codecBytes = codec.toByteArray(Charsets.US_ASCII)
        val entry = element(
            byteArrayOf(0xAE.toByte()),
            element(byteArrayOf(0xD7.toByte()), byteArrayOf(1)) +
                element(byteArrayOf(0x86.toByte()), codecBytes),
        )
        val tracks = element(byteArrayOf(0x16, 0x54, 0xAE.toByte(), 0x6B), entry)
        val segment = byteArrayOf(0x18, 0x53, 0x80.toByte(), 0x67) +
            byteArrayOf(0xFF.toByte()) + tracks // unknown segment size
        val header = element(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()), ByteArray(0))
        return header + segment
    }
}

/** One parsed Ogg page. */
class OggPage(val flags: Int, val granule: Long, val seq: Int, val crcOk: Boolean)

/** A parsed Ogg stream: its pages, its logical packets, and the granule each packet completed at. */
class ParsedOgg(val pages: List<OggPage>, val packets: List<ByteArray>, val packetGranules: List<Long>)

/**
 * A compact independent Ogg reader for the tests: walks the pages,
 * validates each page's CRC with the production function (itself pinned
 * against outside known answers above), and reassembles the packet
 * stream from the segment tables.
 */
fun parseOgg(bytes: ByteArray): ParsedOgg {
    val pages = ArrayList<OggPage>()
    val packets = ArrayList<ByteArray>()
    val granules = ArrayList<Long>()
    var pos = 0
    var current = ByteArrayOutputStream()
    while (pos < bytes.size) {
        require(bytes.copyOfRange(pos, pos + 4).contentEquals("OggS".toByteArray(Charsets.US_ASCII))) {
            "page at $pos does not start with OggS"
        }
        val flags = bytes[pos + 5].toInt() and 0xFF
        var granule = 0L
        for (i in 0 until 8) granule = granule or ((bytes[pos + 6 + i].toLong() and 0xFF) shl (8 * i))
        var seq = 0
        // The sequence number sits at offset 18 (after the 8-byte granule
        // and the 4-byte serial at 14); the first cut of this parser read
        // the serial and reported it as the sequence.
        for (i in 0 until 4) seq = seq or ((bytes[pos + 18 + i].toInt() and 0xFF) shl (8 * i))
        val segCount = bytes[pos + 26].toInt() and 0xFF
        val segTable = IntArray(segCount) { bytes[pos + 27 + it].toInt() and 0xFF }
        val payloadSize = segTable.sum()
        val pageEnd = pos + 27 + segCount + payloadSize
        val pageBytes = bytes.copyOfRange(pos, pageEnd)
        val crcField = pageBytes.copyOfRange(22, 26)
        pageBytes[22] = 0
        pageBytes[23] = 0
        pageBytes[24] = 0
        pageBytes[25] = 0
        val crcOk = crcField.contentEquals(le32(OggOpus.oggCrc(pageBytes)))
        pages += OggPage(flags, granule, seq, crcOk)
        var p = pos + 27 + segCount
        for (seg in segTable) {
            current.write(bytes, p, seg)
            p += seg
            if (seg < 255) {
                packets += current.toByteArray()
                granules += granule
                current = ByteArrayOutputStream()
            }
        }
        pos = pageEnd
    }
    return ParsedOgg(pages, packets, granules)
}

private fun le32(value: Int): ByteArray = byteArrayOf(
    (value and 0xFF).toByte(),
    ((value ushr 8) and 0xFF).toByte(),
    ((value ushr 16) and 0xFF).toByte(),
    ((value ushr 24) and 0xFF).toByte(),
)
