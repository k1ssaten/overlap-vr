package io.github.haor.overlap.core

import java.io.File

/** The cases that the PC app checks too. */
internal fun circuits() {
    val cases =
        File("../../desktop/core/geo/testdata/circuits.txt").readLines().filterNot {
            it.startsWith("#")
        }
    check("all circuits are there", cases.size >= 50) { "${cases.size}" }
    for (case in cases) {
        val (name, places, kind, order) = case.split(" | ")
        val way =
            Circuit(
                places.split("; ").map { p -> p.split(" ").map(String::toDouble).toDoubleArray() }
            )
        check(name, way.order.joinToString(" ") == order && way.closed == (kind == "ring")) {
            "${way.order} ${way.closed}"
        }
    }
}
