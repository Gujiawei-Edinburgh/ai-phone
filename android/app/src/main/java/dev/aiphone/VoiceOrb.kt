package dev.aiphone

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View

/** A slow breath indicates a running session, independent of speech volume. */
class VoiceOrb(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val circle = Path().apply { addCircle(0f, 0f, 1f, Path.Direction.CW) }
    private val sky = LinearGradient(0f, -1f, 0f, 1f,
        intArrayOf(0xff97e8ff.toInt(), 0xffc7f5ff.toInt(), 0xff3f9cff.toInt(), 0xff2446e8.toInt()),
        floatArrayOf(0f, .32f, .68f, 1f), Shader.TileMode.CLAMP)
    private fun glow(color: Int) = RadialGradient(0f, 0f, 1f, color, color and 0xffffff, Shader.TileMode.CLAMP)
    private val light = glow(Color.WHITE)
    private val cyan = glow(0xff44f5ff.toInt())
    private val blue = glow(0xff0044fa.toInt())
    private val pulse = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2600
        repeatMode = ValueAnimator.REVERSE
        repeatCount = ValueAnimator.INFINITE
        addUpdateListener { invalidate() }
    }

    fun animateSession(active: Boolean) {
        if (active && !pulse.isStarted) pulse.start()
        if (!active && pulse.isStarted) pulse.cancel()
    }

    override fun onDetachedFromWindow() {
        animateSession(false)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val t = if (pulse.isStarted) pulse.animatedFraction else .32f
        val radius = minOf(width * .36f, height * .44f) * (.93f + .07f * t)
        canvas.translate(width / 2f, height / 2f)
        canvas.scale(radius, radius)
        paint.shader = sky
        canvas.drawCircle(0f, 0f, 1f, paint)
        canvas.clipPath(circle)
        fun cloud(shader: Shader, x: Float, y: Float, w: Float, h: Float, angle: Float) {
            canvas.save()
            canvas.translate(x, y)
            canvas.rotate(angle)
            canvas.scale(w, h)
            paint.shader = shader
            canvas.drawCircle(0f, 0f, 1f, paint)
            canvas.restore()
        }
        cloud(blue, .7f, .34f - .28f * t, 1.1f, .92f, -30f)
        cloud(cyan, -.7f, .28f, .92f, .86f, 0f)
        cloud(light, -.3f, -.34f + .27f * t, 1.45f, .42f, 25f - t * 38f)
        cloud(light, .36f, -.23f, .87f, .38f, -28f + t * 51f)
        cloud(light, -.22f, .15f - .2f * t, .85f, .24f, -33f + t * 25f)
    }
}
