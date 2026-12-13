package com.carplayer.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.lang.reflect.InvocationTargetException

/**
 * Funzione VOCALI, identica in CarPlayer e CarLauncherCP (stesso file, cambia
 * solo il package): scollega temporaneamente SOLO il profilo vivavoce (HFP)
 * verso il telefono collegato, lasciando attiva la musica Bluetooth (A2DP).
 * Così i vocali WhatsApp usano il microfono del telefono invece di quello
 * dell'autoradio. Il vivavoce si riattiva a mano dal pannello in alto o da
 * solo dopo 5 minuti.
 *
 * L'autoradio è il lato ricevente: il profilo giusto è HEADSET_CLIENT
 * (BluetoothHfpClient), nascosto nelle API pubbliche, quindi costanti e
 * metodi si leggono via reflection. Prima si imposta la policy FORBIDDEN
 * (altrimenti il sistema ricollega subito il vivavoce), poi disconnect.
 * Ripristino: policy ALLOWED + connect. A2DP non viene mai scollegato, il
 * Bluetooth non viene spento e nessun dispositivo viene dissociato.
 *
 * Se l'autoradio blocca queste chiamate (probabile: richiedono un permesso
 * di sistema), l'app lo dice con una diagnostica chiara invece di fingere
 * che abbia funzionato: il successo si dichiara solo dopo aver riletto lo
 * stato reale del profilo.
 */
class VocaliManager(
    private val activity: Activity,
    /** Aggiorna il tasto VOCALI in-app: attivo e/o operazione in corso. */
    private val onState: (active: Boolean, busy: Boolean) -> Unit
) {
    private val appCtx: Context = activity.applicationContext
    private val ui = Handler(Looper.getMainLooper())
    private val prefs = appCtx.getSharedPreferences("vocali", Context.MODE_PRIVATE)
    private val dp: Float get() = appCtx.resources.displayMetrics.density

    private var busy = false
    /** Vocali attivati da questa app (stato salvato, con scadenza). */
    private var ownActive = prefs.getBoolean(KEY_ACTIVE, false)
    /** Vivavoce già scollegato (es. dall'altra app) con telefono in A2DP. */
    private var externalActive = false

    private var hfpProxy: Any? = null
    private var hfpProfileUsed = -1
    private var hfpTriedFallback = false
    private var a2dpProxy: Any? = null
    private var a2dpProfileUsed = -1
    private var pendingOp: String? = null // "attiva" / "ripristina"
    private var pendingAfterPermission: String? = null
    private var initialSyncDone = false

    private var opDevice: BluetoothDevice? = null
    private var opBefore = -1
    private val opErrors = ArrayList<String>()
    private var verifyRetries = 0

    private var overlayView: View? = null
    private var overlayStatus: TextView? = null
    private var overlayDetail: TextView? = null
    private var overlayTransient = false

    // Costanti dei profili nascosti: lette dai campi veri di BluetoothProfile,
    // col valore AOSP solo come ripiego se il campo non esiste su questa radio.
    private val profileHeadsetClient = profileConst("HEADSET_CLIENT", 16)
    private val profileA2dpSink = profileConst("A2DP_SINK", 11)
    private val policyAllowed = profileConst("POLICY_ALLOWED", 100)
    private val policyForbidden = profileConst("POLICY_FORBIDDEN", 0)

    private fun profileConst(name: String, fallback: Int): Int = try {
        BluetoothProfile::class.java.getField(name).getInt(null)
    } catch (e: Exception) {
        fallback
    }

    private val adapter: BluetoothAdapter? by lazy {
        try {
            (appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (e: Exception) {
            null
        }
    }

    private val autoRestore = Runnable {
        if (ownActive && !busy) restore(auto = true)
    }
    private val overlayTick = Runnable { updateOverlayText() }
    private val proxyTimeout = Runnable { onProxyTimeout() }
    private val initialFallback = Runnable {
        // Il proxy HFP non è arrivato: mi fido dello stato salvato.
        if (!initialSyncDone && ownActive) {
            scheduleAutoRestore()
            showOverlay()
            notifyState()
        }
    }

    fun isActive(): Boolean = ownActive || externalActive

    /** Da chiamare all'avvio: prepara i profili e sistema eventuali ripristini pendenti. */
    fun start() {
        notifyState()
        requestA2dpProxy()
        requestHfpProxy()
        ui.postDelayed(initialFallback, 2500)
    }

    /** Da chiamare quando l'app torna in primo piano: riallinea lo stato reale. */
    fun refresh() {
        if (busy || hfpProxy == null) return
        syncWithRealState()
    }

    /** Tocco sul tasto VOCALI in-app: attiva, oppure riattiva il vivavoce. */
    fun toggle() {
        if (busy) return
        if (isActive()) restore(auto = false) else activate()
    }

    /** Chiusura vera dell'app: prova a riattivare il vivavoce e toglie il pannello. */
    fun onAppClosing() {
        hideOverlay()
        if (ownActive && !busy) restore(auto = false)
    }

    /** Ritorna true se il risultato dei permessi era quello dei VOCALI. */
    fun onPermissionResult(code: Int, res: IntArray): Boolean {
        if (code != REQ_BT) return false
        val op = pendingAfterPermission
        pendingAfterPermission = null
        val granted = res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            showDialog(
                "Permesso Bluetooth negato",
                "Senza il permesso «Dispositivi nelle vicinanze» (Bluetooth) non posso " +
                    "vedere il telefono collegato né scollegare il vivavoce.\n\n" +
                    "Puoi concederlo da Impostazioni > App > " + appName() +
                    " > Autorizzazioni, poi ripremere VOCALI."
            )
            return true
        }
        if (op == "attiva") activate() else if (op == "ripristina") restore(auto = false)
        return true
    }

    private fun appName(): String = try {
        appCtx.applicationInfo.loadLabel(appCtx.packageManager).toString()
    } catch (e: Exception) {
        "questa app"
    }

    private fun notifyState() = onState(isActive(), busy)

    private fun hasBtPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensureBtPermission(op: String): Boolean {
        if (hasBtPermission()) return true
        pendingAfterPermission = op
        try {
            activity.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
        } catch (e: Exception) {
            pendingAfterPermission = null
            showDialog(
                "Permesso Bluetooth mancante",
                "Serve il permesso Bluetooth per gestire il vivavoce del telefono collegato."
            )
        }
        return false
    }

    // ------------------------------------------------------------------ proxy

    private val hfpListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            hfpProxy = proxy
            hfpProfileUsed = profile
            ui.removeCallbacks(proxyTimeout)
            val op = pendingOp
            pendingOp = null
            when (op) {
                "attiva" -> doActivate()
                "ripristina" -> doRestore(auto = pendingAuto)
                else -> syncWithRealState()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == hfpProfileUsed) {
                hfpProxy = null
                hfpProfileUsed = -1
            }
        }
    }

    private val a2dpListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            a2dpProxy = proxy
            a2dpProfileUsed = profile
            if (!busy && hfpProxy != null) syncWithRealState()
        }

        override fun onServiceDisconnected(profile: Int) {
            a2dpProxy = null
            a2dpProfileUsed = -1
        }
    }

    private var pendingAuto = false

    private fun requestHfpProxy() {
        if (hfpProxy != null) return
        val ad = adapter ?: return
        val ok = try {
            ad.getProfileProxy(appCtx, hfpListener, profileHeadsetClient)
        } catch (e: Exception) {
            false
        }
        if (!ok && !hfpTriedFallback) {
            hfpTriedFallback = true
            try {
                ad.getProfileProxy(appCtx, hfpListener, BluetoothProfile.HEADSET)
            } catch (e: Exception) {
            }
        }
    }

    private fun requestA2dpProxy() {
        if (a2dpProxy != null) return
        val ad = adapter ?: return
        val ok = try {
            ad.getProfileProxy(appCtx, a2dpListener, profileA2dpSink)
        } catch (e: Exception) {
            false
        }
        if (!ok) {
            try {
                ad.getProfileProxy(appCtx, a2dpListener, BluetoothProfile.A2DP)
            } catch (e: Exception) {
            }
        }
    }

    /** Esegue l'operazione appena il proxy HFP è pronto, con attesa massima. */
    private fun withHfpProxy(op: String, auto: Boolean) {
        if (hfpProxy != null) {
            if (op == "attiva") doActivate() else doRestore(auto)
            return
        }
        pendingOp = op
        pendingAuto = auto
        requestHfpProxy()
        ui.removeCallbacks(proxyTimeout)
        ui.postDelayed(proxyTimeout, 3000)
    }

    private fun onProxyTimeout() {
        if (hfpProxy != null) return
        if (!hfpTriedFallback) {
            // HEADSET_CLIENT non risponde: provo il profilo HEADSET classico.
            hfpTriedFallback = true
            val ad = adapter
            val ok = try {
                ad?.getProfileProxy(appCtx, hfpListener, BluetoothProfile.HEADSET) == true
            } catch (e: Exception) {
                false
            }
            if (ok) {
                ui.postDelayed(proxyTimeout, 3000)
                return
            }
        }
        val op = pendingOp
        pendingOp = null
        busy = false
        notifyState()
        if (op != null) {
            opErrors.add("proxy profilo vivavoce (HEADSET_CLIENT/HEADSET): non disponibile")
            showDiagnostic(
                if (op == "attiva") "Vocali non attivati" else "Vivavoce non riattivato",
                null, -1, -1
            )
        }
    }

    // ------------------------------------------------------- lettura dispositivi

    private fun connectedDevices(proxy: Any?): List<BluetoothDevice> {
        if (proxy == null) return emptyList()
        return try {
            val r = proxy.javaClass.getMethod("getConnectedDevices").invoke(proxy)
            (r as? List<*>)?.filterIsInstance<BluetoothDevice>() ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    /**
     * Telefono collegato in A2DP (musica): solo dal profilo sink dell'autoradio.
     * Il profilo A2DP classico è il lato sorgente (cuffie ecc.), non il telefono.
     */
    private fun a2dpPhone(): BluetoothDevice? =
        if (a2dpProfileUsed == profileA2dpSink) connectedDevices(a2dpProxy).firstOrNull()
        else null

    private fun connectionState(proxy: Any?, device: BluetoothDevice): Int {
        if (proxy == null) return -1
        return try {
            val m = proxy.javaClass.getMethod(
                "getConnectionState", BluetoothDevice::class.java
            )
            (m.invoke(proxy, device) as? Int) ?: -1
        } catch (e: Exception) {
            if (connectedDevices(proxy).any { sameDevice(it, device) })
                BluetoothProfile.STATE_CONNECTED else BluetoothProfile.STATE_DISCONNECTED
        }
    }

    private fun sameDevice(a: BluetoothDevice, b: BluetoothDevice): Boolean =
        deviceAddress(a) != null && deviceAddress(a) == deviceAddress(b)

    private fun deviceAddress(d: BluetoothDevice): String? = try {
        d.address
    } catch (e: Exception) {
        null
    }

    private fun deviceName(d: BluetoothDevice?): String {
        if (d == null) return "nessun dispositivo"
        val n = try {
            d.name
        } catch (e: Exception) {
            null
        }
        if (!n.isNullOrBlank()) return n
        return deviceAddress(d) ?: "telefono collegato"
    }

    /** Telefono associato (classe PHONE), per i casi in cui HFP è già giù. */
    private fun bondedPhone(): BluetoothDevice? {
        val ad = adapter ?: return null
        val bonded = try {
            ad.bondedDevices
        } catch (e: Exception) {
            null
        } ?: return null
        val saved = prefs.getString(KEY_ADDRESS, null)
        if (saved != null) bonded.firstOrNull { deviceAddress(it) == saved }?.let { return it }
        return bonded.firstOrNull {
            try {
                it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE
            } catch (e: Exception) {
                false
            }
        } ?: bonded.firstOrNull()
    }

    private fun savedDevice(): BluetoothDevice? {
        val addr = prefs.getString(KEY_ADDRESS, null) ?: return null
        return try {
            adapter?.getRemoteDevice(addr)
        } catch (e: Exception) {
            null
        }
    }

    /** Stato complessivo di un profilo secondo l'adapter (2 = collegato). */
    private fun profileState(profile: Int): Int = try {
        adapter?.getProfileConnectionState(profile) ?: -1
    } catch (e: Exception) {
        -1
    }

    private fun stateLabel(s: Int): String = when (s) {
        BluetoothProfile.STATE_DISCONNECTED -> "scollegato"
        BluetoothProfile.STATE_CONNECTING -> "in collegamento"
        BluetoothProfile.STATE_CONNECTED -> "collegato"
        BluetoothProfile.STATE_DISCONNECTING -> "in scollegamento"
        else -> "sconosciuto"
    }

    // ------------------------------------------------------------ sincronia

    /**
     * Riallinea stato salvato e stato reale: ripristino scaduto da fare,
     * vivavoce già tornato (qualcuno lo ha riattivato), oppure vivavoce giù
     * con telefono in A2DP (attivato dall'altra app: offro la riattivazione).
     */
    private fun syncWithRealState() {
        if (busy || hfpProxy == null) return
        initialSyncDone = true
        ui.removeCallbacks(initialFallback)
        val hfpConnected = connectedDevices(hfpProxy)
        val deadline = prefs.getLong(KEY_DEADLINE, 0L)
        if (ownActive) {
            when {
                deadline in 1..System.currentTimeMillis() -> restore(auto = true)
                hfpConnected.isNotEmpty() -> {
                    // Il vivavoce è di nuovo attivo: stato pulito, niente pannello.
                    clearOwnState()
                    externalActive = false
                    hideOverlay()
                    notifyState()
                }
                else -> {
                    scheduleAutoRestore()
                    showOverlay()
                    notifyState()
                }
            }
            return
        }
        externalActive = hfpConnected.isEmpty() && a2dpPhone() != null &&
            profileState(profileHeadsetClient) != BluetoothProfile.STATE_CONNECTED
        notifyState()
    }

    private fun clearOwnState() {
        ownActive = false
        ui.removeCallbacks(autoRestore)
        prefs.edit().putBoolean(KEY_ACTIVE, false).remove(KEY_DEADLINE).apply()
    }

    private fun saveOwnState(device: BluetoothDevice, deadline: Long) {
        ownActive = true
        externalActive = false
        prefs.edit()
            .putBoolean(KEY_ACTIVE, true)
            .putLong(KEY_DEADLINE, deadline)
            .putString(KEY_ADDRESS, deviceAddress(device))
            .putString(KEY_NAME, deviceName(device))
            .apply()
    }

    private fun scheduleAutoRestore() {
        ui.removeCallbacks(autoRestore)
        val deadline = prefs.getLong(KEY_DEADLINE, 0L)
        if (!ownActive || deadline <= 0L) return
        val delay = (deadline - System.currentTimeMillis()).coerceAtLeast(1000L)
        ui.postDelayed(autoRestore, delay)
    }

    // ------------------------------------------------------------- attivazione

    private fun activate() {
        if (!ensureBtPermission("attiva")) return
        if (adapter == null || adapter?.isEnabled != true) {
            showDialog(
                "Bluetooth spento",
                "Il Bluetooth dell'autoradio è spento o non disponibile: collega prima " +
                    "il telefono, poi premi VOCALI."
            )
            return
        }
        busy = true
        notifyState()
        withHfpProxy("attiva", auto = false)
    }

    private fun doActivate() {
        opErrors.clear()
        val hfpConnected = connectedDevices(hfpProxy)
        val device = hfpConnected.firstOrNull()
        if (device == null) {
            // Vivavoce già scollegato: se il telefono è collegato in A2DP i
            // vocali sono già attivi (magari dall'altra app), non è un errore.
            val a2dpDevice = a2dpPhone()
                ?: if (profileState(profileA2dpSink) == BluetoothProfile.STATE_CONNECTED)
                    bondedPhone() else null
            busy = false
            if (a2dpDevice != null) {
                saveOwnState(a2dpDevice, System.currentTimeMillis() + AUTO_RESTORE_MS)
                scheduleAutoRestore()
                showOverlay()
                notifyState()
                toast("Vocali già attivi: microfono telefono. Vivavoce si riattiva tra 5 minuti.")
            } else {
                notifyState()
                opErrors.add("nessun telefono collegato in vivavoce o in A2DP")
                showDiagnostic("Vocali non attivati", bondedPhone(), -1, -1)
            }
            return
        }
        opDevice = device
        opBefore = connectionState(hfpProxy, device)
        // Policy FORBIDDEN prima di scollegare: con la sola disconnect il
        // sistema ricollega subito il vivavoce.
        invokeBool("setConnectionPolicy", device, policyForbidden)
        invokeBool("disconnect", device)
        verifyRetries = 0
        ui.postDelayed({ verifyActivate() }, VERIFY_MS)
    }

    private fun verifyActivate() {
        val device = opDevice ?: run { busy = false; notifyState(); return }
        val now = connectionState(hfpProxy, device)
        val stillConnected = now == BluetoothProfile.STATE_CONNECTED ||
            connectedDevices(hfpProxy).any { sameDevice(it, device) }
        when {
            !stillConnected && now != BluetoothProfile.STATE_DISCONNECTING -> {
                busy = false
                saveOwnState(device, System.currentTimeMillis() + AUTO_RESTORE_MS)
                scheduleAutoRestore()
                showOverlay()
                notifyState()
                toast("Vocali attivi: microfono telefono. Vivavoce si riattiva tra 5 minuti.")
            }
            now == BluetoothProfile.STATE_DISCONNECTING && verifyRetries < 1 -> {
                verifyRetries++
                ui.postDelayed({ verifyActivate() }, VERIFY_MS)
            }
            else -> {
                busy = false
                // Non lascio la policy bloccata se lo scollegamento è fallito.
                invokeBool("setConnectionPolicy", device, policyAllowed)
                notifyState()
                showDiagnostic("Vocali non attivati", device, opBefore, now)
            }
        }
    }

    // -------------------------------------------------------------- ripristino

    private fun restore(auto: Boolean) {
        if (!ensureBtPermission("ripristina")) return
        busy = true
        notifyState()
        withHfpProxy("ripristina", auto)
    }

    private fun doRestore(auto: Boolean) {
        opErrors.clear()
        val hfpConnected = connectedDevices(hfpProxy)
        if (hfpConnected.isNotEmpty()) {
            busy = false
            clearOwnState()
            externalActive = false
            hideOverlay()
            notifyState()
            toast("Vivavoce attivo")
            return
        }
        val device = savedDevice()
            ?: a2dpPhone()
            ?: bondedPhone()
        if (device == null) {
            busy = false
            clearOwnState()
            externalActive = false
            hideOverlay()
            notifyState()
            toast("Telefono non trovato: vivavoce da riattivare dal Bluetooth")
            return
        }
        opDevice = device
        opBefore = connectionState(hfpProxy, device)
        invokeBool("setConnectionPolicy", device, policyAllowed)
        invokeBool("connect", device)
        verifyRetries = 0
        ui.postDelayed({ verifyRestore(auto) }, VERIFY_MS)
    }

    private fun verifyRestore(auto: Boolean) {
        val device = opDevice ?: run { busy = false; notifyState(); return }
        val now = connectionState(hfpProxy, device)
        val connected = now == BluetoothProfile.STATE_CONNECTED ||
            connectedDevices(hfpProxy).any { sameDevice(it, device) }
        when {
            connected -> {
                busy = false
                clearOwnState()
                externalActive = false
                notifyState()
                showTransientVivavoce()
                toast("Vivavoce attivo")
            }
            now == BluetoothProfile.STATE_CONNECTING && verifyRetries < 2 -> {
                verifyRetries++
                ui.postDelayed({ verifyRestore(auto) }, VERIFY_MS)
            }
            verifyRetries < 1 -> {
                // Il collegamento può metterci qualche secondo in più.
                verifyRetries++
                ui.postDelayed({ verifyRestore(auto) }, VERIFY_MS)
            }
            else -> {
                busy = false
                notifyState()
                if (auto) {
                    // Riprovo da solo tra un minuto; lo stato resta salvato,
                    // così anche al prossimo avvio si riprova.
                    ui.removeCallbacks(autoRestore)
                    ui.postDelayed(autoRestore, 60_000L)
                    showOverlay()
                    toast("Vivavoce non ancora riattivato: riprovo tra un minuto")
                } else {
                    showOverlay()
                    showDiagnostic("Vivavoce non riattivato", device, opBefore, now)
                }
            }
        }
    }

    // ------------------------------------------------------------ reflection

    /** Chiama un metodo nascosto del proxy e registra esito o errore vero. */
    private fun invokeBool(method: String, device: BluetoothDevice, arg: Int? = null): Boolean {
        val proxy = hfpProxy
        if (proxy == null) {
            opErrors.add("$method: proxy vivavoce non disponibile")
            return false
        }
        val label = if (arg == null) method
        else "$method(" + (if (arg == policyForbidden) "FORBIDDEN" else "ALLOWED") + ")"
        return try {
            val m = if (arg == null)
                proxy.javaClass.getMethod(method, BluetoothDevice::class.java)
            else
                proxy.javaClass.getMethod(
                    method, BluetoothDevice::class.java, java.lang.Integer.TYPE
                )
            val r = if (arg == null) m.invoke(proxy, device) else m.invoke(proxy, device, arg)
            val ok = r as? Boolean ?: true
            opErrors.add("$label: " + if (ok) "ok" else "rifiutato (false)")
            ok
        } catch (e: InvocationTargetException) {
            val cause = e.targetException ?: e
            opErrors.add(
                "$label: " + cause.javaClass.simpleName +
                    (cause.message?.let { " - $it" } ?: "")
            )
            false
        } catch (e: Exception) {
            opErrors.add(
                "$label: " + e.javaClass.simpleName +
                    (e.message?.let { " - $it" } ?: "")
            )
            false
        }
    }

    // ------------------------------------------------------------- diagnostica

    private fun showDiagnostic(title: String, device: BluetoothDevice?, before: Int, after: Int) {
        val sb = StringBuilder()
        sb.append("Dispositivo: ").append(deviceName(device)).append("\n")
        sb.append("Vivavoce prima: ").append(stateLabel(before))
        if (before >= 0) sb.append(" (").append(before).append(")")
        sb.append("\nVivavoce dopo: ").append(stateLabel(after))
        if (after >= 0) sb.append(" (").append(after).append(")")
        if (opErrors.isNotEmpty()) {
            sb.append("\n\nDettagli:\n")
            for (e in opErrors) sb.append("• ").append(e).append("\n")
        }
        sb.append(
            "\nLa musica Bluetooth (A2DP) non è stata toccata.\n\n" +
                "Probabile causa: questa autoradio riserva lo scollegamento del " +
                "vivavoce alle app di sistema. Se il blocco resta, il vivavoce si " +
                "può gestire solo dalle impostazioni Bluetooth dell'autoradio o " +
                "del telefono."
        )
        showDialog(title, sb.toString())
    }

    private fun showDialog(title: String, message: String) {
        if (activity.isFinishing) {
            toast(title)
            return
        }
        try {
            AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("OK") { _, _ -> }
                .show()
        } catch (e: Exception) {
            toast(title)
        }
    }

    private fun toast(s: String) {
        try {
            Toast.makeText(appCtx, s, Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
        }
    }

    // ---------------------------------------------------------------- overlay
    // Pannello compatto in alto, identico nelle due app: stato + tasto grande
    // «Riattiva vivavoce». Non copre i comandi principali e senza il permesso
    // «Visualizza sopra altre app» stato e ripristino restano sul tasto in-app.

    private fun canOverlay(): Boolean =
        Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(appCtx)

    private fun showOverlay() {
        if (!isActive()) return
        if (!canOverlay()) {
            maybeOfferOverlayPermission()
            return
        }
        if (overlayView != null && !overlayTransient) {
            updateOverlayText()
            return
        }
        hideOverlay()
        overlayTransient = false
        addOverlayPanel(
            status = "Vocali attivi: microfono telefono",
            detail = overlayDetailText(),
            buttonText = "Riattiva vivavoce"
        ) { restore(auto = false) }
        ui.removeCallbacks(overlayTick)
        ui.postDelayed(overlayTick, 20_000L)
    }

    private fun showTransientVivavoce() {
        if (!canOverlay()) {
            hideOverlay()
            return
        }
        hideOverlay()
        overlayTransient = true
        addOverlayPanel(
            status = "Vivavoce attivo",
            detail = "Chiamate e vocali di nuovo sull'autoradio",
            buttonText = "OK"
        ) { hideOverlay() }
        ui.postDelayed({ if (overlayTransient) hideOverlay() }, 3000L)
    }

    private fun overlayDetailText(): String {
        val name = prefs.getString(KEY_NAME, null)
        val deadline = prefs.getLong(KEY_DEADLINE, 0L)
        val mins = if (deadline > 0L)
            ((deadline - System.currentTimeMillis()) / 60_000L).coerceAtLeast(0L) + 1
        else 5L
        val base = "Ripristino automatico tra circa $mins min"
        return if (name.isNullOrBlank()) base else "$name · $base"
    }

    private fun updateOverlayText() {
        if (overlayView == null || overlayTransient) return
        overlayDetail?.text = overlayDetailText()
        ui.postDelayed(overlayTick, 20_000L)
    }

    private fun addOverlayPanel(
        status: String,
        detail: String,
        buttonText: String,
        onButton: () -> Unit
    ) {
        val accent = 0xFF3DDC97.toInt()
        val texts = LinearLayout(appCtx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        overlayStatus = TextView(appCtx).apply {
            text = status
            setTextColor(Color.WHITE)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
        }
        overlayDetail = TextView(appCtx).apply {
            text = detail
            setTextColor(0xFFE4EAF3.toInt())
            textSize = 14f
        }
        texts.addView(overlayStatus)
        texts.addView(overlayDetail)
        val button = Button(appCtx).apply {
            text = buttonText
            isAllCaps = false
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFF0B1410.toInt())
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 24 * dp
                setColor(accent)
                setStroke((2 * dp).toInt().coerceAtLeast(2), Color.WHITE)
            }
            setPadding((18 * dp).toInt(), (10 * dp).toInt(), (18 * dp).toInt(), (10 * dp).toInt())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, (52 * dp).toInt()
            ).apply { marginStart = (12 * dp).toInt() }
            setOnClickListener { onButton() }
        }
        val panel = LinearLayout(appCtx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20 * dp
                setColor(0xF2121A26.toInt())
                setStroke((2 * dp).toInt().coerceAtLeast(2), accent)
            }
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (12 * dp).toInt(), (10 * dp).toInt())
            addView(texts)
            addView(button)
        }
        val type = if (Build.VERSION.SDK_INT >= 26)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val screenW = appCtx.resources.displayMetrics.widthPixels
        val width = minOf(screenW - (24 * dp).toInt(), (620 * dp).toInt())
        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = (10 * dp).toInt()
        }
        try {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.addView(panel, params)
            overlayView = panel
        } catch (e: Exception) {
            overlayView = null
            toast("Pannello Vocali non mostrato: usa il tasto VOCALI nell'app")
        }
    }

    private fun hideOverlay() {
        ui.removeCallbacks(overlayTick)
        val v = overlayView ?: return
        overlayView = null
        overlayStatus = null
        overlayDetail = null
        overlayTransient = false
        try {
            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeView(v)
        } catch (e: Exception) {
        }
    }

    /** Chiede una volta sola il permesso del pannello, in italiano chiaro. */
    private fun maybeOfferOverlayPermission() {
        if (Build.VERSION.SDK_INT < 23 || activity.isFinishing) return
        if (prefs.getBoolean(KEY_OVERLAY_ASKED, false)) return
        prefs.edit().putBoolean(KEY_OVERLAY_ASKED, true).apply()
        try {
            AlertDialog.Builder(activity, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Pannello Vocali sopra le app")
                .setMessage(
                    "I vocali sono attivi e il microfono è quello del telefono.\n\n" +
                        "Con il permesso «Visualizza sopra altre app» " + appName() +
                        " mostra in alto un pannello compatto con lo stato e il tasto " +
                        "«Riattiva vivavoce», visibile anche mentre sei su WhatsApp.\n\n" +
                        "Senza permesso non cambia niente: stato e riattivazione restano " +
                        "sul tasto VOCALI dentro l'app, e il vivavoce si riattiva da " +
                        "solo dopo 5 minuti."
                )
                .setPositiveButton("Consenti") { _, _ -> openOverlaySettings() }
                .setNegativeButton("Non ora") { _, _ -> }
                .show()
        } catch (e: Exception) {
        }
    }

    private fun openOverlaySettings() {
        try {
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + appCtx.packageName)
                )
            )
        } catch (e: Exception) {
            toast("Impostazioni > App > " + appName() + " > Visualizza sopra altre app")
        }
    }

    companion object {
        private const val REQ_BT = 7101
        private const val AUTO_RESTORE_MS = 5 * 60 * 1000L
        private const val VERIFY_MS = 1500L
        private const val KEY_ACTIVE = "vocaliActive"
        private const val KEY_DEADLINE = "vocaliDeadline"
        private const val KEY_ADDRESS = "vocaliAddress"
        private const val KEY_NAME = "vocaliName"
        private const val KEY_OVERLAY_ASKED = "vocaliOverlayAsked"
    }
}
