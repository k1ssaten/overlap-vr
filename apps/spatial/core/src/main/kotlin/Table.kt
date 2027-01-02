package io.github.haor.overlap.core

/**
 * Numbers by name: "name = 1 2 3" on each line. Enough for the calibration, the layout and the
 * shapes.
 */
class Table(text: String) {
    private val rows =
        text
            .lines()
            .filter { '=' in it && !it.startsWith("#") }
            .map { it.substringBefore('=').trim() to it.substringAfter('=').trim() }

    fun numbers(name: String) =
        rows
            .first { it.first == name }
            .second
            .split(' ')
            .filter { it.isNotEmpty() }
            .map { it.toDouble() }
            .toDoubleArray()

    fun names(start: String) = rows.map { it.first }.filter { it.startsWith(start) }

    fun rig(image: ImageSize = ImageSize.PICO) =
        Rig(numbers("rig"), numbers("size_bias")[0], image = image)

    fun layout() =
        Layout(
            names("station.").map {
                val v = numbers(it)
                Listed(
                    it.removePrefix("station."),
                    quatMatrix(doubleArrayOf(v[4], v[5], v[6], v[3])),
                    v.copyOf(3),
                )
            }
        )

    /**
     * The outer shapes of one generation of base stations, 1 or 2; one system has only one
     * generation. 0: not known, so all shapes. A row begins with the place of the lamp: nothing
     * here uses it, because a station without power must be found too.
     */
    fun shapes(generation: Int = 0) =
        names(if (generation == 0) "shape." else "shape.$generation.").map {
            Shape(it.removePrefix("shape."), numbers(it).let { v -> v.copyOfRange(3, v.size) })
        }
}
