package com.vick.toycamera.camera

import kotlin.math.abs
import kotlin.math.ln

/** How sharp each tile of the picture was with the lens at [distance]. Distances are in diopters: 0 is far away, 10 is 10 cm. */
class FocusSample(val distance: Float, val tiles: FloatArray)

/** Chooses the focus distances that together make the whole scene sharp. */
object FocusPlanner {
    private const val COLUMNS = 16
    private const val ROWS = 12
    private const val CANDIDATES = 40

    /** Blur this wide, in pixels of the final photo, still looks sharp at normal viewing size. */
    private const val ACCEPTABLE_BLUR = 4.0

    /** How far from the ideal distance, in diopters, a subject still looks sharp. Lengths are in millimetres. */
    fun tolerance(focalLength: Float, aperture: Float, sensorWidth: Float, photoWidth: Int, zoom: Float): Float {
        val blurPerDiopter = focalLength * focalLength / aperture / 1000.0 / sensorWidth * photoWidth * zoom
        return (ACCEPTABLE_BLUR / blurPerDiopter).toFloat().coerceIn(0.2f, 1.5f)
    }

    /**
     * The distances to photograph when the user chose them, ordered for short lens travel after the first one.
     * Only choices so close together that nobody could tell the photos apart share one.
     */
    fun fromPoints(distances: List<Float>, tolerance: Float): List<Float> {
        val stops = mutableListOf<Float>()
        for (d in distances) if (stops.none { abs(it - d) <= tolerance / 4 }) stops += d
        return route(stops[0], stops)
    }

    /** Evenly spaced lens positions for a scan, from far to near. */
    fun scanSteps(nearest: Float): List<Float> {
        val end = nearest.coerceAtMost(10f)
        // About one diopter apart, which is as finely as the small scan pictures can tell them apart.
        val steps = (end + 1).toInt().coerceIn(5, 11)
        return List(steps) { end * it / (steps - 1) }
    }

    fun sharpness(luma: ByteArray, w: Int, h: Int): FloatArray {
        val sums = LongArray(COLUMNS * ROWS)
        val counts = IntArray(COLUMNS * ROWS)
        for (y in 0 until h - 2) for (x in 0 until w - 2) {
            val i = y * w + x
            val v = luma[i].toInt() and 255
            val dx = (luma[i + 2].toInt() and 255) - v
            val dy = (luma[i + 2 * w].toInt() and 255) - v
            val tile = y * ROWS / h * COLUMNS + x * COLUMNS / w
            sums[tile] += (dx * dx + dy * dy).toLong()
            counts[tile]++
        }
        return FloatArray(sums.size) { sums[it].toFloat() / counts[it] }
    }

    /**
     * Returns one to [most] distances, as few as cover the scene, ordered for short lens travel.
     * The first one is [current], the distance in focus now: exactly that if [keep], otherwise the nearest useful one.
     */
    fun plan(samples: List<FocusSample>, current: Float, keep: Boolean, tolerance: Float, most: Int): List<Float> {
        val all = peaks(samples)
        // A few odd tiles are not worth another set of shots.
        val few = maxOf(2, all.size / 50)
        val peaks = all.filter { p -> all.count { abs(it - p) <= tolerance } > few }
        if (peaks.isEmpty() || most <= 1) return listOf(current)
        val low = peaks.min()
        val high = peaks.max()
        val candidates = List(CANDIDATES) { low + (high - low) * it / (CANDIDATES - 1) }.distinct()
        var best = if (keep) listOf(current) else emptyList()
        while (best.isEmpty() || (best.size < most && uncovered(peaks, best, tolerance) > few)) {
            val size = best.size + 1
            best = choose(peaks, candidates, if (keep) listOf(current) else emptyList(), size, tolerance).second
        }
        val stops = best.sorted()
        return route(if (keep) current else stops.minBy { abs(it - current) }, stops)
    }

    /** [stops] starting with [first], then the side that is closer to it, then the other. */
    private fun route(first: Float, unsorted: List<Float>): List<Float> {
        val stops = unsorted.sorted()
        val nearer = stops.filter { it > first }
        val farther = stops.filter { it < first }.reversed()
        fun reach(l: List<Float>) = l.lastOrNull()?.let { abs(it - first) } ?: 0f
        return listOf(first) + if (reach(nearer) <= reach(farther)) nearer + farther else farther + nearer
    }

    private fun uncovered(peaks: List<Float>, stops: List<Float>, tolerance: Float) =
        peaks.count { p -> stops.none { abs(it - p) <= tolerance } }

    /** Tries every way to extend [chosen] to [size] stops; returns the cost and the stops. */
    private fun choose(peaks: List<Float>, from: List<Float>, chosen: List<Float>, size: Int, tolerance: Float): Pair<Double, List<Float>> {
        if (chosen.size == size) {
            return peaks.sumOf { blur(chosen, it, tolerance) } to chosen
        }
        var best = Double.MAX_VALUE to chosen + from.first()
        for ((n, c) in from.withIndex()) {
            val tried = choose(peaks, from.subList(n, from.size), chosen + c, size, tolerance)
            if (tried.first < best.first) best = tried
        }
        return best
    }

    /** Squared, so that a small background is not left badly blurred just to make the rest slightly sharper. */
    private fun blur(chosen: List<Float>, peak: Float, tolerance: Float): Double {
        val off = (chosen.minOf { abs(it - peak) } / tolerance).toDouble()
        val visible = maxOf(0.0, off - 1)
        return visible * visible + 0.01 * off
    }

    /** The sharpest distance of each tile that has enough detail to tell. */
    private fun peaks(samples: List<FocusSample>): List<Float> {
        // The lens may report slightly different positions for the same step.
        val steps = samples.groupBy { Math.round(it.distance * 10) }.toSortedMap().values.map { same ->
            FocusSample(same.map { it.distance }.average().toFloat(),
                FloatArray(same[0].tiles.size) { t -> same.map { it.tiles[t] }.average().toFloat() })
        }
        if (steps.size < 3) return emptyList()
        return steps[0].tiles.indices.mapNotNull { t ->
            val top = steps.indices.maxBy { steps[it].tiles[t] }
            val high = steps[top].tiles[t]
            // Hardly any change means a blank area or only noise.
            if (high < 6f || high < 1.3f * steps.minOf { it.tiles[t] }) return@mapNotNull null
            vertex(steps, top, t)
        }
    }

    /** Peak of the parabola through the best step and its neighbours, on a log scale. */
    private fun vertex(steps: List<FocusSample>, best: Int, tile: Int): Float {
        // At either end of the scan, use the three outermost steps.
        val n = best.coerceIn(1, steps.lastIndex - 1)
        fun x(i: Int) = steps[i].distance
        fun y(i: Int) = ln(steps[i].tiles[tile] + 1f)
        val before = (y(n) - y(n - 1)) / (x(n) - x(n - 1))
        val after = (y(n + 1) - y(n)) / (x(n + 1) - x(n))
        // Not a hill: nothing to refine.
        if (before - after < 1e-6f) return x(best)
        val from = (x(n - 1) + x(n)) / 2
        val to = (x(n) + x(n + 1)) / 2
        return (from + (to - from) * before / (before - after)).coerceIn(x(n - 1), x(n + 1))
    }
}
