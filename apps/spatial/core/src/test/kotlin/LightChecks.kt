package io.github.haor.overlap.core

import java.lang.management.ManagementFactory
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Vertical faces. A room has a back wall, two side walls and furniture at several depths. */
private class Face(
    val x: Double,
    val z: Double,
    val width: Double,
    val low: Double,
    val high: Double,
    val along: Int,
    val paint: Int,
) {
    fun hit(
        ox: Double,
        oy: Double,
        oz: Double,
        dx: Double,
        dy: Double,
        dz: Double,
        far: Double,
    ): Double {
        val t = if (along == 0) (z - oz) / dz else (x - ox) / dx
        if (!(t > 1e-5 && t < far)) return far
        val u = if (along == 0) ox - x + t * dx else oz - z + t * dz
        if (u < 0 || u > width) return far
        val v = oy + t * dy
        return if (v in low..high) t else far
    }
}

private enum class Light(
    val lamp1: Double,
    val lamp2: Double,
    val sun: Double,
    val exposure: Double,
    val gamma: Double,
    val noise: Double,
    val blur: Int,
) {
    NIGHT(6.0, 3.0, .0, 1.0, .48, 1.5, 0),
    DAY(.0, .0, 24.0, .65, .55, 1.2, 0),
    DIM(.0, .45, .0, 2.0, .58, 6.0, 1),
    TURN(3.0, .0, 8.0, 1.4, .42, 2.0, 3),
}

/** Direct light from area sources, plus a diffuse fill. Interpolate irradiance, not albedo. */
private class LitRoom(
    private val seed: Int,
    private val light: Light,
    private val changed: Boolean = false,
) {
    private val random = Random(seed.toLong())

    private fun shift() = random.nextDouble() * .4 - .2

    private val faces =
        listOf(
            Face(-4.0, -2.5, 8.0, .0, 3.0, 0, 0),
            Face(-4.0, -2.5, 6.0, .0, 3.0, 1, 0),
            Face(4.0, -2.5, 6.0, .0, 3.0, 1, 0),
            Face(-2.0 + shift(), -2.1 + shift(), 1.2, .0, 2.35, 0, 1),
            Face(-.55 + shift(), -2.45, 1.12, .88, 1.86, 0, 2),
            Face(.85 + shift(), -2.46, 1.5, .7, 2.45, 0, 3),
            Face(-1.25 + shift(), -1.0 + shift(), 1.8, .0, 1.05, 0, 4),
            Face(.5 + shift(), -1.5 + shift(), .75, .0, 1.56, 0, 5),
            Face(-2.2 + shift(), -.8 + shift(), .65, .0, 1.95, 0, 6),
        )

    private fun lightAt(f: Face, u: Double, y: Double): Double {
        val x = f.x + if (f.along == 0) u else .0
        val z = f.z + if (f.along != 0) u else .0
        var sum = .025 * (light.lamp1 + light.lamp2 + light.sun)
        fun source(sx: Double, sy: Double, sz: Double, area: Double, power: Double) {
            if (power == .0) return
            for (a in -1..1) for (b in -1..1) {
                val dx = sx + a * area - x
                val dy = sy + b * area - y
                val dz = sz - z
                val dd = dx * dx + dy * dy + dz * dz
                val cosine = if (f.along == 0) dz else abs(dx)
                if (
                    cosine <= .0 ||
                        faces.any { it !== f && it.hit(x, y, z, dx, dy, dz, .999) < .999 }
                )
                    continue
                sum += power * cosine / (9 * dd * sqrt(dd))
            }
        }
        source(-1.8, 2.75, .1, .15, light.lamp1)
        source(2.3, 1.7, -.25, .12, light.lamp2)
        source(1.6, 1.7, -2.4, .6, light.sun * .4)
        source(3.9, 2.2, .5, .8, light.sun * .6)
        return sum
    }

    private val fields =
        faces.map { f ->
            val w = 2 + (f.width * 20).toInt()
            val h = 2 + ((f.high - f.low) * 20).toInt()
            DoubleArray(w * h) { i -> lightAt(f, (i % w) * .05, f.low + (i / w) * .05) }
        }

    private fun paint(x: Int, y: Int, id: Int): Double {
        var h = x * 374761393 + y * 668265263 + id * 2147483647 + seed * 1274126177
        h = (h xor (h ushr 13)) * 1274126177
        return ((h xor (h ushr 16)) and 255) / 255.0
    }

    private fun albedo(id: Int, u: Double, v: Double): Double {
        val fine = paint((u * 48).toInt(), (v * 48).toInt(), id)
        val patch = paint((u * 12).toInt(), (v * 12).toInt(), id + 33)
        return when (id) {
            0 -> .58 + .045 * patch + .02 * fine
            1,
            5,
            6 -> {
                val shelf = v * 3
                val book = (u * 18).toInt()
                val tint = paint(book, shelf.toInt(), id)
                val row = shelf % 1
                when {
                    row < .075 -> .43
                    row > .7 + .29 * paint(book, shelf.toInt(), id + 1) -> .04
                    u * 18 % 1 < .08 -> .05
                    else -> .09 + .55 * tint + .15 * fine
                }
            }
            3 -> if (u % .75 < .05 || v % .85 < .05) .075 else if (light.sun > .0) 15.0 else .025
            else ->
                .035 + .36 * paint((u * 4).toInt(), (v * 4).toInt(), id) + .25 * patch + .17 * fine
        }
    }

    private fun sample(o: DoubleArray, dx: Double, dy: Double, dz: Double): Double {
        var far = 99.0
        var index = -1
        for (i in faces.indices) {
            val t = faces[i].hit(o[0], o[1], o[2], dx, dy, dz, far)
            if (t < far) {
                far = t
                index = i
            }
        }
        if (index < 0) return if (dy > 0) .55 else .12
        val f = faces[index]
        val u = if (f.along == 0) o[0] + far * dx - f.x else o[2] + far * dz - f.z
        val v = o[1] + far * dy - f.low
        val w = 2 + (f.width * 20).toInt()
        val i = (v * 20).toInt() * w + (u * 20).toInt()
        val fx = (u * 20) % 1
        val fy = (v * 20) % 1
        val g = fields[index]
        val irradiance =
            (1 - fy) * ((1 - fx) * g[i] + fx * g[i + 1]) +
                fy * ((1 - fx) * g[i + w] + fx * g[i + w + 1])
        // A line of books slides, another shelf gets different books and the screen changes.
        if (changed) {
            if (f.paint == 1 && v in 1.67..2.0) return irradiance * albedo(1, u + .035, v)
            if (f.paint == 1 && v > 2.0) return irradiance * albedo(5, u, v)
            if (f.paint == 2 && v < .65) return irradiance * albedo(8, u, v)
        }
        return irradiance * albedo(f.paint, u, v)
    }

    fun view(rig: Rig, pose: Pose, world: Move, noiseSeed: Long): View {
        val random = Random(noiseSeed)
        val back = world.back()
        return View(
            pose,
            List(2) { eye ->
                val p = Plane(PW / 2, PH / 2)
                val raw = DoubleArray(p.v.size)
                val mid = rig.camera(pose, eye, null, 0)
                val win = tv(mid.r, sub(world.at(vec(1.6, 1.7, -2.4)), mid.o))
                for (y in 0 until p.h) {
                    val v = (2 * y + .5) * STRETCH
                    val c = rig.camera(pose, eye, null, 0, rig.late(PW * .5, v))
                    val o = back.at(c.o)
                    val r = mm(back.r, c.r)
                    val b = (v - rig.n[3]) / rig.n[1]
                    for (x in 0 until p.w) {
                        val a = (2 * x + .5 - rig.n[2]) / rig.n[0]
                        val luminance =
                            sample(
                                o,
                                r[0] * a + r[1] * b + r[2],
                                r[3] * a + r[4] * b + r[5],
                                r[6] * a + r[7] * b + r[8],
                            )
                        val wx = a - win[0] / win[2]
                        val wy = b - win[1] / win[2]
                        val glare = .002 * light.sun / (1 + 18 * (wx * wx + wy * wy))
                        raw[y * p.w + x] = luminance * (1 - .28 * (a * a + b * b)) + glare
                    }
                }
                for (i in raw.indices) {
                    val radius = minOf(light.blur, i % p.w, p.w - 1 - i % p.w)
                    var l = .0
                    for (j in i - radius..i + radius) l += raw[j]
                    l *= light.exposure / (2 * radius + 1)
                    val signal = 255 * l.pow(light.gamma)
                    val noise = light.noise * random.nextGaussian() * sqrt(.5 + signal / 180)
                    p.v[i] = (signal + noise).roundToInt().coerceIn(0, 255).toFloat()
                }
                p
            },
        )
    }
}

private val rig =
    Rig(
        DoubleArray(33).apply {
            for (i in listOf(0, 9)) {
                this[i] = 1040.0
                this[i + 1] = 1040.0
                this[i + 2] = PW * .5
                this[i + 3] = PH * STRETCH * .5
            }
            this[27] = .065
            this[32] = .014
        },
        1.0,
        image = ImageSize.PICO,
    )

private val station = vec(.0, 2.1, -2.33)
private val body = facing(station, vec(.0, 1.5, .5))
private val jump = Move(rot(.0, 2.35, .0), vec(.7, -.2, -1.4))

private fun head(x: Double, turn: Double, roll: Double, world: Move): Pose {
    val at = vec(x, 1.55 + .06 * sin(4 * x), .60 + .05 * cos(3 * x))
    val r = mm(facing(at, station).r, rot(.0, .0, roll))
    return Pose(1.0, mm(world.r, r), world.at(at), vec(.0, turn, .0), DoubleArray(3))
}

private fun measure(label: String, run: () -> Any?) {
    val bean = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    val id = Thread.currentThread().id
    val times = DoubleArray(21)
    val bytes = DoubleArray(times.size)
    var result: Any? = null
    for (i in -10 until times.size) {
        val before = bean.getThreadAllocatedBytes(id)
        val start = System.nanoTime()
        result = run()
        val stop = System.nanoTime()
        if (i >= 0) {
            times[i] = (stop - start) * 1e-6
            bytes[i] = (bean.getThreadAllocatedBytes(id) - before).toDouble()
        }
    }
    check(result != null)
    println("$label %.2f ms %.0f bytes".format(median(times), median(bytes)))
}

private class Trial(private val seed: Int) {
    private val finder = Backdrops(rig)
    private val shape = Shape("2.box", DoubleArray(24))
    private val known = Known(rig, shape, listOf(body), DoubleArray(1), .0)
    private val moved = jump * body
    private val hint = add(moved.p, vec(.015, -.01, .01))
    private val seen = Judge.Seen(.2, Move(mm(moved.r, rot(.0, .07, .0)), hint), shape)
    private val night = LitRoom(seed, Light.NIGHT)
    private val old =
        (-4..0).map { k ->
            val p = head(-1.0 + .165 * k, .0, .02 * k, Move.NONE)
            checkNotNull(
                finder.remember(finder.read(night.view(rig, p, Move.NONE, seed * 100L + k)))
            )
        }
    private val memory = old.map(finder::solid)

    private fun recognize(scene: Scene) =
        Recall(known, backdrops = listOf(old)).recognize(seen, scene)

    /** Each attempt starts with empty history. The station hint is about 2 cm off. */
    fun test(type: Light, sides: IntRange, report: Boolean) {
        val room = LitRoom(seed, type)
        for (side in sides) {
            val p = head(-1.0 + side, if (type == Light.TURN) .45 else .0, .13, jump)
            val scene = finder.read(room.view(rig, p, jump, seed * 100L + side + 1))
            val result = recognize(scene)
            val hand = add(p.p, mv(p.r, vec(.45, -.42, -.55)))
            val error = result?.let { norm(sub(it.best.by.at(jump.back().at(hand)), hand)) * 1000 }
            if (report) {
                val fit = finder.find(memory, listOf(scene), station, hint)
                println(
                    "case $seed $type $side ${scene.eyes[0].ray.size} ${fit?.support ?: 0} ${error?.let { "%.2f".format(it) } ?: "-"}"
                )
            } else {
                check(result?.exact == true && error != null && error < 50) {
                    "$type at $side m: $error mm"
                }
            }
        }
        // Same room dimensions, window and shelving, different shelf contents and furniture.
        val other = LitRoom(seed + 517, type)
        val p = head(.0, .0, -.085, jump)
        val stranger = finder.read(other.view(rig, p, jump, seed * 100L + 22))
        val found = recognize(stranger)
        if (report) println("other $seed $type ${found!=null}")
        check(found == null)
    }

    fun benchmark(stripsOnly: Boolean) {
        val pose = head(.0, .0, .13, jump)
        val view = night.view(rig, pose, jump, seed * 100L + 2)
        val scene = finder.read(view)
        val rgb =
            List(2) { eye ->
                val pixels = view.eyes[eye].v
                ByteArray(3 * PW * PH) { i ->
                    pixels[i / (3 * PW * 2) * (PW / 2) + i / 6 % (PW / 2)].toInt().toByte()
                }
            }
        val cut = Cutter { eye, x, y, w, h ->
            val i = 3 * y * PW
            Patch(x, y, w, h, rgb[eye].copyOfRange(i, i + 3 * w * h))
        }
        measure("view, strips") { finder.view(pose, cut) }
        measure("read, strips") { finder.read(pose, cut) }
        measure("read, gray") { finder.read(view) }
        measure("remember") { finder.remember(scene) }
        measure("find") { finder.find(memory, listOf(scene), station, hint) }
        if (stripsOnly) return
        measure("view, RGB") { finder.view(pose, rgb[0], rgb[1]) }
        measure("read, RGB") { finder.read(pose, rgb[0], rgb[1]) }
    }
}

private fun seeds(args: List<String>) =
    args.map { it.toInt() }.ifEmpty { listOf(1, 2, 7, 11, 19, 31, 43, 73) }

/** Use "changed" for two-view revisits with moving objects and "bench" for timings. */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "changed") {
        for (seed in seeds(args.drop(1))) changedRoom(seed)
        return
    }
    if (args.firstOrNull() == "bench") {
        Trial(1).benchmark("strips" in args)
        return
    }
    for (seed in seeds(args.toList())) {
        val trial = Trial(seed)
        for (type in Light.entries) trial.test(type, 0..3, true)
    }
}

internal fun lightChecks() {
    rivalTurns()
    directGray()
    val trial = Trial(1)
    trial.test(Light.NIGHT, 2..2, false)
    trial.test(Light.TURN, 3..3, false)
}

/** Different RGB bytes in both eyes, including across every strip boundary. */
private fun directGray() {
    val random = Random(42)
    val rgb = List(2) { ByteArray(PW * PH * 3).also(random::nextBytes) }
    val pose = head(.0, .45, .1, Move.NONE)
    val finder = Backdrops(rig)
    val cut = Cutter { eye, x, y, w, h ->
        val i = 3 * y * PW
        Patch(x, y, w, h, rgb[eye].copyOfRange(i, i + 3 * w * h))
    }
    val strips = finder.view(pose, cut)
    val direct = finder.view(pose, rgb[0], rgb[1])
    val scene = finder.read(pose, rgb[0], rgb[1])
    for (bytes in rgb) bytes.fill(0)
    val expected = finder.read(strips)
    for (eye in 0..1) {
        check(strips.eyes[eye].v.contentEquals(direct.eyes[eye].v))
        val a = scene.eyes[eye]
        val b = expected.eyes[eye]
        check(a.marks.isNotEmpty() && a.marks.contentEquals(b.marks))
        check(a.ray.indices.all { a.ray[it].contentEquals(b.ray[it]) })
    }
}

// Repeated furniture can support two well separated turns about the same station.
private fun rivalTurns() {
    val finder = Backdrops(Rig(DoubleArray(33).apply { this[27] = .065 }, 1.0, image = ImageSize.PICO))
    val random = Random(31)
    val at = vec(.0, 1.5, .0)
    val station = vec(.0, 2.0, -2.0)
    val pose = Pose(.0, rot(.0, .0, .0), at, DoubleArray(3), DoubleArray(3))
    val n = 120
    val marks = ByteArray(n * MARK)
    val old =
        List(n) { i ->
            Backdrops.pack(
                FloatArray(MARK) { if (random.nextBoolean()) random.nextFloat() else .0f },
                marks,
                i * MARK,
            )
            vec(
                random.nextDouble() * 2 - 1,
                .5 + 2 * random.nextDouble(),
                -1.2 - 2 * random.nextDouble(),
            )
        }
    val memory = Solid(at, old, DoubleArray(n) { 1.0 }, marks)
    fun fit(correct: Int): Backing? {
        val rays =
            Array(n) { i ->
                val r = rot(.0, if (i < correct) .4 else -.4, .0)
                unit(sub(add(station, mv(r, sub(old[i], station))), at))
            }
        val eye = Scene.Points(Array(n) { at }, rays, List(n) { vec(.0, .0, 1.0) }, marks)
        return finder.find(listOf(memory), listOf(Scene(pose, listOf(eye))), station, station)
    }
    check(fit(n / 2) == null) { "Equally likely turns must not settle the room" }
    val strong = checkNotNull(fit(90))
    check(abs(strong.yaw - .4) < .001 && strong.support >= 90)
}

/**
 * Two nearby survey views, with imperfect camera timing and stereo calibration. The screen content
 * and a foreground shelf can change between visits.
 */
private fun changedRoom(seed: Int) {
    val random = Random(seed.toLong())
    val camera =
        Rig(
            rig.n.copyOf().apply {
                this[11] += .35 * random.nextGaussian()
                this[30] += .003 * random.nextGaussian()
            },
            1.0,
            image = rig.image,
        )
    val finder = Backdrops(rig)
    val old = LitRoom(seed, Light.NIGHT)
    val new = LitRoom(seed, Light.TURN, true)
    fun look(room: LitRoom, world: Move, x: Double, z: Double, roll: Double, k: Int): Scene {
        val at = vec(x, 1.55 + .06 * sin(4 * x), z)
        val r = mm(facing(at, station).r, rot(.0, .0, roll))
        val p = Pose(1.0, mm(world.r, r), world.at(at), vec(.0, .3, .0), DoubleArray(3))
        val actual = room.view(camera, p, world, seed * 100L + k)
        val measured =
            Pose(
                p.t,
                mm(rot(.0, .001 * random.nextGaussian(), .0), p.r),
                add(p.p, DoubleArray(3) { .002 * random.nextGaussian() }),
                p.w,
                p.v,
            )
        return finder.read(View(measured, actual.eyes))
    }
    val memory =
        List(2) { k ->
            finder.solid(
                checkNotNull(finder.remember(look(old, Move.NONE, -.45 + .2 * k, -.38, .04 * k, k)))
            )
        }
    val target = jump.at(station)
    // Walk sideways first. For the final view, step closer and turn towards the station.
    for (k in 0..4) {
        val z = if (k == 4) -1.2 else -.38
        val scene = look(new, jump, -.25 + .2 * k, z, .12, 10 + k)
        val hint = add(target, DoubleArray(3) { .015 * random.nextGaussian() })
        val matches = finder.matches(memory, listOf(scene), station)
        // Score at the known transform before fitting, independently of the returned pose.
        val e =
            matches
                .map { m ->
                    val y = unit(sub(add(mv(jump.r, m.x), target), m.o))
                    norm(sub(y, m.w))
                }
                .filter { it < .02 }
                .sorted()
        val fit = finder.align(matches, hint)
        val mm =
            fit?.let { b ->
                val r = rot(.0, b.yaw, .0)
                val by = Move(r, sub(b.place, mv(r, station)))
                val hand = add(scene.pose.p, mv(scene.pose.r, vec(.45, -.42, -.55)))
                norm(sub(by.at(jump.back().at(hand)), hand)) * 1000
            }
        val p50 = median(e.toDoubleArray()) * 1000
        val p90 = e.getOrNull(e.size * 9 / 10)?.times(1000)
        val support = fit?.support ?: 0
        println("changed $seed $k ${matches.size} ${e.size} $p50 $p90 $support $mm")
    }
}
