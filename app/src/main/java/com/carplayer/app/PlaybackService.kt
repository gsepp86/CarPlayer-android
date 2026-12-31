package com.carplayer.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.telecom.TelecomManager
import android.view.KeyEvent
import java.io.File
import java.util.concurrent.Executors

/**
 * Motore di riproduzione. Vive in background (servizio in primo piano) così la musica
 * continua anche con il navigatore aperto, e risponde ai tasti del volante (MediaSession).
 *
 * L'audio passa da [ExoEngine] (AndroidX Media3 ExoPlayer): decodifica e uscita su
 * thread propri, nessun blocco dell'interfaccia e lo stesso percorso PCM dei lettori
 * del Play Store, che su queste autoradio si sente.
 */
class PlaybackService : Service() {

    interface Listener { fun onPlaybackChanged() }

    inner class LocalBinder : Binder() {
        fun get(): PlaybackService = this@PlaybackService
    }

    private val binder = LocalBinder()
    var listener: Listener? = null

    var queue: List<Track> = emptyList()
        private set
    var index = -1
        private set
    var playing = false
        private set
    var cover: Bitmap? = null
        private set
    var shuffle = false
        private set
    var repeat = 0 // 0 = no, 1 = tutta la coda, 2 = brano singolo
        private set

    /** Contesto della coda in riproduzione: cartella oppure Preferiti. */
    data class QueueContext(val name: String, val folder: String?, val isFavs: Boolean)

    var queueContext: QueueContext? = null
        private set

    /**
     * Brano cercato in riproduzione con ritorno pendente: contesto precedente
     * salvato (coda, indice, posizione, shuffle/repeat, cronologia) a cui si
     * torna a fine brano se l'utente non sceglie di continuare nella cartella
     * del brano cercato. [choiceReturn] true = scelta esplicita «Torno a…»
     * (stesso esito della scelta predefinita, pannello già chiuso).
     */
    class SearchReturn(
        val queue: List<Track>,
        val index: Int,
        val positionMs: Int,
        val shuffle: Boolean,
        val repeat: Int,
        val history: List<Int>,
        val context: QueueContext,
        var searchedPath: String,
        var searchedFolder: String,
        var searchedName: String,
        var choiceReturn: Boolean = false
    )

    var searchReturn: SearchReturn? = null
        private set

    /**
     * Incrementato quando il contesto cambia da solo (ritorno dal brano
     * cercato, o tocco su un altro brano della coda cercata): la schermata
     * riallinea cartella/Preferiti mostrati. Non cambia per le scelte
     * esplicite nella lista, dove la schermata sa già cosa mostra.
     */
    var contextToken = 0
        private set

    /** Ultimo errore del motore, mostrato nelle impostazioni per capire cosa non va. */
    var lastError = ""
        private set

    val current: Track? get() = queue.getOrNull(index)

    val positionMs: Int
        get() = engine?.positionMs ?: pendingPos

    val durationMs: Int
        get() {
            val d = engine?.durationMs ?: 0
            return if (d > 0) d else (current?.durationMs?.toInt() ?: 0)
        }

    /**
     * Livello del suono (0..1) per l'animazione del fumo. Il motore PCM lo misura
     * dai campioni decodificati; ExoPlayer non li espone, quindi lì la pulsazione
     * è stimata sul tempo del brano. In pausa è sempre zero.
     */
    val level: Float
        get() {
            if (!playing) return 0f
            val e = engine ?: return 0f
            if (e is ExoEngine) {
                val beat = ((positionMs % 500) + 500) % 500 / 500f
                val d = 1f - beat
                return 0.20f + 0.65f * d * d
            }
            return e.level
        }

    private var engine: PlayerEngine? = null
    private var prepared = false
    /** 0 = PCM diretto (quello del "Prova audio"), 1 = ExoPlayer se il PCM fallisce. */
    private var engineStep = 0
    private var loading = false
    private var pendingPlay = false
    private var pendingPos = 0
    private var errors = 0
    private var isForeground = false
    private var coverToken = 0
    private var upcoming = -1
    /** Volume abbassato mentre un'altra app (WhatsApp, navigatore, chiamata) sta suonando. */
    private var ducked = false
    private var duckToken = 0
    /** Volume locale al 12% durante l'audio telefono (oltre alla pausa). */
    private var btDucked = false
    /** Dito sul disco (scratch DJ): volume ridotto e velocità dalla mano. */
    private var scratching = false
    private var scratchTarget = -1
    private var scratchSpeed = 1f
    val scratchActive: Boolean get() = scratching
    /** Musica messa in pausa per l'audio del telefono (vocale Bluetooth). */
    private var pausedByBtAudio = false
    /** Pausa/ripresa comandate da AudioTelefono, non dall'utente. */
    private var btAudioCommand = false

    /** La schermata del player è davanti: a fine chiamata si torna qui. */
    var uiVisible = false
        private set
    private var inCall = false
    private var callStartedAt = 0L
    private var callWasVisible = false
    private var callUiDismissed = false

    /** Usati dalla schermata di chiamata. */
    val inCallNow: Boolean get() = inCall
    val ringingNow: Boolean get() = audio.mode == AudioManager.MODE_RINGTONE
    val callStartedAtMs: Long get() = callStartedAt
    val speakerAvailable: Boolean
        get() = try {
            audio.mode == AudioManager.MODE_IN_CALL ||
                audio.mode == AudioManager.MODE_IN_COMMUNICATION
        } catch (e: Exception) { false }
    val speakerOn: Boolean
        get() = try { audio.isSpeakerphoneOn } catch (e: Exception) { false }

    fun toggleSpeaker() {
        try {
            audio.isSpeakerphoneOn = !audio.isSpeakerphoneOn
        } catch (e: Exception) {
            lastError = L.t("Vivavoce non disponibile")
        }
    }

    /** Il tasto ✕ chiude solo la schermata: la chiamata resta, la barra torna. */
    fun dismissCallScreen() {
        callUiDismissed = true
    }
    private val callWatch = object : Runnable {
        override fun run() {
            checkCallState()
            main.postDelayed(this, 1000)
        }
    }
    private val history = ArrayList<Int>()
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private lateinit var session: MediaSession
    private lateinit var audio: AudioManager
    private lateinit var route: AudioRoute
    private lateinit var nm: NotificationManager

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    // ---------------------------------------------------------------- ciclo di vita

    override fun onCreate() {
        super.onCreate()
        L.init(this)
        audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        route = AudioRoute(this)
        route.setSink(Prefs.int(this, "outSink"))
        nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        shuffle = Prefs.bool(this, "shuffle")
        repeat = Prefs.int(this, "repeat")

        session = MediaSession(this, "CarPlayer")
        if (Build.VERSION.SDK_INT >= 34) session.setPlaybackToLocal(attrs)
        @Suppress("DEPRECATION")
        session.setFlags(
            MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
        )
        session.setCallback(object : MediaSession.Callback() {
            override fun onPlay() { play() }
            override fun onPause() { pause() }
            override fun onStop() { pause() }
            override fun onSkipToNext() { next() }
            override fun onSkipToPrevious() { prev() }
            override fun onSeekTo(pos: Long) { seekTo(pos.toInt()) }
        })
        session.isActive = true

        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, L.t("Riproduzione"), NotificationManager.IMPORTANCE_LOW)
            )
        }
        main.postDelayed(callWatch, 1200)
        // Audio telefono nelle casse: il rilevamento vive nel servizio, così
        // funziona anche con CarPlayer in background mentre suona. La pausa e
        // la ripresa locali restano responsabilità di CarPlayer anche quando
        // il cambio sorgente lo gestisce CarLauncherCP (claim broadcast).
        AudioTelefono.init(this, "carplayer", object : AudioTelefono.Hooks {
            override fun localPlaying(): Boolean = playing
            override fun pauseLocal(): Boolean = pauseForBtAudio()
            override fun resumeLocal() = resumeFromBtAudio()
            override fun setLocalDuck(on: Boolean) {
                btDucked = on
                applyVolume()
            }
            override fun bringToFront() = openPlayer()
            override fun localTitle(): String? = current?.title
        })
        // Allinea gli interruttori condivisi con CarLauncherCP anche se la
        // schermata non viene aperta (servizio partito da solo).
        SincronizzazioneCP.reconcileAsync(this)
    }

    /** Pausa per l'audio del telefono: solo se stava suonando. */
    fun pauseForBtAudio(): Boolean {
        if (!playing) return false
        btAudioCommand = true
        pause()
        btAudioCommand = false
        pausedByBtAudio = true
        return true
    }

    /** Ripresa dopo l'audio del telefono: solo se la pausa era nostra. */
    fun resumeFromBtAudio() {
        if (!pausedByBtAudio) return
        pausedByBtAudio = false
        btAudioCommand = true
        play()
        btAudioCommand = false
    }

    /** Azione manuale dell'utente: annulla ripresa/ritorno automatici. */
    private fun manualAction() {
        if (btAudioCommand) return
        pausedByBtAudio = false
        AudioTelefono.notifyManualLocalAction()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> togglePlay()
            ACTION_NEXT -> next()
            ACTION_PREV -> prev()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!playing) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        endScratch()
        AudioTelefono.setHooks(null)
        savePosition()
        main.removeCallbacks(callWatch)
        abandonFocus()
        session.release()
        engine?.release()
        engine = null
        io.shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- comandi

    fun setQueue(
        list: List<Track>,
        start: Int,
        play: Boolean,
        posMs: Int = 0,
        context: QueueContext? = null
    ) {
        // Nuova coda esplicita (lista, ripristino): niente ritorno pendente.
        searchReturn = null
        queueContext = context
        queue = list
        history.clear()
        errors = 0
        loadTrack(start, play, posMs)
    }

    /** Esito di [playSearched], per riallineare la schermata. */
    enum class SearchedResult { SAME_CONTEXT, RETURN_PENDING, NEW_CONTEXT }

    /**
     * Fa partire subito un brano dai risultati di ricerca senza stravolgere
     * l'ascolto in corso: se il brano è già nella coda corrente (stessa
     * cartella o Preferiti) parte lì, senza avviso; se non c'è un contesto
     * precedente la sua cartella diventa il contesto, senza avviso;
     * altrimenti salva il contesto precedente e a fine brano ci torna
     * (posizione del brano interrotto inclusa), salvo scelta «Continua in…».
     * Ricerche in catena: finché il ritorno è pendente si conserva il
     * contesto di ritorno originale e cambia solo il brano cercato.
     */
    fun playSearched(track: Track, folderQueue: List<Track>, folderContext: QueueContext): SearchedResult {
        manualAction()
        val pending = searchReturn
        if (pending != null) {
            // Catena: stesso ritorno originale, nuovo brano cercato.
            val q = if (folderQueue.isNotEmpty()) folderQueue else listOf(track)
            val i = q.indexOfFirst { it.path == track.path }.coerceAtLeast(0)
            pending.searchedPath = track.path
            pending.searchedFolder = track.folder
            pending.searchedName = folderContext.name
            pending.choiceReturn = false
            queue = q
            queueContext = folderContext
            history.clear()
            errors = 0
            loadTrack(i, true)
            return SearchedResult.RETURN_PENDING
        }
        val cur = current
        if (cur == null || queue.isEmpty()) {
            val q = if (folderQueue.isNotEmpty()) folderQueue else listOf(track)
            val i = q.indexOfFirst { it.path == track.path }.coerceAtLeast(0)
            setQueue(q, i, true, 0, folderContext)
            return SearchedResult.NEW_CONTEXT
        }
        val inQueue = queue.indexOfFirst { it.path == track.path }
        if (inQueue >= 0) {
            // Stessa cartella corrente (o già nei Preferiti in ascolto):
            // riproduzione normale nella coda attuale, nessun avviso.
            if (inQueue == index) play() else {
                if (index >= 0) {
                    history.add(index)
                    if (history.size > 200) history.removeAt(0)
                }
                loadTrack(inQueue, true)
            }
            return SearchedResult.SAME_CONTEXT
        }
        val prevContext = queueContext ?: QueueContext(
            File(cur.folder).name.ifBlank { L.t("cartella precedente") }, cur.folder, false
        )
        searchReturn = SearchReturn(
            queue = queue,
            index = index,
            positionMs = positionMs,
            shuffle = shuffle,
            repeat = repeat,
            history = ArrayList(history),
            context = prevContext,
            searchedPath = track.path,
            searchedFolder = track.folder,
            searchedName = folderContext.name
        )
        val q = if (folderQueue.isNotEmpty()) folderQueue else listOf(track)
        val i = q.indexOfFirst { it.path == track.path }.coerceAtLeast(0)
        queue = q
        queueContext = folderContext
        history.clear()
        errors = 0
        loadTrack(i, true)
        return SearchedResult.RETURN_PENDING
    }

    /** Scelta dall'avviso: a fine brano si torna al contesto precedente. */
    fun chooseSearchReturn() {
        searchReturn?.choiceReturn = true
        pushState()
    }

    /**
     * Scelta dall'avviso: si continua nella cartella del brano cercato.
     * Il ritorno pendente si chiude subito: da qui in poi coda, successivo
     * e fine brano sono quelli normali della nuova cartella.
     */
    fun chooseSearchContinue(): QueueContext? {
        if (searchReturn == null) return null
        searchReturn = null
        pushState()
        return queueContext
    }

    /**
     * Torna al contesto salvato prima della ricerca: riprende il brano
     * interrotto dalla posizione salvata; se era praticamente finito passa
     * al successivo di quel contesto (shuffle/repeat salvati rispettati).
     */
    private fun returnFromSearch() {
        val r = searchReturn ?: return
        searchReturn = null
        queue = r.queue
        queueContext = r.context
        shuffle = r.shuffle
        repeat = r.repeat
        Prefs.putBool(this, "shuffle", shuffle)
        Prefs.putInt(this, "repeat", repeat)
        history.clear()
        history.addAll(r.history)
        errors = 0
        contextToken++
        val interrupted = r.queue.getOrNull(r.index)
        val dur = interrupted?.durationMs?.toInt() ?: 0
        if (interrupted != null && dur > 0 && r.positionMs >= dur - 1500) {
            index = r.index
            val nx = nextIndex(true)
            if (nx >= 0) {
                history.add(r.index)
                loadTrack(nx, true)
            } else {
                loadTrack(r.index, false, 0)
            }
        } else {
            loadTrack(r.index.coerceIn(0, (r.queue.size - 1).coerceAtLeast(0)), true, r.positionMs)
        }
    }

    fun play() {
        manualAction()
        val t = current ?: return
        if (!prepared || engine == null) {
            // prepare fallita o player perso: si riparte davvero, non si resta in attesa
            pendingPlay = true
            playing = true
            if (!loading) startEngine(t.playUri, pendingPos)
            pushState()
            return
        }
        // il focus è best-effort: su molte autoradio viene negato (radio FM o app
        // di sistema che lo tengono) ma la musica deve partire lo stesso
        requestFocus()
        ensureAudible()
        applyVolume()
        playing = engine?.start() ?: false
        if (!playing) lastError = L.t("Avvio rifiutato dal motore")
        pushState()
    }

    fun pause() {
        manualAction()
        engine?.pause()
        playing = false
        pendingPlay = false
        savePosition()
        pushState()
    }

    fun togglePlay() { if (playing) pause() else play() }

    fun next() {
        manualAction()
        if (queue.isEmpty()) return
        // Successivo manuale durante un brano cercato: vale la scelta
        // predefinita (ritorno al contesto precedente), salvo «Continua in…»
        // già scelto dall'avviso, che chiude il ritorno pendente.
        if (searchReturn != null) {
            returnFromSearch()
            return
        }
        val nx = nextIndex(false)
        if (nx >= 0) {
            history.add(index)
            if (history.size > 200) history.removeAt(0)
            loadTrack(nx, true)
        }
    }

    /**
     * Fa partire subito il brano i della coda (tocco su miniatura o riga della lista).
     * Non mette mai in pausa: se il brano è già caricato ma fermo, lo avvia davvero.
     */
    fun playAt(i: Int) {
        manualAction()
        if (i !in queue.indices) return
        if (i == index) {
            if (!playing || engine?.isPlaying != true) play()
            return
        }
        // Tocco esplicito su un altro brano della coda (miniature): è una
        // scelta di restare in questa cartella, il ritorno pendente si chiude
        // e la schermata riallinea la vista su questa cartella.
        if (searchReturn != null) {
            searchReturn = null
            contextToken++
        }
        if (index >= 0) {
            history.add(index)
            if (history.size > 200) history.removeAt(0)
        }
        loadTrack(i, true)
    }

    private fun shuffleNext(): Int {
        val n = queue.size
        if (upcoming !in 0 until n || upcoming == index) {
            var r: Int
            do { r = (0 until n).random() } while (r == index)
            upcoming = r
        }
        return upcoming
    }

    fun prev() {
        manualAction()
        if (queue.isEmpty()) return
        if (prepared && positionMs > 3000) { seekTo(0); return }
        // Precedente a inizio brano cercato: torna al contesto precedente,
        // coerente con la scelta predefinita (oltre i 3 s riavvia il brano).
        if (searchReturn != null) {
            returnFromSearch()
            return
        }
        val p = when {
            shuffle && history.isNotEmpty() -> history.removeAt(history.lastIndex)
            index > 0 -> index - 1
            else -> queue.size - 1
        }
        loadTrack(p, true)
    }

    fun seekTo(ms: Int) {
        if (prepared) {
            engine?.seekTo(ms)
            pushState()
        } else {
            pendingPos = ms
        }
    }

    // ---------------------------------------------------------------- scratch DJ

    /**
     * Dito sul vinile: volume ridotto (combinato col ducking già attivo) e
     * velocità quasi ferma finché la mano non si muove. Play/pausa non cambiano:
     * se era in pausa resta in pausa alla nuova posizione.
     */
    fun beginScratch() {
        if (current == null) return
        scratching = true
        scratchTarget = positionMs
        scratchSpeed = 0.1f
        engine?.setSpeed(scratchSpeed)
        applyVolume()
    }

    /**
     * Aggiornamento scratch dalla schermata (circa ogni 50 ms): [targetMs] è la
     * posizione del dito (un giro = circa 3 s di brano), [speed] è firmata
     * (positiva avanti, negativa indietro). Avanti velocità e tono seguono la
     * mano su entrambi i motori; indietro è uno scrub con seek ravvicinati,
     * non audio inverso vero. Il seek parte solo se il bersaglio si è spostato
     * abbastanza o il motore è rimasto indietro, così tenere fermo il disco
     * non fa sbattere il decoder con seek identici.
     */
    fun scratchTo(targetMs: Int, speed: Float) {
        if (!scratching || current == null) return
        val dur = durationMs
        val target = if (dur > 0) targetMs.coerceIn(0, dur) else targetMs.coerceAtLeast(0)
        scratchSpeed = kotlin.math.abs(speed).coerceIn(0.1f, 4.5f)
        engine?.setSpeed(scratchSpeed)
        pendingPos = target
        if (kotlin.math.abs(target - scratchTarget) >= 40 ||
            kotlin.math.abs(positionMs - target) > 300
        ) {
            scratchTarget = target
            if (prepared) engine?.seekTo(target)
        }
    }

    /**
     * Fine scratch (rilascio, annullamento, cambio brano): velocità e tono
     * tornano normali e il volume torna quello del solo ducking eventuale.
     * Non avvia né mette in pausa: lo stato play/pausa resta com'era.
     */
    fun endScratch() {
        val was = scratching
        scratching = false
        scratchTarget = -1
        scratchSpeed = 1f
        engine?.setSpeed(1f)
        if (was) applyVolume()
    }

    /** Uscita scelta a mano (0 = automatica). */
    val outputId: Int get() = route.manualSink

    /** Elenco per le impostazioni: prima l'automatico, poi le uscite disponibili. */
    fun outputOptions(): List<Pair<Int, String>> {
        val l = ArrayList<Pair<Int, String>>()
        l.add(AudioRoute.AUTO to L.t("Automatico (consigliato)"))
        for (d in route.outputs()) l.add(d.id to route.labelOf(d))
        return l
    }

    /**
     * Cambia uscita dalle impostazioni. Ricrea il motore sulla rotta nuova, così
     * l'audio riparte dallo stesso punto e non resta agganciato alla vecchia uscita.
     */
    fun setOutput(id: Int) {
        if (route.manualSink == id) return
        route.setSink(id)
        Prefs.putInt(this, "outSink", id)
        if (current == null) return
        val pos = positionMs
        loadTrack(index, playing, pos)
    }

    /**
     * Cambia a mano l'uscita audio (tocco sullo stato in alto): serve sulle autoradio
     * che continuano a mandare la musica sulla rotta sbagliata.
     */
    fun cycleOutput(): String {
        val label = route.cycleSink()
        Prefs.putInt(this, "outSink", route.manualSink)
        if (current != null) {
            val pos = positionMs
            loadTrack(index, playing, pos)
        }
        return label
    }

    fun toggleShuffle() {
        shuffle = !shuffle
        upcoming = -1
        Prefs.putBool(this, "shuffle", shuffle)
    }

    fun cycleRepeat() {
        repeat = (repeat + 1) % 3
        Prefs.putInt(this, "repeat", repeat)
    }

    fun savePosition() {
        val t = current ?: return
        Prefs.putStr(this, "lastPath", t.path)
        Prefs.putInt(this, "lastPos", positionMs)
    }

    // ---------------------------------------------------------------- chiamate e barra sopra le app

    /** La schermata principale dice quando è davanti: a fine chiamata si torna qui. */
    fun setUiVisible(visible: Boolean) {
        uiVisible = visible
    }

    /** Riapre il player (a fine chiamata, o dal tasto APRI della barra). */
    fun openPlayer() {
        try {
            startActivity(
                Intent(this, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                )
            )
        } catch (e: Exception) { }
    }

    /**
     * Sorveglia chiamate e vivavoce Bluetooth (HF): all'inizio di una chiamata apre la
     * schermata di chiamata a tutto schermo di CarPlayer. A fine chiamata il player
     * torna davanti, se era visibile quando la chiamata è iniziata.
     */
    private fun checkCallState() {
        val mode = audio.mode
        @Suppress("DEPRECATION")
        val hf = try { audio.isBluetoothScoOn } catch (e: Exception) { false }
        val telecom = if (Build.VERSION.SDK_INT >= 31) {
            try {
                (getSystemService(Context.TELECOM_SERVICE) as? TelecomManager)?.isInCall == true
            } catch (e: Exception) { false }
        } else false
        val now = mode == AudioManager.MODE_IN_CALL ||
            mode == AudioManager.MODE_IN_COMMUNICATION ||
            mode == AudioManager.MODE_RINGTONE || hf || telecom
        if (now == inCall) return
        inCall = now
        if (now) {
            callStartedAt = System.currentTimeMillis()
            callWasVisible = uiVisible
            callUiDismissed = false
            launchCallScreen()
        } else {
            val lasted = System.currentTimeMillis() - callStartedAt
            if (callWasVisible && lasted > 2500) openPlayer()
            callWasVisible = false
        }
    }

    /**
     * Apre la schermata di chiamata a tutto schermo al posto di quella dell'autoradio.
     * Serve il permesso delle finestre sopra le app: senza, Android 10 blocca l'apertura
     * di una schermata da parte di un servizio in background.
     */
    private fun launchCallScreen() {
        if (callUiDismissed) return
        if (!Prefs.bool(this, "callScreen", true)) return
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) return
        try {
            startActivity(
                Intent(this, CallScreenActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            )
        } catch (e: Exception) {
            lastError = L.t("Schermata chiamata non aperta")
        }
    }

    /**
     * Risponde alla chiamata che sta squillando, come il tasto dell'auricolare.
     * Senza il permesso di dialer l'unico modo è simulare quel tasto: è lo stesso
     * segnale che manda il volante, quindi lo gestisce il telefono/telecom.
     */
    fun acceptCall() = headsetHook()

    /** Chiude la chiamata in corso (o la rifiuta, se sta squillando). */
    fun endCall() = headsetHook()

    private fun headsetHook() {
        try {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HEADSETHOOK))
        } catch (e: Exception) {
            lastError = L.t("Tasto chiamata non disponibile")
        }
    }

    // ---------------------------------------------------------------- motore

    private fun loadTrack(i: Int, play: Boolean, posMs: Int = 0) {
        val t = queue.getOrNull(i) ?: return
        // cambio brano: scratch chiuso e motore riusato rimesso a velocità 1
        // prima del caricamento, così il nuovo brano non eredita tono/volume
        endScratch()
        index = i
        upcoming = -1
        prepared = false
        engineStep = 0
        pendingPlay = play
        pendingPos = posMs
        playing = play
        startEngine(t.playUri, posMs)
        Prefs.putStr(this, "lastPath", t.path)
        Prefs.putInt(this, "lastPos", posMs)
        loadCover(t)
        pushState()
    }

    private fun startEngine(source: String, startMs: Int) {
        loading = true
        prepared = false
        // PCM diretto come prima scelta: scrive su AudioTrack, la stessa uscita del
        // "Prova audio" che si sente. Se non riesce, si passa a ExoPlayer.
        val usePcm = engineStep == 0
        val existing = engine
        val reuse = if (usePcm) existing is PcmEngine else existing is ExoEngine
        var e = existing
        if (e == null || !reuse) {
            e?.release()
            val n: PlayerEngine = if (usePcm) PcmEngine(this) else ExoEngine(this)
            n.onPrepared = { onPrepared() }
            n.onCompletion = { onCompleted() }
            n.onError = { msg -> handleEngineError(msg) }
            engine = n
            e = n
        }
        e.setVolume(volumeNow())
        e.setSpeed(if (scratching) scratchSpeed else 1f)
        route.chosen()?.let { e.setPreferredDevice(it) }
        try {
            e.load(source, startMs)
        } catch (ex: Exception) {
            handleEngineError(ex.message ?: L.t("caricamento"))
        }
    }

    private fun onPrepared() {
        prepared = true
        loading = false
        errors = 0
        lastError = ""
        applyVolume()
        engine?.setSpeed(if (scratching) scratchSpeed else 1f)
        if (pendingPos > 0) engine?.seekTo(pendingPos)
        if (pendingPlay) {
            requestFocus()
            ensureAudible()
            playing = engine?.start() ?: false
            if (!playing) lastError = L.t("Avvio rifiutato dal motore")
        } else {
            playing = false
        }
        pendingPlay = false
        pushState()
    }

    private fun onCompleted() {
        endScratch()
        if (repeat == 2) {
            // Ripeti-brano: il brano cercato si ripete e il ritorno resta
            // pendente finché l'utente non cambia repeat o brano.
            engine?.seekTo(0)
            engine?.start()
            playing = true
            pushState()
            return
        }
        // Fine del brano cercato senza scelta «Continua in…»: ritorno
        // automatico al contesto precedente.
        if (searchReturn != null) {
            returnFromSearch()
            return
        }
        val nx = nextIndex(true)
        if (nx < 0) {
            playing = false
            engine?.seekTo(0)
            pushState()
            return
        }
        history.add(index)
        if (history.size > 200) history.removeAt(0)
        loadTrack(nx, true)
    }

    /**
     * Errore del motore. Prima si prova l'altro motore (PCM → ExoPlayer) sullo stesso
     * brano e dallo stesso punto; se falliscono entrambi si passa al brano dopo.
     */
    private fun handleEngineError(msg: String) {
        lastError = if (engineStep == 0) "PCM $msg" else "Exo $msg"
        val t = current
        if (engineStep == 0 && t != null) {
            engineStep = 1
            engine?.release()
            engine = null
            startEngine(t.playUri, pendingPos)
            pushState()
            return
        }
        loading = false
        failTrack()
    }

    private fun failTrack() {
        prepared = false
        // Brano cercato illeggibile: si torna al contesto precedente invece
        // di avanzare nella cartella cercata senza avviso.
        if (searchReturn != null) {
            errors = 0
            returnFromSearch()
            return
        }
        errors++
        if (queue.size <= 1 || errors >= queue.size) {
            playing = false
            errors = 0
            pushState()
            return
        }
        val nx = nextIndex(false)
        if (nx >= 0) loadTrack(nx, playing) else { playing = false; pushState() }
    }

    private fun nextIndex(auto: Boolean): Int {
        val n = queue.size
        if (n == 0) return -1
        if (shuffle && n > 1) return shuffleNext()
        val nx = index + 1
        return if (nx < n) nx else if (repeat == 1 || !auto) 0 else -1
    }

    private fun loadCover(t: Track) {
        val token = ++coverToken
        cover = null
        io.execute {
            val b = Covers.load(this@PlaybackService, t.playUri, t.path, 600)
            main.post {
                if (token == coverToken) { cover = b; pushState() }
            }
        }
    }

    // ---------------------------------------------------------------- audio focus

    /**
     * Su queste autoradio il focus viene revocato appena parte la musica (radio FM o
     * app di sistema che lo tengono): reagire mettendo in pausa faceva fermare il brano
     * un istante dopo il tocco, e sembrava che la traccia fosse solo selezionata.
     * Quindi la musica non si ferma mai per il focus: si abbassa soltanto il volume
     * (ducking) quando parla un'altra fonte, per esempio un vocale di WhatsApp o il
     * navigatore, e si riporta a piena voce quando l'altra fonte ha finito.
     */
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> duck(true)
            AudioManager.AUDIOFOCUS_GAIN -> duck(false)
        }
    }

    private fun volumeNow(): Float {
        val base = when {
            btDucked -> BT_DUCK_VOLUME
            ducked -> DUCK_VOLUME
            else -> 1f
        }
        // lo scratch si combina col ducking esistente, non lo sostituisce
        return if (scratching) base * SCRATCH_VOLUME else base
    }

    private fun applyVolume() {
        duckToken++ // l'ultimo volume deciso vince su eventuali rampe in corso
        engine?.setVolume(volumeNow())
    }

    /** Abbassa o rialza la musica con una piccola rampa, senza mai metterla in pausa. */
    private fun duck(on: Boolean) {
        if (on == ducked) return
        ducked = on
        val token = ++duckToken
        val target = volumeNow()
        for (i in 1..6) {
            main.postDelayed({
                if (token == duckToken) engine?.setVolume(target * i / 6f)
            }, i * 35L)
        }
    }

    private val focusRequest: AudioFocusRequest? by lazy {
        if (Build.VERSION.SDK_INT >= 26) {
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
        } else {
            null
        }
    }

    /**
     * Alcune autoradio tengono il canale multimediale mutato o a volume zero: senza
     * questo il play va avanti ma non esce un suono. Si alza solo se serve.
     */
    @Suppress("DEPRECATION")
    private fun ensureAudible() {
        try {
            if (audio.isStreamMute(AudioManager.STREAM_MUSIC)) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, 0)
            }
            if (audio.getStreamVolume(AudioManager.STREAM_MUSIC) <= 0) {
                val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, (max * 7) / 10, 0)
            }
        } catch (e: Exception) { }
    }

    @Suppress("DEPRECATION")
    private fun requestFocus(): Boolean {
        val req = focusRequest
        val granted = if (req != null) {
            audio.requestAudioFocus(req)
        } else {
            audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
        return granted == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    @Suppress("DEPRECATION")
    private fun abandonFocus() {
        val req = focusRequest
        if (req != null) audio.abandonAudioFocusRequest(req) else audio.abandonAudioFocus(focusListener)
    }

    // ---------------------------------------------------------------- sessione e notifica

    private fun pushState() {
        updateSession()
        updateNotification()
        listener?.onPlaybackChanged()
    }

    private fun updateSession() {
        val t = current
        if (t != null) {
            val md = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, t.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, t.artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs.toLong())
            cover?.let { md.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
            session.setMetadata(md.build())
        }
        val actions = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_SEEK_TO or
            PlaybackState.ACTION_STOP
        val st = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(st, positionMs.toLong(), if (playing) 1f else 0f)
                .build()
        )
    }

    private fun immutableFlag() = if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0

    private fun actionIntent(action: String): PendingIntent {
        val i = Intent(this, PlaybackService::class.java).setAction(action)
        return PendingIntent.getService(
            this, action.hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()
        )
    }

    @Suppress("DEPRECATION")
    private fun buildNotification(): Notification {
        val t = current
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else Notification.Builder(this)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or immutableFlag()
        )
        b.setSmallIcon(R.drawable.ic_note)
            .setContentTitle(t?.title ?: "CarPlayer")
            .setContentText(t?.artist ?: "")
            .setLargeIcon(cover)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(playing)
            .addAction(R.drawable.ic_prev, L.t("Precedente"), actionIntent(ACTION_PREV))
            .addAction(
                if (playing) R.drawable.ic_pause else R.drawable.ic_play,
                if (playing) L.t("Pausa") else "Play",
                actionIntent(ACTION_TOGGLE)
            )
            .addAction(R.drawable.ic_next, L.t("Successivo"), actionIntent(ACTION_NEXT))
            .setStyle(
                Notification.MediaStyle()
                    .setMediaSession(session.sessionToken)
                    .setShowActionsInCompactView(0, 1, 2)
            )
        return b.build()
    }

    @Suppress("DEPRECATION")
    private fun updateNotification() {
        if (current == null) return
        val n = buildNotification()
        if (playing) {
            if (!isForeground) isForeground = enterForeground(n)
            nm.notify(NOTIF_ID, n)
        } else {
            if (isForeground) {
                stopForeground(false)
                isForeground = false
            }
            nm.notify(NOTIF_ID, n)
        }
    }

    private fun enterForeground(n: Notification): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIF_ID, n)
        }
        true
    } catch (e: Exception) {
        false
    }

    companion object {
        private const val CHANNEL = "playback"
        private const val NOTIF_ID = 7
        const val ACTION_TOGGLE = "com.carplayer.app.TOGGLE"
        const val ACTION_NEXT = "com.carplayer.app.NEXT"
        const val ACTION_PREV = "com.carplayer.app.PREV"

        /** Volume della musica mentre parla un'altra fonte (WhatsApp, navigatore…). */
        private const val DUCK_VOLUME = 0.18f
        private const val BT_DUCK_VOLUME = 0.12f
        /** Fattore volume mentre la mano tiene il disco (scratch DJ). */
        private const val SCRATCH_VOLUME = 0.25f
        /** Attesa prima di rialzare, così i suoni brevi non fanno "pompare" il volume. */
        private const val DUCK_HOLD_MS = 900L
    }
}
