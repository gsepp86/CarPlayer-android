package com.carplayer.app

import android.animation.ValueAnimator
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.sin

/**
 * Schermata di chiamata a tutto schermo di CarPlayer.
 *
 * Prende il posto della schermata del telefono dell'autoradio: a sinistra chi chiama
 * (nome o numero, e niente numero quando è il proprio), a destra il brano in corso con
 * l'animazione che indica che la musica è in pausa. Il tasto grande chiude la chiamata
 * e riporta alla musica; «SCHERMATA TELEFONO» torna invece all'app del telefono.
 *
 * Si chiude da sola quando la chiamata finisce.
 */
class CallScreenActivity : Activity(), PlaybackService.Listener {

    private var svc: PlaybackService? = null
    private var bound = false

    private lateinit var tvCaller: TextView
    private lateinit var tvCallState: TextView
    private lateinit var tvTimer: TextView
    private lateinit var btnAnswer: TextView
    private lateinit var btnSpeaker: TextView
    private lateinit var btnHangup: TextView
    private lateinit var btnShowPhone: TextView
    private lateinit var tvHint: TextView
    private lateinit var tvTrack: TextView
    private lateinit var tvTrackArtist: TextView
    private lateinit var tvAudioState: TextView
    private lateinit var ivCover: ImageView
    private lateinit var barsBox: LinearLayout

    private var accent = Themes.DEFAULT_ACCENT
    private val bars = ArrayList<View>()
    private var anim: ValueAnimator? = null
    private var barBase = 4
    private var barAmp = 6
    private var lastCover: Bitmap? = null

    private val dp: Float get() = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()
    private val ui = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 500)
        }
    }

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) {
            val s = (b as PlaybackService.LocalBinder).get()
            svc = s
            bound = true
            s.listener = this@CallScreenActivity
            render()
        }

        override fun onServiceDisconnected(n: ComponentName?) {
            svc = null
            bound = false
        }
    }

    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(L.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        accent = Themes.accent(this)
        setContentView(R.layout.activity_call)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        window.statusBarColor = Themes.bgStyle(this).end
        window.navigationBarColor = Themes.bgStyle(this).end

        val root = findViewById<View>(R.id.callRoot)
        root.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(Themes.bgStyle(this).start, Themes.bgStyle(this).end)
        )

        tvCaller = findViewById(R.id.tvCaller)
        tvCallState = findViewById(R.id.tvCallState)
        tvTimer = findViewById(R.id.tvTimer)
        btnAnswer = findViewById(R.id.btnAnswer)
        btnSpeaker = findViewById(R.id.btnSpeaker)
        btnHangup = findViewById(R.id.btnHangup)
        btnShowPhone = findViewById(R.id.btnShowPhone)
        tvHint = findViewById(R.id.tvHint)
        tvTrack = findViewById(R.id.tvTrack)
        tvTrackArtist = findViewById(R.id.tvTrackArtist)
        tvAudioState = findViewById(R.id.tvAudioState)
        ivCover = findViewById(R.id.ivCover)
        barsBox = findViewById(R.id.barsBox)

        val display = Fonts.display(this)
        val legible = Fonts.legible(this)
        tvCaller.typeface = display
        tvTimer.typeface = display
        tvCallState.typeface = legible
        tvTrack.typeface = legible
        tvTrackArtist.typeface = legible
        tvAudioState.typeface = legible
        btnHangup.typeface = legible
        btnAnswer.typeface = legible
        btnSpeaker.typeface = legible
        btnShowPhone.typeface = legible
        tvHint.typeface = legible
        tvCaller.setTextColor(accent)
        tvCallState.setTextColor(accent)
        tvTimer.setTextColor(0xFFD4DBE5.toInt())
        findViewById<ImageView>(R.id.ivAvatar).imageTintList =
            android.content.res.ColorStateList.valueOf(accent)
        (findViewById<View>(R.id.btnHangup).background as? GradientDrawable)?.setColor(0xFFE53935.toInt())

        stylePill(btnAnswer, accent)
        stylePill(btnSpeaker, accent)
        stylePill(btnShowPhone, 0xFFD4DBE5.toInt())
        tvHint.text = L.t("chiudi = termina la chiamata e torna alla musica")

        btnHangup.setOnClickListener {
            svc?.endCall()
            svc?.openPlayer()
            finish()
        }
        btnAnswer.setOnClickListener { svc?.acceptCall() }
        btnSpeaker.setOnClickListener {
            svc?.toggleSpeaker()
            render()
        }
        btnShowPhone.setOnClickListener {
            svc?.dismissCallScreen()
            finish()
        }
        findViewById<View>(R.id.btnDismiss).setOnClickListener {
            svc?.dismissCallScreen()
            finish()
        }

        buildBars()
        startAnim()

        val i = Intent(this, PlaybackService::class.java)
        startService(i)
        bindService(i, conn, Context.BIND_AUTO_CREATE)
    }

    private fun stylePill(v: TextView, color: Int) {
        v.setTextColor(color)
        v.background = GradientDrawable().apply {
            cornerRadius = px(28).toFloat()
            setColor(alpha(color, 0.16f))
            setStroke(px(1).coerceAtLeast(1), alpha(color, 0.65f))
        }
    }

    private fun buildBars() {
        bars.clear()
        repeat(5) {
            val b = View(this).apply {
                background = GradientDrawable().apply {
                    cornerRadius = px(2).toFloat()
                    setColor(accent)
                }
            }
            bars.add(b)
            barsBox.addView(b, LinearLayout.LayoutParams(px(4), px(barBase)).apply {
                marginStart = px(2)
                marginEnd = px(2)
            })
        }
        val label = TextView(this).apply {
            text = L.t("  AUDIO IN PAUSA")
            setTextColor(0xFFD4DBE5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Fonts.legible(this@CallScreenActivity)
            letterSpacing = 0.08f
        }
        barsBox.addView(label)
    }

    private fun startAnim() {
        anim?.cancel()
        anim = ValueAnimator.ofFloat(0f, (2 * Math.PI).toFloat()).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { a ->
                val phase = a.animatedValue as Float
                bars.forEachIndexed { i, v ->
                    val h = barBase + (barAmp * (0.5f + 0.5f * sin(phase + i * 0.8f))).toInt()
                    v.layoutParams = (v.layoutParams as LinearLayout.LayoutParams).apply {
                        height = px(h.coerceAtLeast(3))
                    }
                }
            }
            start()
        }
    }

    override fun onStart() {
        super.onStart()
        ui.post(tick)
    }

    override fun onStop() {
        ui.removeCallbacks(tick)
        super.onStop()
    }

    override fun onDestroy() {
        anim?.cancel()
        anim = null
        svc?.listener = null
        try { unbindService(conn) } catch (e: Exception) { }
        super.onDestroy()
    }

    /** Indietro = mostra la schermata del telefono, senza terminare la chiamata. */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        svc?.dismissCallScreen()
        finish()
    }

    override fun onPlaybackChanged() = render()

    private fun render() {
        val s = svc ?: return
        if (bound && !s.inCallNow) {
            finish()
            return
        }
        if (s.inCallNow && bound && !isFinishing) {
            val label = CallInfo.label(this)
            tvCaller.text = label ?: ""
            tvCaller.visibility = if (label.isNullOrBlank()) View.GONE else View.VISIBLE
            tvCallState.text = if (s.ringingNow) L.t("CHIAMATA IN ARRIVO") else L.t("CHIAMATA IN CORSO")
            tvTimer.text = if (s.ringingNow) "" else fmt(System.currentTimeMillis() - s.callStartedAtMs)
            btnAnswer.visibility = if (s.ringingNow) View.VISIBLE else View.GONE
            btnSpeaker.visibility = if (s.speakerAvailable) View.VISIBLE else View.GONE
            btnSpeaker.text = if (s.speakerOn) L.t("VIVAVOCE  ON") else L.t("VIVAVOCE")
        }

        val t = s.current
        tvTrack.text = t?.title ?: L.t("Nessun brano")
        tvTrackArtist.text = t?.let {
            it.artist.takeIf { a -> a.isNotBlank() } ?: Library.folderLabel(it.folder, null)
        } ?: ""
        if (s.cover !== lastCover) {
            lastCover = s.cover
            val c = s.cover
            if (c != null) {
                ivCover.setPadding(0, 0, 0, 0)
                ivCover.setImageBitmap(c)
            } else {
                ivCover.setPadding(px(18), px(18), px(18), px(18))
                ivCover.setImageResource(R.drawable.ic_note)
            }
        }
        if (s.playing) {
            barBase = 10
            barAmp = 14
            tvAudioState.text = L.t("CHIAMATA IN CORSO · AUDIO ABBASSATO")
        } else {
            barBase = 4
            barAmp = 6
            tvAudioState.text = L.t("CHIAMATA IN CORSO · AUDIO IN PAUSA")
        }
    }

    private fun fmt(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }

    private fun alpha(color: Int, a: Float): Int =
        (color and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)
}
