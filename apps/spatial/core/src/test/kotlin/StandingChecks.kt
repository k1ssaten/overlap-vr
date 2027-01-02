package io.github.haor.overlap.core

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** A second measurement in the same world: when does the first one stay? */
internal fun secondMeasurement() {
    val eye = vec(.2, 1.6, .3)
    val rooms =
        mapOf(
            "opposite corners" to listOf(vec(-1.8, 2.2, -2.4), vec(1.9, 2.0, 2.3)),
            "both in front" to listOf(vec(-1.7, 2.1, -3.1), vec(1.6, 2.3, -3.0)),
            "three" to listOf(vec(-1.7, 2.1, -2.6), vec(1.6, 2.3, -2.4), vec(.4, 2.2, 2.5)),
        )
    fun at(p: List<DoubleArray>, by: Move = Move.NONE) =
        p.map { by * Move(rot(.0, .3, .0), it) }
    for ((name, p) in rooms) {
        val all = p.indices.toList()
        fun old(sd: Double = .018, seen: List<Int> = all, seasoned: Boolean = true) =
            Standing(at(p), "2.0-one-piece", seen, sd, seasoned)
        fun new(by: Move = Move.NONE, sd: Double = .040, seen: List<Int> = all) =
            Standing(at(p, by), "2.0-one-piece", seen, sd, true)
        fun shift(mm: Double, a: Double) =
            Move(Move.NONE.r, vec(.001 * mm * cos(a), .0, .001 * mm * sin(a)))

        check("$name: a clearly better answer stays", old().against(new(), eye).stays)
        check(
            "$name: a third station that was hidden this time does not matter",
            old().against(new(seen = listOf(0, 1)), eye).stays,
        )
        check("$name: about as exact", !old().against(new(sd = .026), eye).stays)
        check("$name: the better one always counts", !old(.040).against(new(sd = .018), eye).stays)
        check("$name: more stations", !old(seen = listOf(0)).against(new(), eye).stays)
        check("$name: the first lens", !old(seasoned = false).against(new(), eye).stays)
        check(
            "$name: another housing",
            !old().against(Standing(at(p), "2.0-step", all, .040, true), eye).stays,
        )
        // An answer that is wrong and looks exact must not survive a new measurement.
        for (mm in listOf(20.0, 30.0, 50.0, 200.0)) for (i in 0 until 48) {
            val v = old().against(new(shift(mm, 2 * PI * i / 48)), eye)
            check("$name: the room has moved by $mm mm", !v.stays) { "$i ${v.hand} ${v.view}" }
        }
        for (degrees in listOf(-1.0, -.4, .4, 1.0)) {
            val about = Move(rot(.0, degrees * PI / 180, .0), DoubleArray(3))
            val by = Move(Move.NONE.r, eye) * about * Move(Move.NONE.r, mul(eye, -1.0))
            check("$name: a turn about the user", !old().against(new(by), eye).stays) { "$degrees" }
        }
    }
    check(
        "another number of stations",
        !Standing(at(rooms.getValue("three")), null, listOf(0, 1), .01, true)
            .against(
                Standing(at(rooms.getValue("both in front")), null, listOf(0, 1), .04, true),
                eye,
            )
            .stays,
    )
}
