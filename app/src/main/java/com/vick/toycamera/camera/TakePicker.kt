package com.vick.toycamera.camera

/** How likely each eye of one face is open, 0..1, or null where that could not be told. */
data class Face(val left: Float?, val right: Float?) {
    /** The less open eye counts. */
    val open: Float? get() = listOfNotNull(left, right).minOrNull()
    val closed: Boolean get() = open?.let { it < 0.4f } == true
}

/** Finds the photo in which nobody blinks. */
object TakePicker {
    /**
     * [closed] are the photos in which somebody's eyes look closed, and [best] is the one to show first.
     * [suggested] is whether [best] is worth recommending: not if nothing is known about it or somebody blinks in it.
     */
    class Verdict(val closed: Set<Int>, val best: Int, val suggested: Boolean)

    /** [photos] has the faces found in each photo. */
    fun pick(photos: List<List<Face>>): Verdict {
        val people = photos.maxOf { it.size }
        val best = photos.indices.minWith(
            // A face that was found in another photo but not here is probably turned away or blurred.
            compareBy<Int> { n -> photos[n].count { it.closed } + people - photos[n].size }
                .thenBy { n -> photos[n].count { it.closed } }
                .thenByDescending { n -> photos[n].mapNotNull { it.open }.minOrNull() ?: 0f },
        )
        val closed = photos.indices.filterTo(mutableSetOf()) { n -> photos[n].any { it.closed } }
        return Verdict(closed, best, best !in closed && photos[best].any { it.open != null })
    }
}
