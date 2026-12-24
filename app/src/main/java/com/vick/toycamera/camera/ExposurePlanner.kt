package com.vick.toycamera.camera

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

data class Exposure(val timeNs: Long, val iso: Int) {
    /** Difference in stops from [base]. */
    fun evFrom(base: Exposure): Double =
        ln(timeNs.toDouble() * iso / (base.timeNs.toDouble() * base.iso)) / ln(2.0)
}

data class SensorLimits(val minTimeNs: Long, val maxTimeNs: Long, val minIso: Int, val maxIso: Int)

/** How many stops to go down and up from the normal exposure. */
data class EvRange(val under: Int, val over: Int)

object ExposurePlanner {
    /** Longest shutter time that still tends to be sharp handheld. */
    private const val HANDHELD_NS = 1_000_000_000L / 15

    /** EV steps with the normal exposure first, so the shot matches the moment of the press. */
    fun steps(range: EvRange, frames: Int): List<Double> = when (frames) {
        1 -> listOf(0.0)
        5 -> listOf(0.0, -range.under / 2.0, -range.under.toDouble(), range.over / 2.0, range.over.toDouble())
        else -> listOf(0.0, -range.under.toDouble(), range.over.toDouble())
    }

    /** [histogram] is the brightness of the metered preview. */
    fun autoRange(histogram: IntArray): EvRange {
        val total = histogram.sum().coerceAtLeast(1).toDouble()
        val blown = (240..255).sumOf { histogram[it] } / total
        val dark = (0..50).sumOf { histogram[it] } / total
        val under = when {
            blown > 0.06 -> 3
            blown > 0.004 -> 2
            else -> 1
        }
        val over = when {
            dark > 0.35 -> 3
            dark > 0.08 -> 2
            else -> 1
        }
        return EvRange(under, over)
    }

    fun expose(base: Exposure, ev: Double, limits: SensorLimits): Exposure {
        val target = base.timeNs.toDouble() * base.iso * 2.0.pow(ev)
        val time: Double
        if (ev <= 0) {
            // Darker: drop ISO first (less noise), then shorten the shutter.
            val iso = (target / base.timeNs).coerceIn(limits.minIso.toDouble(), limits.maxIso.toDouble())
            time = target / iso
        } else {
            // Brighter: lengthen the shutter up to the handheld limit, then raise ISO.
            val longest = max(base.timeNs, HANDHELD_NS).toDouble()
            time = (target / base.iso.coerceIn(limits.minIso, limits.maxIso)).coerceAtMost(longest)
        }
        val timeNs = time.roundToLong().coerceIn(limits.minTimeNs, limits.maxTimeNs)
        val iso = (target / timeNs).roundToInt().coerceIn(limits.minIso, limits.maxIso)
        return Exposure(timeNs, iso)
    }
}
