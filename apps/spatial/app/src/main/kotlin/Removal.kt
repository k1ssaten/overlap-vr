package io.github.haor.overlap

import io.github.haor.overlap.core.Aim
import io.github.haor.overlap.core.Gaze
import io.github.haor.overlap.core.Move
import io.github.haor.overlap.core.Target
import io.github.haor.overlap.core.angle
import io.github.haor.overlap.core.dot
import io.github.haor.overlap.core.mul
import io.github.haor.overlap.core.mv
import io.github.haor.overlap.core.samePlace
import io.github.haor.overlap.core.sub
import io.github.haor.overlap.core.tv
import kotlin.math.abs

/** Pass this exact handle back on a tap. A station number alone can belong to a later visit. */
class StationChoice
internal constructor(val number: Int, internal val place: Move, internal val eye: DoubleArray) {
    fun inStage(stage: Move) = stage * place
}

class Removal internal constructor(val number: Int, now: Double) {
    val until = now + 5.0

    fun canUndo(now: Double) = now < until
}

/** The name beside a station with its cross out, in the frame of the guide. Half its size, in metres. */
internal class OpenName(val choice: StationChoice, val at: Move, val halfWidth: Double, val halfHeight: Double) {
    fun inFrame(m: Move) = OpenName(choice, m * at, halfWidth, halfHeight)

    /** The user looks at it. The eyes are known to about one degree. */
    fun covers(eye: DoubleArray, ray: DoubleArray): Boolean {
        val here = at.back()
        val o = here.at(eye)
        val d = mv(here.r, ray)
        if (abs(d[2]) < .01) return false
        val t = -o[2] / d[2]
        val more = .0175 * t
        return t > 0 && abs(o[0] + t * d[0]) <= halfWidth + more && abs(o[1] + t * d[1]) <= halfHeight + more
    }
}

/** A chip appears only after a second, closer look at a measured outline. */
internal class StationFocus {
    private var looking: Move? = null
    private var since = .0
    private var choice: StationChoice? = null
    @Volatile
    var request: StationChoice? = null
        private set

    @Synchronized
    fun next(
        now: Double,
        head: Move,
        targets: List<Target>,
        gaze: Gaze? = null,
        name: OpenName? = null,
        /** The ray of a hand is on that name. */
        pointed: Boolean = false,
    ): StationChoice? {
        val axis = gaze?.ray ?: Aim.axis(head)
        fun offset(t: Target) = angle(axis, sub(t.at.p, head.p))
        val closest = targets.filter { it.outlined && offset(it) < 6.5 }.minByOrNull(::offset)
        val at = closest?.at
        val last = looking
        // A name can extend beyond its station and overlap another outline.
        val open = choice?.takeIf { it === name?.choice }
        val owner = open?.selected(targets)
        if (owner != null) {
            val other = closest?.takeUnless { it === owner }
            if (pointed && other == null) return open
            if (checkNotNull(name).covers(head.p, axis) && other?.covers(head.p, axis) != true)
                return open
        }
        if (last == null || at == null || !same(head, last, at) || owner != null && closest !== owner) {
            looking = at
            choice = null
            since = now
        }
        if (at == null || now - since < .9) return null
        return choice ?: StationChoice(Numbers.of(at.p), at, head.p).also { choice = it }
    }

    private fun same(head: Move, a: Move, b: Move) = near(a, b) && samePlace(head.p, a.p, b.p)

    /** An overlapping name yields only within the other outline's extent towards the ray. */
    private fun Target.covers(eye: DoubleArray, ray: DoubleArray): Boolean {
        val centre = sub(at.p, eye)
        val offset = tv(at.r, sub(mul(ray, dot(centre, ray)), centre))
        val squared = dot(offset, offset)
        val p = checkNotNull(shape).points
        return squared < 1e-12 ||
            (p.indices step 3).any { i ->
                p[i] * offset[0] + p[i + 1] * offset[1] + p[i + 2] * offset[2] >= squared
            }
    }

    @Synchronized
    fun remove(target: StationChoice) {
        if (target === choice) request = target
    }

    @Synchronized
    fun clear() {
        choice = null
        looking = null
        request = null
    }
}

// Undo republishes the solve. Its inputs include gravity and even a disputed station
// that was left out of the answer sent to the PC.
internal fun Found.canUndo(pictures: Seen?, current: List<Station>): Boolean {
    if (misplaced == null) return sameSurvey(list, current)
    val original = pictures?.tried ?: return false
    return sameSurvey(original, current) && sameSurvey(list, current.filterNot { it.id == misplaced })
}
