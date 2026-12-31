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
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sin

/**
 * Animazione laterale. Uno stile alla volta, scelto dalle impostazioni:
 * disco in vinile (predefinito), cassetta, equalizzatore, onda, fumo colorato.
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
        const val STYLE_SMOKE = 4

        /** Nomi mostrati nelle impostazioni, nello stesso ordine degli stili. */
        val STYLE_NAMES =
            arrayOf(L.t("Disco in vinile"), L.t("Cassetta"), L.t("Equalizzatore"), L.t("Onda"), L.t("Fumo colorato"))
    }

    private val density = resources.displayMetrics.density
    private val tau = (2 * PI).toFloat()

    private val vinyl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF101114.toInt() }
    private val groove = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
        color = 0xFF2E333D.toInt()
    }
    // Linea esterna del disco: non più netta, ma una fascia sfumata che si
    // scioglie nello sfondo della schermata.
    private val rimColor = 0xFF9AA7BA.toInt()
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG)
    // Linea intorno all'etichetta centrale: come era prima (più sottile e scura).
    private val innerRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = 0xFF454C59.toInt()
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG)

    // cassetta
    private val body = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bodyRim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = 0xFF9AA7BA.toInt()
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
        color = 0x59FFFFFF
    }

    // fumo: uno sprite morbido, disegnato una volta e poi tinto e riusato
    private val smokePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val smokeSprite: Bitmap by lazy(LazyThreadSafetyMode.NONE) { makePuff() }
    private val smokeFilters = arrayOfNulls<PorterDuffColorFilter>(12)
    private val smokeRect = RectF()

    /** Tinta di partenza di ogni sbuffo, mescolata per non legarla all'altezza. */
    private val smokeTint = IntArray(22) { (it * 5) % 12 }

    /**
     * Livello del suono (0..1) chiesto al servizio a ogni fotogramma: dà il ritmo
     * al fumo. Se non c'è (nessun servizio), il fumo respira piano da solo.
     */
    var levelProvider: (() -> Float)? = null
    private var level = 0f

    private val note = ctx.getDrawable(R.drawable.ic_note)
    private var cover: Bitmap? = null
    private var spinning = false
    /** Dito sul vinile (scratch DJ): la rotazione segue la mano, non l'animator. */
    private var scratching = false
    private var scratchBaseRotation = 0f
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
            // il livello insegue il suono senza scatti: il fumo pulsa, non tremola
            val target = levelProvider?.invoke() ?: 0f
            level += (target.coerceIn(0f, 1f) - level) * 0.22f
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
        if (!on) level = 0f
        applySpin()
    }

    /** Stile dell'animazione laterale scelto nelle impostazioni. */
    fun setStyle(s: Int) {
        val n = s.coerceIn(0, STYLE_NAMES.lastIndex)
        if (n == style) return
        // cambio stile (cassetta compresa): niente scratch residuo sulla vista
        scratching = false
        style = n
        rebuild()
        applySpin()
        invalidate()
    }

    fun currentStyle(): Int = style

    /**
     * Inizio scratch, solo vinile: ferma l'animator e ricorda l'angolo attuale,
     * così il disco resta sotto il dito senza salti. Gli altri stili non si toccano.
     */
    fun beginScratch() {
        if (style != STYLE_VINYL) return
        scratching = true
        scratchBaseRotation = rotation
        if (spin.isStarted) spin.pause()
    }

    /** Rotazione del vinile durante lo scratch: delta totale in gradi dal tocco. */
    fun scratchTo(deltaDegrees: Float) {
        if (!scratching || style != STYLE_VINYL) return
        rotation = scratchBaseRotation + deltaDegrees
    }

    /**
     * Fine scratch: l'animator riparte dall'angolo lasciato dal dito (niente
     * salto indietro), girando solo se la musica sta suonando; in pausa il
     * disco resta fermo in quella posizione.
     */
    fun endScratch() {
        if (!scratching) return
        scratching = false
        if (style != STYLE_VINYL || !isAttachedToWindow) return
        val normalized = ((rotation % 360f) + 360f) % 360f
        rotation = normalized
        if (!spin.isStarted) spin.start()
        spin.pause()
        spin.currentPlayTime = (normalized / 360f * spin.duration).toLong()
        if (spinning) spin.resume() else spin.pause()
    }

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
        if (scratching && style == STYLE_VINYL) return // comanda il dito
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
        scratching = false
        spin.cancel()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        rebuild()
    }

    private fun rebuild() {
        buildSmokeColors()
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
            STYLE_SMOKE -> drawSmoke(c)
            else -> drawVinyl(c)
        }
    }

    // ---------------------------------------------------------------- vinile

    private fun drawVinyl(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 2f * density
        if (r <= 0f) return
        val bodyR = r - 1.5f * density

        c.drawCircle(cx, cy, bodyR, vinyl)
        var g = bodyR * 0.64f
        while (g < bodyR * 0.97f) {
            c.drawCircle(cx, cy, g, groove)
            g += 5f * density
        }
        // bordo morbido: gradiente radiale che sfuma il colore del bordo nello sfondo
        softEdge(c, cx, cy, bodyR, r)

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

    /**
     * Bordo sfumato del disco: invece di una linea netta, una fascia di gradiente
     * larga pochi millimetri che parte trasparente, prende il colore del bordo sul
     * filo del disco e si dissolve nello sfondo. Niente linea dura contro il fondo.
     */
    private fun softEdge(c: Canvas, cx: Float, cy: Float, rBody: Float, rOut: Float) {
        if (rOut <= 0f) return
        val k = (rBody / rOut).coerceIn(0.3f, 0.995f)
        edge.shader = RadialGradient(
            cx, cy, rOut,
            intArrayOf(
                Color.TRANSPARENT,
                withAlpha(rimColor, 0x00),
                withAlpha(rimColor, 0x1E),
                withAlpha(rimColor, 0x7A),
                withAlpha(rimColor, 0x00)
            ),
            floatArrayOf(
                0f,
                (k - 0.10f).coerceIn(0f, 0.99f),
                (k - 0.03f).coerceIn(0f, 0.995f),
                k,
                1f
            ),
            Shader.TileMode.CLAMP
        )
        c.drawCircle(cx, cy, rOut, edge)
        edge.shader = null
    }

    private fun withAlpha(c: Int, a: Int): Int = (c and 0x00FFFFFF) or (a shl 24)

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

        bodyRim.color = 0xFF9AA7BA.toInt()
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

    // ---------------------------------------------------------------- fumo colorato

    /**
     * Colori del fumo: dodici tinte ruotate intorno al colore del tema, così il fumo
     * è colorato ma resta intonato alla schermata. Il filtro tinge lo sprite bianco.
     */
    private fun buildSmokeColors() {
        val hsv = FloatArray(3)
        Color.colorToHSV(accent, hsv)
        val base = hsv[0]
        for (i in smokeFilters.indices) {
            // una tinta su quattro più spenta: il fumo non sembra una bandiera
            val sat = if (i % 4 == 3) 0.45f else 0.62f
            val c = Color.HSVToColor(floatArrayOf((base + i * 30f) % 360f, sat, 1f))
            smokeFilters[i] = PorterDuffColorFilter(c, PorterDuff.Mode.SRC_IN)
        }
    }

    /**
     * Sbuffo bianco con bordi molto sfumati (sfocatura "finta", senza RenderScript
     * né effetti di sistema): pochi cerchi morbidi sovrapposti, fatto una volta sola.
     */
    private fun makePuff(): Bitmap {
        val s = 192
        val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val cc = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        fun blob(fx: Float, fy: Float, fr: Float, alpha: Int) {
            val r = s * fr
            p.shader = RadialGradient(
                s * fx, s * fy, r,
                intArrayOf(
                    Color.argb(alpha, 255, 255, 255),
                    Color.argb(alpha * 3 / 10, 255, 255, 255),
                    Color.argb(0, 255, 255, 255)
                ),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            cc.drawCircle(s * fx, s * fy, r, p)
        }
        blob(0.50f, 0.50f, 0.48f, 255)
        blob(0.34f, 0.62f, 0.34f, 180)
        blob(0.66f, 0.38f, 0.30f, 160)
        return b
    }

    /**
     * Fumo sfumato e colorato a ritmo di musica: una foschia di fondo, poi gli
     * sbuffi che nascono in basso, salgono ondeggiando e svaniscono in alto. A ogni
     * colpo del brano diventano più luminosi e si allargano. Sono sprite morbidi
     * al posto di una vera sfocatura: anche su autoradio lente resta leggero.
     */
    private fun drawSmoke(c: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val beat = 0.25f + 0.75f * level
        val drift = (phase * 0.35f).toInt()

        // foschia: pochi sbuffi grandissimi e lenti, danno continuità al fumo
        for (i in 0 until 5) {
            val life = (phase * 0.05f + i * 0.23f) % 1f
            val y = h * 1.05f - life * h * 0.90f
            val x = w / 2f + sin(phase * 0.35f + i * 2.1f) * w * 0.18f
            val r = w * (0.42f + 0.10f * sin(phase * 0.5f + i))
            val a = ((0.14f + 0.22f * beat) * 255f).toInt()
            puff(c, x, y, r, a, (i * 3 + drift) % smokeFilters.size)
        }

        for (i in smokeTint.indices) {
            // posizioni, velocità e dimensioni diverse per ogni sbuffo
            val j1 = hash(i + 1)
            val j2 = hash(i + 7)
            val j3 = hash(i + 13)
            val seed = i * 0.618f
            val life = (phase * 0.16f * (0.8f + 0.4f * j1) + seed) % 1f
            val fade = sin((life * PI).toFloat()).coerceAtLeast(0f)
            val y = h * 1.03f - life * h * 1.12f
            val sway = sin(phase * 0.8f + seed * 6.28f) * 0.62f +
                sin(phase * 1.6f + seed * 3.1f) * 0.38f
            val x = w / 2f + (sway * 0.7f + (j2 - 0.5f) * 1.6f) * w * 0.30f * (0.35f + 0.65f * life)
            val r = w * (0.13f + 0.24f * life) * (0.75f + 0.55f * j3) * (0.85f + 0.30f * beat)
            val a = (fade * (0.20f + 0.42f * beat) * 255f).toInt()
            puff(c, x, y, r, a, (smokeTint[i] + drift) % smokeFilters.size)
        }

        smokePaint.alpha = 255
        smokePaint.colorFilter = null
    }

    /** Disegna uno sbuffo tinto: lo sprite bianco prende il colore dalla tinta. */
    private fun puff(c: Canvas, x: Float, y: Float, r: Float, alpha: Int, color: Int) {
        if (alpha <= 0 || r <= 0f) return
        smokeRect.set(x - r, y - r, x + r, y + r)
        smokePaint.colorFilter = smokeFilters[color]
        smokePaint.alpha = alpha.coerceIn(0, 255)
        c.drawBitmap(smokeSprite, null, smokeRect, smokePaint)
    }

    /** Numero pseudo-casuale stabile (sempre lo stesso a ogni fotogramma). */
    private fun hash(k: Int): Float {
        val v = sin(k * 12.9898f + 78.233f) * 43758.5453f
        return v - floor(v)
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
