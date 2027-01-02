package io.github.haor.overlap

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Shader
import kotlin.math.hypot

/**
 * Hundreds of small points of light in two drawings: first the blue light around them, then the
 * points. One drawing for each point costs the main thread many times more. Nothing here is made
 * anew for a picture.
 */
internal class Points(most: Int) {
    private val halos = Squares(most, 0f, HALO)
    private val disks = Squares(most, HALO.toFloat(), DISK)
    private val paint =
        Paint(Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(picture, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }

    /** The same light as [light]. */
    fun add(x: Float, y: Float, r: Float, alpha: Float, lit: Float) {
        if (r <= 0f || alpha < .01f) return
        if (lit > .03f) halos.add(x, y, r * 4.4f, .62f * lit)
        disks.add(x, y, r * DISK / (DISK - 2 * EDGE), alpha)
    }

    fun draw(canvas: Canvas) {
        halos.draw(canvas, paint)
        disks.draw(canvas, paint)
    }

    /** Squares with one part of the picture on them, each with an alpha of its own. */
    private class Squares(private val most: Int, left: Float, wide: Int) {
        private val places = FloatArray(8 * most)
        private val colors = IntArray(4 * most)
        private val parts =
            FloatArray(8 * most) {
                val far = if (it % 2 == 0) it % 8 == 2 || it % 8 == 4 else it % 8 > 4
                (if (it % 2 == 0) left else 0f) + if (far) wide - .5f else .5f
            }
        private val order = ShortArray(6 * most) { (it / 6 * 4 + CORNERS[it % 6]).toShort() }
        private var count = 0

        fun add(x: Float, y: Float, half: Float, alpha: Float) {
            if (count == most) return
            val n = 8 * count
            places[n] = x - half
            places[n + 1] = y - half
            places[n + 2] = x + half
            places[n + 3] = y - half
            places[n + 4] = x + half
            places[n + 5] = y + half
            places[n + 6] = x - half
            places[n + 7] = y + half
            val color = ((alpha.coerceAtMost(1f) * 255).toInt() shl 24) or 0xffffff
            colors.fill(color, 4 * count, 4 * count + 4)
            count++
        }

        fun draw(canvas: Canvas, paint: Paint) {
            if (count > 0)
                canvas.drawVertices(
                    Canvas.VertexMode.TRIANGLES,
                    8 * count,
                    places,
                    0,
                    parts,
                    0,
                    colors,
                    0,
                    order,
                    0,
                    6 * count,
                    paint,
                )
            count = 0
        }
    }

    private companion object {
        const val HALO = 64
        const val DISK = 32
        /** Clear pixels around the disk, so that its edge is soft. */
        const val EDGE = 2
        val CORNERS = intArrayOf(0, 1, 2, 0, 2, 3)

        /** On the left the light around a point, on the right the point. */
        val picture: Bitmap by lazy {
            val pixels =
                IntArray((HALO + DISK) * HALO) {
                    val x = it % (HALO + DISK) + .5f
                    val y = it / (HALO + DISK) + .5f
                    if (x < HALO) {
                        val d = hypot(x - HALO / 2, y - HALO / 2) / (HALO / 2)
                        val a = if (d < .35f) 1 - d / .35f * .62f else .38f * (1 - (d - .35f) / .65f)
                        ((a.coerceIn(0f, 1f) * 255).toInt() shl 24) or 0x5472ff
                    } else {
                        val d = hypot(x - HALO - DISK / 2, y - DISK / 2)
                        val a = (DISK / 2 - EDGE + .5f - d).coerceIn(0f, 1f)
                        ((a * 255).toInt() shl 24) or 0xffffff
                    }
                }
            Bitmap.createBitmap(pixels, HALO + DISK, HALO, Bitmap.Config.ARGB_8888)
        }
    }
}
