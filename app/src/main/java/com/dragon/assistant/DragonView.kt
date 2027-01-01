package com.dragon.assistant

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.view.Choreographer
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

class DragonView(context: Context) : View(context), Choreographer.FrameCallback {

    private enum class State { IDLE, ORBITING }

    private val d = resources.displayMetrics.density
    private val n = 42
    private val px = FloatArray(n)
    private val py = FloatArray(n)
    private val tx = FloatArray(n)
    private val ty = FloatArray(n)
    private val half = FloatArray(n) { i ->
        val t = i / (n - 1f)
        d * if (t < 0.25f) 7.5f + t * 14f else 11f - (t - 0.25f) * 12f
    }

    private var state = State.IDLE
    private var running = false
    private var lastNanos = 0L
    private var time = 0f
    private var blend = 0f
    private var travel = 0f
    private var flightStart = 0f
    private var jaw = 0f
    private var side = -1f
    private var emit = 0f

    private var targetRestX = -1f
    private var targetRestY = -1f
    private var restX = -1f
    private var restY = -1f

    private val point = FloatArray(2)

    // Verlet whiskers: two chains of 8 nodes
    private val wx = FloatArray(16)
    private val wy = FloatArray(16)
    private val wox = FloatArray(16)
    private val woy = FloatArray(16)
    private var whiskersReady = false

    private class Particle {
        var x = 0f; var y = 0f; var vx = 0f; var vy = 0f
        var age = 0f; var life = 0f; var size = 0f; var type = 0
    }

    private val particles = Array(260) { Particle() }
    private var nextParticle = 0

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    }

    private val body = Path()
    private val temp = Path()

    private fun c(hex: String) = Color.parseColor(hex)

    private fun vertical(vararg colors: Int) =
        LinearGradient(0f, -1f, 0f, 1f, colors, null, Shader.TileMode.CLAMP)

    private fun radial(vararg colors: Int) =
        RadialGradient(0f, 0f, 1f, colors, null, Shader.TileMode.CLAMP)

    private val scaleShader = LinearGradient(
        -1f, 0f, 1f, 0f,
        intArrayOf(c("#B3F4FDFF"), c("#995CBEFF"), c("#800E3A72")), null, Shader.TileMode.CLAMP
    )
    private val goldShader = vertical(c("#CCFFFFFF"), c("#A6BDEBFF"), c("#8C4A90CC"))
    private val skinShader = LinearGradient(
        0f, -11f, 0f, 9f,
        intArrayOf(c("#E6E8FAFF"), c("#CC4FA8EC"), c("#B30C2F60")), null, Shader.TileMode.CLAMP
    )
    private val flameShader = LinearGradient(
        0f, 0f, 1f, 0f,
        intArrayOf(c("#E6FFFFFF"), c("#B33FC4FF"), c("#000A3C8C")), null, Shader.TileMode.CLAMP
    )
    private val coreFire = radial(c("#FFFFFFFF"), c("#CCD6F8FF"), c("#007FDBFF"))
    private val goldFire = radial(c("#FFA8EEFF"), c("#BB2FA8FF"), c("#000A5CE0"))
    private val redFire = radial(c("#CC1E7BE0"), c("#880B3A8C"), c("#00051A40"))
    private val smoke = radial(c("#88DDF4FF"), c("#55A8D8F0"), c("#00A8D8F0"))
    private val eyeGlow = radial(c("#FFB8F4FF"), c("#661EC8FF"), c("#000070FF"))
    private val iris = SweepGradient(
        0f, 0f,
        intArrayOf(c("#00C8FF"), c("#E0FCFF"), c("#0066E8"), c("#40E0FF"), c("#00C8FF")), null
    )

    // Unit shapes, reused through canvas transforms
    private val scalePath = Path().apply {
        moveTo(1f, 0f); quadTo(0f, -1.1f, -1f, 0f); quadTo(0f, 1.1f, 1f, 0f); close()
    }
    private val flamePath = Path().apply {
        moveTo(0f, -0.35f); cubicTo(0.3f, -0.7f, 0.55f, 0.1f, 1f, -0.3f)
        quadTo(0.75f, 0.1f, 0.85f, 0.25f); cubicTo(0.55f, 0.15f, 0.35f, 0.6f, 0f, 0.35f); close()
    }
    private val clawPath = Path().apply {
        moveTo(0f, -1f); quadTo(5f, -1.5f, 7f, 2.5f); quadTo(3.5f, 0.5f, 0f, 1f); close()
    }
    private val skull = Path().apply {
        moveTo(-4f, -7f); quadTo(3f, -12f, 9f, -8f); lineTo(12f, -5f); lineTo(20f, -5.5f)
        quadTo(26f, -6f, 26f, -1f); lineTo(23f, 2f); lineTo(8f, 2.5f); lineTo(3f, 5f)
        lineTo(-5f, 8f); quadTo(-9f, 0f, -4f, -7f); close()
    }
    private val lowerJaw = Path().apply {
        moveTo(2f, 3f); lineTo(21f, 3.5f); quadTo(22f, 6f, 17f, 7f)
        quadTo(7f, 10f, -2f, 8f); close()
    }
    private val horn = Path().apply {
        moveTo(3f, -8f); cubicTo(-4f, -16f, -11f, -12f, -21f, -18f)
        cubicTo(-15f, -13f, -13f, -13f, -10f, -12f); lineTo(-13f, -19f)
        quadTo(-7f, -16f, -6f, -12f); quadTo(-2f, -10f, -2f, -7f); close()
    }
    private val teeth = Path().apply {
        for (x in floatArrayOf(10f, 14f, 17.5f)) {
            moveTo(x, 2f); lineTo(x + 1f, 5f); lineTo(x + 2.2f, 2f); close()
        }
        moveTo(21f, 1.5f); quadTo(23f, 5f, 21.5f, 8f); quadTo(24f, 5f, 24f, 1f); close()
    }
    private val lowerTeeth = Path().apply {
        for (x in floatArrayOf(9f, 13f)) {
            moveTo(x, 3.5f); lineTo(x + 1f, 1f); lineTo(x + 2f, 3.5f); close()
        }
        moveTo(18f, 4f); quadTo(21f, 1f, 19.5f, -1.5f); quadTo(18f, 1f, 16.5f, 4f); close()
    }
    private val matrix = Matrix()

    fun setRestPosition(x: Float, y: Float) {
        targetRestX = x
        targetRestY = y
        if (restX < 0f) {
            restX = x
            restY = y
        }
    }

    fun triggerFlight() {
        if (state == State.IDLE) {
            state = State.ORBITING
            if (blend == 0f) travel = 0f
            flightStart = travel
        } else {
            state = State.IDLE
        }
        start()
    }

    fun stopAnimation() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    private fun start() {
        if (running) return
        running = true
        lastNanos = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        start()
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val dt = if (lastNanos == 0L) 1f / 60f
        else ((frameTimeNanos - lastNanos) / 1e9f).coerceIn(0f, 0.033f)
        lastNanos = frameTimeNanos
        if (width > 0 && height > 0) update(dt)
        invalidate()
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun orbitPoint(s: Float) {
        val m = 12f * d
        val r = 34f * d
        val w = width - 2 * m - 2 * r
        val h = height - 2 * m - 2 * r
        val arc = (PI / 2).toFloat() * r
        val total = 2 * (w + h) + 4 * arc
        var q = ((s % total) + total) % total
        val lengths = floatArrayOfSides
        lengths[0] = w; lengths[1] = arc; lengths[2] = h; lengths[3] = arc
        lengths[4] = w; lengths[5] = arc; lengths[6] = h; lengths[7] = arc
        var k = 0
        while (k < 7 && q > lengths[k]) { q -= lengths[k]; k++ }
        val l = m + r
        val rr = width - m - r
        val b = height - m - r
        val a = q / r + (k / 2 - 1) * (PI / 2).toFloat()
        when (k) {
            0 -> set(l + q, m)
            2 -> set(width - m, l + q)
            4 -> set(rr - q, height - m)
            6 -> set(m, b - q)
            else -> {
                val cx = if (k == 1 || k == 3) rr else l
                val cy = if (k == 1 || k == 7) l else b
                set(cx + cos(a) * r, cy + sin(a) * r)
            }
        }
    }

    private val floatArrayOfSides = FloatArray(8)

    private fun set(x: Float, y: Float) {
        point[0] = x; point[1] = y
    }

    private fun update(dt: Float) {
        time += dt
        if (targetRestX < 0f) {
            targetRestX = width - 45f * d
            targetRestY = height - 60f * d
        }
        if (restX < 0f) {
            restX = targetRestX
            restY = targetRestY
        } else {
            restX += (targetRestX - restX) * min(1f, dt * 14f)
            restY += (targetRestY - restY) * min(1f, dt * 14f)
        }

        val m = 12f * d
        val r = 34f * d
        val arc = (PI / 2).toFloat() * r
        val w = width - 2 * m - 2 * r
        val h = height - 2 * m - 2 * r
        val perimeter = 2 * (w + h) + 4 * arc

        // يبدأ الدوران من نفس الزاوية اللي واقف فيها التنين حالياً
        val startAt = when {
            restX < width / 2f && restY < height / 2f -> 0f // أعلى يسار
            restX >= width / 2f && restY < height / 2f -> w + arc // أعلى يمين
            restX >= width / 2f && restY >= height / 2f -> w + h + 2 * arc // أسفل يمين
            else -> 2 * w + h + 3 * arc // أسفل يسار
        }

        val goal = if (state == State.ORBITING) 1f else 0f
        blend = (blend + (if (goal > blend) dt else -dt) / 0.9f).coerceIn(0f, 1f)
        val ease = blend * blend * (3 - 2 * blend)
        if (blend > 0f) travel += dt * 720f * d * ease
        if (state == State.ORBITING && travel - flightStart >= perimeter * 2) state = State.IDLE

        val breath = 1f + 0.035f * sin(time * 2f)
        var angle = -(PI / 2).toFloat()
        val seg = d * (5.1f + 1.4f * ease)
        for (i in 0 until n) {
            val t = i / (n - 1f)
            val radius = d * (31f - 19f * t) * breath
            var cx = restX + cos(angle) * radius
            var cy = restY + sin(angle) * radius
            angle += d * 5.1f / radius
            if (i < 4) cy += sin(time * 1.7f) * 2f * d * (1 - i / 4f)
            // طيران عكس عقارب الساعة
            if (ease > 0f) {
                val s = startAt - travel + i * seg
                orbitPoint(s)
                val ox = point[0]
                val oy = point[1]
                orbitPoint(s - 2f * d)
                val dx = point[0] - ox
                val dy = point[1] - oy
                val len = hypot(dx, dy).coerceAtLeast(0.001f)
                val wave = sin(time * 11f - i * 0.45f) * 2.2f * d * min(1f, i / 8f)
                cx += (ox - dy / len * wave - cx) * ease
                cy += (oy + dx / len * wave - cy) * ease
            }
            if (i > 0) {
                val dx = cx - px[i - 1]
                val dy = cy - py[i - 1]
                val len = hypot(dx, dy)
                if (len > seg * 1.3f) {
                    cx = px[i - 1] + dx / len * seg * 1.3f
                    cy = py[i - 1] + dy / len * seg * 1.3f
                }
            }
            px[i] = cx; py[i] = cy
        }
        for (i in 0 until n) {
            val a = if (i == 0) 0 else i - 1
            val b = if (i == n - 1) i else i + 1
            val dx = px[a] - px[b]
            val dy = py[a] - py[b]
            val len = hypot(dx, dy).coerceAtLeast(0.001f)
            tx[i] = dx / len; ty[i] = dy / len
        }
        side = -1f

        val breathing = blend > 0.9f && sin(time * 2.6f) > -0.55f
        jaw += ((if (breathing) 36f else 2f + sin(time * 2f)) - jaw) * min(1f, dt * 10f)
        updateWhiskers(dt)

        for (p in particles) {
            if (p.age >= p.life) continue
            p.age += dt
            p.x += p.vx * dt
            p.y += p.vy * dt
            if (p.type != 0) {
                p.vy -= 18f * d * dt
                p.vx += sin(time * 5f + p.size) * 30f * d * dt
            }
        }
        emit += dt
        while (emit > 1f / 60f) {
            emit -= 1f / 60f
            val nx = -ty[0] * side
            val ny = tx[0] * side
            val mouthX = px[0] + tx[0] * 25f * d + nx * 4f * d
            val mouthY = py[0] + ty[0] * 25f * d + ny * 4f * d
            if (breathing) {
                repeat(3) {
                    val speed = d * (950f + rnd(0f, 250f))
                    val spread = d * rnd(-70f, 70f)
                    spawn(0, mouthX, mouthY, tx[0] * speed + nx * spread,
                        ty[0] * speed + ny * spread, rnd(0.16f, 0.32f), rnd(4f, 8f))
                }
                if (Random.nextFloat() < 0.35f) spawn(1, mouthX, mouthY, tx[0] * 200f * d,
                    ty[0] * 200f * d, rnd(0.5f, 1f), rnd(5f, 9f))
            } else if (blend < 0.1f && Random.nextFloat() < 0.07f) {
                spawn(1, px[0] + tx[0] * 23f * d, py[0] + ty[0] * 23f * d - 3f * d,
                    rnd(-9f, 9f) * d, -rnd(5f, 18f) * d, 1.4f, rnd(2f, 4f))
            }
            if (Random.nextFloat() < 0.1f + 0.5f * blend) spawn(2, px[n - 1], py[n - 1],
                rnd(-25f, 25f) * d, rnd(-30f, 10f) * d, rnd(0.4f, 1.1f), rnd(0.8f, 2f))
        }
    }

    private fun rnd(a: Float, b: Float) = a + Random.nextFloat() * (b - a)

    private fun spawn(type: Int, x: Float, y: Float, vx: Float, vy: Float, life: Float, size: Float) {
        val p = particles[nextParticle]
        nextParticle = (nextParticle + 1) % particles.size
        p.type = type; p.x = x; p.y = y; p.vx = vx; p.vy = vy
        p.age = 0f; p.life = life; p.size = size * d
    }

    private fun updateWhiskers(dt: Float) {
        for (k in 0..1) {
            val s = if (k == 0) 1f else -1f
            val ax = px[0] + tx[0] * 21f * d - ty[0] * s * 3f * d
            val ay = py[0] + ty[0] * 21f * d + tx[0] * s * 3f * d
            val base = k * 8
            for (j in 0 until 8) {
                val i = base + j
                if (j == 0 || !whiskersReady) {
                    wx[i] = ax - tx[0] * j * 4f * d; wy[i] = ay - ty[0] * j * 4f * d
                    wox[i] = wx[i]; woy[i] = wy[i]
                    continue
                }
                val vx = (wx[i] - wox[i]) * 0.82f
                val vy = (wy[i] - woy[i]) * 0.82f
                wox[i] = wx[i]; woy[i] = wy[i]
                wx[i] += vx - ty[0] * s * d * 26f * dt + sin(time * 4f + j) * d * 0.15f
                wy[i] += vy + tx[0] * s * d * 26f * dt - d * 4f * dt
                val dx = wx[i] - wx[i - 1]
                val dy = wy[i] - wy[i - 1]
                val len = hypot(dx, dy).coerceAtLeast(0.001f)
                wx[i] = wx[i - 1] + dx / len * 4f * d
                wy[i] = wy[i - 1] + dy / len * 4f * d
            }
        }
        whiskersReady = true
    }

    private fun heading(i: Int) = atan2(ty[i], tx[i]) * 180f / PI.toFloat()

    private fun buildBody() {
        body.rewind()
        edge(1f, 0, n - 1, true)
        edge(-1f, n - 1, 0, false)
        body.close()
    }

    private fun edge(s: Float, from: Int, to: Int, first: Boolean) {
        val step = if (to > from) 1 else -1
        var i = from
        var lastX = px[i] - ty[i] * half[i] * s
        var lastY = py[i] + tx[i] * half[i] * s
        if (first) body.moveTo(lastX, lastY) else body.lineTo(lastX, lastY)
        while (i != to) {
            i += step
            val x = px[i] - ty[i] * half[i] * s
            val y = py[i] + tx[i] * half[i] * s
            body.quadTo(lastX, lastY, (lastX + x) / 2, (lastY + y) / 2)
            lastX = x; lastY = y
        }
        body.lineTo(lastX, lastY)
    }

    private fun shaded(canvas: Canvas, path: Path, shader: Shader) {
        fill.color = Color.BLACK
        fill.shader = shader
        canvas.drawPath(path, fill)
        fill.shader = null
    }

    private fun solid(canvas: Canvas, path: Path, color: Int) {
        fill.color = color
        canvas.drawPath(path, fill)
    }

    private fun flame(canvas: Canvas, x: Float, y: Float, deg: Float, len: Float, wide: Float) {
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(deg)
        canvas.scale(len, wide)
        shaded(canvas, flamePath, flameShader)
        canvas.restore()
    }

    private fun orb(canvas: Canvas, paint: Paint, shader: Shader, x: Float, y: Float, r: Float, a: Int) {
        paint.shader = shader
        paint.alpha = a
        canvas.save()
        canvas.translate(x, y)
        canvas.scale(r, r)
        canvas.drawCircle(0f, 0f, 1f, paint)
        canvas.restore()
        paint.shader = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!whiskersReady) return
        buildBody()

        canvas.save()
        canvas.translate(4f * d, 7f * d)
        line.color = c("#0A2A55")
        for (k in 3 downTo 1) {
            line.alpha = 18
            line.strokeWidth = k * 4f * d
            canvas.drawPath(body, line)
        }
        solid(canvas, body, 0x250A2A55)
        canvas.restore()

        drawLeg(canvas, 9, -1f, 0f)
        drawLeg(canvas, 27, -1f, 2f)

        for (i in n - 3 downTo 2 step 2) {
            val nx = ty[i] * side
            val ny = -tx[i] * side
            val wave = sin(time * 8f - i * 0.6f)
            val deg = atan2(ny - ty[i] * (1.2f + wave * 0.3f), nx - tx[i] * (1.2f + wave * 0.3f)) *
                180f / PI.toFloat()
            flame(canvas, px[i] + nx * half[i] * 0.6f, py[i] + ny * half[i] * 0.6f,
                deg, half[i] + 6f * d, 7f * d)
        }

        for (k in -2..2) {
            flame(canvas, px[n - 1], py[n - 1],
                heading(n - 1) + 180f + k * 23f + sin(time * 13f + k) * 10f,
                d * (24f - abs(k) * 4f), 9f * d)
        }

        solid(canvas, body, c("#550B2E5C"))

        for (i in n - 2 downTo 1) {
            val w = half[i]
            canvas.save()
            canvas.translate(px[i], py[i])
            canvas.rotate(heading(i))
            canvas.scale(1f, side)
            for (row in 0..2) {
                canvas.save()
                canvas.translate(if (row == 1) -2.5f * d else 0f, w * (-0.68f + row * 0.46f))
                canvas.scale(4.6f * d, w * 0.34f)
                shaded(canvas, scalePath, scaleShader)
                canvas.restore()
            }
            canvas.translate(0f, w * 0.62f)
            canvas.scale(3.4f * d, w * 0.38f)
            shaded(canvas, scalePath, goldShader)
            canvas.restore()
        }

        for (i in 1 until n) {
            val lit = -ty[i] * -0.6f + tx[i] * -0.8f
            val s = if (lit > 0) 1f else -1f
            val a = i - 1
            val x0 = px[a] - ty[a] * half[a] * s * 0.92f
            val y0 = py[a] + tx[a] * half[a] * s * 0.92f
            val x1 = px[i] - ty[i] * half[i] * s * 0.92f
            val y1 = py[i] + tx[i] * half[i] * s * 0.92f
            line.color = c("#8FE9FF")
            line.alpha = (50 + 150 * abs(lit)).toInt().coerceAtMost(220)
            line.strokeWidth = 1.2f * d
            canvas.drawLine(x0, y0, x1, y1, line)
        }

        drawLeg(canvas, 12, 1f, PI.toFloat())
        drawLeg(canvas, 30, 1f, 5f)
        drawHead(canvas)
        drawParticles(canvas)
    }

    private fun drawLeg(canvas: Canvas, i: Int, s: Float, phase: Float) {
        val stride = sin(time * (2f + 7f * blend) + phase)
        val nx = -ty[i] * s * side
        val ny = tx[i] * s * side
        val hx = px[i] + nx * half[i] * 0.4f
        val hy = py[i] + ny * half[i] * 0.4f
        val kx = hx + nx * 8f * d - tx[i] * (5f + stride * 3f) * d
        val ky = hy + ny * 8f * d - ty[i] * (5f + stride * 3f) * d
        val fx = kx + nx * 3f * d + tx[i] * (6f + stride * 4f) * d
        val fy = ky + ny * 3f * d + ty[i] * (6f + stride * 4f) * d

        line.color = c("#990A2A52")
        line.strokeWidth = 8f * d
        canvas.drawLine(hx, hy, kx, ky, line)
        line.strokeWidth = 6f * d
        canvas.drawLine(kx, ky, fx, fy, line)
        line.color = if (s > 0) c("#D95FC8FF") else c("#A61E5FA8")
        line.strokeWidth = 4.5f * d
        canvas.drawLine(hx, hy, kx, ky, line)
        line.strokeWidth = 3f * d
        canvas.drawLine(kx, ky, fx, fy, line)
        flame(canvas, kx, ky, heading(i) + 180f, 13f * d, 5f * d)

        val dir = atan2(fy - ky, fx - kx) * 180f / PI.toFloat()
        for (k in 0..3) {
            canvas.save()
            canvas.translate(fx, fy)
            canvas.rotate(dir - 60f + k * 40f)
            canvas.translate(1.5f * d, 0f)
            canvas.scale(d, d)
            solid(canvas, clawPath, c("#E6F8FF"))
            canvas.restore()
        }
    }

    private fun drawHead(canvas: Canvas) {
        for (k in 0..1) {
            for (j in 1 until 8) {
                val i = k * 8 + j
                line.color = c("#CCBFEFFF")
                line.strokeWidth = d * (2.4f - j * 0.27f)
                canvas.drawLine(wx[i - 1], wy[i - 1], wx[i], wy[i], line)
            }
        }
        canvas.save()
        canvas.translate(px[0], py[0])
        canvas.rotate(heading(0))
        canvas.scale(d, side * d)

        for (k in 0..8) {
            val a = 110f + k * 17.5f + sin(time * 9f + k * 1.7f) * 8f
            flame(canvas, -2f, 0f, a, if (k % 2 == 0) 23f else 17f, 10f)
        }

        canvas.save()
        canvas.translate(4f, -2f)
        solid(canvas, horn, c("#992E6FB8"))
        canvas.restore()

        if (jaw > 6f) {
            temp.rewind()
            matrix.setRotate(jaw, 2f, 3f)
            temp.moveTo(0f, 2f)
            temp.lineTo(23f, 1f)
            val tip = floatArrayOfTip
            tip[0] = 21f; tip[1] = 4f
            matrix.mapPoints(tip)
            temp.lineTo(tip[0], tip[1])
            temp.close()
            solid(canvas, temp, c("#CC062250"))
            orb(canvas, glow, goldFire, 7f, 4f, 9f, (jaw * 6).toInt().coerceAtMost(230))
        }
        canvas.save()
        canvas.rotate(jaw, 2f, 3f)
        shaded(canvas, lowerJaw, skinShader)
        solid(canvas, lowerTeeth, c("#F2FBFF"))
        line.color = c("#7FD8FF")
        line.strokeWidth = 1.3f
        canvas.drawLine(-1f, 8f, 17f, 7f, line)
        canvas.restore()

        shaded(canvas, skull, skinShader)
        line.color = c("#BFF3FF")
        line.strokeWidth = 0.7f
        canvas.drawPath(skull, line)
        solid(canvas, teeth, c("#F2FBFF"))

        line.color = c("#0A2A55")
        line.strokeWidth = 1f
        for (k in 0..2) canvas.drawArc(11f + k * 3.5f, -6f, 16f + k * 3.5f, -1f, 200f, 120f, false, line)
        canvas.drawArc(-3f, -3f, 8f, 8f, 90f, 130f, false, line)
        fill.color = c("#041433")
        canvas.drawOval(21.5f, -4.5f, 24.5f, -2.5f, fill)

        val open = if (blend < 0.5f && time % 4.2f > 4.02f) 0.1f else 1f
        orb(canvas, glow, eyeGlow, 6f, -4.5f, 8f, (210 * open).toInt())
        canvas.save()
        canvas.translate(6f, -4.5f)
        canvas.scale(1f, open)
        fill.color = Color.BLACK
        fill.shader = iris
        canvas.drawOval(-3.2f, -2.3f, 3.2f, 2.3f, fill)
        fill.shader = null
        fill.color = c("#02122E")
        canvas.drawOval(-0.6f, -2.1f, 0.6f, 2.1f, fill)
        fill.color = Color.WHITE
        canvas.drawCircle(1.2f, -0.9f, 0.55f, fill)
        canvas.restore()

        line.color = c("#0B2A52")
        line.strokeWidth = 2.8f
        canvas.drawLine(1f, -8.5f, 11f, -5.5f, line)
        line.color = c("#8FE6FF")
        line.strokeWidth = 0.8f
        canvas.drawLine(0f, -9.8f, 11f, -6.8f, line)

        shaded(canvas, horn, goldShaderHorn)
        line.color = c("#E0FBFF")
        line.strokeWidth = 0.6f
        canvas.drawPath(horn, line)
        canvas.restore()
    }

    private val floatArrayOfTip = FloatArray(2)
    private val goldShaderHorn = LinearGradient(
        0f, -19f, 0f, -7f,
        intArrayOf(c("#F2FFFFFF"), c("#CC9FDFFF"), c("#B32E6FB8")), null, Shader.TileMode.CLAMP
    )

    private fun drawParticles(canvas: Canvas) {
        for (pass in 0..4) {
            for (p in particles) {
                if (p.age >= p.life) continue
                val t = p.age / p.life
                val a = (255 * (1 - t)).toInt().coerceIn(0, 255)
                val stage = when (p.type) {
                    1 -> 0
                    2 -> 4
                    else -> if (t > 0.6f) 1 else if (t > 0.25f) 2 else 3
                }
                if (stage != pass) continue
                when (stage) {
                    0 -> orb(canvas, fill, smoke, p.x, p.y, p.size * (0.6f + 2f * t), a)
                    1 -> orb(canvas, fill, redFire, p.x, p.y, p.size * (1f + 1.6f * t), (a * 2).coerceAtMost(255))
                    2 -> orb(canvas, fill, goldFire, p.x, p.y, p.size * (0.9f + 1.4f * t), 240)
                    3 -> orb(canvas, glow, coreFire, p.x, p.y, p.size * (0.7f + t), 255)
                    else -> {
                        line.color = c("#9FE8FF")
                        line.alpha = a
                        line.strokeWidth = p.size
                        canvas.drawLine(p.x, p.y, p.x - p.vx * 0.04f, p.y - p.vy * 0.04f, line)
                    }
                }
            }
        }
        fill.alpha = 255
    }
}
