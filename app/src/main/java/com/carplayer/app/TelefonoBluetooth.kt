package com.carplayer.app

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.lang.reflect.InvocationTargetException

/**
 * Impostazione «Disattiva chiamate (solo musica Bluetooth)», identica in
 * CarPlayer e CarLauncherCP (stesso file, cambia solo il package).
 *
 * È un interruttore discreto nelle impostazioni, senza tasto in schermata e
 * senza pannelli: quando è attivo scollega in modo persistente SOLO il
 * profilo vivavoce (HFP) verso il telefono, lasciando attiva la musica
 * Bluetooth (A2DP). Così i vocali WhatsApp usano il microfono del telefono
 * e le telefonate non vanno in vivavoce sull'autoradio. Niente timer: resta
 * così finché l'utente non spegne l'interruttore.
 *
 * L'autoradio è il lato ricevente: il profilo giusto è HEADSET_CLIENT
 * (BluetoothHfpClient), nascosto nelle API pubbliche, quindi costanti e
 * metodi si leggono via reflection. Prima si imposta la policy FORBIDDEN
 * (altrimenti il sistema ricollega subito il vivavoce), poi disconnect.
 * Ripristino: policy ALLOWED + connect. A2DP non viene mai scollegato, il
 * Bluetooth non viene spento e nessun dispositivo viene dissociato.
 *
 * Anti-conflitto fra le due app: si applica solo quando l'utente cambia
 * QUESTO interruttore, all'avvio se la preferenza locale è attiva, o quando
 * il telefono si collega con la preferenza attiva. Se la preferenza locale
 * è spenta non si riattiva MAI il vivavoce da soli (potrebbe averlo
 * disattivato l'altra app).
 *
 * Il successo si dichiara solo dopo aver riletto lo stato reale del
 * profilo: se l'autoradio blocca, l'interruttore torna indietro e la
 * diagnostica in italiano resta consultabile nelle impostazioni.
 */
class TelefonoBluetoothManager(
    private val activity: Activity,
    /** Da chiamare quando stato/interruttore/diagnostica cambiano (impostazioni aperte). */
    private val onChanged: () -> Unit
) {
    private val appCtx: Context = activity.applicationContext
    private val ui = Handler(Looper.getMainLooper())
    private val prefs = appCtx.getSharedPreferences("telefono_bluetooth", Context.MODE_PRIVATE)

    /** Preferenza persistente dell'utente (interruttore nelle impostazioni). */
    val enabled: Boolean get() = prefs.getBoolean(KEY_ENABLED, false)

    /** Operazione in corso con verifica dello stato reale. */
    var busy = false
        private set

    private var hfpProxy: Any? = null
    private var hfpProfileUsed = -1
    private var hfpTriedFallback = false
    private var a2dpProxy: Any? = null
    private var a2dpProfileUsed = -1
    private var pendingOp: Op? = null
    private var pendingAfterPermission: Boolean? = null
    private var startupApplyPending = false
    private var receiverOn = false
    private var closed = false

    private var opKind: Op? = null
    private var opDevice: BluetoothDevice? = null
    private var opBefore = -1
    private val opErrors = ArrayList<String>()
    private var verifyRetries = 0

    private enum class Op { ENABLE_USER, DISABLE_USER, APPLY_AUTO }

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

    private val proxyTimeout = Runnable { onProxyTimeout() }
    private val applyDelayed = Runnable { applyAuto() }

    // ------------------------------------------------------------ ciclo di vita

    /**
     * All'avvio: prepara i profili, ascolta il collegamento del telefono e,
     * se la preferenza locale è attiva, la applica. Se è spenta non tocca
     * niente (anti-conflitto con l'altra app).
     */
    fun start() {
        registerReceiver()
        requestA2dpProxy()
        requestHfpProxy()
        if (enabled) {
            startupApplyPending = true
            // Se i proxy sono già pronti applico subito, altrimenti ci pensa
            // il listener quando il profilo vivavoce arriva.
            if (hfpProxy != null) {
                startupApplyPending = false
                applyAuto()
            }
        }
        onChanged()
    }

    /** Ritorno in primo piano / apertura impostazioni: solo stato, nessuna applicazione. */
    fun refresh() {
        if (closed) return
        requestA2dpProxy()
        requestHfpProxy()
        onChanged()
    }

    fun close() {
        closed = true
        ui.removeCallbacks(proxyTimeout)
        ui.removeCallbacks(applyDelayed)
        if (receiverOn) {
            try { appCtx.unregisterReceiver(receiver) } catch (e: Exception) { }
            receiverOn = false
        }
        closeProxy(hfpProfileUsed, hfpProxy)
        closeProxy(a2dpProfileUsed, a2dpProxy)
        hfpProxy = null
        a2dpProxy = null
    }

    private fun closeProxy(profile: Int, proxy: Any?) {
        if (proxy == null || profile < 0) return
        try {
            adapter?.closeProfileProxy(profile, proxy as BluetoothProfile)
        } catch (e: Exception) {
        }
    }

    /**
     * Collegamento del telefono (ACL o musica A2DP): con la preferenza attiva
     * applico lo scollegamento del vivavoce dopo una breve attesa, così il
     * profilo HFP fa in tempo a salire e la verifica è sullo stato reale.
     * Con la preferenza spenta non faccio niente: mai riattivare da soli.
     */
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (closed) return
            when (intent?.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED,
                ACTION_A2DP_SINK_STATE -> {
                    if (enabled && !busy) {
                        ui.removeCallbacks(applyDelayed)
                        ui.postDelayed(applyDelayed, CONNECT_APPLY_MS)
                    }
                    onChanged()
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR
                    )
                    if (state == BluetoothAdapter.STATE_ON && enabled && !busy) {
                        // Il telefono potrebbe ricollegarsi da solo: ricontrollo tra poco.
                        ui.removeCallbacks(applyDelayed)
                        ui.postDelayed(applyDelayed, BT_ON_APPLY_MS)
                    }
                    onChanged()
                }
                else -> onChanged()
            }
        }
    }

    private fun registerReceiver() {
        if (receiverOn) return
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(ACTION_A2DP_SINK_STATE)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appCtx.registerReceiver(receiver, filter)
            }
            receiverOn = true
        } catch (e: Exception) {
            receiverOn = false
        }
    }

    // ------------------------------------------------------------- interruttore

    /** L'utente ha cambiato l'interruttore nelle impostazioni. */
    fun setEnabled(want: Boolean) {
        if (closed || busy || want == enabled) return
        if (!ensureBtPermission(want)) return
        if (adapter == null) {
            saveDiagnostic(
                L.t("Telefono Bluetooth non disponibile"),
                L.t("Questa autoradio non espone il Bluetooth all'app: non posso ") +
                    L.t("gestire il vivavoce del telefono.")
            )
            onChanged()
            return
        }
        busy = true
        onChanged()
        withHfpProxy(if (want) Op.ENABLE_USER else Op.DISABLE_USER)
    }

    /** Ritorna true se il risultato dei permessi era quello di questa impostazione. */
    fun onPermissionResult(code: Int, res: IntArray): Boolean {
        if (code != REQ_BT) return false
        val want = pendingAfterPermission
        pendingAfterPermission = null
        val granted = res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            saveDiagnostic(
                L.t("Permesso Bluetooth negato"),
                L.t("Senza il permesso «Dispositivi nelle vicinanze» (Bluetooth) non posso ") +
                    L.t("vedere il telefono collegato né gestire il vivavoce.\n\n") +
                    L.t("Puoi concederlo da Impostazioni > App > ") + appName() +
                    L.t(" > Autorizzazioni, poi riprovare con l'interruttore qui sopra.")
            )
            onChanged()
            return true
        }
        if (want != null) setEnabled(want)
        return true
    }

    private fun appName(): String = try {
        appCtx.applicationInfo.loadLabel(appCtx.packageManager).toString()
    } catch (e: Exception) {
        L.t("questa app")
    }

    private fun hasBtPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private fun ensureBtPermission(want: Boolean): Boolean {
        if (hasBtPermission()) return true
        pendingAfterPermission = want
        try {
            activity.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
        } catch (e: Exception) {
            pendingAfterPermission = null
            saveDiagnostic(
                L.t("Permesso Bluetooth mancante"),
                L.t("Serve il permesso Bluetooth per gestire il vivavoce del telefono collegato.")
            )
            onChanged()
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
            when {
                op != null -> doOp(op)
                startupApplyPending -> {
                    startupApplyPending = false
                    applyAuto()
                }
                else -> onChanged()
            }
        }

        override fun onServiceDisconnected(profile: Int) {
            if (profile == hfpProfileUsed) {
                hfpProxy = null
                hfpProfileUsed = -1
            }
            onChanged()
        }
    }

    private val a2dpListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            a2dpProxy = proxy
            a2dpProfileUsed = profile
            // Telefono già in musica all'avvio ma proxy A2DP arrivato tardi:
            // con la preferenza attiva ricontrollo (policy/scollegamento).
            if (enabled && !busy && hfpProxy != null && !startupApplyPending) {
                ui.removeCallbacks(applyDelayed)
                ui.postDelayed(applyDelayed, 500L)
            }
            onChanged()
        }

        override fun onServiceDisconnected(profile: Int) {
            a2dpProxy = null
            a2dpProfileUsed = -1
            onChanged()
        }
    }

    private fun requestHfpProxy() {
        if (hfpProxy != null || closed) return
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
        if (a2dpProxy != null || closed) return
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
    private fun withHfpProxy(op: Op) {
        if (hfpProxy != null) {
            doOp(op)
            return
        }
        pendingOp = op
        requestHfpProxy()
        ui.removeCallbacks(proxyTimeout)
        ui.postDelayed(proxyTimeout, 3000L)
    }

    private fun onProxyTimeout() {
        if (hfpProxy != null || closed) return
        if (!hfpTriedFallback) {
            // HEADSET_CLIENT non risponde: provo il profilo HEADSET classico.
            hfpTriedFallback = true
            val ok = try {
                adapter?.getProfileProxy(appCtx, hfpListener, BluetoothProfile.HEADSET) == true
            } catch (e: Exception) {
                false
            }
            if (ok) {
                ui.postDelayed(proxyTimeout, 3000L)
                return
            }
        }
        val op = pendingOp
        pendingOp = null
        busy = false
        if (op != null) {
            opErrors.clear()
            opErrors.add(L.t("proxy profilo vivavoce (HEADSET_CLIENT/HEADSET): non disponibile"))
            saveDiagnostic(
                if (op == Op.DISABLE_USER) L.t("Vivavoce non riattivato")
                else L.t("Chiamate non disattivate"),
                bondedPhone(), -1, -1
            )
        }
        onChanged()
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
        if (d == null) return L.t("nessun dispositivo")
        val n = try {
            d.name
        } catch (e: Exception) {
            null
        }
        if (!n.isNullOrBlank()) return n
        return deviceAddress(d) ?: L.t("telefono collegato")
    }

    /** Telefono associato noto (salvato o classe PHONE), per policy senza telefono presente. */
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
        }
    }

    private fun savedDevice(): BluetoothDevice? {
        val addr = prefs.getString(KEY_ADDRESS, null) ?: return null
        return try {
            adapter?.getRemoteDevice(addr)
        } catch (e: Exception) {
            null
        }
    }

    private fun rememberDevice(d: BluetoothDevice) {
        prefs.edit()
            .putString(KEY_ADDRESS, deviceAddress(d))
            .putString(KEY_NAME, deviceName(d))
            .apply()
    }

    private fun stateLabel(s: Int): String = when (s) {
        BluetoothProfile.STATE_DISCONNECTED -> L.t("scollegato")
        BluetoothProfile.STATE_CONNECTING -> L.t("in collegamento")
        BluetoothProfile.STATE_CONNECTED -> L.t("collegato")
        BluetoothProfile.STATE_DISCONNECTING -> L.t("in scollegamento")
        else -> L.t("sconosciuto")
    }

    // ------------------------------------------------------------ stato reale

    /** Riga di stato nelle impostazioni: preferenza + stato reale del vivavoce. */
    fun statusText(): String {
        if (busy) return L.t("Stato: operazione in corso, verifica dello stato reale del vivavoce…")
        if (!hasBtPermission()) {
            return if (enabled)
                L.t("Stato: interruttore attivo, ma manca il permesso Bluetooth. ") +
                    L.t("Spegni e riaccendi l'interruttore per concederlo.")
            else
                L.t("Stato: permesso Bluetooth non ancora concesso; verrà chiesto ") +
                    L.t("accendendo l'interruttore.")
        }
        val ad = adapter ?: return L.t("Stato: Bluetooth non disponibile su questa autoradio.")
        if (!ad.isEnabled) {
            return if (enabled)
                L.t("Stato: in attesa del telefono — Bluetooth spento; appena il telefono ") +
                    L.t("si collega, il vivavoce verrà scollegato.")
            else L.t("Stato reale: Bluetooth spento, telefono non collegato.")
        }
        if (hfpProxy == null) return L.t("Stato: verifica in corso…")
        val hfpDevice = connectedDevices(hfpProxy).firstOrNull()
        if (hfpDevice != null) {
            val name = deviceName(hfpDevice)
            return if (enabled)
                L.t("Stato reale: vivavoce ancora collegato") + " (" + name + "), " + L.t("anche se l'interruttore ") +
                    L.t("è attivo. Spegni e riaccendi l'interruttore per riprovare.")
            else
                L.t("Stato reale: vivavoce collegato") + " (" + name + ") — " + L.t("le chiamate vanno sull'autoradio.")
        }
        val a2dp = a2dpPhone()
        if (a2dp != null) {
            val name = deviceName(a2dp)
            return if (enabled)
                L.t("Stato reale: vivavoce scollegato, musica Bluetooth attiva") + " (" + name + ") — " +
                    L.t("chiamate disattivate, vocali col microfono del telefono.")
            else
                L.t("Stato reale: vivavoce scollegato") + " (" + name + "), " + L.t("anche se questo interruttore ") +
                    L.t("è spento — potrebbe averlo disattivato l'altra app; ") +
                    appName() + L.t(" non lo riattiva da solo.")
        }
        return if (enabled)
            L.t("Stato: in attesa del telefono — appena si collega, il vivavoce verrà ") +
                L.t("scollegato e resterà solo la musica Bluetooth.")
        else
            L.t("Stato reale: telefono non collegato — al collegamento il vivavoce ") +
                L.t("sarà disponibile.")
    }

    /** Ultima diagnostica salvata (null se nessuna / ultimo tentativo riuscito). */
    fun diagnosticText(): String? = prefs.getString(KEY_DIAG, null)?.takeIf { it.isNotBlank() }

    private fun saveEnabled(on: Boolean) {
        // Solo cambiamenti veri dell'utente (verificati): si timbrano e si
        // sincronizzano con CarLauncherCP. Riapplicazioni automatiche dello
        // stesso valore non devono far vincere un valore vecchio.
        if (on == enabled) {
            prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        } else {
            SincronizzazioneCP.recordLocalChange(appCtx, SincronizzazioneCP.KEY_HFP, on)
        }
    }

    /**
     * Valore arrivato da CarLauncherCP (preferenza già salvata dalla
     * sincronizzazione): se è attivo riapplico lo scollegamento per
     * sicurezza; se è spento non riattivo niente da solo, come sempre —
     * il vivavoce lo ha già riattivato l'app dove l'utente ha toccato
     * l'interruttore.
     */
    fun onSyncedValue() {
        if (closed) return
        if (enabled && !busy) {
            if (hfpProxy != null) applyAuto()
            else {
                startupApplyPending = true
                requestHfpProxy()
            }
        }
        onChanged()
    }

    private fun clearDiagnostic() {
        prefs.edit().remove(KEY_DIAG).apply()
    }

    private fun saveDiagnostic(title: String, body: String) {
        prefs.edit().putString(KEY_DIAG, "$title\n$body").apply()
    }

    private fun saveDiagnostic(title: String, device: BluetoothDevice?, before: Int, after: Int) {
        val sb = StringBuilder()
        sb.append(L.t("Dispositivo: ")).append(deviceName(device)).append("\n")
        sb.append(L.t("Vivavoce prima: ")).append(stateLabel(before))
        if (before >= 0) sb.append(" (").append(before).append(")")
        sb.append(L.t("\nVivavoce dopo: ")).append(stateLabel(after))
        if (after >= 0) sb.append(" (").append(after).append(")")
        if (opErrors.isNotEmpty()) {
            sb.append(L.t("\n\nDettagli:\n"))
            for (e in opErrors) sb.append("• ").append(e).append("\n")
        }
        sb.append(
            L.t("\nLa musica Bluetooth (A2DP) non è stata toccata.\n\n") +
                L.t("Probabile causa: questa autoradio riserva la gestione del ") +
                L.t("vivavoce alle app di sistema. Se il blocco resta, il vivavoce si ") +
                L.t("può gestire solo dalle impostazioni Bluetooth dell'autoradio o ") +
                L.t("del telefono.")
        )
        saveDiagnostic(title, sb.toString())
    }

    // ------------------------------------------------- attiva / applica (HFP giù)

    /**
     * Applicazione automatica della preferenza già attiva (avvio o telefono
     * appena collegato). Se il telefono non c'è resta «in attesa»; se il
     * sistema blocca, la preferenza resta attiva e la diagnostica lo spiega.
     */
    private fun applyAuto() {
        if (closed || busy || !enabled) return
        if (!hasBtPermission()) {
            saveDiagnostic(
                L.t("Permesso Bluetooth mancante"),
                L.t("L'interruttore «Disattiva chiamate» è attivo, ma senza il permesso ") +
                    L.t("Bluetooth non posso scollegare il vivavoce. Spegni e riaccendi ") +
                    L.t("l'interruttore nelle impostazioni per concederlo.")
            )
            onChanged()
            return
        }
        if (adapter?.isEnabled != true) {
            onChanged() // in attesa del telefono / Bluetooth spento
            return
        }
        busy = true
        onChanged()
        withHfpProxy(Op.APPLY_AUTO)
    }

    private fun doOp(op: Op) {
        opKind = op
        opErrors.clear()
        verifyRetries = 0
        when (op) {
            Op.ENABLE_USER, Op.APPLY_AUTO -> doEnable(op)
            Op.DISABLE_USER -> doDisable()
        }
    }

    private fun doEnable(op: Op) {
        val hfpDevice = connectedDevices(hfpProxy).firstOrNull()
        val a2dp = a2dpPhone()
        if (hfpDevice == null && a2dp == null) {
            // Telefono non collegato: salvo la preferenza e applico al
            // collegamento (receiver ACL/A2DP). Stato «in attesa del telefono».
            if (op == Op.ENABLE_USER) {
                saveEnabled(true)
                clearDiagnostic()
            }
            busy = false
            onChanged()
            return
        }
        val device = hfpDevice ?: a2dp!!
        rememberDevice(device)
        opDevice = device
        opBefore = connectionState(hfpProxy, device)
        // Policy FORBIDDEN prima di scollegare: con la sola disconnect il
        // sistema ricollega subito il vivavoce. Se HFP è già giù (es. spento
        // dall'altra app) la policy serve a farlo restare giù.
        invokeBool("setConnectionPolicy", device, policyForbidden)
        if (hfpDevice != null) invokeBool("disconnect", device)
        ui.postDelayed({ verifyEnable(op) }, VERIFY_MS)
    }

    private fun verifyEnable(op: Op) {
        if (closed) return
        val device = opDevice ?: run { busy = false; onChanged(); return }
        val now = connectionState(hfpProxy, device)
        val stillConnected = now == BluetoothProfile.STATE_CONNECTED ||
            connectedDevices(hfpProxy).any { sameDevice(it, device) }
        when {
            !stillConnected && now != BluetoothProfile.STATE_DISCONNECTING -> {
                busy = false
                if (op == Op.ENABLE_USER) saveEnabled(true)
                clearDiagnostic()
                onChanged()
            }
            now == BluetoothProfile.STATE_DISCONNECTING && verifyRetries < 1 -> {
                verifyRetries++
                ui.postDelayed({ verifyEnable(op) }, VERIFY_MS)
            }
            else -> {
                busy = false
                // Non lascio la policy bloccata se lo scollegamento è fallito.
                // Interruttore: torna spento se era l'utente ad accenderlo;
                // la preferenza già attiva resta (diagnostica nelle impostazioni).
                invokeBool("setConnectionPolicy", device, policyAllowed)
                saveDiagnostic(L.t("Chiamate non disattivate"), device, opBefore, now)
                onChanged()
            }
        }
    }

    // ------------------------------------------------------- spegni (HFP su)

    private fun doDisable() {
        val hfpDevice = connectedDevices(hfpProxy).firstOrNull()
        val a2dp = a2dpPhone()
        when {
            hfpDevice != null -> {
                // Già collegato: rimetto la policy ALLOWED così resta
                // disponibile anche ai prossimi collegamenti.
                rememberDevice(hfpDevice)
                opDevice = hfpDevice
                opBefore = connectionState(hfpProxy, hfpDevice)
                val ok = invokeBool("setConnectionPolicy", hfpDevice, policyAllowed)
                busy = false
                if (ok) {
                    saveEnabled(false)
                    clearDiagnostic()
                } else {
                    saveDiagnostic(
                        L.t("Vivavoce non riattivato"), hfpDevice, opBefore,
                        connectionState(hfpProxy, hfpDevice)
                    )
                }
                onChanged()
            }
            a2dp != null -> {
                rememberDevice(a2dp)
                opDevice = a2dp
                opBefore = connectionState(hfpProxy, a2dp)
                invokeBool("setConnectionPolicy", a2dp, policyAllowed)
                invokeBool("connect", a2dp)
                ui.postDelayed({ verifyDisable() }, VERIFY_MS)
            }
            else -> {
                // Telefono assente: tolgo il blocco policy sul telefono noto,
                // così al prossimo collegamento il vivavoce sarà disponibile.
                val device = savedDevice() ?: bondedPhone()
                busy = false
                if (device == null) {
                    saveEnabled(false)
                    clearDiagnostic()
                } else {
                    opDevice = device
                    opBefore = connectionState(hfpProxy, device)
                    val ok = invokeBool("setConnectionPolicy", device, policyAllowed)
                    if (ok) {
                        saveEnabled(false)
                        clearDiagnostic()
                    } else {
                        saveDiagnostic(
                            L.t("Vivavoce non riattivato"), device, opBefore,
                            connectionState(hfpProxy, device)
                        )
                    }
                }
                onChanged()
            }
        }
    }

    private fun verifyDisable() {
        if (closed) return
        val device = opDevice ?: run { busy = false; onChanged(); return }
        val now = connectionState(hfpProxy, device)
        val connected = now == BluetoothProfile.STATE_CONNECTED ||
            connectedDevices(hfpProxy).any { sameDevice(it, device) }
        when {
            connected -> {
                busy = false
                saveEnabled(false)
                clearDiagnostic()
                onChanged()
            }
            now == BluetoothProfile.STATE_CONNECTING && verifyRetries < 2 -> {
                verifyRetries++
                ui.postDelayed({ verifyDisable() }, VERIFY_MS)
            }
            verifyRetries < 1 -> {
                // Il collegamento può metterci qualche secondo in più.
                verifyRetries++
                ui.postDelayed({ verifyDisable() }, VERIFY_MS)
            }
            else -> {
                // Interruttore torna attivo: il vivavoce non è tornato.
                busy = false
                saveDiagnostic(L.t("Vivavoce non riattivato"), device, opBefore, now)
                onChanged()
            }
        }
    }

    // ------------------------------------------------------------ reflection

    /** Chiama un metodo nascosto del proxy e registra esito o errore vero. */
    private fun invokeBool(method: String, device: BluetoothDevice, arg: Int? = null): Boolean {
        val proxy = hfpProxy
        if (proxy == null) {
            opErrors.add(method + L.t(": proxy vivavoce non disponibile"))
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
            opErrors.add("$label: " + if (ok) "ok" else L.t("rifiutato (false)"))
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

    companion object {
        private const val REQ_BT = 7101
        private const val VERIFY_MS = 1500L
        private const val CONNECT_APPLY_MS = 2000L
        private const val BT_ON_APPLY_MS = 3000L
        private const val ACTION_A2DP_SINK_STATE =
            "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED"
        private const val KEY_ENABLED = "hfpOff"
        private const val KEY_ADDRESS = "hfpAddress"
        private const val KEY_NAME = "hfpName"
        private const val KEY_DIAG = "hfpDiag"
    }
}
