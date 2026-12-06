package com.carplayer.app

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min
import kotlin.math.sin

/**
 * Pannello laterale del player disegnato **sopra le altre app**.
 *
 * Serve quando l'autoradio apre a tutto schermo la sua schermata del telefono
 * (chiamata o vocale in corso): il pannello resta incollato al **bordo sinistro**,
 * quindi il centro dello schermo (contatto, numero, tasti del telefono) resta
 * libero e senza sovrapposizioni. Mostra copertina, brano, lo stato della chiamata,
 * un'animazione che indica che la musica è in pausa e i comandi.
 *
 * Richiede il permesso «Visualizza sopra altre app» (SYSTEM_ALERT_WINDOW): se manca,
 * [canShow] è falso e il pannello non viene creato (nessun errore).
 */
class CallMiniPlayer(private val svc: PlaybackService) {

    private val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var win: View? = null
    private var tvTitle: TextView? = null
    private var tvArtist: TextView? = null
    private var tvStatus: TextView? = null
    private var tvState: TextView? = null
    private var ivCover: ImageView? = null
    private var btnPlay: ImageButton? = null
    private var btnAnswer: TextView? = null
    private var btnEnd: TextView? = null
    private var accentColor = Themes.DEFAULT_ACCENT

    private val bars = ArrayList<View>()
    private var anim: ValueAnimator? = null
    private var barBase = 4
    private var barAmp = 6

    private val dp: Float get() = svc.resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    val visible: Boolean get() = win != null

    fun canShow(): Boolean = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(svc)

    fun show() {
        if (win != null || !canShow()) return
        val accent = Themes.accent(svc)
        accentColor = accent
        val bg = Themes.bgStyle(svc).end
        val screen = svc.resources.displayMetrics
        // schermi bassi (autoradio 1024x600 con densità alta): tutto più compatto
        val compact = screen.heightPixels / dp < 380f
        val pad = if (compact) 10 else 14
        val cover = if (compact) 40 else 54

        val card = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(px(pad), px(pad), px(pad), px(pad))
            background = GradientDrawable().apply {
                cornerRadius = px(16).toFloat()
                setColor(alpha(bg, 0.97f))
                setStroke(px(1).coerceAtLeast(1), alpha(accent, 0.55f))
            }
            elevation = px(8).toFloat()
        }

        ivCover = ImageView(svc).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.ic_note)
            setPadding(px(10), px(10), px(10), px(10))
            background = GradientDrawable().apply {
                cornerRadius = px(10).toFloat()
                setColor(alpha(accent, 0.22f))
            }
        }
        card.addView(ivCover, LinearLayout.LayoutParams(px(cover), px(cover)))

        tvTitle = TextView(svc).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (compact) 14f else 16f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(0, px(8), 0, 0)
        }
        card.addView(tvTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        tvArtist = TextView(svc).apply {
            setTextColor(0xFF9AA3AF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(0, px(2), 0, 0)
        }
        card.addView(tvArtist, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // stato della chiamata (sostituisce quello che diceva la barra in alto)
        tvStatus = TextView(svc).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            gravity = Gravity.CENTER
            setPadding(0, px(6), 0, 0)
        }
        card.addView(tvStatus)

        // animazione: barrette basse che «respirano» = riproduzione sospesa
        val animRow = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, px(8), 0, 0)
        }
        bars.clear()
        repeat(4) { i ->
            val b = View(svc).apply {
                background = GradientDrawable().apply {
                    cornerRadius = px(2).toFloat()
                    setColor(accent)
                }
            }
            val lp = LinearLayout.LayoutParams(px(4), px(barBase)).apply {
                marginStart = px(2)
                marginEnd = px(2)
            }
            bars.add(b)
            animRow.addView(b, lp)
            b.tag = i
        }
        tvState = TextView(svc).apply {
            setTextColor(0xFFD4DBE5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            setPadding(px(8), 0, 0, 0)
        }
        animRow.addView(tvState)
        card.addView(animRow)

        val controls = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(10), 0, 0)
        }

        btnPlay = icon(R.drawable.ic_play, if (compact) 38 else 44, accent) { svc.togglePlay() }
        controls.addView(btnPlay)

        val open = TextView(svc).apply {
            text = "APRI"
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            gravity = Gravity.CENTER
            setPadding(px(12), px(9), px(12), px(9))
            background = GradientDrawable().apply {
                cornerRadius = px(20).toFloat()
                setColor(alpha(accent, 0.18f))
                setStroke(px(1).coerceAtLeast(1), alpha(accent, 0.7f))
            }
            setOnClickListener { svc.openPlayer() }
        }
        controls.addView(open, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = px(4)
            marginEnd = px(4)
        })

        controls.addView(TextView(svc).apply {
            text = "\u2715"
            setTextColor(0xFF9AA3AF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
            setPadding(px(8), px(4), px(4), px(4))
            setOnClickListener { hide() }
        })
        card.addView(controls)

        btnAnswer = pill("RISPONDI", accent) { svc.acceptCall() }
        card.addView(btnAnswer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = px(8)
        })

        btnEnd = pill("CHIUDI", 0xFFFF5A5A.toInt()) { svc.endCall() }
        card.addView(btnEnd, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = px(6)
        })

        val panelW = min((screen.widthPixels * 0.30f).toInt(), px(260)).coerceAtLeast(px(150))
        val type = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            panelW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            // bordo sinistro, centrato in altezza: il centro dello schermo resta libero
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            x = px(6)
        }
        win = try {
            wm.addView(card, params)
            card
        } catch (e: Exception) {
            null
        }
        startAnim()
        update()
    }

    /** Aggiorna lo stato della chiamata, il brano e il play (chiamata dal servizio). */
    fun update(ringing: Boolean = false) {
        if (win == null) return
        val t = svc.current
        tvTitle?.text = t?.title ?: "CarPlayer"
        tvArtist?.text = t?.let {
            it.artist.takeIf { a -> a.isNotBlank() } ?: Library.label(it.folder)
        } ?: "Musica"
        tvStatus?.text = if (ringing) "CHIAMATA IN ARRIVO" else "CHIAMATA IN CORSO"
        tvStatus?.setTextColor(if (ringing) accentColor else 0xFFD4DBE5.toInt())
        btnAnswer?.visibility = if (ringing) View.VISIBLE else View.GONE
        btnEnd?.text = if (ringing) "RIFIUTA" else "CHIUDI"
        btnPlay?.setImageResource(if (svc.playing) R.drawable.ic_pause else R.drawable.ic_play)
        // pausa = barrette basse e lente, riproduzione = più alte
        if (svc.playing) {
            barBase = 10
            barAmp = 14
            tvState?.text = "IN RIPRODUZIONE"
        } else {
            barBase = 4
            barAmp = 6
            tvState?.text = "IN PAUSA"
        }
        val c = svc.cover
        if (c != null) {
            ivCover?.setPadding(0, 0, 0, 0)
            ivCover?.setImageBitmap(c)
        }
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
                    val h = barBase + (barAmp * (0.5f + 0.5f * sin(phase + i * 0.9f))).toInt()
                    v.layoutParams = (v.layoutParams as LinearLayout.LayoutParams).apply {
                        height = px(h.coerceAtLeast(3))
                    }
                }
            }
            start()
        }
    }

    fun hide() {
        val v = win ?: return
        win = null
        anim?.cancel()
        anim = null
        try {
            wm.removeView(v)
        } catch (e: Exception) { }
    }

    /** Tastino con etichetta (RISPONDI, CHIUDI) nel colore indicato. */
    private fun pill(label: String, color: Int, tap: () -> Unit): TextView =
        TextView(svc).apply {
            text = label
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            setPadding(px(8), px(9), px(8), px(9))
            background = GradientDrawable().apply {
                cornerRadius = px(20).toFloat()
                setColor(alpha(color, 0.18f))
                setStroke(px(1).coerceAtLeast(1), alpha(color, 0.7f))
            }
            setOnClickListener { tap() }
        }

    private fun icon(res: Int, size: Int, tint: Int, tap: () -> Unit): ImageButton =
        ImageButton(svc).apply {
            setImageResource(res)
            imageTintList = ColorStateList.valueOf(tint)
            background = null
            scaleType = ImageView.ScaleType.FIT_CENTER
            minimumWidth = 0
            minimumHeight = 0
            setPadding(px(6), px(6), px(6), px(6))
            setOnClickListener { tap() }
            layoutParams = LinearLayout.LayoutParams(px(size), px(size))
        }

    private fun alpha(color: Int, a: Float): Int =
        (color and 0x00FFFFFF) or ((a.coerceIn(0f, 1f) * 255).toInt() shl 24)
}
