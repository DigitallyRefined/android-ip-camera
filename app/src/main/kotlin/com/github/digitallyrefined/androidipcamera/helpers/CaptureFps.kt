package com.github.digitallyrefined.androidipcamera.helpers

/** An advertised camera capture-FPS range in whole frames per second. */
data class FpsRange(val lower: Int, val upper: Int)

/**
 * Picks the advertised range that should be requested for [target] FPS.
 *
 * Cameras advertise ranges such as `[7,30]` and `[30,30]`. Picking the widest range (as the
 * previous code did) lets auto-exposure fall all the way to the lower bound in low light, so a
 * request for 30 FPS could record at 7 FPS. Prefer instead the tightest range that contains the
 * target, which for most devices is the fixed `[target,target]` range:
 *
 *  1. the range containing the target with the smallest upper bound,
 *     then the highest lower bound (an exact lock wins);
 *  2. otherwise the highest range below the target;
 *  3. otherwise the lowest range above the target.
 *
 * Only advertised ranges are returned; this never invents an unsupported rate.
 */
object CaptureFps {
    fun select(ranges: List<FpsRange>, target: Int): FpsRange? {
        if (target <= 0) return null
        val valid = ranges
            .filter { it.lower > 0 && it.upper >= it.lower }
            .distinct()
        return valid.filter { target in it.lower..it.upper }
            .minWithOrNull(compareBy({ it.upper }, { -it.lower }))
            ?: valid.filter { it.upper < target }
                .maxWithOrNull(compareBy({ it.upper }, { it.lower }))
            ?: valid.minWithOrNull(compareBy({ it.lower }, { it.upper }))
    }

    /**
     * Like [select], but the frame rate may drop to [minFps] in low light.
     *
     * A fixed `[30,30]` range caps the exposure time of every frame at 1/30 s, so a dark scene
     * stays dark however far auto-exposure pushes the sensor's analogue gain. Requesting a range
     * whose floor is lower instead lets the driver lengthen the exposure (and the frame) in low
     * light, which is what the stock camera app does. The ceiling stays at [target] and the floor
     * never goes below [minFps]:
     *
     *  1. a range with exactly the [target] ceiling whose floor is still >= [minFps], preferring
     *     the lowest such floor (the most exposure headroom the user allowed);
     *  2. otherwise any range containing [target], preferring the one that violates the floor the
     *     least (highest floor), then the tightest ceiling;
     *  3. otherwise the plain tight [select] result.
     *
     * [minFps] at or above [target] means "never slow down" and returns [select].
     */
    fun select(ranges: List<FpsRange>, target: Int, minFps: Int): FpsRange? {
        if (target <= 0) return null
        if (minFps <= 0 || minFps >= target) return select(ranges, target)
        val valid = ranges
            .filter { it.lower > 0 && it.upper >= it.lower }
            .distinct()
        valid.filter { it.upper == target && it.lower >= minFps }
            .minWithOrNull(compareBy({ it.lower }, { it.upper }))
            ?.let { return it }
        // Every remaining candidate contains the target but no exact-ceiling range respects the
        // floor (some HALs only advertise one wide range). Pick the highest floor, i.e. the range
        // closest to the requested floor, and only then the tightest ceiling.
        valid.filter { target in it.lower..it.upper }
            .maxWithOrNull(compareBy({ it.lower }, { -it.upper }))
            ?.let { return it }
        return select(valid, target)
    }
}
