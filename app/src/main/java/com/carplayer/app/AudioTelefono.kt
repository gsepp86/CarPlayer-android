package com.carplayer.app

import android.Manifest
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.os.Looper
import android.telecom.TelecomManager
import android.widget.TextView
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Impostazione «Audio telefono nelle casse», stessa logica e stessi testi in
 * CarPlayer e CarLauncherCP (in CarLauncherCP è la versione Java equivalente).
 *
 * Problema: con il vivavoce HFP disattivato, i vocali WhatsApp viaggiano sul
 * canale musica Bluetooth (A2DP), ma si sentono nelle casse solo se
 * l'autoradio è già sulla sorgente Bluetooth. Se sta suonando CarPlayer
 * (file locali), il vocale resta muto.
 *
 * Cosa fa: rileva l'inizio della riproduzione audio A2DP dal telefono (non la
 * semplice connessione), mette in pausa la musica locale se stava suonando,
 * apre l'app/sorgente Bluetooth audio di sistema individuata a runtime e, a
 * fine audio (2,5 s di silenzio), torna indietro e riprende la musica locale
 * solo se era in corso prima. Se l'utente torna a mano o agisce sui comandi
 * durante il vocale, non gli si forza né il ritorno né la ripresa. Con una
 * chiamata HFP attiva non si commuta.
 *
 * Segnali di rilevamento (niente polling pesante, niente permessi di sistema):
 *  1. broadcast A2DP_SINK PLAYING_STATE_CHANGED (stato 10 = in riproduzione,
 *     11 = fermo): è il segnale giusto, dice che il telefono sta mandando
 *     audio sul canale musica. Verifica incrociata col proxy A2DP_SINK
 *     (isA2dpPlaying via reflection) prima di dichiarare la fine.
 *  2. broadcast AVRCP controller PLAYBACK_STATE_CHANGED (ripiego, se il
 *     firmware non manda il primo).
 *  3. sessioni media attive (MediaSessionManager) delle sole app Bluetooth,
 *     se l'accesso alle notifiche è concesso; senza, questo segnale manca e
 *     la diagnostica lo dice.
 * Non usati come innesco: perdita di audio focus e callback di riproduzione
 * di AudioManager, perché scattano anche per navigatore e altre app locali
 * (falsi positivi) e non distinguono l'audio del telefono.
 *
 * Anti-conflitto fra CarPlayer e CarLauncherCP: una sola app gestisce il
 * passaggio. Protocollo identico nelle due app (CarLauncherCP 1.22.0):
 *  - azione broadcast: "com.cp.btaudio.CLAIM"
 *  - extra "owner": package di chi manda
 *  - extra "state": "claim" | "release"
 *  - extra "expires_at": scadenza in SystemClock.elapsedRealtime(),
 *    TTL 30 s, claim rinnovato ogni 12 s
 *  - extra "foreground": Boolean, chi manda era in primo piano al claim
 * Chi rileva aspetta prima di commutare: app in primo piano 0 ms, launcher
 * in background 700 ms, altra app in background 1400 ms (CarPlayer in
 * background aspetta quindi 1400 ms, in primo piano 0 ms) e rinuncia se
 * arriva il claim dell'altra: il primo claim vince, "release" a fine
 * ritorno. Chi riceve il claim dell'altra non commuta: CarPlayer mette
 * comunque in pausa la musica locale e la riprende a fine audio/ritorno
 * solo se era in corso e l'utente non ha cambiato a mano, anche se il
 * cambio sorgente lo fa il launcher. Se il "release" non arriva (app
 * chiusa o claim scaduto), chi segue chiude da solo dopo il silenzio
 * rilevato più una grazia di 2,5 s. Niente doppi cambi, niente loop.
 * Rete di sicurezza: isA2dpPlaying sul proxy A2DP_SINK (profilo 11) ogni
 * 3 s a schermo acceso, per i firmware che perdono i broadcast. Durante il
 * passaggio, pillola discreta «Audio telefono • Torna» se il permesso
 * sopra le app è concesso. *
 * Diagnostica onesta nelle impostazioni: ultimo evento con ora, sorgente
 * Bluetooth trovata, esito del passaggio e del ritorno, errore se il
 * firmware blocca. L'apertura dell'app Bluetooth è una richiesta al sistema:
 * se l'autoradio non espone una sorgente Bluetooth apribile da un'app
 * normale, resta la pausa locale e la diagnostica lo spiega.
 */
object AudioTelefono {

    /** Agganci dell'app ospite: in CarPlayer li fornisce PlaybackService. */
    interface Hooks {
        /** La musica locale sta suonando ora. */
        fun localPlaying(): Boolean

        /** Pausa locale se stava suonando. Ritorna true se era in corso. */
        fun pauseLocal(): Boolean

        /** Riprende la musica locale solo se era stata messa in pausa da noi. */
        fun resumeLocal()

        /** Riporta questa app in primo piano. */
        fun bringToFront()
    }

    private enum class Role { NONE, WAIT_CLAIM, CLAIMER, FOLLOWER }

    private val ui = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private var prefs: SharedPreferences? = null
    private var appId = "carplayer"
    private var hooks: Hooks? = null
    private var activityRef: WeakReference<Activity>? = null
    private var started = false
    private var receiverOn = false
    private var foreground = false
    private var pendingEnable = false

    /** Da chiamare quando stato/diagnostica cambiano (impostazioni aperte). */
    var onChanged: (() -> Unit)? = null

    val enabled: Boolean
        get() = prefs?.getBoolean(KEY_ENABLED, true) ?: true

    // stato della sessione audio telefono in corso
    private var role = Role.NONE
    private var phonePlaying = false
    private var claimerOwner = ""
    private var claimExpiry = 0L
    private var phonePlayingSince = 0L
    private var pill: TextView? = null
    private var myClaimForeground = false
    private var switched = false
    private var switchedAt = 0L
    private var wasLocalPlaying = false
    private var manualOverride = false

    // proxy A2DP_SINK (profilo nascosto, via reflection come per HFP)
    private var a2dpProxy: Any? = null
    private val profileA2dpSink = profileConst("A2DP_SINK", 11)

    private fun profileConst(name: String, fallback: Int): Int = try {
        BluetoothProfile::class.java.getField(name).getInt(null)
    } catch (e: Exception) {
        fallback
    }

    private val adapter: BluetoothAdapter? by lazy {
        try {
            (appCtx?.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------ ciclo di vita

    /**
     * Avvio (idempotente): da MainActivity e da PlaybackService, così il
     * rilevamento vive anche con CarPlayer in background mentre suona.
     * [id] è "carplayer" o "carlauncher" nel protocollo anti-conflitto.
     */
    fun init(ctx: Context, id: String, h: Hooks?) {
        appId = id
        if (h != null) hooks = h
        if (started) return
        started = true
        appCtx = ctx.applicationContext
        prefs = appCtx!!.getSharedPreferences("audio_telefono", Context.MODE_PRIVATE)
        registerReceiver()
        requestA2dpProxy()
        setupMediaSessions()
        discoverBtAppAsync()
        ui.removeCallbacks(safetyNet)
        ui.postDelayed(safetyNet, SAFETY_MS)
    }

    fun setHooks(h: Hooks?) {
        hooks = h
    }

    /** Activity corrente: serve per chiedere il permesso Bluetooth. */
    fun attachActivity(a: Activity) {
        activityRef = WeakReference(a)
        if (enabled && !hasBtPermission() && prefs?.getBoolean(KEY_ASKED_PERM, false) != true) {
            // Predefinito attivo: al primo avvio chiedo il permesso una volta,
            // altrimenti il rilevamento A2DP potrebbe non arrivare mai.
            prefs?.edit()?.putBoolean(KEY_ASKED_PERM, true)?.apply()
            pendingEnable = true
            requestBtPermission()
        }
        requestA2dpProxy()
    }

    /** L'app è in primo piano (onStart/onStop dell'activity principale). */
    fun setForeground(fg: Boolean) {
        val was = foreground
        foreground = fg
        if (fg && !was && role != Role.NONE && phonePlaying) {
            // Tornato a mano durante il vocale (non per il nostro ritorno, che
            // avviene a sessione chiusa): niente ritorno né ripresa forzati.
            if (System.currentTimeMillis() - switchedAt > MANUAL_GUARD_MS || !switched) {
                manualOverride = true
                hidePill()
                saveEvent("ritorno manuale durante l'audio telefono: niente ripresa automatica")
            }
        }
    }

    /** L'utente ha agito sui comandi locali (play/pausa/brano) durante la sessione. */
    fun notifyManualLocalAction() {
        if (role != Role.NONE && phonePlaying) {
            manualOverride = true
            wasLocalPlaying = false
        }
    }

    /** Apertura impostazioni: aggiorna proxy, sorgente trovata e testi. */
    fun refresh() {
        requestA2dpProxy()
        setupMediaSessions()
        if (prefs?.getString(KEY_BT_PACKAGE, null) == null) discoverBtAppAsync()
        onChanged?.invoke()
    }

    // ------------------------------------------------------------- interruttore

    /** L'utente ha cambiato l'interruttore nelle impostazioni: effetto subito. */
    fun setEnabled(want: Boolean) {
        if (want == enabled && !pendingEnable) return
        if (want && !hasBtPermission()) {
            pendingEnable = true
            prefs?.edit()?.putBoolean(KEY_ASKED_PERM, true)?.apply()
            if (!requestBtPermission()) {
                pendingEnable = false
                saveError(
                    "Permesso Bluetooth mancante: senza il permesso «Dispositivi " +
                        "nelle vicinanze» non posso rilevare l'audio del telefono."
                )
                onChanged?.invoke()
            }
            return
        }
        applyEnabled(want)
    }

    private fun applyEnabled(want: Boolean) {
        pendingEnable = false
        prefs?.edit()?.putBoolean(KEY_ENABLED, want)?.apply()
        if (want) {
            registerReceiver()
            requestA2dpProxy()
            setupMediaSessions()
            discoverBtAppAsync()
            saveEvent("interruttore attivato")
        } else {
            // Spegnimento durante una sessione: smetto di gestire senza
            // forzare ritorno/ripresa; l'altra app chiude da sola al silenzio.
            if (role == Role.CLAIMER) sendBroadcast("release")
            hidePill()
            cancelTimers()
            role = Role.NONE
            phonePlaying = false
            switched = false
            wasLocalPlaying = false
            manualOverride = false
            saveEvent("interruttore disattivato")
        }
        onChanged?.invoke()
    }

    /** Ritorna true se il risultato dei permessi era di questa impostazione. */
    fun onPermissionResult(code: Int, res: IntArray): Boolean {
        if (code != REQ_BT) return false
        val granted = res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            // Il receiver va riregistrato perché i broadcast Bluetooth
            // arrivino col permesso appena concesso.
            unregisterReceiver()
            registerReceiver()
            requestA2dpProxy()
            setupMediaSessions()
            if (pendingEnable) applyEnabled(true)
        } else {
            pendingEnable = false
            // Permesso negato: interruttore spento, così lo stato è onesto.
            prefs?.edit()?.putBoolean(KEY_ENABLED, false)?.apply()
            saveError(
                "Permesso Bluetooth negato: senza il permesso «Dispositivi nelle " +
                    "vicinanze» non posso rilevare l'audio del telefono. Puoi " +
                    "concederlo da Impostazioni > App > " + appName() +
                    " > Autorizzazioni, poi riaccendere l'interruttore qui sopra."
            )
            onChanged?.invoke()
        }
        return true
    }

    private fun appName(): String = try {
        val c = appCtx ?: return "questa app"
        c.applicationInfo.loadLabel(c.packageManager).toString()
    } catch (e: Exception) {
        "questa app"
    }

    private fun hasBtPermission(): Boolean {
        val c = appCtx ?: return false
        return Build.VERSION.SDK_INT < 31 ||
            c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestBtPermission(): Boolean {
        val a = activityRef?.get() ?: return false
        return try {
            a.requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQ_BT)
            true
        } catch (e: Exception) {
            false
        }
    }

    // ---------------------------------------------------------------- receiver

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            when (action) {
                ACTION_CLAIM -> onClaimBroadcast(intent)
                ACTION_A2DP_SINK_PLAYING -> {
                    val state = stateExtra(intent)
                    when (state) {
                        STATE_PLAYING -> onPhonePlaying("canale musica Bluetooth (A2DP)", true)
                        STATE_NOT_PLAYING -> onPhoneStopped("canale musica Bluetooth fermo")
                    }
                }
                ACTION_A2DP_PLAYING -> {
                    // Variante non-sink che alcuni firmware mandano al posto
                    // di quella A2DP_SINK: stesso stato 10/11, da verificare.
                    when (stateExtra(intent)) {
                        STATE_PLAYING -> onPhonePlaying("canale musica Bluetooth (variante A2DP)", false)
                        STATE_NOT_PLAYING -> onPhoneStopped("canale musica Bluetooth fermo")
                    }
                }
                ACTION_AVRCP_PLAYBACK -> {
                    // Valori AVRCP: 1 = in riproduzione, 0/2 = fermo/in pausa.
                    val avrcpState = intent.getIntExtra(EXTRA_AVRCP_STATE, -1)
                        .takeIf { it != -1 }
                        ?: intent.getIntExtra(
                            "android.bluetooth.profile.extra.PLAYBACK_STATE", -1
                        )
                    when (avrcpState) {
                        1 -> onPhonePlaying("AVRCP del telefono", false)
                        0, 2 -> onPhoneStopped("AVRCP fermo")
                    }
                }
                ACTION_A2DP_SINK_CONN -> {
                    val state = stateExtra(intent)
                    if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        onPhoneStopped("musica Bluetooth scollegata")
                    }
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED ->
                    onPhoneStopped("telefono scollegato")
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR
                    )
                    if (state == BluetoothAdapter.STATE_OFF) {
                        onPhoneStopped("Bluetooth spento")
                    }
                }
            }
        }
    }

    /** Lo stato può stare in chiavi diverse secondo il firmware: le provo tutte. */
    private fun stateExtra(intent: Intent): Int {
        for (k in arrayOf(
            "android.bluetooth.profile.extra.STATE",
            "android.bluetooth.a2dp-sink.profile.extra.STATE",
            "android.bluetooth.a2dp.profile.extra.STATE"
        )) {
            val v = intent.getIntExtra(k, Int.MIN_VALUE)
            if (v != Int.MIN_VALUE) return v
        }
        return -1
    }

    private fun registerReceiver() {
        if (receiverOn) return
        val c = appCtx ?: return
        val filter = IntentFilter().apply {
            addAction(ACTION_CLAIM)
            addAction(ACTION_A2DP_SINK_PLAYING)
            addAction(ACTION_A2DP_PLAYING)
            addAction(ACTION_AVRCP_PLAYBACK)
            addAction(ACTION_A2DP_SINK_CONN)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                c.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                c.registerReceiver(receiver, filter)
            }
            receiverOn = true
        } catch (e: Exception) {
            receiverOn = false
        }
    }

    private fun unregisterReceiver() {
        if (!receiverOn) return
        try {
            appCtx?.unregisterReceiver(receiver)
        } catch (e: Exception) {
        }
        receiverOn = false
    }

    // ------------------------------------------------------- proxy A2DP (verifica)

    private val a2dpListener = object : BluetoothProfile.ServiceListener {
        override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
            a2dpProxy = proxy
        }

        override fun onServiceDisconnected(profile: Int) {
            a2dpProxy = null
        }
    }

    private fun requestA2dpProxy() {
        if (a2dpProxy != null) return
        val c = appCtx ?: return
        try {
            adapter?.getProfileProxy(c, a2dpListener, profileA2dpSink)
        } catch (e: Exception) {
        }
    }

    private fun a2dpConnectedDevices(): List<BluetoothDevice>? {
        val proxy = a2dpProxy ?: return null
        return try {
            val r = proxy.javaClass.getMethod("getConnectedDevices").invoke(proxy)
            (r as? List<*>)?.filterIsInstance<BluetoothDevice>() ?: emptyList()
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Il telefono sta davvero mandando audio A2DP? true/false se il proxy
     * risponde, null se il firmware non lo espone a un'app normale.
     */
    private fun a2dpPlayingNow(): Boolean? {
        val proxy = a2dpProxy ?: return null
        val devices = a2dpConnectedDevices() ?: return null
        if (devices.isEmpty()) return false
        for (d in devices) {
            try {
                val m = proxy.javaClass.getMethod("isA2dpPlaying", BluetoothDevice::class.java)
                if (m.invoke(proxy, d) == true) return true
            } catch (e: Exception) {
                return null
            }
        }
        return false
    }

    // ------------------------------------------------------ sessioni media (ripiego)

    private var mediaSessionsOn = false
    private val mediaControllers = ArrayList<MediaController>()
    private val mediaCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            when (state?.state) {
                PlaybackState.STATE_PLAYING -> onPhonePlaying("sessione media Bluetooth", false)
                PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED ->
                    onPhoneStopped("sessione media Bluetooth ferma")
            }
        }
    }

    /**
     * Sessioni media delle sole app Bluetooth: richiede l'accesso alle
     * notifiche per questa app. Se manca, il segnale non c'è e basta: restano
     * i broadcast A2DP/AVRCP.
     */
    private fun setupMediaSessions() {
        if (mediaSessionsOn) return
        val c = appCtx ?: return
        try {
            val msm = c.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
                ?: return
            val listener = ownNotificationListener(c) ?: run {
                prefs?.edit()?.putBoolean(KEY_MEDIA_SIGNAL, false)?.apply()
                return
            }
            val update = { controllers: List<MediaController> ->
                for (old in mediaControllers) {
                    try {
                        old.unregisterCallback(mediaCallback)
                    } catch (e: Exception) {
                    }
                }
                mediaControllers.clear()
                for (mc in controllers) {
                    if (!isBluetoothPackage(mc.packageName)) continue
                    try {
                        mc.registerCallback(mediaCallback, ui)
                        mediaControllers.add(mc)
                        if (mc.playbackState?.state == PlaybackState.STATE_PLAYING) {
                            onPhonePlaying("sessione media Bluetooth", false)
                        }
                    } catch (e: Exception) {
                    }
                }
            }
            update(msm.getActiveSessions(listener))
            msm.addOnActiveSessionsChangedListener({ controllers ->
                if (controllers != null) update(controllers)
            }, listener, ui)
            mediaSessionsOn = true
            prefs?.edit()?.putBoolean(KEY_MEDIA_SIGNAL, true)?.apply()
        } catch (e: Exception) {
            // SecurityException senza accesso notifiche: segnale assente.
            prefs?.edit()?.putBoolean(KEY_MEDIA_SIGNAL, false)?.apply()
        }
    }

    /** Componente del listener notifiche di QUESTA app, se dichiarato. */
    private fun ownNotificationListener(c: Context): ComponentName? {
        return try {
            val intent = Intent("android.service.notification.NotificationListenerService")
            val services = c.packageManager.queryIntentServices(intent, 0)
            for (ri in services) {
                val si = ri.serviceInfo ?: continue
                if (si.packageName == c.packageName) {
                    return ComponentName(si.packageName, si.name)
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }

    private fun isBluetoothPackage(pkg: String?): Boolean {
        if (pkg.isNullOrEmpty()) return false
        val p = pkg.lowercase(Locale.US)
        if (p == appCtx?.packageName) return false
        val btPkg = prefs?.getString(KEY_BT_PACKAGE, null)
        return p == btPkg || p.contains("bluetooth") || p.contains(".bt.") ||
            p.endsWith(".bt") || p.contains("a2dp")
    }

    // ------------------------------------------------------------ chiamata attiva

    /** Chiamata HFP/vivavoce in corso: in quel caso non si commuta mai. */
    private fun callActive(): Boolean {
        val c = appCtx ?: return false
        return try {
            val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            @Suppress("DEPRECATION")
            val sco = try {
                am.isBluetoothScoOn
            } catch (e: Exception) {
                false
            }
            val telecom = if (Build.VERSION.SDK_INT >= 31) {
                try {
                    (c.getSystemService(Context.TELECOM_SERVICE) as? TelecomManager)
                        ?.isInCall == true
                } catch (e: Exception) {
                    false
                }
            } else {
                false
            }
            am.mode == AudioManager.MODE_IN_CALL ||
                am.mode == AudioManager.MODE_IN_COMMUNICATION ||
                am.mode == AudioManager.MODE_RINGTONE || sco || telecom
        } catch (e: Exception) {
            false
        }
    }

    // ------------------------------------------------------------- eventi telefono

    private fun onPhonePlaying(source: String, trusted: Boolean) {
        if (!enabled) return
        ui.removeCallbacks(endDebounce)
        if (phonePlaying) return // già in sessione: niente nuovi claim (no loop)
        // Segnali secondari: se il proxy dice che nessun telefono è collegato
        // in A2DP, è un falso positivo locale (es. app Bluetooth a vuoto).
        if (!trusted) {
            val devices = a2dpConnectedDevices()
            if (devices != null && devices.isEmpty()) return
        }
        phonePlaying = true
        phonePlayingSince = SystemClock.elapsedRealtime()
        if (role != Role.NONE) return // ripresa dentro la stessa sessione
        saveEvent("audio telefono iniziato ($source)")
        if (callActive()) {
            saveEvent("audio telefono rilevato ma chiamata in corso: nessun passaggio")
            return
        }
        val local = hooks?.localPlaying() == true
        when {
            foreground -> claimNow()
            local -> {
                // In background ma musica locale in corso: protocollo
                // anti-conflitto, CarPlayer in background aspetta 1400 ms il
                // claim dell'altra app (launcher in background 700 ms, app
                // in primo piano 0 ms), altrimenti gestisco io.
                role = Role.WAIT_CLAIM
                ui.postDelayed(claimDelayed, CLAIM_WAIT_BG_MS)
            }
            else -> saveEvent(
                "audio telefono rilevato ($source), ma nessuna musica locale e " +
                    "app non in primo piano: nessun passaggio"
            )
        }
        onChanged?.invoke()
    }

    private fun onPhoneStopped(source: String) {
        if (!phonePlaying) return
        phonePlaying = false
        saveEvent("audio telefono finito ($source), attendo il silenzio")
        ui.removeCallbacks(claimDelayed)
        if (role == Role.WAIT_CLAIM) role = Role.NONE
        if (role == Role.CLAIMER || role == Role.FOLLOWER) {
            ui.removeCallbacks(endDebounce)
            // Debounce: 2,5 s di silenzio per chi gestisce; chi segue aspetta
            // altri 2,5 s il "release" dell'altra app prima di chiudere da solo.
            ui.postDelayed(endDebounce, if (role == Role.CLAIMER) SILENCE_MS else SILENCE_MS + GRACE_MS)
        }
        onChanged?.invoke()
    }

    private val claimDelayed = object : Runnable {
        override fun run() {
            if (role == Role.WAIT_CLAIM && phonePlaying && enabled) claimNow()
        }
    }

    private val endDebounce = object : Runnable {
        override fun run() {
            // Verifica finale: se il proxy dice che il telefono suona ancora,
            // il segnale di stop era prematuro; aspetto il prossimo stop.
            if (a2dpPlayingNow() == true) {
                phonePlaying = true
                saveEvent("segnale di fine prematuro: il telefono sta ancora suonando")
                return
            }
            when (role) {
                Role.CLAIMER -> finishClaimer("silenzio rilevato")
                Role.FOLLOWER -> finishFollower("release non ricevuta dall'altra app")
                else -> {
                }
            }
        }
    }

    private val heartbeat = object : Runnable {
        override fun run() {
            if (role == Role.CLAIMER && phonePlaying) {
                sendBroadcast("claim")
                ui.postDelayed(this, HEARTBEAT_MS)
            }
        }
    }

    /**
     * Rete di sicurezza identica al launcher: isA2dpPlaying sul proxy
     * A2DP_SINK ogni 3 s a schermo acceso, solo quando può servire (app in
     * primo piano, musica locale in corso o sessione attiva). Copre i
     * firmware che perdono i broadcast di inizio/fine riproduzione.
     */
    private val safetyNet = object : Runnable {
        override fun run() {
            ui.postDelayed(this, SAFETY_MS)
            if (!enabled || !screenOn()) return
            if (!foreground && role == Role.NONE && hooks?.localPlaying() != true) return
            when (a2dpPlayingNow()) {
                true -> if (!phonePlaying) {
                    onPhonePlaying("verifica A2DP (isA2dpPlaying)", true)
                }
                false -> if (phonePlaying && role != Role.NONE &&
                    SystemClock.elapsedRealtime() - phonePlayingSince > SAFETY_STOP_GUARD_MS
                ) {
                    onPhoneStopped("verifica A2DP: telefono fermo")
                }
                null -> {
                }
            }
        }
    }

    private fun screenOn(): Boolean = try {
        val pm = appCtx?.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm?.isInteractive != false
    } catch (e: Exception) {
        true
    }

    private fun cancelTimers() {
        ui.removeCallbacks(claimDelayed)
        ui.removeCallbacks(endDebounce)
        ui.removeCallbacks(heartbeat)
    }

    // ------------------------------------------------------------ claim / gestione

    private fun claimNow() {
        if (role == Role.CLAIMER || role == Role.FOLLOWER) return
        role = Role.CLAIMER
        claimerOwner = appCtx?.packageName ?: 
        myClaimForeground = foreground
        manualOverride = false
        switched = false
        // Prima la pausa locale (solo se stava suonando), poi il passaggio.
        wasLocalPlaying = hooks?.pauseLocal() == true
        sendBroadcast("claim")
        ui.postDelayed(heartbeat, HEARTBEAT_MS)
        switchToBtSource()
        onChanged?.invoke()
    }

    private fun onClaimBroadcast(intent: Intent) {
        val state = intent.getStringExtra("state") ?: return
        val owner = intent.getStringExtra("owner") ?: return
        if (owner == appCtx?.packageName) return
        if (!enabled) return
        when (state) {
            "claim" -> {
                if (intent.getLongExtra("expires_at", 0L) <= SystemClock.elapsedRealtime()) return
                when (role) {
                    // Primo claim vince: se sto aspettando o sono libero,
                    // rinuncio e seguo; se ho già reclamato io, resto io.
                    Role.NONE, Role.WAIT_CLAIM -> becomeFollower(owner, intent)
                    Role.FOLLOWER -> {
                        if (owner == claimerOwner) {
                            claimExpiry = intent.getLongExtra("expires_at", 0L)
                        }
                    }
                    Role.CLAIMER -> {
                    }
                }
            }
            "release" -> {
                if (role == Role.FOLLOWER && owner == claimerOwner) {
                    if (phonePlaying) {
                        // Release senza fine audio rilevata da me: chiudo al
                        // silenzio, senza riprendere sopra il vocale.
                        saveEvent("release ricevuta da " + appLabel(owner) +
                            ": chiudo al silenzio")
                        claimExpiry = 0L
                    } else {
                        finishFollower("release ricevuta da " + appLabel(owner))
                    }
                }
            }
        }
        onChanged?.invoke()
    }

    private fun becomeFollower(owner: String, intent: Intent) {
        ui.removeCallbacks(claimDelayed)
        role = Role.FOLLOWER
        claimerOwner = owner
        claimExpiry = intent.getLongExtra("expires_at", 0L)
        if (!phonePlaying) phonePlayingSince = SystemClock.elapsedRealtime()
        phonePlaying = true
        manualOverride = false
        switched = false
        // La pausa locale resta responsabilità di CarPlayer anche se il
        // cambio sorgente lo fa l'altra app.
        wasLocalPlaying = hooks?.pauseLocal() == true
        saveEvent("passaggio gestito da " + appLabel(owner) +
            if (wasLocalPlaying) "; musica locale messa in pausa" else "")
    }

    private fun finishClaimer(reason: String) {
        val doReturn = switched && !manualOverride
        val doResume = wasLocalPlaying && !manualOverride
        hidePill()
        cancelTimers()
        role = Role.NONE
        switched = false
        wasLocalPlaying = false
        manualOverride = false
        if (doReturn) {
            try {
                hooks?.bringToFront()
                saveReturn("richiesto ritorno a " + appName() + " ($reason)")
                clearError()
            } catch (e: Exception) {
                saveError("Ritorno a " + appName() + " non riuscito: " +
                    e.javaClass.simpleName)
            }
        } else {
            saveReturn(
                if (manualOverride) "nessun ritorno forzato (azione manuale dell'utente)"
                else "nessun ritorno necessario ($reason)"
            )
        }
        if (doResume) {
            // Piccola attesa perché la schermata torni davanti prima del play.
            ui.postDelayed({ hooks?.resumeLocal() }, RESUME_DELAY_MS)
        }
        // Release a fine ritorno, come da protocollo.
        sendBroadcast("release")
        onChanged?.invoke()
    }

    private fun finishFollower(reason: String) {
        val doResume = wasLocalPlaying && !manualOverride
        cancelTimers()
        role = Role.NONE
        switched = false
        wasLocalPlaying = false
        manualOverride = false
        saveReturn("chiusura da seguace ($reason)" +
            if (doResume) "; ripresa musica locale" else "")
        if (doResume) hooks?.resumeLocal()
        onChanged?.invoke()
    }

    private fun appLabel(owner: String): String =
        if (owner == "com.carplayer.app") "CarPlayer" else "CarLauncherCP"

    /** Broadcast del protocollo anti-conflitto, identico al launcher. */
    private fun sendBroadcast(state: String) {
        val c = appCtx ?: return
        claimExpiry = SystemClock.elapsedRealtime() + CLAIM_TTL_MS
        val base = Intent(ACTION_CLAIM).apply {
            putExtra("owner", c.packageName)
            putExtra("state", state)
            putExtra("expires_at", claimExpiry)
            putExtra("foreground", myClaimForeground)
        }
        try {
            c.sendBroadcast(base)
        } catch (e: Exception) {
        }
        // Anche esplicito verso l'altra app: gli impliciti possono essere
        // filtrati da alcuni firmware; i duplicati sono innocui (stesso
        // owner/state, il primo claim vince e il release chiude una volta).
        for (pkg in KNOWN_PACKAGES) {
            if (pkg == c.packageName) continue
            try {
                c.sendBroadcast(Intent(base).setPackage(pkg))
            } catch (e: Exception) {
            }
        }
    }

    // ------------------------------------------------------------- pillola Torna

    /**
     * Pillola discreta «Audio telefono • Torna» sopra la sorgente Bluetooth,
     * solo se il permesso sopra le app è già concesso. Tocco: ritorno e
     * ripresa immediati su scelta dell'utente, sessione chiusa con release.
     */
    private fun showPill() {
        val c = appCtx ?: return
        if (pill != null) return
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(c)) return
        try {
            val tv = TextView(c)
            tv.text = "Audio telefono  •  Torna"
            tv.setTextColor(Color.WHITE)
            tv.textSize = 16f
            val padH = (22 * c.resources.displayMetrics.density).toInt()
            val padV = (12 * c.resources.displayMetrics.density).toInt()
            tv.setPadding(padH, padV, padH, padV)
            tv.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 40 * c.resources.displayMetrics.density
                setColor(0xE61B2432.toInt())
                setStroke(2, Color.WHITE)
            }
            tv.setOnClickListener {
                manualOverride = false
                finishClaimer("tasto Torna")
            }
            val type = if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            params.y = (28 * c.resources.displayMetrics.density).toInt()
            (c.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .addView(tv, params)
            pill = tv
        } catch (e: Exception) {
            pill = null
        }
    }

    private fun hidePill() {
        val tv = pill ?: return
        pill = null
        try {
            (appCtx?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                ?.removeView(tv)
        } catch (e: Exception) {
        }
    }

    // ------------------------------------------------------- sorgente Bluetooth

    /**
     * Apre l'app/sorgente Bluetooth audio di sistema. Su queste autoradio il
     * cambio sorgente vero lo fa il firmware quando la sua app Bluetooth viene
     * in primo piano: da un'app normale non c'è un'API sorgente/MCU, quindi
     * l'apertura è una richiesta e la diagnostica dice com'è andata.
     */
    private fun switchToBtSource() {
        val c = appCtx ?: return
        val target = discoverBtApp()
        if (target == null) {
            switched = false
            saveSwitch("nessuna app Bluetooth audio trovata")
            saveError(
                "Non ho trovato un'app/sorgente Bluetooth audio apribile su " +
                    "questa autoradio: la musica locale è in pausa, ma la " +
                    "sorgente va cambiata a mano. Se l'app Bluetooth ha un " +
                    "nome particolare, la diagnostica qui sopra mostra cosa " +
                    "è stato cercato."
            )
            return
        }
        val (pkg, label) = target
        try {
            val intent = c.packageManager.getLaunchIntentForPackage(pkg)
                ?: throw IllegalStateException("nessuna schermata di avvio")
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            c.startActivity(intent)
            switched = true
            switchedAt = System.currentTimeMillis()
            saveSwitch("richiesta apertura sorgente Bluetooth «$label» ($pkg)")
            clearError()
            showPill()
        } catch (e: Exception) {
            switched = false
            saveSwitch("apertura sorgente Bluetooth «$label» ($pkg) non riuscita")
            saveError(
                "L'autoradio ha bloccato l'apertura della sorgente Bluetooth " +
                    "«$label» ($pkg): " + e.javaClass.simpleName +
                    (e.message?.let { " - $it" } ?: "") +
                    ". La musica locale resta in pausa e riprende a fine vocale."
            )
        }
    }

    private fun discoverBtAppAsync() {
        Thread {
            discoverBtApp()
            ui.post { onChanged?.invoke() }
        }.start()
    }

    /**
     * Individua a runtime l'app Bluetooth audio: prima i pacchetti noti del
     * mondo autoradio Android, poi le app avviabili con nome Bluetooth/BT
     * Music/A2DP, con punteggio. Ritorna (pacchetto, nome) o null.
     */
    private fun discoverBtApp(): Pair<String, String>? {
        val c = appCtx ?: return null
        val pm = c.packageManager
        var best: Pair<String, String>? = null
        var bestScore = 39 // sotto questa soglia non è una sorgente Bluetooth

        fun consider(pkg: String, label: String, base: Int) {
            if (pkg == c.packageName) return
            val p = pkg.lowercase(Locale.US)
            val l = label.lowercase(Locale.US)
            if (p.contains("carplayer") || p.contains("carlauncher")) return
            if (p == "com.android.settings" || p.contains("settings") ||
                l.contains("impostazioni") || l == "settings"
            ) return
            val flat = (p + " " + l).replace(Regex("[^a-z0-9]"), "")
            var score = base
            when {
                flat.contains("btmusic") || flat.contains("bluetoothmusic") ||
                    flat.contains("musicabluetooth") -> score += 100
                flat.contains("a2dp") -> score += 90
                l == "bluetooth" -> score += 70
                flat.contains("bluetooth") -> score += 60
                p.contains(".bt.") || p.endsWith(".bt") -> score += 60
                l.contains("bt music") || l.contains("musica bt") -> score += 80
                Regex("\\bbt\\b").containsMatchIn(l) -> score += 40
            }
            if (score > bestScore) {
                // Deve essere davvero apribile.
                val launch = try {
                    pm.getLaunchIntentForPackage(pkg)
                } catch (e: Exception) {
                    null
                }
                if (launch != null) {
                    bestScore = score
                    best = pkg to label
                }
            }
        }

        for (pkg in KNOWN_BT_PACKAGES) {
            try {
                val info = pm.getApplicationInfo(pkg, 0)
                consider(pkg, info.loadLabel(pm).toString(), 50)
            } catch (e: Exception) {
                // pacchetto assente su questa autoradio
            }
        }
        try {
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            for (ri in pm.queryIntentActivities(main, 0)) {
                val ai = ri.activityInfo ?: continue
                val label = try {
                    ri.loadLabel(pm).toString()
                } catch (e: Exception) {
                    ai.packageName
                }
                consider(ai.packageName, label, 0)
            }
        } catch (e: Exception) {
        }
        val found = best
        if (found != null) {
            prefs?.edit()
                ?.putString(KEY_BT_PACKAGE, found.first)
                ?.putString(KEY_BT_LABEL, found.second)
                ?.apply()
        }
        return found
    }

    // --------------------------------------------------------------- diagnostica

    /** Riga di stato nelle impostazioni: interruttore, evento, sorgente, esiti. */
    fun statusText(): String {
        val sb = StringBuilder()
        sb.append(
            when {
                !enabled -> "Stato: spento — l'audio del telefono si sente solo " +
                    "se l'autoradio è già sulla sorgente Bluetooth."
                !hasBtPermission() -> "Stato: attivo, ma manca il permesso " +
                    "Bluetooth. Spegni e riaccendi l'interruttore per concederlo."
                role == Role.CLAIMER -> "Stato: audio telefono in corso, " +
                    "passaggio gestito da " + appName() + "."
                role == Role.FOLLOWER -> "Stato: audio telefono in corso, " +
                    "passaggio gestito da " + appLabel(claimerOwner) + "."
                else -> "Stato: attivo, in ascolto dell'audio del telefono."
            }
        )
        val btLabel = prefs?.getString(KEY_BT_LABEL, null)
        val btPkg = prefs?.getString(KEY_BT_PACKAGE, null)
        sb.append("\nSorgente Bluetooth: ")
        sb.append(
            if (btLabel != null && btPkg != null) "«$btLabel» ($btPkg)"
            else "non ancora trovata su questa autoradio"
        )
        prefs?.getString(KEY_EVENT, null)?.let { sb.append("\nUltimo evento: ").append(it) }
        prefs?.getString(KEY_SWITCH, null)?.let { sb.append("\nUltimo passaggio: ").append(it) }
        prefs?.getString(KEY_RETURN, null)?.let { sb.append("\nUltimo ritorno: ").append(it) }
        if (prefs?.getBoolean(KEY_MEDIA_SIGNAL, true) == false) {
            sb.append(
                "\nSegnale sessioni media non disponibile (manca l'accesso " +
                    "alle notifiche): restano i segnali Bluetooth A2DP/AVRCP."
            )
        }
        return sb.toString()
    }

    /** Ultimo errore salvato (null se nessuno / ultimo passaggio riuscito). */
    fun diagnosticText(): String? =
        prefs?.getString(KEY_DIAG, null)?.takeIf { it.isNotBlank() }

    private fun nowLabel(): String =
        SimpleDateFormat("HH:mm:ss", Locale.ITALY).format(Date())

    private fun saveEvent(text: String) {
        prefs?.edit()?.putString(KEY_EVENT, nowLabel() + " — " + text)?.apply()
    }

    private fun saveSwitch(text: String) {
        prefs?.edit()?.putString(KEY_SWITCH, nowLabel() + " — " + text)?.apply()
    }

    private fun saveReturn(text: String) {
        prefs?.edit()?.putString(KEY_RETURN, nowLabel() + " — " + text)?.apply()
    }

    private fun saveError(text: String) {
        prefs?.edit()?.putString(KEY_DIAG, text)?.apply()
    }

    private fun clearError() {
        prefs?.edit()?.remove(KEY_DIAG)?.apply()
    }

    companion object {
        private const val REQ_BT = 7102
        private const val SILENCE_MS = 2500L
        private const val GRACE_MS = 2500L
        private const val HEARTBEAT_MS = 12000L
        private const val CLAIM_TTL_MS = 30000L
        private const val CLAIM_WAIT_BG_MS = 1400L
        private const val SAFETY_MS = 3000L
        private const val SAFETY_STOP_GUARD_MS = 6000L
        private const val RESUME_DELAY_MS = 350L
        private const val MANUAL_GUARD_MS = 1200L

        private const val STATE_PLAYING = 10
        private const val STATE_NOT_PLAYING = 11

        // Protocollo anti-conflitto, identico in CarPlayer e CarLauncherCP.
        private const val ACTION_CLAIM = "com.cp.btaudio.CLAIM"
        private val KNOWN_PACKAGES = listOf("com.carplayer.app", "com.carlaunchercp")

        private const val ACTION_A2DP_SINK_PLAYING =
            "android.bluetooth.a2dp-sink.profile.action.PLAYING_STATE_CHANGED"
        private const val ACTION_A2DP_PLAYING =
            "android.bluetooth.a2dp.profile.action.PLAYING_STATE_CHANGED"
        private const val ACTION_A2DP_SINK_CONN =
            "android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED"
        private const val ACTION_AVRCP_PLAYBACK =
            "android.bluetooth.avrcp-controller.profile.action.PLAYBACK_STATE_CHANGED"
        private const val EXTRA_AVRCP_STATE =
            "android.bluetooth.avrcp-controller.profile.extra.PLAYBACK_STATE"

        /** Pacchetti Bluetooth noti delle autoradio Android (SYU/FYT, MTC, TS…). */
        private val KNOWN_BT_PACKAGES = listOf(
            "com.syu.bt", "com.syu.bluetooth", "com.microntek.bluetooth",
            "com.mtc.bluetooth", "com.ts.bluetooth", "com.topway.bluetooth",
            "com.autochips.bluetooth", "com.spd.bluetooth", "com.nwd.bluetooth",
            "com.hzbhd.bluetooth", "com.fyt.bluetooth", "com.car.bluetooth",
            "com.bluetooth.music", "com.bt.music", "com.android.bluetooth"
        )

        private const val KEY_ENABLED = "audioTelefono"
        private const val KEY_ASKED_PERM = "audioTelefonoPermAsked"
        private const val KEY_EVENT = "audioTelefonoEvent"
        private const val KEY_SWITCH = "audioTelefonoSwitch"
        private const val KEY_RETURN = "audioTelefonoReturn"
        private const val KEY_DIAG = "audioTelefonoDiag"
        private const val KEY_BT_PACKAGE = "audioTelefonoBtPackage"
        private const val KEY_BT_LABEL = "audioTelefonoBtLabel"
        private const val KEY_MEDIA_SIGNAL = "audioTelefonoMediaSignal"
    }
}
