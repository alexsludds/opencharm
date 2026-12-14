package dev.opencharm.nav

/**
 * Follows you along a [Route] from GPS fixes: where you are on the line, the next step and how far
 * it is, and when to buzz. Each step buzzes twice at most: a soft tap about [prepareM] before it and
 * the turn's own pattern at [nowM]. Wandering more than [offRouteM] from the line for a few fixes in
 * a row reports [Cue.OFF_ROUTE] once, so the caller can find a new route.
 */
class Guide(val route: Route, private val prepareM: Double = 60.0, private val nowM: Double = 18.0, private val offRouteM: Double = 40.0) {
    enum class Cue { PREPARE, TURN, ARRIVED, OFF_ROUTE }

    data class Progress(
        /** Where you are, snapped to the route when you're on it. */
        val at: LatLng,
        /** The step to do next, or null once you've arrived. */
        val next: Step?,
        /** Metres to [next]. */
        val toNext: Double,
        /** Metres left to walk. */
        val remaining: Double,
        /** Metres from the route line. */
        val offBy: Double,
        val offRoute: Boolean,
        val arrived: Boolean,
        /** Something to buzz for, at most once each. */
        val cue: Cue?,
        /** Index of the route segment you're on; the line before it is walked. */
        val segment: Int,
    )

    private val pts = route.points
    /** Metres from the start to each point. */
    private val cum = DoubleArray(pts.size).also { c -> for (i in 1 until pts.size) c[i] = c[i - 1] + Geo.distance(pts[i - 1], pts[i]) }
    val total: Double get() = cum.last()

    private var segment = 0
    private var along = 0.0
    private var offCount = 0
    private var offReported = false
    private val prepared = HashSet<Int>()
    private val turned = HashSet<Int>()
    var arrived = false; private set

    /** Distance along the route of a step's point. */
    fun stepAt(s: Step): Double = cum[s.at.coerceIn(0, cum.lastIndex)]

    fun update(fix: LatLng, accuracyM: Double = 10.0): Progress {
        // Look a little behind and well ahead of where you were; never jump back to an earlier pass
        // over the same street (out-and-back routes).
        val from = (segment - 2).coerceAtLeast(0)
        val to = minOf(pts.size - 2, segment + 60)
        var best = segment; var bestSnap = Geo.snap(fix, pts[segment.coerceAtMost(pts.size - 2)], pts[(segment + 1).coerceAtMost(pts.size - 1)])
        for (i in from..to) {
            val s = Geo.snap(fix, pts[i], pts[i + 1])
            if (s.metres < bestSnap.metres - .5) { best = i; bestSnap = s }
        }
        val limit = maxOf(offRouteM, accuracyM * 1.5)
        var cue: Cue? = null
        val off = bestSnap.metres > limit
        if (off) {
            offCount++
            if (offCount >= OFF_FIXES && !offReported && !arrived) { offReported = true; cue = Cue.OFF_ROUTE }
        } else {
            offCount = 0; offReported = false
            segment = best
            along = maxOf(along - 15, cum[best] + Geo.distance(pts[best], bestSnap.point)).coerceAtMost(total)
        }
        val remaining = (total - along).coerceAtLeast(0.0)
        val toEnd = Geo.distance(fix, route.end)
        if (!arrived && (toEnd <= ARRIVE_M || (!off && remaining <= ARRIVE_M))) { arrived = true; cue = Cue.ARRIVED }
        val idx = route.steps.indexOfFirst { s -> s.turn != Turn.DEPART && stepAt(s) > along + 2 }
        val next = if (arrived) null else route.steps.getOrNull(idx)
        val toNext = next?.let { stepAt(it) - along } ?: 0.0
        if (cue == null && next != null && !off) {
            if (next.turn.acts && next.turn != Turn.ARRIVE) {
                if (toNext <= nowM && turned.add(idx)) { cue = Cue.TURN; prepared.add(idx) }
                else if (toNext <= prepareM && toNext > nowM && prepared.add(idx)) cue = Cue.PREPARE
            }
        }
        return Progress(if (off) fix else bestSnap.point, next, toNext, remaining, bestSnap.metres, offCount >= OFF_FIXES, arrived, cue, segment)
    }

    companion object {
        const val OFF_FIXES = 3
        const val ARRIVE_M = 20.0
    }
}
