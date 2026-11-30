package com.carplayer.app

import android.animation.ObjectAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Animazione laterale. Uno stile alla volta, scelto dalle impostazioni:
 * disco in vinile (predefinito), cassetta, equalizzatore, onda.
 *
 * Il vinile ha il disegno statico (messo in cache dalla GPU) e ruota la vista
 * intera, quindi costa quasi zero anche su autoradio lenti. Gli altri stili
 * ridisegnano pochi tratti e si fermano quando la musica è in pausa.
 */
class DiscView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) :
    View(ctx, attrs) {

    companion object {
        const val STYLE_VINYL = 0
        const val STYLE_CASSETTE = 1
        const val STYLE_EQ = 2
        const val STYLE_WAVE = 3

        /** Nomi mostrati nelle impostazioni, nello stesso ordine degli stili. */
        val STYLE_NAMES = arrayOf("Disco in vinile", "Cassetta", "Equalizzatore", "Onda")
    }

    private val density = resources.displayMetrics.density
    private val tau = (2 * PI).toFloat()

    private val vinyl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF101114.toInt() }
    private val groove = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = 0xFF1E2025.toInt()
    }
    // Linea esterna del disco: un po' più contrastata dell'originale,
    // ma senza esagerare (ridotta rispetto alla v2.6).
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = 0xFF6B7280.toInt()
    }
    // Linea intorno all'etichetta centrale: come era prima (più sottile e scura).
    private val innerRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = 0xFF2B2E35.toInt()
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG)

    // cassetta
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bodyRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = 0xFF6B7280.toInt()
    }
    private val window = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0B0D11.toInt() }
    private val reel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A1D23.toInt() }
    private val hub = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tooth = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE7ECF3.toInt() }
    private val tape = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val art = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    // equalizzatore e onda
    private val bar = Paint(Paint.ANTI_ALIAS_FLAG)
    private val waveLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.5f * density
    }
    private val waveGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 9f * density
    }
    private val baseline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0x33FFFFFF
    }

    private val note = ctx.getDrawable(R.drawable.ic_note)
    private var cover: Bitmap? = null
    private var spinning = false
    private var style = STYLE_VINYL
    private var accent = 0xFF3DDC97.toInt()

    /** Tempo accumulato dell'animazione: resta fermo quando la musica è in pausa. */
    private var phase = 0f
    private var lastFrame = 0L

    private val frames = object : Runnable {
        override fun run() {
            if (!spinning || style == STYLE_VINYL) return
            val now = SystemClock.uptimeMillis()
            phase += (now - lastFrame).coerceIn(0L, 60L) / 1000f
            lastFrame = now
            invalidate()
            postDelayed(this, 33)
        }
    }

    private val spin: ObjectAnimator =
        ObjectAnimator.ofFloat(this, View.ROTATION, 0f, 360f).apply {
            duration = 9000
            repeatCount = ObjectAnimator.INFINITE
            interpolator = LinearInterpolator()
        }

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
        // nota scura e ben visibile sul verde del disco
        note?.setTint(0xFF0A0C10.toInt())
    }

    fun setCover(b: Bitmap?) {
        cover = b
        rebuild()
        invalidate()
    }

    fun setSpinning(on: Boolean) {
        spinning = on
        applySpin()
    }

    /** Stile dell'animazione laterale scelto nelle impostazioni. */
    fun setStyle(s: Int) {
        val n = s.coerceIn(0, STYLE_NAMES.lastIndex)
        if (n == style) return
        style = n
        rebuild()
        applySpin()
        invalidate()
    }

    fun currentStyle(): Int = style

    /** Colore del tema scelto dalle impostazioni. */
    fun setAccent(c: Int) {
        accent = c
        rebuild()
        invalidate()
    }

    private fun darker(c: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(c, hsv)
        hsv[2] = (hsv[2] * 0.45f).coerceAtLeast(0.08f)
        return Color.HSVToColor(hsv)
    }

    private fun lighter(c: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(c, hsv)
        hsv[2] = (hsv[2] * 1.25f).coerceAtMost(1f)
        return Color.HSVToColor(hsv)
    }

    private fun applySpin() {
        if (!isAttachedToWindow) return
        if (style == STYLE_VINYL) {
            removeCallbacks(frames)
            if (!spin.isStarted) spin.start()
            if (spinning) spin.resume() else spin.pause()
        } else {
            // gli altri stili non ruotano la vista: si animano da soli
            spin.cancel()
            rotation = 0f
            removeCallbacks(frames)
            if (spinning) {
                lastFrame = SystemClock.uptimeMillis()
                post(frames)
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applySpin()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frames)
        spin.cancel()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        rebuild()
    }

    private fun rebuild() {
        hub.color = darker(accent)
        val r = min(width, height) / 2f
        if (r <= 0f) return
        val rc = r * 0.58f
        val cx = width / 2f
        val cy = height / 2f
        val b = cover
        if (b != null) {
            val s = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val sc = (2f * rc) / min(b.width, b.height)
            val m = Matrix()
            m.setScale(sc, sc)
            m.postTranslate(cx - b.width * sc / 2f, cy - b.height * sc / 2f)
            s.setLocalMatrix(m)
            label.shader = s
        } else {
            label.shader = RadialGradient(
                cx, cy, rc,
                intArrayOf(accent, darker(accent)),
                null, Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(c: Canvas) {
        when (style) {
            STYLE_CASSETTE -> drawCassette(c)
            STYLE_EQ -> drawEq(c)
            STYLE_WAVE -> drawWave(c)
            else -> drawVinyl(c)
        }
    }

    // ---------------------------------------------------------------- vinile

    private fun drawVinyl(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 2f * density
        if (r <= 0f) return

        c.drawCircle(cx, cy, r, vinyl)
        var g = r * 0.64f
        while (g < r * 0.97f) {
            c.drawCircle(cx, cy, g, groove)
            g += 5f * density
        }
        c.drawCircle(cx, cy, r, rim)

        val rc = r * 0.58f
        c.drawCircle(cx, cy, rc, label)
        if (cover == null) {
            note?.let {
                val half = (rc * 0.62f).toInt()
                it.setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
                it.draw(c)
            }
        }
        c.drawCircle(cx, cy, rc, innerRim)
    }

    // ---------------------------------------------------------------- cassetta

    private fun drawCassette(c: Canvas) {
        val w = min(width * 0.96f, height * 1.55f)
        val h = w * 0.63f
        val l = (width - w) / 2f
        val t = (height - h) / 2f
        val rect = RectF(l, t, l + w, t + h)
        val rr = h * 0.09f

        body.shader = LinearGradient(l, t, l + w, t + h, accent, darker(accent), Shader.TileMode.CLAMP)
        c.drawRoundRect(rect, rr, rr, body)
        body.shader = null

        // etichetta: la copertina del brano, oppure la tinta del tema
        val lbl = RectF(l + w * 0.05f, t + h * 0.06f, l + w * 0.95f, t + h * 0.56f)
        val lr = h * 0.05f
        c.save()
        c.clipPath(Path().apply { addRoundRect(lbl, lr, lr, Path.Direction.CW) })
        val b = cover
        if (b != null) {
            val s = maxOf(lbl.width() / b.width, lbl.height() / b.height)
            c.translate(lbl.centerX() - b.width * s / 2f, lbl.centerY() - b.height * s / 2f)
            c.scale(s, s)
            c.drawBitmap(b, 0f, 0f, art)
        } else {
            body.shader = LinearGradient(
                lbl.left, lbl.top, lbl.right, lbl.bottom,
                lighter(accent), darker(accent), Shader.TileMode.CLAMP
            )
            c.drawRect(lbl, body)
            body.shader = null
            note?.let {
                val half = (lbl.height() * 0.32f).toInt()
                it.setBounds(
                    (lbl.centerX() - half).toInt(), (lbl.centerY() - half).toInt(),
                    (lbl.centerX() + half).toInt(), (lbl.centerY() + half).toInt()
                )
                it.draw(c)
            }
        }
        c.restore()
        bodyRim.color = 0x66FFFFFF
        bodyRim.strokeWidth = 1.5f * density
        c.drawRoundRect(lbl, lr, lr, bodyRim)

        // finestra con i due rulli che girano
        val win = RectF(l + w * 0.08f, t + h * 0.61f, l + w * 0.92f, t + h * 0.93f)
        c.drawRoundRect(win, h * 0.05f, h * 0.05f, window)
        val rad = win.height() * 0.34f
        val lx = win.left + win.width() * 0.27f
        val rx = win.left + win.width() * 0.73f
        // nastro teso tra i due rulli, dietro di loro
        tape.color = (accent and 0x00FFFFFF) or 0x88000000.toInt()
        tape.strokeWidth = rad * 0.55f
        c.drawLine(lx, win.centerY(), rx, win.centerY(), tape)
        val rot = phase * 2.4f
        reel(c, lx, win.centerY(), rad, rot)
        reel(c, rx, win.centerY(), rad, -rot)

        bodyRim.color = 0xFF6B7280.toInt()
        bodyRim.strokeWidth = 2.5f * density
        c.drawRoundRect(rect, rr, rr, bodyRim)
    }

    private fun reel(c: Canvas, cx: Float, cy: Float, rad: Float, rot: Float) {
        c.drawCircle(cx, cy, rad, reel)
        c.drawCircle(cx, cy, rad * 0.52f, hub)
        for (k in 0 until 6) {
            val a = rot + k * tau / 6f
            c.drawCircle(cx + cos(a) * rad * 0.78f, cy + sin(a) * rad * 0.78f, rad * 0.11f, tooth)
        }
    }

    // ---------------------------------------------------------------- equalizzatore

    private fun drawEq(c: Canvas) {
        val n = 21
        val gap = width * 0.007f
        val bw = (width - gap * (n + 1)) / n
        val base = height * 0.90f
        val maxH = height * 0.72f
        val r = bw * 0.45f
        bar.color = accent
        for (i in 0 until n) {
            val p = phase * 2.6f + i * 0.62f
            var v = 0.5f + 0.3f * sin(p) + 0.2f * sin(p * 1.9f + 1.1f)
            v = v.coerceIn(0.05f, 1f)
            val bh = maxH * v
            val x = gap + i * (bw + gap)
            bar.alpha = (90 + 165 * v).toInt().coerceIn(0, 255)
            c.drawRoundRect(RectF(x, base - bh, x + bw, base), r, r, bar)
            // riflesso basso, tenue
            bar.alpha = 36
            c.drawRoundRect(RectF(x, base + gap * 2f, x + bw, base + gap * 2f + bh * 0.28f), r, r, bar)
        }
        bar.alpha = 255
        c.drawLine(0f, base + gap, width.toFloat(), base + gap, baseline)
    }

    // ---------------------------------------------------------------- onda

    private fun drawWave(c: Canvas) {
        val cy = height / 2f
        val amp = height * 0.20f
        val path = Path()
        var x = 0f
        var first = true
        while (x <= width) {
            val k = x / width
            val taper = sin((k * PI).toFloat())
            val y = cy + sin(k * 7.5f + phase * 3.2f) * amp * taper
            if (first) { path.moveTo(x, y); first = false } else path.lineTo(x, y)
            x += 3f
        }
        waveGlow.color = (accent and 0x00FFFFFF) or 0x4D000000
        c.drawPath(path, waveGlow)
        waveLine.color = accent
        c.drawPath(path, waveLine)
        c.drawLine(0f, cy, width.toFloat(), cy, baseline)
    }
}
