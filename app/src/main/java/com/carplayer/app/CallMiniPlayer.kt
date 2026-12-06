package com.carplayer.app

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
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min

/**
 * Barra compatta del player disegnata **sopra le altre app**.
 *
 * Serve quando l'autoradio apre a tutto schermo la sua schermata del telefono
 * (chiamata o vocale in corso): senza questa barra il player sparisce sotto e non
 * si vede più né il brano né i comandi. La barra mostra copertina, titolo, autore,
 * precedente, play/pausa, successivo e il tasto APRI per tornare al player.
 *
 * Richiede il permesso «Visualizza sopra altre app» (SYSTEM_ALERT_WINDOW): se manca,
 * [canShow] è falso e la barra non viene creata (nessun errore).
 */
class CallMiniPlayer(private val svc: PlaybackService) {

    private val wm = svc.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var win: View? = null
    private var tvTitle: TextView? = null
    private var tvArtist: TextView? = null
    private var ivCover: ImageView? = null
    private var btnPlay: ImageButton? = null
    private var btnAnswer: TextView? = null
    private var accentColor = Themes.DEFAULT_ACCENT

    private val dp: Float get() = svc.resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    val visible: Boolean get() = win != null

    fun canShow(): Boolean = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(svc)

    fun show() {
        if (win != null || !canShow()) return
        val accent = Themes.accent(svc)
        accentColor = accent
        val bg = Themes.bgStyle(svc).end

        val bar = LinearLayout(svc).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(8), px(8), px(8))
            background = GradientDrawable().apply {
                cornerRadius = px(14).toFloat()
                setColor(alpha(bg, 0.96f))
                setStroke(px(1).coerceAtLeast(1), alpha(accent, 0.55f))
            }
            elevation = px(8).toFloat()
        }

        ivCover = ImageView(svc).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setImageResource(R.drawable.ic_note)
            setPadding(px(12), px(12), px(12), px(12))
            background = GradientDrawable().apply {
                cornerRadius = px(9).toFloat()
                setColor(alpha(accent, 0.22f))
            }
        }
        bar.addView(ivCover, LinearLayout.LayoutParams(px(52), px(52)))

        val texts = LinearLayout(svc).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), 0, px(8), 0)
        }
        tvTitle = TextView(svc).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        tvArtist = TextView(svc).apply {
            setTextColor(0xFF9AA3AF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        texts.addView(tvTitle)
        texts.addView(tvArtist)
        bar.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // come il banner di Google Maps: rispondi alla chiamata in arrivo…
        btnAnswer = pill("RISPONDI", accent) { svc.acceptCall() }
        bar.addView(btnAnswer)

        btnPlay = icon(R.drawable.ic_play, 46, accent) { svc.togglePlay() }
        bar.addView(btnPlay)

        // …e chiudi quella in corso (o rifiuta se sta squillando)
        bar.addView(pill("CHIUDI", 0xFFFF5A5A.toInt()) { svc.endCall() })

        val open = TextView(svc).apply {
            text = "APRI"
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f
            setPadding(px(14), px(10), px(14), px(10))
            background = GradientDrawable().apply {
                cornerRadius = px(22).toFloat()
                setColor(alpha(accent, 0.18f))
                setStroke(px(1).coerceAtLeast(1), alpha(accent, 0.7f))
            }
            setOnClickListener { svc.openPlayer() }
        }
        bar.addView(open)

        val close = TextView(svc).apply {
            text = "\u2715"
            setTextColor(0xFF9AA3AF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(px(12), px(10), px(10), px(10))
            setOnClickListener { hide() }
        }
        bar.addView(close)

        val screen = svc.resources.displayMetrics
        val width = min((screen.widthPixels * 0.92f).toInt(), px(720)).coerceAtLeast(px(320))
        val type = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = px(8)
        }
        win = try {
            wm.addView(bar, params)
            bar
        } catch (e: Exception) {
            null
        }
        update()
    }

    /** Aggiorna lo stato della chiamata, il brano e il play (chiamata dal servizio). */
    fun update(ringing: Boolean = false) {
        if (win == null) return
        val t = svc.current
        tvTitle?.text = t?.title ?: "CarPlayer"
        // al posto dell'autore: lo stato della chiamata, come nel banner di Maps
        tvArtist?.text = if (ringing) "CHIAMATA IN ARRIVO" else "CHIAMATA IN CORSO"
        tvArtist?.setTextColor(if (ringing) accentColor else 0xFFD4DBE5.toInt())
        btnAnswer?.visibility = if (ringing) View.VISIBLE else View.GONE
        btnPlay?.setImageResource(if (svc.playing) R.drawable.ic_pause else R.drawable.ic_play)
        val c = svc.cover
        if (c != null) {
            ivCover?.setPadding(0, 0, 0, 0)
            ivCover?.setImageBitmap(c)
        }
    }

    fun hide() {
        val v = win ?: return
        win = null
        try {
            wm.removeView(v)
        } catch (e: Exception) { }
    }

    /** Tastino con etichetta (RISPONDI, CHIUDI) nel colore indicato. */
    private fun pill(label: String, color: Int, tap: () -> Unit): TextView =
        TextView(svc).apply {
            text = label
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply {
                cornerRadius = px(22).toFloat()
                setColor(alpha(color, 0.18f))
                setStroke(px(1).coerceAtLeast(1), alpha(color, 0.7f))
            }
            setOnClickListener { tap() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = px(4)
                marginEnd = px(4)
            }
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
