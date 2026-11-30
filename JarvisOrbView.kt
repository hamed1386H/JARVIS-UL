package com.chtai.assistant

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.math.*

/**
 * Scalable, voice-reactive JARVIS robot. Drawn as vector-like Canvas artwork so it
 * remains crisp on high-density and 4K displays without shipping a blurry bitmap.
 */
class JarvisOrbView(context: Context) : View(context) {
    enum class Mode { IDLE, LISTENING, THINKING, SPEAKING }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var phase = 0f
    private var mode = Mode.IDLE
    private var audioLevel = 0f
    private var mouthPhase = 0f
    private var depthPhase = 0f
    private var animator: ValueAnimator? = null

    fun setAudioLevel(level: Float) {
        audioLevel = level.coerceIn(0f, 1f)
        invalidate()
    }

    fun setMode(next: Mode) {
        mode = next
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2800L
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                phase = it.animatedValue as Float
                mouthPhase = (mouthPhase + 0.18f) % 1f
                depthPhase = (depthPhase + 0.035f) % 1f
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    private fun rounded(canvas: Canvas, rect: RectF, radius: Float, shader: Shader) {
        paint.style = Paint.Style.FILL
        paint.shader = shader
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.shader = null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val scale = min(w / 360f, h / 420f)
        canvas.save()
        canvas.translate((w - 360f * scale) / 2f, (h - 420f * scale) / 2f)
        canvas.scale(scale, scale)

        val accent = when (mode) {
            Mode.LISTENING -> Color.rgb(65, 220, 255)
            Mode.THINKING -> Color.rgb(185, 125, 255)
            Mode.SPEAKING -> Color.rgb(95, 160, 255)
            Mode.IDLE -> Color.rgb(135, 125, 255)
        }
        val glow = 0.82f + 0.18f * sin(phase * Math.PI * 2).toFloat()
        val energy = if (mode == Mode.SPEAKING || mode == Mode.LISTENING) audioLevel else 0.08f

        // Layered 8D depth field: soft volumetric rings and a rotating holographic reticle.
        val depthPulse = 0.5f + 0.5f * sin(depthPhase * Math.PI * 2).toFloat()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.1f
        paint.color = Color.argb((38 + 32 * depthPulse).toInt(), 85, 205, 255)
        canvas.drawCircle(180f, 205f, 164f + 5f * depthPulse, paint)
        paint.strokeWidth = 0.8f
        paint.color = Color.argb(42, 190, 130, 255)
        canvas.drawCircle(180f, 205f, 145f - 3f * depthPulse, paint)
        canvas.save()
        canvas.rotate(phase * 360f, 180f, 205f)
        paint.strokeWidth = 2.2f
        paint.color = Color.argb(145, 75, 220, 255)
        canvas.drawArc(RectF(20f, 45f, 340f, 365f), 18f, 34f, false, paint)
        paint.color = Color.argb(125, 185, 125, 255)
        canvas.drawArc(RectF(20f, 45f, 340f, 365f), 198f, 27f, false, paint)
        paint.strokeWidth = 1f
        for (tick in 0 until 48) {
            val angle = tick * Math.PI / 24.0
            val inner = if (tick % 4 == 0) 151f else 156f
            val outer = 162f
            val x1 = 180f + cos(angle).toFloat() * inner
            val y1 = 205f + sin(angle).toFloat() * inner * 0.72f
            val x2 = 180f + cos(angle).toFloat() * outer
            val y2 = 205f + sin(angle).toFloat() * outer * 0.72f
            paint.color = Color.argb(if (tick % 4 == 0) 125 else 55, 105, 195, 255)
            canvas.drawLine(x1, y1, x2, y2, paint)
        }
        canvas.restore()

        // Atmospheric halo and delicate orbital arcs.
        paint.style = Paint.Style.FILL
        paint.shader = RadialGradient(180f, 194f, 178f,
            intArrayOf(Color.argb((72 * glow).toInt(), 85, 100, 255), Color.argb(28, 132, 70, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 0.58f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(180f, 194f, 178f, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.4f
        paint.color = Color.argb(90, 105, 190, 255)
        canvas.drawOval(RectF(18f, 128f, 342f, 286f), paint)
        canvas.save()
        canvas.rotate(-12f + phase * 24f, 180f, 205f)
        paint.color = Color.argb(115, 177, 115, 255)
        paint.strokeWidth = 2f
        canvas.drawArc(RectF(32f, 106f, 328f, 304f), 205f, 105f, false, paint)
        paint.color = Color.argb(145, 75, 205, 255)
        canvas.drawArc(RectF(32f, 106f, 328f, 304f), 22f, 58f, false, paint)
        canvas.restore()

        // Neck and compact shoulder/chest base.
        val shoulder = Path().apply {
            moveTo(112f, 325f); quadTo(124f, 300f, 150f, 296f)
            lineTo(210f, 296f); quadTo(236f, 300f, 248f, 325f)
            lineTo(276f, 374f); quadTo(180f, 420f, 84f, 374f); close()
        }
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(88f, 300f, 270f, 402f,
            intArrayOf(Color.rgb(245, 248, 255), Color.rgb(145, 151, 218), Color.rgb(51, 42, 105)),
            null, Shader.TileMode.CLAMP)
        canvas.drawPath(shoulder, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.2f
        paint.color = Color.argb(210, 115, 220, 255)
        canvas.drawPath(shoulder, paint)
        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(118f, 319f, 242f, 378f,
            intArrayOf(Color.rgb(14, 25, 68), Color.rgb(65, 63, 135), Color.rgb(11, 15, 42)),
            null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(RectF(125f, 316f, 235f, 374f), 25f, 25f, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = Color.argb(220, 76, 215, 255)
        canvas.drawArc(RectF(140f, 324f, 220f, 374f), 10f, 160f, false, paint)

        // Side audio modules behind the head.
        for (side in listOf(-1f, 1f)) {
            val x = 180f + side * 133f
            val ear = RectF(x - 24f, 160f, x + 24f, 260f)
            rounded(canvas, ear, 22f, LinearGradient(ear.left, ear.top, ear.right, ear.bottom,
                intArrayOf(Color.rgb(33, 40, 100), Color.rgb(175, 186, 255), Color.rgb(49, 39, 114)),
                null, Shader.TileMode.CLAMP))
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f
            paint.color = if (side < 0) Color.rgb(60, 220, 255) else Color.rgb(188, 120, 255)
            canvas.drawRoundRect(RectF(x - 13f, 177f, x + 13f, 243f), 14f, 14f, paint)
            paint.style = Paint.Style.FILL
            paint.shader = RadialGradient(x, 210f, 15f,
                intArrayOf(Color.WHITE, if (side < 0) Color.rgb(60, 210, 255) else Color.rgb(184, 115, 255), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP)
            canvas.drawCircle(x, 210f, 15f, paint)
            paint.shader = null
        }

        // Main pearlescent robot shell.
        val head = RectF(48f, 62f, 312f, 326f)
        paint.style = Paint.Style.FILL
        paint.setShadowLayer(22f, 0f, 12f, Color.argb(105, 80, 90, 255))
        paint.shader = LinearGradient(66f, 60f, 298f, 322f,
            intArrayOf(Color.rgb(255, 255, 255), Color.rgb(219, 224, 255), Color.rgb(145, 139, 221), Color.rgb(68, 58, 135)),
            floatArrayOf(0f, 0.34f, 0.78f, 1f), Shader.TileMode.CLAMP)
        canvas.drawRoundRect(head, 86f, 86f, paint)
        paint.shader = null
        paint.clearShadowLayer()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2.4f
        paint.color = Color.argb(230, 235, 244, 255)
        canvas.drawRoundRect(head, 86f, 86f, paint)

        // Soft reflective streaks on the shell.
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 5f
        paint.color = Color.argb(125, 255, 255, 255)
        canvas.drawArc(RectF(68f, 72f, 290f, 292f), 202f, 90f, false, paint)
        paint.strokeWidth = 2f
        paint.color = Color.argb(110, 75, 220, 255)
        canvas.drawArc(RectF(57f, 80f, 303f, 315f), 100f, 90f, false, paint)
        paint.strokeCap = Paint.Cap.BUTT

        // Glossy black face visor.
        val visor = RectF(72f, 144f, 288f, 258f)
        paint.style = Paint.Style.FILL
        paint.setShadowLayer(18f, 0f, 8f, Color.argb(145, 10, 12, 45))
        paint.shader = LinearGradient(82f, 145f, 278f, 258f,
            intArrayOf(Color.rgb(3, 7, 25), Color.rgb(12, 17, 47), Color.rgb(1, 4, 18)),
            null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(visor, 52f, 52f, paint)
        paint.shader = null
        paint.clearShadowLayer()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = Color.argb(150, 128, 180, 255)
        canvas.drawRoundRect(visor, 52f, 52f, paint)

        // Eyes: subtle blink and a listening/speaking glow.
        val blink = if (phase > 0.965f) 0.12f else 1f
        val eyeH = (42f + energy * 9f) * blink
        for (x in listOf(137f, 223f)) {
            paint.style = Paint.Style.FILL
            paint.shader = RadialGradient(x, 202f, 34f,
                intArrayOf(Color.argb(155, 30, 210, 255), Color.argb(70, 60, 125, 255), Color.TRANSPARENT),
                null, Shader.TileMode.CLAMP)
            canvas.drawCircle(x, 202f, 34f, paint)
            paint.shader = null
            val eye = RectF(x - 10f, 202f - eyeH / 2f, x + 10f, 202f + eyeH / 2f)
            rounded(canvas, eye, 12f, LinearGradient(eye.left, eye.top, eye.right, eye.bottom,
                intArrayOf(Color.rgb(220, 255, 255), Color.rgb(45, 224, 255), Color.rgb(65, 115, 255)),
                null, Shader.TileMode.CLAMP))
        }

        // Animated mouth/waveform: it opens and pulses only while JARVIS speaks.
        val mouthWidth = if (mode == Mode.SPEAKING) 18f + energy * 20f else 17f
        val mouthHeight = if (mode == Mode.SPEAKING) 4f + energy * 15f * (0.55f + 0.45f * sin(mouthPhase * Math.PI * 2).toFloat().absoluteValue) else 3.5f
        val mouth = RectF(180f - mouthWidth / 2f, 238f - mouthHeight / 2f, 180f + mouthWidth / 2f, 238f + mouthHeight / 2f)
        paint.style = Paint.Style.FILL
        paint.setShadowLayer(12f, 0f, 0f, Color.rgb(40, 210, 255))
        paint.shader = LinearGradient(mouth.left, mouth.top, mouth.right, mouth.bottom,
            intArrayOf(Color.rgb(220, 255, 255), Color.rgb(65, 225, 255), Color.rgb(135, 105, 255)),
            null, Shader.TileMode.CLAMP)
        canvas.drawRoundRect(mouth, 9f, 9f, paint)
        paint.shader = null
        paint.clearShadowLayer()

        // Floating status particles, brighter during voice activity.
        for (i in 0 until 10) {
            val a = phase * Math.PI * 2 * (if (i % 2 == 0) 1.0 else -0.7) + i * Math.PI / 5
            val radius = 158f + (i % 3) * 9f
            val x = 180f + cos(a).toFloat() * radius
            val y = 206f + sin(a).toFloat() * radius * 0.54f
            paint.style = Paint.Style.FILL
            paint.color = if (i % 2 == 0) Color.argb(190, 80, 220, 255) else Color.argb(180, 190, 135, 255)
            canvas.drawCircle(x, y, 1.5f + energy * 2.2f, paint)
        }
        canvas.restore()
    }
}
