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
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.os.Looper
import android.telecom.TelecomManager
import android.widget.Button
import android.widget.LinearLayout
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
 * semplice connessione), abbassa la musica locale al 12% e la mette in pausa
 * se stava suonando, apre l'app/sorgente Bluetooth audio di sistema
 * individuata a runtime e, a fine audio (2,5 s di silenzio), torna indietro
 * e riprende la musica locale solo se era in corso prima. Se l'utente torna
 * a mano o agisce sui comandi durante il vocale, non gli si forza né il
 * ritorno né la ripresa. Con una chiamata HFP attiva non si commuta.
 *
 * Volume: aprendo la sorgente Bluetooth il volume generale cala molto
 * (guadagno di sorgente del firmware / ducking dell'app Bluetooth: questo
 * codice non abbassa mai il volume di sistema). Solo l'app proprietaria del
 * claim alza STREAM_MUSIC all'85% del massimo durante l'audio telefono,
 * salvando il livello precedente (anche su disco, per ripristinarlo se l'app
 * viene chiusa a metà) e ripristinandolo esattamente a fine audio, al
 * ritorno manuale, allo spegnimento dell'interruttore o se parte una
 * chiamata. Nei primi 2,5 s, se il firmware riabbassa il volume dopo
 * l'apertura della sorgente, il livello viene riapplicato; dopo, un cambio
 * di volume è considerato manuale e non viene contrastato né annullato al
 * ripristino. La diagnostica mostra prima/durante/dopo: se il livello
 * Android risulta alzato ma il suono resta basso, il calo è nel guadagno
 * MCU/firmware, che un'app normale non può comandare.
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
 * passaggio, se il permesso sopra le app è concesso, un overlay a schermo
 * intero copre l'app Bluetooth dell'autoradio: titolo dai metadati della
 * sessione media Bluetooth se disponibili, altrimenti «Messaggio vocale in
 * riproduzione» (l'app di provenienza non è distinguibile e non viene
 * inventata), barre animate e tasto grande «Torna». Senza permesso nessun
 * overlay: si vede l'app Bluetooth, come prima, e nelle impostazioni c'è
 * il pulsante per concederlo.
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

        /** Abbassa (12%) o rialza il volume del player locale durante il vocale. */
        fun setLocalDuck(on: Boolean)

        /** Riporta questa app in primo piano. */
        fun bringToFront()

        /** Titolo della traccia locale (per «In pausa: …» nell'overlay). */
        fun localTitle(): String?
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
    private var overlayRoot: LinearLayout? = null
    private var overlayTitle: TextView? = null
    private var overlaySubtitle: TextView? = null
    private var overlayPaused: TextView? = null
    private var overlayEq: PhoneEqView? = null
    private var myClaimForeground = false
    private var switched = false
    private var switchedAt = 0L
    private var wasLocalPlaying = false
    private var manualOverride = false

    // gestione volume durante l'audio telefono (solo proprietario del claim)
    private var volumeApplied = false
    private var savedVolume = -1
    private var appliedVolume = -1
    private var volumeMax = 0
    private var wasMuted = false
    private var volumeAppliedAt = 0L
    private var manualVolumeAdopted = false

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
        restorePendingVolumeOnInit()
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
                restorePhoneVolume(L.t("ritorno manuale"))
                hooks?.setLocalDuck(false)
                hideOverlay()
                saveEvent(L.t("ritorno manuale durante l'audio telefono: niente ripresa automatica"))
            }
        }
    }

    /** L'utente ha agito sui comandi locali (play/pausa/brano) durante la sessione. */
    fun notifyManualLocalAction() {
        if (role != Role.NONE && phonePlaying) {
            manualOverride = true
            wasLocalPlaying = false
            // L'utente ha ripreso il controllo: volumi di nuovo suoi.
            restorePhoneVolume(L.t("comando manuale"))
            hooks?.setLocalDuck(false)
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
                    L.t("Permesso Bluetooth mancante: senza il permesso «Dispositivi ") +
                        L.t("nelle vicinanze» non posso rilevare l'audio del telefono.")
                )
                onChanged?.invoke()
            }
            return
        }
        applyEnabled(want)
    }

    /**
     * Valore arrivato da CarLauncherCP: stesso effetto immediato del tocco
     * sull'interruttore, ma senza chiedere permessi da background (se il
     * permesso Bluetooth manca qui, lo dice lo stato in impostazioni) e
     * senza reinviare il valore alla gemella.
     */
    fun applySynced(ctx: Context, want: Boolean) {
        if (prefs == null) init(ctx, "carplayer", null)
        if (want == enabled) {
            onChanged?.invoke()
            return
        }
        applyEnabled(want, fromSync = true)
    }

    private fun applyEnabled(want: Boolean, fromSync: Boolean = false) {
        pendingEnable = false
        val ctx = appCtx
        if (!fromSync && ctx != null && want != enabled) {
            // Cambiamento vero dell'utente: timbra e sincronizza con
            // CarLauncherCP (salva anche il valore).
            SincronizzazioneCP.recordLocalChange(ctx, SincronizzazioneCP.KEY_AUDIO, want)
        } else {
            prefs?.edit()?.putBoolean(KEY_ENABLED, want)?.apply()
        }
        if (want) {
            registerReceiver()
            requestA2dpProxy()
            setupMediaSessions()
            discoverBtAppAsync()
            saveEvent(L.t("interruttore attivato"))
        } else {
            // Spegnimento durante una sessione: smetto di gestire senza
            // forzare ritorno/ripresa; l'altra app chiude da sola al silenzio.
            // Il volume però va ripristinato subito, è una nostra modifica.
            restorePhoneVolume(L.t("interruttore spento"))
            hooks?.setLocalDuck(false)
            if (role == Role.CLAIMER) sendBroadcast("release")
            hideOverlay()
            cancelTimers()
            role = Role.NONE
            phonePlaying = false
            switched = false
            wasLocalPlaying = false
            manualOverride = false
            saveEvent(L.t("interruttore disattivato"))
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
                L.t("Permesso Bluetooth negato: senza il permesso «Dispositivi nelle ") +
                    L.t("vicinanze» non posso rilevare l'audio del telefono. Puoi ") +
                    L.t("concederlo da Impostazioni > App > ") + appName() +
                    L.t(" > Autorizzazioni, poi riaccendere l'interruttore qui sopra.")
            )
            onChanged?.invoke()
        }
        return true
    }

    private fun appName(): String {
        val c = appCtx ?: return L.t("questa app")
        return try {
            c.applicationInfo.loadLabel(c.packageManager).toString()
        } catch (e: Exception) {
            L.t("questa app")
        }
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
                        STATE_PLAYING -> onPhonePlaying(L.t("canale musica Bluetooth (A2DP)"), true)
                        STATE_NOT_PLAYING -> onPhoneStopped(L.t("canale musica Bluetooth fermo"))
                    }
                }
                ACTION_A2DP_PLAYING -> {
                    // Variante non-sink che alcuni firmware mandano al posto
                    // di quella A2DP_SINK: stesso stato 10/11, da verificare.
                    when (stateExtra(intent)) {
                        STATE_PLAYING -> onPhonePlaying(L.t("canale musica Bluetooth (variante A2DP)"), false)
                        STATE_NOT_PLAYING -> onPhoneStopped(L.t("canale musica Bluetooth fermo"))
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
                        1 -> onPhonePlaying(L.t("AVRCP del telefono"), false)
                        0, 2 -> onPhoneStopped(L.t("AVRCP fermo"))
                    }
                }
                ACTION_A2DP_SINK_CONN -> {
                    val state = stateExtra(intent)
                    if (state == BluetoothProfile.STATE_DISCONNECTED) {
                        onPhoneStopped(L.t("musica Bluetooth scollegata"))
                    }
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED ->
                    onPhoneStopped(L.t("telefono scollegato"))
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(
                        BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR
                    )
                    if (state == BluetoothAdapter.STATE_OFF) {
                        onPhoneStopped(L.t("Bluetooth spento"))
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
                PlaybackState.STATE_PLAYING -> {
                    onPhonePlaying(L.t("sessione media Bluetooth"), false)
                    updateOverlayTexts()
                }
                PlaybackState.STATE_PAUSED, PlaybackState.STATE_STOPPED ->
                    onPhoneStopped(L.t("sessione media Bluetooth ferma"))
            }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            // Titolo/artista della traccia Bluetooth arrivati o cambiati:
            // se l'overlay è visibile, aggiorna solo i testi.
            updateOverlayTexts()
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
                            onPhonePlaying(L.t("sessione media Bluetooth"), false)
                        }
                    } catch (e: Exception) {
                    }
                }
            }
            update(msm.getActiveSessions(listener))
            msm.addOnActiveSessionsChangedListener({ controllers ->
                if (controllers != null) {
                    update(controllers)
                    updateOverlayTexts()
                }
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
        saveEvent(L.t("audio telefono iniziato") + " (" + source + ")")
        if (callActive()) {
            saveEvent(L.t("audio telefono rilevato ma chiamata in corso: nessun passaggio"))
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
                L.t("audio telefono rilevato") + " (" + source + "), " + L.t("ma nessuna musica locale e ") +
                    L.t("app non in primo piano: nessun passaggio")
            )
        }
        onChanged?.invoke()
    }

    private fun onPhoneStopped(source: String) {
        if (!phonePlaying) return
        phonePlaying = false
        saveEvent(L.t("audio telefono finito") + " (" + source + "), " + L.t("attendo il silenzio"))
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
                saveEvent(L.t("segnale di fine prematuro: il telefono sta ancora suonando"))
                return
            }
            when (role) {
                Role.CLAIMER -> finishClaimer(L.t("silenzio rilevato"))
                Role.FOLLOWER -> finishFollower(L.t("release non ricevuta dall'altra app"))
                else -> {
                }
            }
        }
    }

    private val heartbeat = object : Runnable {
        override fun run() {
            if (role == Role.CLAIMER && phonePlaying) {
                if (volumeApplied && callActive()) {
                    // Chiamata partita durante il vocale: volume subito a
                    // posto e niente ripresa locale sopra la chiamata.
                    restorePhoneVolume(L.t("chiamata in corso"))
                    hooks?.setLocalDuck(false)
                    hideOverlay()
                    manualOverride = true
                    wasLocalPlaying = false
                    saveEvent(L.t("chiamata in corso durante l'audio telefono: volume ripristinato"))
                } else {
                    checkManualVolume()
                }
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
            // Chiamata partita durante il vocale: l'overlay non deve coprire
            // la schermata di chiamata (controllo anche nell'heartbeat).
            if (overlayRoot != null && callActive()) hideOverlay()
            if (!enabled || !screenOn()) return
            if (!foreground && role == Role.NONE && hooks?.localPlaying() != true) return
            when (a2dpPlayingNow()) {
                true -> if (!phonePlaying) {
                    onPhonePlaying(L.t("verifica A2DP (isA2dpPlaying)"), true)
                }
                false -> if (phonePlaying && role != Role.NONE &&
                    SystemClock.elapsedRealtime() - phonePlayingSince > SAFETY_STOP_GUARD_MS
                ) {
                    onPhoneStopped(L.t("verifica A2DP: telefono fermo"))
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
        claimerOwner = appCtx?.packageName ?: ""
        myClaimForeground = foreground
        manualOverride = false
        switched = false
        // Prima duck + pausa locale (solo se stava suonando), poi volume
        // telefono alzato e passaggio alla sorgente Bluetooth.
        hooks?.setLocalDuck(true)
        wasLocalPlaying = hooks?.pauseLocal() == true
        sendBroadcast("claim")
        applyPhoneVolume()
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
                        saveEvent(L.t("release ricevuta da ") + appLabel(owner) +
                            L.t(": chiudo al silenzio"))
                        claimExpiry = 0L
                    } else {
                        finishFollower(L.t("release ricevuta da ") + appLabel(owner))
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
        // Duck + pausa locale restano responsabilità di CarPlayer anche se
        // il cambio sorgente e il volume li gestisce l'altra app.
        hooks?.setLocalDuck(true)
        wasLocalPlaying = hooks?.pauseLocal() == true
        saveEvent(L.t("passaggio gestito da ") + appLabel(owner) +
            if (wasLocalPlaying) L.t("; musica locale messa in pausa") else "")
    }

    private fun finishClaimer(reason: String) {
        val doReturn = switched && !manualOverride
        val doResume = wasLocalPlaying && !manualOverride
        restorePhoneVolume(reason)
        hooks?.setLocalDuck(false)
        hideOverlay()
        cancelTimers()
        role = Role.NONE
        switched = false
        wasLocalPlaying = false
        manualOverride = false
        if (doReturn) {
            try {
                hooks?.bringToFront()
                saveReturn(L.t("richiesto ritorno a ") + appName() + " ($reason)")
                clearError()
            } catch (e: Exception) {
                saveError(L.t("Ritorno a ") + appName() + L.t(" non riuscito: ") +
                    e.javaClass.simpleName)
            }
        } else {
            saveReturn(
                if (manualOverride) L.t("nessun ritorno forzato (azione manuale dell'utente)")
                else L.t("nessun ritorno necessario") + " (" + reason + ")"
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
        hooks?.setLocalDuck(false)
        hideOverlay() // sicurezza: da seguace l'overlay non si mostra, ma non resta mai appeso
        cancelTimers()
        role = Role.NONE
        switched = false
        wasLocalPlaying = false
        manualOverride = false
        saveReturn(L.t("chiusura da seguace") + " (" + reason + ")" +
            if (doResume) L.t("; ripresa musica locale") else "")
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

    // ------------------------------------------------------------ volume telefono

    private fun audioManager(): AudioManager? = try {
        appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    } catch (e: Exception) {
        null
    }

    /**
     * Alza STREAM_MUSIC all'85% del massimo (mai abbassarlo sotto il livello
     * scelto dall'utente) per compensare il calo di guadagno della sorgente
     * Bluetooth. Solo il proprietario del claim chiama questa funzione.
     */
    private fun applyPhoneVolume() {
        if (volumeApplied) return // vocali consecutivi: niente oscillazioni
        val am = audioManager() ?: return
        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (max <= 0) return
            val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val target = maxOf(current, (max * VOLUME_PERCENT + 99) / 100)
            savedVolume = current
            volumeMax = max
            @Suppress("DEPRECATION")
            wasMuted = try {
                am.isStreamMute(AudioManager.STREAM_MUSIC)
            } catch (e: Exception) {
                false
            }
            manualVolumeAdopted = false
            volumeAppliedAt = SystemClock.elapsedRealtime()
            // Salvataggio su disco PRIMA di toccare il volume: se l'app viene
            // chiusa a metà vocale, al prossimo avvio si ripristina.
            prefs?.edit()
                ?.putInt(KEY_VOL_SAVED, savedVolume)
                ?.putInt(KEY_VOL_APPLIED, target)
                ?.putBoolean(KEY_VOL_MUTED, wasMuted)
                ?.apply()
            if (wasMuted) {
                @Suppress("DEPRECATION")
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0
                )
            }
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            appliedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            volumeApplied = true
            saveVolumeDiag(
                L.t("prima ") + savedVolume + "/" + max + L.t(", durante l'audio telefono ") +
                    appliedVolume.toString() + "/" + max + L.t(" (richiesto ") + target + "/" + max + ")" +
                    if (appliedVolume < target) {
                        L.t(": l'autoradio ha tenuto un livello più basso di ") +
                            L.t("quello richiesto")
                    } else {
                        ""
                    }
            )
            // Il firmware può riabbassare il volume appena la sorgente
            // Bluetooth si apre: riapplico nei primi istanti (vedi guard).
            ui.removeCallbacks(volumeGuard)
            ui.postDelayed(volumeGuard, VOLUME_GUARD_MS)
            ui.postDelayed(volumeGuard, VOLUME_SETTLE_MS)
        } catch (e: Exception) {
            volumeApplied = false
            saveVolumeDiag(L.t("gestione volume non riuscita: ") + e.javaClass.simpleName)
        }
    }

    private val volumeGuard = object : Runnable {
        override fun run() {
            if (!volumeApplied || manualVolumeAdopted) return
            val am = audioManager() ?: return
            try {
                val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                if (current == appliedVolume) return
                val elapsed = SystemClock.elapsedRealtime() - volumeAppliedAt
                if (elapsed <= VOLUME_SETTLE_MS && current < appliedVolume) {
                    // Calo del firmware subito dopo l'apertura sorgente:
                    // riapplico il livello una volta, senza inseguirlo oltre.
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, appliedVolume, 0)
                    val readback = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    saveVolumeDiag(
                        L.t("il volume era calato a ") + current + "/" + volumeMax + L.t(" aprendo ") +
                            L.t("la sorgente Bluetooth, riapplicato ") +
                            readback.toString() + "/" + volumeMax + L.t(" (prima ") + savedVolume + "/" + volumeMax + ")"
                    )
                    appliedVolume = readback
                } else {
                    adoptManualVolume(current)
                }
            } catch (e: Exception) {
            }
        }
    }

    /** Cambio volume a mano durante il vocale: lo adotto, non lo contrasto. */
    private fun checkManualVolume() {
        if (!volumeApplied || manualVolumeAdopted) return
        if (SystemClock.elapsedRealtime() - volumeAppliedAt <= VOLUME_SETTLE_MS) return
        val am = audioManager() ?: return
        try {
            val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (current != appliedVolume) adoptManualVolume(current)
        } catch (e: Exception) {
        }
    }

    private fun adoptManualVolume(current: Int) {
        manualVolumeAdopted = true
        savedVolume = current
        appliedVolume = current
        prefs?.edit()?.putInt(KEY_VOL_SAVED, current)
            ?.putInt(KEY_VOL_APPLIED, current)?.apply()
        saveVolumeDiag(
            L.t("volume cambiato a mano durante l'audio telefono: lasciato a ") +
                current.toString() + "/" + volumeMax + L.t(", non viene contrastato né annullato")
        )
        onChanged?.invoke()
    }

    /** Ripristina esattamente il volume precedente (se non cambiato a mano). */
    private fun restorePhoneVolume(reason: String) {
        ui.removeCallbacks(volumeGuard)
        if (!volumeApplied) return
        volumeApplied = false
        val am = audioManager()
        try {
            if (am != null && savedVolume >= 0) {
                val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val settled = SystemClock.elapsedRealtime() - volumeAppliedAt >
                    VOLUME_SETTLE_MS
                if (!manualVolumeAdopted && settled && current != appliedVolume) {
                    // Cambiato a mano e non ancora rilevato: resta il suo.
                    saveVolumeDiag(
                        L.t("volume lasciato a ") + current + "/" + volumeMax + " " +
                            L.t("(cambiato a mano durante l'audio telefono)")
                    )
                } else {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0)
                    if (wasMuted) {
                        @Suppress("DEPRECATION")
                        am.adjustStreamVolume(
                            AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0
                        )
                    }
                    val readback = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    saveVolumeDiag(
                        L.t("volume ripristinato a ") + readback + "/" + volumeMax + " " +
                            L.t("(era ") + savedVolume + "/" + volumeMax + L.t(" prima del vocale, ") +
                            L.t("durante ") + appliedVolume + "/" + volumeMax + "; " + reason + ")"
                    )
                }
            }
        } catch (e: Exception) {
            saveVolumeDiag(L.t("ripristino volume non riuscito: ") + e.javaClass.simpleName)
        }
        savedVolume = -1
        appliedVolume = -1
        manualVolumeAdopted = false
        wasMuted = false
        prefs?.edit()?.remove(KEY_VOL_SAVED)?.remove(KEY_VOL_APPLIED)
            ?.remove(KEY_VOL_MUTED)?.apply()
    }

    /** App chiusa/sospesa a metà vocale: al riavvio il volume torna a posto. */
    private fun restorePendingVolumeOnInit() {
        val p = prefs ?: return
        if (!p.contains(KEY_VOL_SAVED)) return
        val saved = p.getInt(KEY_VOL_SAVED, -1)
        val muted = p.getBoolean(KEY_VOL_MUTED, false)
        p.edit().remove(KEY_VOL_SAVED).remove(KEY_VOL_APPLIED)
            .remove(KEY_VOL_MUTED).apply()
        val am = audioManager() ?: return
        try {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (saved in 0..max) {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
                if (muted) {
                    @Suppress("DEPRECATION")
                    am.adjustStreamVolume(
                        AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0
                    )
                }
                saveVolumeDiag(
                    L.t("volume ripristinato all'avvio a ") + saved + "/" + max + " " +
                        L.t("(app chiusa durante un audio telefono)")
                )
            }
        } catch (e: Exception) {
        }
    }

    private fun saveVolumeDiag(text: String) {
        prefs?.edit()?.putString(KEY_VOLUME, nowLabel() + " — " + text)?.apply()
    }

    // ------------------------------------------------- overlay messaggio vocale

    /**
     * Overlay a schermo intero sopra la sorgente Bluetooth, solo se il
     * permesso sopra le app è già concesso: copre l'app Bluetooth
     * dell'autoradio durante il vocale. Mostra il titolo dai metadati della
     * sessione media Bluetooth se disponibili, altrimenti «Messaggio vocale
     * in riproduzione» (WhatsApp/Telegram/altre app non sono distinguibili e
     * il nome non viene inventato), barre animate e tasto grande «Torna» con
     * lo stesso percorso di ritorno della vecchia pillola. FLAG_NOT_FOCUSABLE:
     * i tasti volume (e gli altri tasti hardware) restano all'autoradio.
     * Senza permesso non mostra niente e il comportamento è quello di prima.
     */
    private fun showOverlay() {
        val c = appCtx ?: return
        if (overlayRoot != null) {
            // Vocali consecutivi o nuovo segnale a overlay già visibile:
            // aggiorna solo i testi, niente rimozione/riaggiunta.
            updateOverlayTexts()
            return
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(c)) return
        try {
            val density = c.resources.displayMetrics.density
            fun dp(v: Int): Int = (v * density).toInt()
            val accent = Themes.accent(c)
            val bg = Themes.bgStyle(c)

            val root = LinearLayout(c)
            root.orientation = LinearLayout.VERTICAL
            root.gravity = Gravity.CENTER
            root.setPadding(dp(40), dp(32), dp(40), dp(32))
            root.background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR, intArrayOf(bg.start, bg.end)
            )

            val label = TextView(c)
            label.text = L.t("AUDIO TELEFONO")
            label.setTextColor(accent)
            label.textSize = 16f
            label.typeface = Typeface.DEFAULT_BOLD
            label.letterSpacing = 0.2f
            label.gravity = Gravity.CENTER
            root.addView(
                label,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { gravity = Gravity.CENTER_HORIZONTAL }
            )

            val title = TextView(c)
            title.setTextColor(Color.WHITE)
            title.textSize = 40f
            title.typeface = Typeface.DEFAULT_BOLD
            title.gravity = Gravity.CENTER
            title.maxLines = 3
            title.ellipsize = TextUtils.TruncateAt.END
            root.addView(
                title,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(18) }
            )

            val subtitle = TextView(c)
            subtitle.setTextColor(0xFFE4EAF3.toInt())
            subtitle.textSize = 20f
            subtitle.gravity = Gravity.CENTER
            subtitle.maxLines = 2
            subtitle.ellipsize = TextUtils.TruncateAt.END
            root.addView(
                subtitle,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            )

            val eq = PhoneEqView(c, accent)
            root.addView(
                eq,
                LinearLayout.LayoutParams(dp(252), dp(76)).apply {
                    topMargin = dp(28)
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            )

            val back = Button(c)
            back.text = L.t("Torna")
            back.textSize = 24f
            back.typeface = Typeface.DEFAULT_BOLD
            back.setTextColor(0xFF0B0F14.toInt())
            back.isAllCaps = false
            back.minimumWidth = dp(260)
            back.minimumHeight = dp(68)
            back.setPadding(dp(56), dp(16), dp(56), dp(16))
            back.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(36).toFloat()
                setColor(accent)
            }
            back.setOnClickListener {
                manualOverride = false
                finishClaimer(L.t("tasto Torna"))
            }
            root.addView(
                back,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(30)
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            )

            val paused = TextView(c)
            paused.setTextColor(0xFFC9D2E0.toInt())
            paused.textSize = 15f
            paused.gravity = Gravity.CENTER
            paused.maxLines = 1
            paused.ellipsize = TextUtils.TruncateAt.END
            root.addView(
                paused,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(26) }
            )

            overlayTitle = title
            overlaySubtitle = subtitle
            overlayPaused = paused
            overlayEq = eq
            updateOverlayTexts()

            val type = if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            )
            params.gravity = Gravity.TOP or Gravity.START
            (c.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
                .addView(root, params)
            overlayRoot = root
            eq.start()
        } catch (e: Exception) {
            // Diagnostica onesta: l'overlay non è comparso, si vede l'app
            // Bluetooth; il ritorno automatico a fine audio resta attivo.
            overlayEq?.stop()
            overlayRoot = null
            overlayTitle = null
            overlaySubtitle = null
            overlayPaused = null
            overlayEq = null
            saveError(
                L.t("Overlay messaggio vocale non mostrato: l'autoradio ha ") +
                    L.t("bloccato la finestra sopra le app (") +
                    e.javaClass.simpleName + L.t("). Durante il vocale si vede ") +
                    L.t("l'app Bluetooth e il tasto Torna non è disponibile, ma ") +
                    L.t("il ritorno automatico a fine audio resta attivo.")
            )
            onChanged?.invoke()
        }
    }

    /**
     * Testi dell'overlay dai metadati della sessione media Bluetooth (se
     * l'accesso alle notifiche li rende disponibili), altrimenti testo
     * generico onesto. In basso, la traccia locale in pausa se c'è.
     */
    private fun updateOverlayTexts() {
        val titleView = overlayTitle ?: return
        val subtitleView = overlaySubtitle ?: return
        var btTitle: String? = null
        var btArtist: String? = null
        // Prima la sessione in riproduzione con un titolo, poi una qualsiasi.
        for (pass in 0..1) {
            for (mc in mediaControllers) {
                if (pass == 0 &&
                    mc.playbackState?.state != PlaybackState.STATE_PLAYING
                ) {
                    continue
                }
                val md = try {
                    mc.metadata
                } catch (e: Exception) {
                    null
                } ?: continue
                var t = md.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim()
                if (t.isNullOrEmpty()) {
                    t = md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.trim()
                }
                if (!t.isNullOrEmpty()) {
                    btTitle = t
                    btArtist = md.getString(MediaMetadata.METADATA_KEY_ARTIST)?.trim()
                    break
                }
            }
            if (btTitle != null) break
        }
        val shownTitle = btTitle
        if (shownTitle != null) {
            titleView.text = shownTitle
            val shownArtist = btArtist
            subtitleView.text =
                if (!shownArtist.isNullOrEmpty() && shownArtist != shownTitle) {
                    shownArtist
                } else {
                    L.t("Audio telefono")
                }
        } else {
            titleView.text = L.t("Messaggio vocale in riproduzione")
            subtitleView.text = L.t("Audio telefono")
        }
        val pausedView = overlayPaused
        if (pausedView != null) {
            var local: String? = null
            if (wasLocalPlaying) {
                local = try {
                    hooks?.localTitle()?.trim()
                } catch (e: Exception) {
                    null
                }
            }
            val shownLocal = local
            if (!shownLocal.isNullOrEmpty()) {
                pausedView.text = L.t("In pausa: ") + shownLocal
                pausedView.visibility = View.VISIBLE
            } else {
                pausedView.text = ""
                pausedView.visibility = View.GONE
            }
        }
    }

    /**
     * Rimuove l'overlay e ferma l'animazione. Chiamata in tutti i punti in
     * cui prima si rimuoveva la pillola (fine audio/ritorno automatico,
     * ritorno manuale, interruttore spento) più chiamata in corso e chiusura
     * da seguace: non deve mai restare appeso sopra le altre schermate.
     */
    private fun hideOverlay() {
        val root = overlayRoot ?: return
        overlayRoot = null
        overlayTitle = null
        overlaySubtitle = null
        overlayPaused = null
        overlayEq?.stop()
        overlayEq = null
        try {
            (appCtx?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)
                ?.removeView(root)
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
            saveSwitch(L.t("nessuna app Bluetooth audio trovata"))
            saveError(
                L.t("Non ho trovato un'app/sorgente Bluetooth audio apribile su ") +
                    L.t("questa autoradio: la musica locale è in pausa, ma la ") +
                    L.t("sorgente va cambiata a mano. Se l'app Bluetooth ha un ") +
                    L.t("nome particolare, la diagnostica qui sopra mostra cosa ") +
                    L.t("è stato cercato.")
            )
            return
        }
        val (pkg, label) = target
        try {
            val intent = c.packageManager.getLaunchIntentForPackage(pkg)
                ?: throw IllegalStateException(L.t("nessuna schermata di avvio"))
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            c.startActivity(intent)
            switched = true
            switchedAt = System.currentTimeMillis()
            saveSwitch(L.t("richiesta apertura sorgente Bluetooth") + " «" + label + "» (" + pkg + ")")
            clearError()
            showOverlay()
        } catch (e: Exception) {
            switched = false
            saveSwitch(L.t("apertura sorgente Bluetooth") + " «" + label + "» (" + pkg + ") " + L.t("non riuscita"))
            saveError(
                L.t("L'autoradio ha bloccato l'apertura della sorgente Bluetooth ") +
                    "«$label» ($pkg): " + e.javaClass.simpleName +
                    (e.message?.let { " - $it" } ?: "") +
                    L.t(". La musica locale resta in pausa e riprende a fine vocale.")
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
                !enabled -> L.t("Stato: spento — l'audio del telefono si sente solo ") +
                    L.t("se l'autoradio è già sulla sorgente Bluetooth.")
                !hasBtPermission() -> L.t("Stato: attivo, ma manca il permesso ") +
                    L.t("Bluetooth. Spegni e riaccendi l'interruttore per concederlo.")
                role == Role.CLAIMER -> L.t("Stato: audio telefono in corso, ") +
                    L.t("passaggio gestito da ") + appName() + "."
                role == Role.FOLLOWER -> L.t("Stato: audio telefono in corso, ") +
                    L.t("passaggio gestito da ") + appLabel(claimerOwner) + "."
                else -> L.t("Stato: attivo, in ascolto dell'audio del telefono.")
            }
        )
        val btLabel = prefs?.getString(KEY_BT_LABEL, null)
        val btPkg = prefs?.getString(KEY_BT_PACKAGE, null)
        sb.append(L.t("\nSorgente Bluetooth: "))
        sb.append(
            if (btLabel != null && btPkg != null) "«$btLabel» ($btPkg)"
            else L.t("non ancora trovata su questa autoradio")
        )
        prefs?.getString(KEY_EVENT, null)?.let { sb.append(L.t("\nUltimo evento: ")).append(it) }
        prefs?.getString(KEY_SWITCH, null)?.let { sb.append(L.t("\nUltimo passaggio: ")).append(it) }
        prefs?.getString(KEY_RETURN, null)?.let { sb.append(L.t("\nUltimo ritorno: ")).append(it) }
        prefs?.getString(KEY_VOLUME, null)?.let { sb.append(L.t("\nVolume: ")).append(it) }
        val overlayOk = appCtx?.let {
            Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(it)
        } ?: false
        sb.append(
            if (overlayOk) {
                L.t("\nOverlay messaggio vocale: attivo (permesso concesso).")
            } else {
                L.t("\nOverlay messaggio vocale: non attivo, manca il permesso ") +
                    L.t("«Visualizza sopra altre app»: durante il vocale si vede ") +
                    L.t("l'app Bluetooth dell'autoradio. Concedilo col pulsante qui sotto.")
            }
        )
        sb.append(
            L.t("\nSe il livello qui sopra risulta alzato ma il vocale resta ") +
                L.t("basso, il calo è nel guadagno della sorgente Bluetooth ") +
                L.t("dell'autoradio (firmware/MCU), che un'app normale non può ") +
                L.t("comandare: in quel caso alza il volume della sorgente ") +
                L.t("Bluetooth dalle impostazioni audio dell'autoradio, se c'è.")
        )
        if (prefs?.getBoolean(KEY_MEDIA_SIGNAL, true) == false) {
            sb.append(
                L.t("\nSegnale sessioni media non disponibile (manca l'accesso ") +
                    L.t("alle notifiche): restano i segnali Bluetooth A2DP/AVRCP.")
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
    private const val VOLUME_PERCENT = 85
    private const val VOLUME_GUARD_MS = 700L
    private const val VOLUME_SETTLE_MS = 2500L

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
    private const val KEY_VOLUME = "audioTelefonoVolume"
    private const val KEY_VOL_SAVED = "audioTelefonoVolSaved"
    private const val KEY_VOL_APPLIED = "audioTelefonoVolApplied"
    private const val KEY_VOL_MUTED = "audioTelefonoVolMuted"
}

/**
 * Barre equalizzatore dell'overlay messaggio vocale, nello stile dell'EqView
 * della schermata principale: 7 barre arrotondate animate con un semplice
 * postDelayed ogni 120 ms, solo mentre l'overlay è visibile. stop() è
 * garantita alla rimozione dell'overlay e in onDetachedFromWindow.
 */
private class PhoneEqView(context: Context, barColor: Int) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = barColor
        style = Paint.Style.FILL
    }
    private var running = false
    private var phase = 0

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            phase++
            if (phase > 10000) phase = 0
            invalidate()
            postDelayed(this, 120L)
        }
    }

    fun start() {
        if (running) return
        running = true
        postDelayed(tick, 120L)
    }

    fun stop() {
        running = false
        removeCallbacks(tick)
    }

    override fun onDetachedFromWindow() {
        stop()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bars = 7
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val slot = w / bars
        val barW = slot * 0.55f
        for (i in 0 until bars) {
            val wave = Math.abs(Math.sin(phase * 0.55 + i * 0.9))
            val level = 0.18 + 0.82 * wave
            val barH = (h * level).toFloat()
            val left = i * slot + (slot - barW) / 2f
            val top = (h - barH) / 2f
            canvas.drawRoundRect(
                left, top, left + barW, top + barH, barW / 2f, barW / 2f, paint
            )
        }
    }
}
