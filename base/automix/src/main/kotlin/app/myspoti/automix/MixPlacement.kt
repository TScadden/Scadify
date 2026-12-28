/* SPDX-License-Identifier: GPL-3.0-only */
package app.myspoti.automix

import kotlin.math.abs

/**
 * Where the Mix editor's transition window ends on the outgoing song: the one placement
 * quantity both the "Ends N bars early" stepper and a drag across the waveform set.
 *
 * The planner's own end for an offset is the end of A's bar that many bars before the last
 * (see [MixPlanner.planCustom]); [endTimeForOffset] repeats that arithmetic exactly, and
 * [offsetForEndTime] inverts it by choosing the offset whose planner end is closest to the
 * asked time — bar-snapped by construction, and clamped to the offsets a placement can
 * name at all, so a drag can never land somewhere the planner has no bar for.
 */
object MixPlacement {
    /** The placement range: the window may end at most this many bars before A's last bar. */
    const val MAX_END_OFFSET = 16

    /** The shortest window a manual (free-time) placement may name, seconds. */
    const val MANUAL_MIN_SECONDS = 0.5

    /** The most bars a placement can name (the planner's own coercion in planCustom). */
    const val MAX_BARS = 32

    /** The window end (A seconds) the planner uses for [endBarOffset]. */
    fun endTimeForOffset(a: TrackAnalysis, endBarOffset: Int): Double {
        if (a.bars == 0) return a.contentEnd
        val endBar = (a.bars - 1 - endBarOffset.coerceAtLeast(0)).coerceAtLeast(0)
        return a.barEnd(endBar)
    }

    /** The offset (0..[maxOffset], and never past A's first bar) whose end time is closest to [targetEnd]. */
    fun offsetForEndTime(a: TrackAnalysis, targetEnd: Double, maxOffset: Int = MAX_END_OFFSET): Int {
        if (a.bars == 0) return 0
        val limit = minOf(maxOffset, a.bars - 1).coerceAtLeast(0)
        var best = 0
        var bestDist = Double.POSITIVE_INFINITY
        for (o in 0..limit) {
            val d = abs(endTimeForOffset(a, o) - targetEnd)
            if (d < bestDist) { bestDist = d; best = o }
        }
        return best
    }

    /** The bar the window ENDS on for a placement (its last bar), clamped onto the song. */
    fun endBarFor(a: TrackAnalysis, endBarOffset: Int): Int =
        (a.bars - 1 - endBarOffset.coerceAtLeast(0)).coerceAtLeast(0)

    /**
     * The bar the window STARTS on for a placement of [bars] ending [endBarOffset] early.
     * Negative when the placement cannot fit (the window would begin before the song): the
     * steppers can name such a placement (the planner then refuses it), the drags cannot.
     */
    fun startBarFor(a: TrackAnalysis, bars: Int, endBarOffset: Int): Int =
        endBarFor(a, endBarOffset) - bars.coerceAtLeast(1) + 1

    /** The window's start (A seconds) for a placement: the start of its first bar. */
    fun startTimeFor(a: TrackAnalysis, bars: Int, endBarOffset: Int): Double {
        if (a.bars == 0) return a.contentStart
        return a.barStarts[startBarFor(a, bars, endBarOffset).coerceIn(0, a.bars - 1)]
    }

    /**
     * A drag of the whole window (its middle): the offset sliding the window of [bars] so its
     * start sits closest to [targetStart], the length untouched. The window stays inside the
     * song (its start never before the first bar) and inside the placement range, so a slide
     * can never push it partly off either edge.
     */
    fun offsetForWindowStart(a: TrackAnalysis, bars: Int, targetStart: Double, maxOffset: Int = MAX_END_OFFSET): Int {
        if (a.bars == 0) return 0
        val limit = minOf(maxOffset, a.bars - bars.coerceAtLeast(1)).coerceAtLeast(0)
        var best = 0
        var bestDist = Double.POSITIVE_INFINITY
        for (o in 0..limit) {
            val d = abs(startTimeFor(a, bars, o) - targetStart)
            if (d < bestDist) { bestDist = d; best = o }
        }
        return best
    }

    /**
     * A drag of the window's START edge with its end planted: the (bars, offset) pair derived
     * together from the planted end (named by [endBarOffset]) and the dragged start — the
     * start bar closest to [targetStart], the length at least one bar and at most [MAX_BARS],
     * the start never before the song's first bar, so the handles can never cross. The offset
     * of the pair names the same end it was given: the end does not move.
     */
    fun placementForStartTime(a: TrackAnalysis, endBarOffset: Int, targetStart: Double): Pair<Int, Int> {
        if (a.bars == 0) return 1 to endBarOffset.coerceAtLeast(0)
        val endBar = endBarFor(a, endBarOffset)
        val firstStart = maxOf(0, endBar - MAX_BARS + 1)
        var best = endBar
        var bestDist = Double.POSITIVE_INFINITY
        for (s in firstStart..endBar) {
            val d = abs(a.barStarts[s] - targetStart)
            if (d < bestDist) { bestDist = d; best = s }
        }
        return (endBar - best + 1) to (a.bars - 1 - endBar)
    }
}
