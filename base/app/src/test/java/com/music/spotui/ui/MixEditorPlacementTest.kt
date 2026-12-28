/* SPDX-License-Identifier: GPL-3.0-only */
package com.music.spotui.ui

import app.myspoti.automix.Grid
import app.myspoti.automix.MixPlacement
import app.myspoti.automix.MixPlan
import app.myspoti.automix.MixPlanner
import app.myspoti.automix.TrackAnalysis
import com.music.spotui.data.local.MixEdit
import com.music.spotui.data.local.MixEdits
import com.music.spotui.ui.screens.MixDragZone
import com.music.spotui.ui.screens.helperPlacementForManual
import com.music.spotui.ui.screens.manualDefaultWindow
import com.music.spotui.ui.screens.manualEntryDragged
import com.music.spotui.ui.screens.manualSeedFromPlan
import com.music.spotui.ui.screens.manualWindowEndDragged
import com.music.spotui.ui.screens.manualWindowMoved
import com.music.spotui.ui.screens.manualWindowStartDragged
import com.music.spotui.ui.screens.mixDragZone
import com.music.spotui.ui.screens.mixInitialOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.roundToInt

/**
 * The Mix editor's opening placement: a saved mix reopens at the placement it was saved
 * with — the editor's initial offset is the edit's own, and the plan built from it ends the
 * window exactly where the saved placement (and the waveform's handle) says it ends.
 * The fixture mirrors the automix tests': 240 s at 120 BPM, a bar every 2 s, 120 bars.
 */
class MixEditorPlacementTest {
    private fun track(): TrackAnalysis {
        val beat = 0.5
        val barSec = 4 * beat
        val bars = (240.0 / barSec).toInt()
        val grid = Grid(0.0, beat, (240.0 / beat).toInt(), 1.0, 0.0, 1.0)
        return TrackAnalysis(240.0, 0.0, 240.0, -10.0, 0, 1.0, 120.0,
            true, grid, grid, DoubleArray((240.0 / beat).toInt()) { it * beat },
            DoubleArray(bars) { it * barSec },
            FloatArray(bars) { -10f }, FloatArray(bars) { -16f }, FloatArray(bars) { -20f },
            FloatArray(bars), FloatArray(bars), 0, false, 0.0, 0.0)
    }

    @Test fun aSavedMixReopensAtItsDraggedPlacement() {
        val a = track(); val b = track()
        for (k in intArrayOf(0, 3, 7, 16)) {
            val saved = MixEdit(MixPlan.Style.BLEND, bars = 8, endBarOffset = k, eq = true)
            val initial = mixInitialOffset(saved, autoEndA = null, contentEnd = a.contentEnd, barSec = 2.0)
            assertEquals("saved offset $k", k, initial)
            val plan = MixPlanner.planCustom(a, b, saved.style, saved.bars, initial, saved.eq, earliestExit = 0.0)!!
            assertEquals("window end for saved offset $k", MixPlacement.endTimeForOffset(a, k), plan.endA, 1e-9)
        }
    }

    @Test fun withoutASaveTheAutoPlanPlacementOpens() {
        // No save: the editor opens where the automatic plan ends, derived exactly as the
        // pre-helper code derived it (bars early of the content end, rounded, 0..16).
        val a = track(); val b = track()
        val auto = MixPlanner.planBounded(a, b, MixPlanner.Settings())!!
        val initial = mixInitialOffset(null, auto.endA, a.contentEnd, barSec = 2.0)
        assertEquals(((a.contentEnd - auto.endA) / 2.0).roundToInt().coerceIn(0, 16), initial)
        // And with neither a save nor an auto plan, the window opens at the song's end.
        assertEquals(0, mixInitialOffset(null, null, a.contentEnd, barSec = 2.0))
    }

    /** A short song: 40 s at 120 BPM, a bar every 2 s, 20 bars — few enough that the song's own edges bind before the placement range does. */
    private fun shortTrack(): TrackAnalysis {
        val beat = 0.5
        val barSec = 4 * beat
        val grid = Grid(0.0, beat, (40.0 / beat).toInt(), 1.0, 0.0, 1.0)
        return TrackAnalysis(40.0, 0.0, 40.0, -10.0, 0, 1.0, 120.0,
            true, grid, grid, DoubleArray((40.0 / beat).toInt()) { it * beat },
            DoubleArray(20) { it * barSec },
            FloatArray(20) { -10f }, FloatArray(20) { -16f }, FloatArray(20) { -20f },
            FloatArray(20), FloatArray(20), 0, false, 0.0, 0.0)
    }

    @Test fun aMiddleDragPreservesBarsAndMovesOnlyTheOffset() {
        val a = track()
        // The placement the editor opens with: 8 bars ending 4 early — 216 s to 232 s.
        assertEquals(216.0, MixPlacement.startTimeFor(a, 8, 4), 1e-9)
        assertEquals(232.0, MixPlacement.endTimeForOffset(a, 4), 1e-9)
        // Sliding the window's start to 200 s moves only the offset: the window lands at
        // 200–216, its 8 bars (16 s) untouched.
        val moved = MixPlacement.offsetForWindowStart(a, 8, 200.0)
        assertEquals(12, moved)
        assertEquals(200.0, MixPlacement.startTimeFor(a, 8, moved), 1e-9)
        assertEquals(216.0, MixPlacement.endTimeForOffset(a, moved), 1e-9)
        // Clamped at the placement range's far edge (16 bars early) and at the song's end.
        assertEquals(MixPlacement.MAX_END_OFFSET, MixPlacement.offsetForWindowStart(a, 8, -100.0))
        assertEquals(0, MixPlacement.offsetForWindowStart(a, 8, 10_000.0))
    }

    @Test fun aMiddleDragClampsAtTheSongsOwnEdges() {
        val s = shortTrack()
        // 8 bars on a 20-bar song: the window can slide at most 12 bars early before its
        // start would leave the song — the song's edge binds before the range's 16 does.
        val moved = MixPlacement.offsetForWindowStart(s, 8, -50.0)
        assertEquals(12, moved)
        assertEquals(0.0, MixPlacement.startTimeFor(s, 8, moved), 1e-9)
        assertEquals(0, MixPlacement.offsetForWindowStart(s, 8, 500.0))
    }

    @Test fun aStartHandleDragKeepsTheEndPlanted() {
        val a = track()
        // The end is planted at offset 4 (ends 232 s). Dragging the start to 200 s derives
        // the pair together: 16 bars, the same offset — and the end time is unmoved.
        val (bars, offset) = MixPlacement.placementForStartTime(a, 4, 200.0)
        assertEquals(16, bars)
        assertEquals(4, offset)
        assertEquals(232.0, MixPlacement.endTimeForOffset(a, offset), 1e-9)
        assertEquals(200.0, MixPlacement.startTimeFor(a, bars, offset), 1e-9)
        // Dragging the start later shortens from the same planted end.
        val (bars2, offset2) = MixPlacement.placementForStartTime(a, 4, 228.0)
        assertEquals(2, bars2)
        assertEquals(4, offset2)
        assertEquals(232.0, MixPlacement.endTimeForOffset(a, offset2), 1e-9)
    }

    @Test fun theHandlesCannotCrossAndTheLengthNeverDropsBelowOneBar() {
        val a = track()
        // The start dragged to (or past) the planted end stops at one bar.
        assertEquals(1, MixPlacement.placementForStartTime(a, 4, 230.0).first)
        assertEquals(1, MixPlacement.placementForStartTime(a, 4, 10_000.0).first)
        // The start dragged before the song stops at the longest placement, 32 bars...
        assertEquals(32, MixPlacement.placementForStartTime(a, 4, -100.0).first)
        // ...or at the song's first bar, when the song is shorter than that.
        val s = shortTrack()
        val (bars, _) = MixPlacement.placementForStartTime(s, 4, -10.0)
        assertEquals(16, bars)
        assertEquals(0.0, MixPlacement.startTimeFor(s, bars, 4), 1e-9)
    }

    @Test fun anEndHandleDragIsTodaysOffsetForEndTime() {
        val a = track()
        // The end handle runs the very derivation the original drag ran: the offset whose
        // planner end is closest to the finger.
        assertEquals(4, MixPlacement.offsetForEndTime(a, 232.0))
        assertEquals(4, MixPlacement.offsetForEndTime(a, 231.0))
        assertEquals(5, MixPlacement.offsetForEndTime(a, 229.0))
        assertEquals(0, MixPlacement.offsetForEndTime(a, 240.0))
        assertEquals(MixPlacement.MAX_END_OFFSET, MixPlacement.offsetForEndTime(a, 0.0))
        // And every offset in the range round-trips through its own end time.
        for (o in 0..MixPlacement.MAX_END_OFFSET) {
            assertEquals(o, MixPlacement.offsetForEndTime(a, MixPlacement.endTimeForOffset(a, o)))
        }
    }

    @Test fun dragZonesNameTheHandlesTheMiddleAndTheOutside() {
        // A window spanning 40%..60% of the song, handles claiming 5% either side.
        assertEquals(MixDragZone.StartHandle, mixDragZone(0.41f, 0.4f, 0.6f, 0.05f))
        assertEquals(MixDragZone.EndHandle, mixDragZone(0.59f, 0.4f, 0.6f, 0.05f))
        assertEquals(MixDragZone.Middle, mixDragZone(0.5f, 0.4f, 0.6f, 0.05f))
        assertEquals(MixDragZone.Free, mixDragZone(0.1f, 0.4f, 0.6f, 0.05f))
        assertEquals(MixDragZone.Free, mixDragZone(0.9f, 0.4f, 0.6f, 0.05f))
        // A one-bar window on a long song: both handles claim the middle — the nearer wins.
        assertEquals(MixDragZone.StartHandle, mixDragZone(0.5f, 0.49f, 0.51f, 0.05f))
        assertEquals(MixDragZone.EndHandle, mixDragZone(0.505f, 0.49f, 0.51f, 0.05f))
    }

    @Test fun aDragProducedEditRoundTripsUnchanged() {
        val a = track()
        // The pair a start-handle drag to 200 s produces at offset 4, saved as an edit.
        val (bars, offset) = MixPlacement.placementForStartTime(a, 4, 200.0)
        val edit = MixEdit(MixPlan.Style.BLEND, bars = bars, endBarOffset = offset, eq = true)
        MixEdits.edits.clear()
        MixEdits.set("local:p1", "song-a", "song-b", edit)
        val text = MixEdits.writeText()
        MixEdits.edits.clear()
        assertNull(MixEdits.get("local:p1", "song-a", "song-b"))
        MixEdits.read(text)
        val back = MixEdits.get("local:p1", "song-a", "song-b")
        assertEquals(edit, back)
        assertEquals(edit.fingerprint, back!!.fingerprint)
        MixEdits.edits.clear()
    }

    @Test fun manualDragsClampAtTheSongEdgesAndTheFloor() {
        // The whole window slides, its length preserved, clamped at both edges of the song.
        assertEquals(0.0 to 16.0, manualWindowMoved(100.0, 116.0, -50.0, 240.0))
        assertEquals(224.0 to 240.0, manualWindowMoved(100.0, 116.0, 500.0, 240.0))
        assertEquals(90.0 to 106.0, manualWindowMoved(100.0, 116.0, 90.0, 240.0))
        // The start edge: the end planted, never closer than the half-second floor.
        assertEquals(115.5 to 116.0, manualWindowStartDragged(100.0, 116.0, 115.9))
        assertEquals(0.0 to 116.0, manualWindowStartDragged(100.0, 116.0, -5.0))
        assertEquals(90.0 to 116.0, manualWindowStartDragged(100.0, 116.0, 90.0))
        // The end edge: the start planted, clamped at the song's end and the floor.
        assertEquals(100.0 to 100.5, manualWindowEndDragged(100.0, 116.0, 100.2, 240.0))
        assertEquals(100.0 to 240.0, manualWindowEndDragged(100.0, 116.0, 999.0, 240.0))
        // B's entry marker: inside B, with room for the shortest window left after it.
        assertEquals(0.0, manualEntryDragged(0.0, -3.0, 200.0), 1e-9)
        assertEquals(199.5, manualEntryDragged(0.0, 500.0, 200.0), 1e-9)
        assertEquals(42.0, manualEntryDragged(0.0, 42.0, 200.0), 1e-9)
    }

    @Test fun aManualPlanCarriesExactlyItsStatedTimes() {
        val plan = MixPlanner.planManual(MixPlan.Style.FADE, 100.0, 116.0, 4.0, eq = true,
            durationA = 240.0, durationB = 200.0, earliest = 0.0)!!
        assertEquals(100.0, plan.exitA, 1e-9)
        assertEquals(116.0, plan.endA, 1e-9)
        assertEquals(4.0, plan.entryB, 1e-9)
        assertEquals(16.0, plan.length, 1e-9)
        // No tempo data anywhere in a manual plan: B plays at its natural speed, unsynced.
        assertEquals(1.0, plan.speedB, 1e-9)
        assertEquals(0, plan.beats)
        assertEquals(true, plan.userEq)
        // A manual blend is the same shape: the style picks the curve, never a tempo bend.
        val blend = MixPlanner.planManual(MixPlan.Style.BLEND, 100.0, 116.0, 4.0, eq = false,
            durationA = 240.0, durationB = 200.0, earliest = 0.0)!!
        assertEquals(MixPlan.Style.BLEND, blend.style)
        assertEquals(1.0, blend.speedB, 1e-9)
        assertEquals(100.0, blend.exitA, 1e-9)
    }

    @Test fun aManualPlanClampsToTheSongsAndRefusesWhatCannotPlay() {
        // B has only 5 s left after its entry: the window shortens to what B can play.
        val shortened = MixPlanner.planManual(MixPlan.Style.FADE, 100.0, 116.0, 195.0, eq = true,
            durationA = 240.0, durationB = 200.0, earliest = 0.0)!!
        assertEquals(5.0, shortened.length, 1e-9)
        // The window's end past A's end clamps to it.
        val clamped = MixPlanner.planManual(MixPlan.Style.FADE, 230.0, 250.0, 0.0, eq = true,
            durationA = 240.0, durationB = 200.0, earliest = 0.0)!!
        assertEquals(240.0, clamped.endA, 1e-9)
        // An entry at B's very end leaves nothing to play.
        assertNull(MixPlanner.planManual(MixPlan.Style.FADE, 100.0, 116.0, 200.0, eq = true,
            durationA = 240.0, durationB = 200.0, earliest = 0.0))
        // A window that has already passed at the earliest exit is refused, as a helper
        // placement is: this play falls back on the automatic plan.
        assertNull(MixPlanner.planManual(MixPlan.Style.FADE, 100.0, 116.0, 0.0, eq = true,
            durationA = 240.0, durationB = 200.0, earliest = 100.5))
        // A window under the half-second floor is not a mix.
        assertNull(MixPlanner.planManual(MixPlan.Style.FADE, 100.0, 100.3, 0.0, eq = true,
            durationA = 240.0, durationB = 200.0, earliest = 0.0))
    }

    @Test fun aManualEditOnAnUnanalysedSongStillPlansAtNaturalSpeed() {
        // No analysis at all: the plan is built from the stated times and the songs' lengths
        // alone (here even the lengths are unknown — nothing clamps, the times stand).
        val plan = MixPlanner.planManual(MixPlan.Style.FADE, 100.0, 116.0, 4.0, eq = false,
            durationA = 0.0, durationB = 0.0, earliest = 0.0)
        assertNotNull(plan)
        assertEquals(100.0, plan!!.exitA, 1e-9)
        assertEquals(116.0, plan.endA, 1e-9)
        assertEquals(4.0, plan.entryB, 1e-9)
        assertEquals(1.0, plan.speedB, 1e-9)
    }

    @Test fun switchingModesSeedsFromThePlanAndSnapsToTheBars() {
        val a = track()
        // Helper → Manual: the manual window is the plan's own times, unmoved.
        assertEquals(Triple(216.0, 232.0, 3.0), manualSeedFromPlan(216.0, 232.0, 3.0, 240.0, 200.0))
        // A plan reaching past A's end seeds clamped inside the song.
        assertEquals(Triple(238.0, 240.0, 0.0), manualSeedFromPlan(238.0, 250.0, 0.0, 240.0, 200.0))
        // Manual → Helper: the window snaps to the nearest bar placement — the manual window
        // at 200–232 is the 16-bar placement ending 4 early, and the seeded one round-trips.
        assertEquals(16 to 4, helperPlacementForManual(a, 200.0, 232.0))
        assertEquals(8 to 4, helperPlacementForManual(a, 216.0, 232.0))
        // No plan at all: the default window is the song's last eight seconds, B from 0.
        assertEquals(Triple(232.0, 240.0, 0.0), manualDefaultWindow(240.0, 200.0))
        assertEquals(Triple(0.0, 6.0, 0.0), manualDefaultWindow(6.0, 200.0))
    }
}
