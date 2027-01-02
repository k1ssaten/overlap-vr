package io.github.haor.overlap

import com.pico.spatial.ml.securemr.GlobalTensor
import com.pico.spatial.ml.securemr.Tensor
import io.github.haor.overlap.core.Net
import java.nio.FloatBuffer
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** The first point is the tracking origin. All coordinates are in pixels of the finder image. */
class Detection(val score: Float, val points: FloatArray) {
    val size
        get() = max(range(0), range(1))

    private fun range(k: Int): Float {
        var a = Float.MAX_VALUE
        var b = -Float.MAX_VALUE
        for (i in 0 until POINTS) {
            val v = points[2 * i + k]
            a = min(a, v)
            b = max(b, v)
        }
        return b - a
    }
}

const val POINTS = 11
private const val STEP = 4f
private const val MIN_SCORE = .4f

/**
 * The same decoding as in the training code: peaks of the score map, and the points as a weighted
 * mean around each peak.
 */
private fun decode(o: FloatArray, points: FloatBuffer, n: Int): List<Detection> {
    val out = ArrayList<Detection>()
    for (y in 0 until n) for (x in 0 until n) {
        val s = o[y * n + x]
        if (!(s >= MIN_SCORE)) continue
        var top = true
        for (v in max(0, y - 4)..min(n - 1, y + 4)) for (u in max(0, x - 4)..min(n - 1, x + 4)) if (
            o[v * n + u] > s
        )
            top = false
        if (!top) continue
        val p = FloatArray(2 * POINTS)
        var sum = 0f
        for (v in max(0, y - 2)..min(n - 1, y + 2)) for (u in max(0, x - 2)..min(n - 1, x + 2)) {
            val w = o[v * n + u]
            if (w <= .5f * s) continue
            // Each cell has coordinate pairs followed by one unused spread per point.
            val at = (v * n + u) * 3 * POINTS
            sum += w
            for (i in 0 until POINTS) {
                p[2 * i] += w * (points[at + 2 * i] + (u + .5f) * STEP)
                p[2 * i + 1] += w * (points[at + 2 * i + 1] + (v + .5f) * STEP)
            }
        }
        for (i in p.indices) p[i] /= sum
        out += Detection(s, p)
    }
    val keep = ArrayList<Detection>()
    for (d in out.sortedByDescending { it.score }) if (
        keep.all { hypot(d.points[0] - it.points[0], d.points[1] - it.points[1]) > .4f * it.size }
    )
        keep += d
    return keep
}

// A neighbor must exceed half a retained peak (at least .2). sigmoid(-2) is below .12.
private fun hasPeak(scores: FloatArray): Boolean {
    var found = false
    for (i in scores.indices) {
        val v = scores[i]
        val s = if (v < -2f) 0f else 1f / (1f + exp(-v))
        scores[i] = s
        if (s >= MIN_SCORE) found = true
    }
    return found
}

/** Finder model behind a picture tensor of any size. */
class Finder(
    private val ml: Ml,
    backend: Backend,
    source: GlobalTensor,
    sourceH: Int,
    sourceW: Int,
    model: String = "f4_896",
    val size: Int = SIDE,
) {
    private val cells = (size / 4) * (size / 4)
    private val score = ml.floats(cells, 1)
    private val points = ml.floats(cells, 3 * POINTS)
    private val graph =
        ml.Graph {
            with(ml) {
                val small =
                    if (sourceH == size && sourceW == size) source
                    else {
                        val sx = size.toFloat() / sourceW
                        val sy = size.toFloat() / sourceH
                        val a =
                            newLocalTensor(
                                Tensor.MultiDimensionalInitInfo(
                                    Tensor.DataType.FLOAT32,
                                    intArrayOf(2, 3),
                                )
                            )
                        ml.writeFloats(
                            a,
                            floatArrayOf(sx, 0f, .5f * sx - .5f, 0f, sy, .5f * sy - .5f),
                        )
                        localImage(size, size).also { applyAffine(a, source, it) }
                    }
                val f = localImage(size, size, Tensor.DataType.Image.RGB_FLOAT)
                ml.checkActive()
                copy(small, f)
                model(
                    model,
                    backend,
                    listOf("image" to f),
                    listOf("score" to score, "points" to points),
                )
            }
        }

    fun submit() = graph.submit()

    private val scores = FloatArray(cells)

    fun await(limitMs: Long = 3000) {
        graph.await(limitMs)
        ml.output(score, cells) { it.get(scores) }
    }

    fun result(): List<Detection> {
        if (!hasPeak(scores)) return emptyList()
        // Read only the points near a peak. The full map is over six MiB per picture.
        return ml.output(points, cells * 3 * POINTS) { decode(scores, it, size / 4) }
    }
}

/** Side of the picture that the finder looks at. */
const val SIDE = 896

/** The second network: it reads how the outline of a station lies in both pictures. */
class Aligner(private val ml: Ml, backend: Backend, model: String = "c3") : Net {
    private val inputs = List(2) { ml.floats(9216, 6) }
    private val outputs = List(2) { ml.floats(2304, 2) }
    private val graph =
        ml.Graph {
            with(ml) {
                model(
                    model,
                    backend,
                    listOf("first" to inputs[0], "second" to inputs[1]),
                    listOf("first_map" to outputs[0], "second_map" to outputs[1]),
                )
            }
        }

    override fun run(left: FloatArray, right: FloatArray): Array<FloatArray> {
        ml.writeFloats(inputs[0], left)
        ml.writeFloats(inputs[1], right)
        graph.run()
        return arrayOf(ml.readFloats(outputs[0], 4608), ml.readFloats(outputs[1], 4608))
    }

    companion object {
        const val INPUT = 55296
    }
}
