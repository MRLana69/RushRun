package com.example.rushrun

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Drawing and input only. All game rules live in RunnerGame (GameLogic.kt).

private const val CAM_DEPTH = 4f          // perspective: p = CAM_DEPTH / (CAM_DEPTH + z)
private const val SEG_LEN = 2f            // road stripe / building segment length
private const val ROAD_FAR = 60f
private const val WALL_BLOCK = 6          // segments per building colour block
private const val WALL_H = 0.5f           // building height at p == 1, as a fraction of screen height
private const val JUMP_PX = 0.3f          // must match GameLogic's visual scale: height * h * JUMP_PX

private val SKY_TOP = Color.rgb(20, 40, 95)
private val SKY_MID = Color.rgb(120, 70, 130)
private val SKY_LOW = Color.rgb(255, 150, 90)
private val ROAD_A = Color.rgb(84, 84, 98)
private val ROAD_B = Color.rgb(72, 72, 86)
private val BOARD = Color.rgb(255, 210, 40)
private val WALL_COLORS = intArrayOf(
    Color.rgb(230, 90, 80),
    Color.rgb(255, 180, 60),
    Color.rgb(90, 180, 230),
    Color.rgb(120, 210, 120),
    Color.rgb(200, 120, 230),
    Color.rgb(240, 130, 170)
)

private fun shade(color: Int, k: Float): Int = Color.rgb(
    (Color.red(color) * k).toInt(),
    (Color.green(color) * k).toInt(),
    (Color.blue(color) * k).toInt()
)

private fun powerLabel(p: PowerKind): String = when (p) {
    PowerKind.HOVERBOARD -> "HOVER"
    PowerKind.MAGNET -> "MAGNET"
    PowerKind.JETPACK -> "JETPACK"
    PowerKind.MULTIPLIER -> "x2"
    PowerKind.MYSTERY -> "?"
}

private fun powerColor(p: PowerKind): Int = when (p) {
    PowerKind.HOVERBOARD -> Color.rgb(90, 200, 255)
    PowerKind.MAGNET -> Color.rgb(230, 80, 220)
    PowerKind.JETPACK -> Color.rgb(255, 150, 40)
    PowerKind.MULTIPLIER -> Color.rgb(120, 230, 90)
    PowerKind.MYSTERY -> Color.rgb(200, 200, 200)
}

class GameView(context: Context) : View(context) {

    private val prefs = context.getSharedPreferences("rushrun", Context.MODE_PRIVATE)
    private var best = prefs.getInt("best", 0)
    private var recordedDeath = false
    private var deadAtMs = 0L

    private val game = RunnerGame(System.nanoTime())

    // screen geometry, set in onSizeChanged
    private var w = 0f
    private var h = 0f
    private var horizonY = 0f
    private var groundY = 0f
    private var cx = 0f
    private var laneSpacing = 0f      // lane-to-lane distance on screen at p == 1
    private var skyShader: Shader? = null

    private var laneVisual = 1f       // animated lane position for drawing
    private var runPhase = 0f
    private var lastFrameNs = 0L
    private var shake = 0f

    private var touchX = 0f
    private var touchY = 0f

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val limb = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(6f, 0f, 2f, Color.BLACK)
    }
    private val dim = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private val roadPath = Path()
    private val rect = RectF()

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        w = width.toFloat()
        h = height.toFloat()
        horizonY = h * 0.34f
        groundY = h * 0.86f
        cx = w / 2f
        laneSpacing = w * 0.27f
        skyShader = LinearGradient(
            0f, 0f, 0f, horizonY,
            intArrayOf(SKY_TOP, SKY_MID, SKY_LOW),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    fun pauseGame() {
        game.pause()
        lastFrameNs = 0L
    }

    // ---- input ----------------------------------------------------------------

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                touchX = event.x
                touchY = event.y
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.x - touchX
                val dy = event.y - touchY
                val minSwipe = 28f * resources.displayMetrics.density
                when {
                    abs(dx) < minSwipe && abs(dy) < minSwipe -> onTap()
                    abs(dx) > abs(dy) -> game.changeLane(if (dx < 0f) -1 else 1)
                    dy < 0f -> game.jump()
                    else -> game.roll()
                }
            }
        }
        return true
    }

    private fun onTap() {
        when (game.phase) {
            Phase.READY -> startRun()
            Phase.PLAYING -> game.jump()
            Phase.PAUSED -> {
                game.resume()
                lastFrameNs = 0L
                postInvalidateOnAnimation()
            }
            Phase.DEAD -> {
                if (System.currentTimeMillis() - deadAtMs > 700L) startRun()
            }
        }
    }

    private fun startRun() {
        game.startRun()
        recordedDeath = false
        laneVisual = 1f
        lastFrameNs = 0L
        postInvalidateOnAnimation()
    }

    // ---- frame ----------------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        val now = System.nanoTime()
        val dt = if (lastFrameNs == 0L) 0f else min(0.05f, (now - lastFrameNs) / 1_000_000_000f)
        lastFrameNs = now

        game.update(dt)
        if (game.phase == Phase.DEAD && !recordedDeath) {
            recordedDeath = true
            deadAtMs = System.currentTimeMillis()
            if (game.currentScore() > best) {
                best = game.currentScore()
                prefs.edit().putInt("best", best).apply()
            }
        }

        laneVisual += (game.lane - laneVisual) * min(1f, dt * 14f)
        runPhase += dt * (if (game.phase == Phase.PLAYING) game.speed * 0.7f else 6f)
        if (game.isStumbling()) shake = max(shake, game.stumbleTimer / STUMBLE_TIME)
        shake = max(0f, shake - dt * 2f)

        canvas.save()
        if (shake > 0f) canvas.translate(sin(runPhase * 13f) * shake * h * 0.01f, 0f)
        drawSky(canvas)
        drawTrack(canvas)
        drawItems(canvas)
        drawSpeedLines(canvas)
        drawChaser(canvas)
        drawPlayer(canvas)
        canvas.restore()
        drawHud(canvas)

        if (game.phase == Phase.PLAYING || game.phase == Phase.READY || shake > 0f) {
            postInvalidateOnAnimation()
        }
    }

    // projection: p == 1 at the player, p -> 0 at the horizon
    private fun proj(z: Float): Float = CAM_DEPTH / (CAM_DEPTH + z)

    private fun sy(p: Float): Float = horizonY + (groundY - horizonY) * p

    private fun sx(laneX: Float, p: Float): Float = cx + (laneX - 1f) * laneSpacing * p

    // ---- world ----------------------------------------------------------------

    private fun drawSky(c: Canvas) {
        fill.shader = skyShader
        c.drawRect(0f, 0f, w, horizonY + 1f, fill)
        fill.shader = null

        fill.color = Color.rgb(255, 225, 140)
        c.drawCircle(cx, horizonY - h * 0.12f, w * 0.12f, fill)

        fill.color = Color.rgb(45, 25, 75)
        for (i in 0 until 14) {
            val bx = w * i / 13f
            val bh = h * (0.03f + 0.09f * ((i * 37) % 5) / 4f)
            c.drawRect(bx - w * 0.06f, horizonY - bh, bx + w * 0.06f, horizonY + 1f, fill)
        }

        fill.color = Color.rgb(60, 140, 70)
        c.drawRect(0f, horizonY, w, h, fill)
    }

    // Track, buildings on both sides, and the road. Drawn far to near so nearer pieces overlap farther ones.
    private fun drawTrack(c: Canvas) {
        val nearP = (h - horizonY) / (groundY - horizonY)
        roadPath.reset()
        roadPath.moveTo(sx(-0.5f, 1f), groundY)
        roadPath.lineTo(sx(2.5f, 1f), groundY)
        roadPath.lineTo(sx(2.5f, nearP), h)
        roadPath.lineTo(sx(-0.5f, nearP), h)
        roadPath.close()
        fill.color = ROAD_A
        c.drawPath(roadPath, fill)

        val baseIdx = floor(game.distance / SEG_LEN).toInt()
        val count = (ROAD_FAR / SEG_LEN).toInt() + 2
        for (k in count - 1 downTo 0) {
            val idx = baseIdx + k
            val z0 = idx * SEG_LEN - game.distance
            val z1 = z0 + SEG_LEN
            val p0 = proj(z0)
            val p1 = proj(z1)
            val odd = (idx and 1) == 1

            val wallBase = WALL_COLORS[(idx / WALL_BLOCK) % WALL_COLORS.size]
            val wallColor = if (odd) shade(wallBase, 0.8f) else wallBase
            val top0 = sy(p0) - WALL_H * h * p0
            val top1 = sy(p1) - WALL_H * h * p1
            drawWall(c, sx(-0.5f, p0), sy(p0), sx(-0.5f, p1), sy(p1), top0, top1, wallColor)
            drawWall(c, sx(2.5f, p0), sy(p0), sx(2.5f, p1), sy(p1), top0, top1, wallColor)

            roadPath.reset()
            roadPath.moveTo(sx(-0.5f, p0), sy(p0))
            roadPath.lineTo(sx(2.5f, p0), sy(p0))
            roadPath.lineTo(sx(2.5f, p1), sy(p1))
            roadPath.lineTo(sx(-0.5f, p1), sy(p1))
            roadPath.close()
            fill.color = if (odd) ROAD_B else ROAD_A
            c.drawPath(roadPath, fill)

            linePaint.color = Color.WHITE
            linePaint.strokeWidth = max(1f, laneSpacing * 0.03f * p0)
            c.drawLine(sx(-0.5f, p0), sy(p0), sx(-0.5f, p1), sy(p1), linePaint)
            c.drawLine(sx(2.5f, p0), sy(p0), sx(2.5f, p1), sy(p1), linePaint)
            if (!odd) {
                linePaint.color = Color.argb(180, 255, 255, 255)
                c.drawLine(sx(0.5f, p0), sy(p0), sx(0.5f, p1), sy(p1), linePaint)
                c.drawLine(sx(1.5f, p0), sy(p0), sx(1.5f, p1), sy(p1), linePaint)
            }
        }
    }

    private fun drawWall(
        c: Canvas,
        x0: Float, y0: Float, x1: Float, y1: Float,
        top0: Float, top1: Float, color: Int
    ) {
        roadPath.reset()
        roadPath.moveTo(x0, y0)
        roadPath.lineTo(x1, y1)
        roadPath.lineTo(x1, top1)
        roadPath.lineTo(x0, top0)
        roadPath.close()
        fill.color = color
        c.drawPath(roadPath, fill)
    }

    private fun drawSpeedLines(c: Canvas) {
        val intensity = ((game.speed - 13f) / 9f).coerceIn(0f, 1f)
        if (intensity <= 0f) return
        linePaint.color = Color.argb((90 * intensity).toInt(), 255, 255, 255)
        linePaint.strokeWidth = max(2f, w * 0.004f)
        for (i in 0 until 14) {
            val seed = i * 9301 + 49297
            val fx = (seed % 233280) / 233280f
            val fy = ((seed * 7 + 13) % 997) / 997f
            val t = (fy + game.distance * 0.015f) % 1f
            val y = horizonY + (h - horizonY) * t
            val x = w * fx
            c.drawLine(x, y, x, y + h * 0.05f * intensity, linePaint)
        }
    }

    // ---- items ----------------------------------------------------------------

    private fun drawItems(c: Canvas) {
        game.items.sortByDescending { it.z }
        for (item in game.items) {
            if (item.z < -1.5f) continue
            drawItem(c, item)
        }
    }

    private fun drawItem(c: Canvas, item: Item) {
        val p = proj(item.z)
        val x = sx(item.lane.toFloat(), p)
        val base = sy(p)
        val bw = laneSpacing * 0.72f * p

        when (item.kind) {
            Kind.COIN -> {
                val r = laneSpacing * 0.13f * p
                val cy = base - item.height * h * JUMP_PX * p - h * 0.08f * p
                val sw = max(0.2f, abs(cos(runPhase * 3f + item.z)))
                fill.color = Color.rgb(255, 200, 40)
                rect.set(x - r * sw, cy - r, x + r * sw, cy + r)
                c.drawOval(rect, fill)
                fill.color = Color.rgb(255, 240, 160)
                rect.set(x - r * sw * 0.5f, cy - r * 0.7f, x, cy - r * 0.2f)
                c.drawOval(rect, fill)
            }
            Kind.BARRIER -> {
                val bh = h * 0.08f * p
                fill.color = Color.rgb(220, 50, 50)
                c.drawRect(x - bw / 2f, base - bh, x + bw / 2f, base, fill)
                fill.color = Color.WHITE
                c.drawRect(x - bw / 2f, base - bh, x + bw / 2f, base - bh + bh * 0.3f, fill)
            }
            Kind.GATE -> {
                val gTop = base - h * 0.3f * p
                val gBottom = base - h * 0.2f * p
                val post = max(2f, bw * 0.06f)
                fill.color = Color.rgb(70, 70, 80)
                c.drawRect(x - bw / 2f, gTop, x - bw / 2f + post, base, fill)
                c.drawRect(x + bw / 2f - post, gTop, x + bw / 2f, base, fill)
                fill.color = BOARD
                c.drawRect(x - bw / 2f, gTop, x + bw / 2f, gBottom, fill)
                fill.color = Color.rgb(30, 30, 30)
                val midTop = gTop + (gBottom - gTop) * 0.4f
                val midBottom = gTop + (gBottom - gTop) * 0.6f
                c.drawRect(x - bw / 2f, midTop, x + bw / 2f, midBottom, fill)
            }
            Kind.TRAIN -> {
                val tw = laneSpacing * 0.8f * p
                val th = h * 0.27f * p
                fill.color = Color.rgb(40, 110, 200)
                c.drawRect(x - tw / 2f, base - th, x + tw / 2f, base, fill)
                fill.color = Color.rgb(20, 60, 120)
                c.drawRect(x - tw / 2f, base - th, x + tw / 2f, base - th + th * 0.08f, fill)
                fill.color = Color.rgb(190, 225, 255)
                val ww = tw * 0.22f
                val wh = th * 0.2f
                for (k in 0..2) {
                    val wx = x - tw / 2f + tw * (0.12f + k * 0.3f)
                    c.drawRect(wx, base - th * 0.7f, wx + ww, base - th * 0.7f + wh, fill)
                }
            }
            Kind.POWERUP -> {
                val s = laneSpacing * 0.42f * p
                val cy = base - s - h * 0.02f * p
                val pk = item.power ?: PowerKind.MYSTERY
                fill.color = powerColor(pk)
                rect.set(x - s / 2f, cy - s / 2f, x + s / 2f, cy + s / 2f)
                c.drawRoundRect(rect, s * 0.2f, s * 0.2f, fill)
                text.textAlign = Paint.Align.CENTER
                text.textSize = s * 0.42f
                c.drawText(powerLabel(pk), x, cy + s * 0.15f, text)
            }
        }
    }

    // ---- characters -----------------------------------------------------------

    private fun drawChaser(c: Canvas) {
        val closeness = 1f - (game.chaserGap / MAX_GAP).coerceIn(0f, 1f)
        val s = 1.05f + 0.55f * closeness
        val px = sx(laneVisual, 1f) - laneSpacing * 0.05f
        val feetY = groundY + h * (0.04f + 0.1f * closeness)
        drawHumanoid(
            c, px, feetY, s,
            rolling = false, airborne = false, lean = 0f,
            shirt = Color.rgb(40, 90, 200), cap = Color.rgb(20, 40, 120), skin = Color.rgb(230, 190, 150)
        )
    }

    private fun drawPlayer(c: Canvas) {
        val px = sx(laneVisual, 1f)
        val airborne = game.jumpY > 0f
        val feetY = groundY - game.playerHeight() * h * JUMP_PX

        // shadow stays on the track and shrinks while airborne
        val k = 1f - min(1f, game.playerHeight() * 1.6f) * 0.55f
        fill.color = Color.argb((120 * k).toInt(), 0, 0, 0)
        rect.set(px - laneSpacing * 0.32f * k, groundY - h * 0.018f, px + laneSpacing * 0.32f * k, groundY + h * 0.018f)
        c.drawOval(rect, fill)

        if (game.isOn(PowerKind.JETPACK)) drawJetFlames(c, px, feetY)
        if (game.isOn(PowerKind.HOVERBOARD)) drawBoard(c, px, feetY)

        val lean = (game.lane - laneVisual) * 10f
        val rolling = game.rollTimer > 0f && !airborne
        drawHumanoid(
            c, px, feetY, 1f,
            rolling = rolling, airborne = airborne, lean = lean,
            shirt = Color.rgb(255, 120, 30), cap = Color.rgb(230, 40, 60), skin = Color.rgb(255, 205, 165)
        )
    }

    private fun drawBoard(c: Canvas, px: Float, feetY: Float) {
        fill.color = BOARD
        rect.set(px - laneSpacing * 0.3f, feetY + h * 0.01f, px + laneSpacing * 0.3f, feetY + h * 0.026f)
        c.drawRoundRect(rect, h * 0.01f, h * 0.01f, fill)
    }

    private fun drawJetFlames(c: Canvas, px: Float, feetY: Float) {
        val flick = 0.7f + 0.3f * sin(runPhase * 30f)
        fill.color = Color.rgb(255, 170, 60)
        rect.set(px - laneSpacing * 0.08f, feetY, px + laneSpacing * 0.08f, feetY + h * 0.05f * flick)
        c.drawOval(rect, fill)
    }

    private fun drawHumanoid(
        c: Canvas,
        px: Float,
        feetY: Float,
        s: Float,
        rolling: Boolean,
        airborne: Boolean,
        lean: Float,
        shirt: Int,
        cap: Int,
        skin: Int
    ) {
        c.save()
        c.rotate(lean, px, feetY - h * 0.1f * s)
        val bodyW = laneSpacing * 0.42f * s

        if (rolling) {
            val r = bodyW * 0.5f
            val cy = feetY - r
            fill.color = shirt
            c.drawCircle(px, cy, r, fill)
            fill.color = cap
            rect.set(px - r, cy - r * 0.15f, px + r, cy + r * 0.15f)
            c.drawRect(rect, fill)
            c.restore()
            return
        }

        val legLen = h * 0.065f * s
        val bodyH = h * 0.09f * s
        val headR = h * 0.038f * s
        val hipY = feetY - legLen
        val swing = if (airborne) 0f else sin(runPhase) * laneSpacing * 0.14f * s

        limb.color = Color.rgb(35, 35, 60)
        limb.strokeWidth = h * 0.02f * s
        c.drawLine(px, hipY, px + swing, feetY, limb)
        c.drawLine(px, hipY, px - swing, feetY, limb)

        val bodyTop = hipY - bodyH
        fill.color = shirt
        rect.set(px - bodyW / 2f, bodyTop, px + bodyW / 2f, hipY)
        c.drawRoundRect(rect, bodyW * 0.3f, bodyW * 0.3f, fill)

        limb.color = skin
        limb.strokeWidth = h * 0.016f * s
        val armY = bodyTop + bodyH * 0.25f
        c.drawLine(px - bodyW / 2f, armY, px - bodyW / 2f - swing * 0.8f, armY + bodyH * 0.7f, limb)
        c.drawLine(px + bodyW / 2f, armY, px + bodyW / 2f + swing * 0.8f, armY + bodyH * 0.7f, limb)

        val headY = bodyTop - headR
        fill.color = skin
        c.drawCircle(px, headY, headR, fill)
        fill.color = cap
        rect.set(px - headR, headY - headR, px + headR, headY + headR)
        c.drawArc(rect, 180f, 180f, true, fill)
        c.restore()
    }

    // ---- HUD ------------------------------------------------------------------

    private fun drawHud(c: Canvas) {
        if (game.phase == Phase.READY) {
            c.drawRect(0f, 0f, w, h, dim)
            drawCentered(c, "RUSH RUN", h * 0.4f, h * 0.075f)
            drawCentered(c, "tap to start", h * 0.5f, h * 0.035f)
            drawCentered(c, "swipe left / right: lane", h * 0.6f, h * 0.028f)
            drawCentered(c, "swipe up / tap: jump   swipe down: roll", h * 0.65f, h * 0.028f)
            return
        }

        text.textAlign = Paint.Align.LEFT
        text.textSize = h * 0.04f
        c.drawText("${game.currentScore()}", w * 0.05f, h * 0.075f, text)
        text.textSize = h * 0.028f
        c.drawText("coins ${game.coins}", w * 0.05f, h * 0.12f, text)
        text.textAlign = Paint.Align.RIGHT
        c.drawText("best ${max(best, game.currentScore())}", w * 0.95f, h * 0.075f, text)

        drawChaserBar(c)
        drawPowerBars(c)

        if (game.isStumbling()) {
            fill.color = Color.argb((90 * game.stumbleTimer / STUMBLE_TIME).toInt(), 255, 40, 40)
            c.drawRect(0f, 0f, w, h, fill)
        }

        when (game.phase) {
            Phase.PAUSED -> {
                c.drawRect(0f, 0f, w, h, dim)
                drawCentered(c, "PAUSED", h * 0.45f, h * 0.07f)
                drawCentered(c, "tap to continue", h * 0.55f, h * 0.035f)
            }
            Phase.DEAD -> {
                c.drawRect(0f, 0f, w, h, dim)
                val why = if (game.deathCause == DeathCause.TRAIN) "hit by a train" else "the inspector caught you"
                drawCentered(c, "GAME OVER", h * 0.38f, h * 0.07f)
                drawCentered(c, why, h * 0.45f, h * 0.03f)
                drawCentered(c, "score ${game.currentScore()}", h * 0.53f, h * 0.04f)
                drawCentered(c, "best $best", h * 0.6f, h * 0.035f)
                drawCentered(c, "tap to run again", h * 0.7f, h * 0.035f)
            }
            else -> {}
        }
    }

    private fun drawChaserBar(c: Canvas) {
        val bw = w * 0.4f
        val left = cx - bw / 2f
        val y = h * 0.16f
        val ratio = (game.chaserGap / MAX_GAP).coerceIn(0f, 1f)
        fill.color = Color.argb(120, 0, 0, 0)
        rect.set(left, y, left + bw, y + h * 0.012f)
        c.drawRect(rect, fill)
        fill.color = if (ratio > 0.5f) Color.rgb(90, 220, 110) else Color.rgb(240, 80, 70)
        rect.set(left, y, left + bw * ratio, y + h * 0.012f)
        c.drawRect(rect, fill)
    }

    private fun drawPowerBars(c: Canvas) {
        var y = h * 0.22f
        for (pk in PowerKind.entries) {
            if (pk == PowerKind.MYSTERY || !game.isOn(pk)) continue
            val ratio = game.powerLeft(pk) / game.powerDuration(pk)
            fill.color = powerColor(pk)
            rect.set(w * 0.05f, y, w * 0.05f + w * 0.35f * ratio, y + h * 0.014f)
            c.drawRect(rect, fill)
            text.textAlign = Paint.Align.LEFT
            text.textSize = h * 0.022f
            c.drawText(powerLabel(pk), w * 0.05f, y - h * 0.006f, text)
            y += h * 0.05f
        }
    }

    private fun drawCentered(c: Canvas, s: String, y: Float, size: Float) {
        text.textAlign = Paint.Align.CENTER
        text.textSize = size
        c.drawText(s, cx, y, text)
    }
}
