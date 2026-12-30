package com.gamepilot

import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** Align independently recognized lines without treating adjacent inventory
 * cells, repeated controls or a parent panel as the same observation. */
internal object SpatialEvidence {
    data class Box(val x0: Int, val y0: Int, val x1: Int, val y1: Int) {
        fun inside(width: Int, height: Int) =
            x0 >= 0 && y0 >= 0 && x0 < x1 && y0 < y1 && x1 <= width && y1 <= height

        fun overlap(other: Box): Double {
            val width = min(x1, other.x1) - max(x0, other.x0)
            val height = min(y1, other.y1) - max(y0, other.y0)
            if (width <= 0 || height <= 0) return 0.0
            val area = (x1 - x0).toDouble() * (y1 - y0)
            val otherArea = (other.x1 - other.x0).toDouble() * (other.y1 - other.y0)
            return width.toDouble() * height / max(area, otherArea)
        }
    }

    private val spaces = Regex("\\s+")
    private val number = Regex("""[0-9]+""")
    private fun normalize(s: String) = Normalizer.normalize(s, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).trim().replace(spaces, " ")
    data class Observation(val label: String, val box: Box) {
        val key = normalize(label)
        val numbers = number.findAll(key).map { it.value }.toList()
    }
    data class Fusion(val lines: List<Observation>, val ambiguous: Set<Box>, val conflictingCount: Boolean)

    fun fuse(width: Int, height: Int, readings: List<Observation>): Fusion {
        require(width > 0 && height > 0)
        val kept = mutableListOf<Observation>()
        val conflicts = mutableSetOf<Box>()
        var uncertain = false
        // Bucket by vertical extent to keep scans local in scrolling lists.
        val bands = Array(32) { mutableListOf<Observation>() }
        for (raw in readings) {
            val box = raw.box
            if (raw.key.isEmpty()) continue
            if (!box.inside(width, height)) {
                // Preserve risk and identity evidence, never tap a clipped target.
                conflicts.add(box)
                kept.add(raw)
                continue
            }
            val first = (box.y0 * 32L / height).toInt()
            val last = ((box.y1 - 1) * 32L / height).toInt()
            var duplicate = false
            for (index in first..last) {
                for (prior in bands[index]) {
                    if (index > first && (prior.box.y0 * 32L / height).toInt() != index) continue
                    val overlap = box.overlap(prior.box)
                    if (raw.key == prior.key && overlap >= 0.6) duplicate = true
                    if (raw.key != prior.key && overlap >= 0.55) {
                        conflicts.add(box)
                        conflicts.add(prior.box)
                        if (raw.numbers != prior.numbers) uncertain = true
                    }
                }
            }
            if (!duplicate) {
                kept.add(raw)
                for (index in first..last) bands[index].add(raw)
            }
        }
        return Fusion(kept, conflicts, uncertain)
    }
}
