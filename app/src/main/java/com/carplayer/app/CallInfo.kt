package com.carplayer.app

import android.content.Context

/**
 * Chi sta chiamando, ricavato dalla notifica di chiamata del sistema.
 *
 * Un'app normale non può leggere il numero della chiamata in corso (serve essere il
 * dialer di sistema): l'unica via è la notifica che il telefono/telecom pubblica,
 * leggibile solo se l'utente concede «Accesso alle notifiche». Se non c'è, la
 * schermata mostra solo «chiamata in corso», senza numeri inventati.
 */
object CallInfo {

    @Volatile
    private var caller: String? = null

    @Volatile
    private var sourcePkg: String? = null

    /** Testi generici che non sono un nome né un numero. */
    private val generic = setOf(
        "chiamata in corso", "chiamata in arrivo", "in chiamata", "chiamata",
        "telefono", "phone", "calling", "incoming call", "chiamata whatsapp"
    )

    fun set(pkg: String?, title: String?, text: String?) {
        val t = clean(title)
        val x = clean(text)
        val candidate = when {
            t != null && !isGeneric(t) -> t
            x != null && !isGeneric(x) -> x.substringBefore("·").trim().takeIf {
                it.isNotEmpty() && !isGeneric(it)
            }
            else -> null
        }
        if (candidate != null) {
            caller = candidate
            sourcePkg = pkg
        }
    }

    fun clear(pkg: String?) {
        if (sourcePkg == null || sourcePkg == pkg) {
            caller = null
            sourcePkg = null
        }
    }

    /**
     * Nome o numero da mostrare, oppure null quando non c'è o quando è lo stesso
     * numero dell'autoradio (durante i vocali la schermata del telefono mostra il
     * proprio numero: non ha senso ripeterlo).
     */
    fun label(c: Context): String? {
        val r = caller ?: return null
        val self = Prefs.str(c, "selfNumber", null)
        if (!self.isNullOrBlank()) {
            val a = digits(r)
            val b = digits(self)
            if (a.isNotEmpty() && a == b) return null
        }
        return r
    }

    private fun clean(s: String?): String? {
        val v = s?.trim()?.trim('.', ',', ':', '-', '·')?.trim()
        return if (v.isNullOrEmpty()) null else v
    }

    private fun isGeneric(s: String) = s.lowercase() in generic

    private fun digits(s: String) = s.filter { it.isDigit() }
}
