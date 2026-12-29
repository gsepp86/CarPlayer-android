package com.carplayer.app

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sincronizzazione delle impostazioni condivise fra CarPlayer e
 * CarLauncherCP: «Disattiva chiamate (solo musica Bluetooth)» e «Audio
 * telefono nelle casse». Stesso protocollo nelle due app.
 *
 * Come funziona:
 * - Ogni app espone un ContentProvider (autorità «<package>.sync») che
 *   accetta letture e scritture SOLO dal package dell'app gemella (verifica
 *   dell'UID chiamante: un'altra app non può fingere di essere la gemella).
 *   Niente permesso signature: le due app possono avere chiavi di firma
 *   diverse, e un permesso signature definito da entrambe smetterebbe di
 *   funzionare in quel caso.
 * - Quando l'utente cambia un interruttore qui, il nuovo valore (con
 *   timestamp) viene salvato e inviato subito alla gemella con call("set"):
 *   la gemella lo salva e ne applica l'effetto vero.
 * - All'avvio e all'apertura delle impostazioni si rilegge lo stato della
 *   gemella (riconciliazione): se un invio è andato perso perché l'altra
 *   app era chiusa/sospesa dall'autoradio, vince comunque il cambiamento
 *   più recente (last-write-wins per singola impostazione, niente rimbalzi:
 *   applicare un valore ricevuto non lo reinvia).
 * - Se la gemella non è installata, o è una versione vecchia senza questo
 *   protocollo, tutto resta locale come prima: nessun errore, nessuna
 *   attesa. La riga in impostazioni dice in che stato siamo.
 * - Prima sincronizzazione (valori salvati dalle versioni vecchie, senza
 *   timestamp): se le due app sono in disaccordo vince il valore diverso
 *   da quello di serie, perché è quello che qualcuno ha scelto apposta.
 *
 * Non sincronizzabile: il permesso di sistema «Visualizza sopra altre app»
 * per l'overlay del vocale. Android lo concede app per app: va concesso una
 * volta in ciascuna, come già spiegato nelle impostazioni.
 */
object SincronizzazioneCP {

    const val KEY_HFP = "hfpOff"
    const val KEY_AUDIO = "audioTelefono"

    private const val TWIN_PACKAGE = "com.carlaunchercp"
    private const val TWIN_AUTHORITY = "com.carlaunchercp.sync"
    private const val TWIN_NAME = "CarLauncherCP"

    // Stato per la riga diagnostica in impostazioni.
    const val STATO_SCONOSCIUTO = 0
    const val STATO_SINCRONIZZATO = 1
    const val STATO_GEMELLA_VECCHIA = 2
    const val STATO_GEMELLA_ASSENTE = 3

    @Volatile
    var stato: Int = STATO_SCONOSCIUTO
        private set

    private val ui = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val reconciling = AtomicBoolean(false)
    @Volatile private var lastReconcileAt = 0L

    /** Avvisato (sul thread principale) quando stato o valori sincronizzati cambiano. */
    fun addListener(l: () -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyListeners() {
        ui.post { for (l in listeners) try { l() } catch (e: Exception) { } }
    }

    fun twinInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(TWIN_PACKAGE, 0)
        true
    } catch (e: Exception) {
        false
    }

    /** Riga discreta in impostazioni > Telefono Bluetooth. */
    fun statusText(ctx: Context): String = when {
        !twinInstalled(ctx) ->
            L.t("Sincronizzazione: ") + TWIN_NAME + L.t(" non è installata, ") +
                L.t("queste impostazioni valgono solo in CarPlayer.")
        stato == STATO_SINCRONIZZATO ->
            L.t("Sincronizzato con ") + TWIN_NAME + L.t(": cambiando questi interruttori ") +
                L.t("qui cambiano anche là, e viceversa. Il permesso overlay ") +
                L.t("resta da concedere in ciascuna app.")
        stato == STATO_GEMELLA_VECCHIA ->
            TWIN_NAME + L.t(" è installata ma è una versione senza ") +
                L.t("sincronizzazione: aggiorna anche quella per allineare ") +
                L.t("questi interruttori. Intanto valgono solo qui.")
        else ->
            L.t("Sincronizzazione con ") + TWIN_NAME + L.t(": verifica in corso…")
    }

    // ------------------------------------------------------------ valori locali

    /**
     * Dove vive ciascuna impostazione in questa app: file preferenze, chiave
     * del valore, valore di serie. Il timestamp sta nello stesso file.
     */
    private fun prefsFile(key: String): String = when (key) {
        KEY_HFP -> "telefono_bluetooth"
        else -> "audio_telefono"
    }

    private fun defaultValue(key: String): Boolean = key == KEY_AUDIO

    private fun tsKey(key: String): String = "sync_ts_$key"

    /** Valore locale e suo timestamp (0 = salvato prima della sincronizzazione). */
    fun localValue(ctx: Context, key: String): Pair<Boolean, Long> {
        val p = ctx.getSharedPreferences(prefsFile(key), Context.MODE_PRIVATE)
        val v = try {
            p.getBoolean(key, defaultValue(key))
        } catch (e: Exception) {
            defaultValue(key)
        }
        val ts = try {
            p.getLong(tsKey(key), 0L)
        } catch (e: Exception) {
            0L
        }
        return v to ts
    }

    /** Salva valore + timestamp insieme, in modo sincrono (l'auto può spegnersi). */
    private fun stampLocal(ctx: Context, key: String, value: Boolean, ts: Long) {
        ctx.getSharedPreferences(prefsFile(key), Context.MODE_PRIVATE)
            .edit().putBoolean(key, value).putLong(tsKey(key), ts).commit()
    }

    /**
     * L'utente ha cambiato l'interruttore in QUESTA app e il cambiamento è
     * stato confermato: salva valore + timestamp e lo invia alla gemella.
     * Da chiamare solo per cambiamenti veri dell'utente, non per
     * riapplicazioni automatiche dello stesso valore.
     */
    fun recordLocalChange(ctx: Context, key: String, value: Boolean) {
        val (_, oldTs) = localValue(ctx, key)
        val ts = maxOf(System.currentTimeMillis(), oldTs + 1)
        stampLocal(ctx, key, value, ts)
        pushAsync(ctx.applicationContext, key, value, ts)
    }

    /**
     * Valore arrivato dalla gemella (o vinto in riconciliazione): lo salva e
     * ne applica l'effetto vero. Non lo reinvia: niente loop di rimbalzo.
     */
    fun applyRemote(ctx: Context, key: String, value: Boolean, ts: Long) {
        stampLocal(ctx, key, value, ts)
        if (key == KEY_AUDIO) {
            // Effetto subito: avvia/ferma rilevamento, overlay, volume.
            AudioTelefono.applySynced(ctx, value)
        }
        // Per «Disattiva chiamate» l'effetto sul vivavoce lo ha già applicato
        // l'app dove l'utente ha toccato l'interruttore; qui basta allineare
        // la preferenza (così all'avvio non si riapplica il valore vecchio)
        // e avvisare la schermata: se è aperta e il valore è attivo, il
        // manager riapplica lo scollegamento per sicurezza.
        notifyListeners()
    }

    // ------------------------------------------------------------ comunicazione

    private fun pushAsync(ctx: Context, key: String, value: Boolean, ts: Long) {
        Thread {
            val ok = push(ctx, key, value, ts)
            stato = when {
                ok -> STATO_SINCRONIZZATO
                twinInstalled(ctx) -> STATO_GEMELLA_VECCHIA
                else -> STATO_GEMELLA_ASSENTE
            }
            notifyListeners()
        }.start()
    }

    /** Invio sincrono alla gemella. False se assente/vecchia/bloccata. */
    private fun push(ctx: Context, key: String, value: Boolean, ts: Long): Boolean {
        if (!twinInstalled(ctx)) return false
        return try {
            val extras = Bundle().apply {
                putBoolean("value", value)
                putLong("ts", ts)
            }
            ctx.contentResolver.call(
                Uri.parse("content://$TWIN_AUTHORITY"), "set", key, extras
            ) != null
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Riconciliazione: rilegge i valori della gemella e allinea le due app
     * sul cambiamento più recente. Da chiamare all'avvio e all'apertura
     * delle impostazioni; gira in background e non blocca mai la schermata.
     */
    fun reconcileAsync(ctx: Context, force: Boolean = false) {
        val appCtx = ctx.applicationContext
        // Non svegliare il processo della gemella a ogni ritorno in primo
        // piano: al massimo una volta al minuto, salvo apertura impostazioni.
        val now = System.currentTimeMillis()
        if (!force && now - lastReconcileAt < 60_000L) return
        if (!reconciling.compareAndSet(false, true)) return
        lastReconcileAt = now
        Thread {
            try {
                reconcile(appCtx)
            } catch (e: Exception) {
                // Mai far cadere l'app per la sincronizzazione.
            } finally {
                reconciling.set(false)
                notifyListeners()
            }
        }.start()
    }

    private fun reconcile(ctx: Context) {
        if (!twinInstalled(ctx)) {
            stato = STATO_GEMELLA_ASSENTE
            return
        }
        val cursor = try {
            ctx.contentResolver.query(
                Uri.parse("content://$TWIN_AUTHORITY/settings"),
                null, null, null, null
            )
        } catch (e: Exception) {
            null
        }
        if (cursor == null) {
            stato = STATO_GEMELLA_VECCHIA
            return
        }
        var answered = false
        cursor.use { c ->
            val kIdx = c.getColumnIndex("key")
            val vIdx = c.getColumnIndex("value")
            val tIdx = c.getColumnIndex("ts")
            if (kIdx < 0 || vIdx < 0 || tIdx < 0) {
                stato = STATO_GEMELLA_VECCHIA
                return
            }
            while (c.moveToNext()) {
                val key = c.getString(kIdx)
                if (key != KEY_HFP && key != KEY_AUDIO) continue
                val twinValue = c.getInt(vIdx) != 0
                val twinTs = c.getLong(tIdx)
                if (!validTs(twinTs)) continue
                answered = true
                val (localVal, localTs) = localValue(ctx, key)
                when {
                    twinTs > localTs -> applyRemote(ctx, key, twinValue, twinTs)
                    localTs > twinTs -> push(ctx, key, localVal, localTs)
                    localVal != twinValue && localTs == 0L -> {
                        // Prima sincronizzazione, valori vecchi in
                        // disaccordo: vince quello diverso dal valore di
                        // serie (scelto apposta da qualcuno), e si timbra
                        // in entrambe le app.
                        val winner = !defaultValue(key)
                        val ts = System.currentTimeMillis()
                        if (localVal != winner) applyRemote(ctx, key, winner, ts)
                        else stampLocal(ctx, key, winner, ts)
                        push(ctx, key, winner, ts)
                    }
                    // Stesso timestamp ma valori diversi (es. permesso
                    // negato in una app): si tiene il valore locale finché
                    // l'utente non tocca un interruttore.
                    else -> Unit
                }
            }
        }
        stato = if (answered) STATO_SINCRONIZZATO else STATO_GEMELLA_VECCHIA
    }

    /** Timestamp sensato: non negativo e non da un futuro lontano (dati guasti). */
    fun validTs(ts: Long): Boolean =
        ts >= 0L && ts <= System.currentTimeMillis() + 24L * 60 * 60 * 1000

    /** Solo l'app gemella (o noi stessi) può leggere/scrivere i valori. */
    fun callerAllowed(ctx: Context): Boolean {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return true
        val packages = try {
            ctx.packageManager.getPackagesForUid(uid)
        } catch (e: Exception) {
            null
        } ?: return false
        return packages.contains(TWIN_PACKAGE)
    }
}

/**
 * Provider esposto alla sola app gemella (controllo in
 * [SincronizzazioneCP.callerAllowed]). La sua esistenza risveglia il
 * processo anche se l'app era chiusa, così il cambiamento arriva subito;
 * se l'app è stata forzata a chiudersi da Android, ci pensa la
 * riconciliazione alla prossima apertura.
 */
class SincronizzazioneProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        if (!SincronizzazioneCP.callerAllowed(ctx)) return null
        val cursor = MatrixCursor(arrayOf("key", "value", "ts"))
        for (key in listOf(SincronizzazioneCP.KEY_HFP, SincronizzazioneCP.KEY_AUDIO)) {
            val (value, ts) = SincronizzazioneCP.localValue(ctx, key)
            cursor.addRow(arrayOf<Any>(key, if (value) 1 else 0, ts))
        }
        return cursor
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (!SincronizzazioneCP.callerAllowed(ctx)) return null
        if (method != "set") return null
        val key = arg ?: return null
        if (key != SincronizzazioneCP.KEY_HFP && key != SincronizzazioneCP.KEY_AUDIO) {
            return null
        }
        if (extras == null || !extras.containsKey("value") || !extras.containsKey("ts")) {
            return null
        }
        val value = extras.getBoolean("value")
        val ts = extras.getLong("ts")
        if (ts <= 0L || !SincronizzazioneCP.validTs(ts)) return null
        val (localVal, localTs) = SincronizzazioneCP.localValue(ctx, key)
        val applied = when {
            ts > localTs -> {
                SincronizzazioneCP.applyRemote(ctx, key, value, ts)
                true
            }
            // Stesso istante, stesso valore: già allineati.
            ts == localTs && value == localVal -> true
            else -> false
        }
        return Bundle().apply { putBoolean("applied", applied) }
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
