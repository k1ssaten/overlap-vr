package io.github.haor.overlap

/** No camera jobs, images or mutable trackers escape into the window. */
data class AnswerView(
    val measurement: Measurement,
    val approximate: Boolean,
    val byMap: Boolean,
    val rechecking: Boolean,
    val holdsExact: Boolean,
    val lost: Boolean,
) {
    val usableFit
        get() = measurement.fit?.takeUnless { lost }
}

fun FitState.view(): AnswerView {
    val k = tracker
    return AnswerView(
        measurement,
        k?.provisional == true,
        k?.byMap == true,
        k?.checking == true,
        k != null && !k.provisional && !k.keep.lost && k.keep.exact,
        k?.keep?.lost == true,
    )
}
