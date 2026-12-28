/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.data.local

import app.myspoti.automix.MixPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Mix editor's saved plans: the store round-trips, and the keying is the playlist plus the
 * ordered pair of track identities — a plan follows its two songs across a reorder (it is not
 * keyed on row positions), and the reversed pair is a different junction.
 */
class MixEditsTest {
    private val edit = MixEdit(MixPlan.Style.BLEND, bars = 12, endBarOffset = 2, eq = false)

    @Test fun roundTripKeepsEveryField() {
        MixEdits.edits.clear()
        MixEdits.set("local:p1", "song-a", "song-b", edit)
        val text = MixEdits.writeText()
        MixEdits.edits.clear()
        assertNull(MixEdits.get("local:p1", "song-a", "song-b"))
        MixEdits.read(text)
        assertEquals(edit, MixEdits.get("local:p1", "song-a", "song-b"))
        MixEdits.edits.clear()
    }

    @Test fun theKeyIsThePairNotThePositions() {
        // The same two songs, wherever they sit in the playlist, share one key; the pair
        // reversed (B into A) is another junction with no edit.
        val key = MixEdits.key("local:p1", "song-a", "song-b")
        assertEquals("local:p1\nsong-a\nsong-b", key)
        assertTrue(key != MixEdits.key("local:p1", "song-b", "song-a"))
        assertTrue(key != MixEdits.key("local:p2", "song-a", "song-b"))
        MixEdits.edits.clear()
        MixEdits.set("local:p1", "song-a", "song-b", edit)
        assertTrue(MixEdits.has("local:p1", "song-a", "song-b"))
        assertFalse(MixEdits.has("local:p1", "song-b", "song-a"))
        // Reset to auto deletes exactly that pair's edit.
        MixEdits.clear("local:p1", "song-a", "song-b")
        assertFalse(MixEdits.has("local:p1", "song-a", "song-b"))
        MixEdits.edits.clear()
    }

    @Test fun aMixSavedInLikedSongsIsFoundByThePlayerSeam() {
        // Playback from Liked Songs (and from an artist's liked songs, which play inside it)
        // reaches the player under the collection URI; the seam maps it to the key the Liked
        // page's strips save under, and the edit is there.
        val key = MixEdits.playlistKeyOf("spotify:collection:tracks")
        assertEquals(MixEdits.LIKED_KEY, key)
        MixEdits.edits.clear()
        MixEdits.set(MixEdits.LIKED_KEY, "song-a", "song-b", edit)
        assertEquals(edit, MixEdits.get(key!!, "song-a", "song-b"))
        // The strip's marker reads the same store: the saved pair is Edited, an unsaved
        // junction (and the reversed pair) is the plain strip.
        assertTrue(MixEdits.has(MixEdits.LIKED_KEY, "song-a", "song-b"))
        assertFalse(MixEdits.has(MixEdits.LIKED_KEY, "song-b", "song-c"))
        assertFalse(MixEdits.has(MixEdits.LIKED_KEY, "song-b", "song-a"))
        MixEdits.edits.clear()
    }

    @Test fun playlistKeysComeFromPlayContexts() {
        assertEquals("local:abc", MixEdits.playlistKeyOf("localplaylist:abc"))
        assertEquals("imported:xyz", MixEdits.playlistKeyOf("scadify:imported:xyz"))
        assertEquals(MixEdits.LIKED_KEY, MixEdits.playlistKeyOf(MixEdits.LIKED_CONTEXT_URI))
        // The queue, an album, a preview: no saved plans there.
        assertNull(MixEdits.playlistKeyOf(""))
        assertNull(MixEdits.playlistKeyOf("spotify:album:1"))
        assertNull(MixEdits.playlistKeyOf("mixpreview:"))
        assertEquals("localplaylist:abc", MixEdits.localContextUri("abc"))
    }

    @Test fun aChangedEditHasAnotherFingerprint() {
        // The player compares fingerprints: an edit saved mid-playback replaces the old plan.
        assertTrue(edit.fingerprint != edit.copy(bars = 8).fingerprint)
        assertTrue(edit.fingerprint != edit.copy(eq = true).fingerprint)
        assertTrue(edit.fingerprint != edit.copy(style = MixPlan.Style.FADE).fingerprint)
        assertEquals(edit.fingerprint, edit.copy().fingerprint)
    }

    private val manualEdit = MixEdit(MixPlan.Style.FADE, bars = 8, endBarOffset = 3, eq = true,
        manual = true, startA = 100.25, endA = 116.5, entryB = 4.75)

    @Test fun aManualEditRoundTripsWithItsModeAndTimes() {
        MixEdits.edits.clear()
        MixEdits.set("local:p1", "song-a", "song-b", manualEdit)
        val text = MixEdits.writeText()
        MixEdits.edits.clear()
        assertNull(MixEdits.get("local:p1", "song-a", "song-b"))
        MixEdits.read(text)
        val back = MixEdits.get("local:p1", "song-a", "song-b")
        assertEquals(manualEdit, back)
        assertEquals(manualEdit.fingerprint, back!!.fingerprint)
        assertTrue(back.manual)
        MixEdits.edits.clear()
    }

    @Test fun aManualEditsFingerprintCoversTheModeAndTheTimes() {
        // A changed time — or the mode itself — is another edit: a plan made from the old
        // one must not be played under the new one's name.
        assertTrue(manualEdit.fingerprint != manualEdit.copy(startA = 101.25).fingerprint)
        assertTrue(manualEdit.fingerprint != manualEdit.copy(endA = 117.5).fingerprint)
        assertTrue(manualEdit.fingerprint != manualEdit.copy(entryB = 5.75).fingerprint)
        assertTrue(manualEdit.fingerprint != manualEdit.copy(manual = false).fingerprint)
        assertEquals(manualEdit.fingerprint, manualEdit.copy().fingerprint)
    }

    @Test fun aFileWrittenBeforeManualModeLoadsAsAHelperEdit() {
        // The pre-manual store shape: no mode, no times — the edit is the helper edit it was.
        val text = "{\"local:p1\\nsong-a\\nsong-b\":{\"style\":\"BLEND\",\"bars\":12,\"offset\":2,\"eq\":false}}"
        MixEdits.edits.clear()
        MixEdits.read(text)
        val back = MixEdits.get("local:p1", "song-a", "song-b")
        assertEquals(edit, back)
        assertFalse(back!!.manual)
        MixEdits.edits.clear()
    }
}
