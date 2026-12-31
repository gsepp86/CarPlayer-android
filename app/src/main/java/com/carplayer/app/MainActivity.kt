package com.carplayer.app

import android.Manifest
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.RelativeSizeSpan
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.io.File
import java.text.Normalizer
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

class MainActivity : Activity(), PlaybackService.Listener {

    private var accent = 0
    private val white = 0xFFFFFFFF.toInt()
    private val gray = 0xFFC9D2E0.toInt() // grigio-azzurro chiaro come nel launcher, leggibile di giorno
    private val soft = 0xFFE4EAF3.toInt() // testo secondario quasi bianco
    private val heartRed = 0xFFFF4D6D.toInt()
    private var baseBg = 0
    private var bgStyle = 0
    private var styleStart = 0
    private var sideAnim = DiscView.STYLE_VINYL
    /** Scratch DJ sul vinile: interruttore Impostazioni, spento di partenza. */
    private var scratchEnabled = false
    // gesto scratch in corso: tocco sul disco da distinguere dal tap play/pausa
    private var scratchDown = false
    private var scratching = false
    private var scratchCancelled = false
    private var scratchPointerId = -1
    private var scratchDownX = 0f
    private var scratchDownY = 0f
    private var scratchLastAngle: Float? = null
    private var scratchTotalDeg = 0f
    private var scratchStartPos = 0
    private var scratchStartPath: String? = null
    private var scratchTargetPos = 0
    private var scratchSpeed = 0f
    private var scratchLastMoveAt = 0L
    private var scratchLastSentAt = 0L

    private val reqExport = 501
    private val reqImport = 502
    private val reqPhone = 503
    private val reqRoot = 504
    /** dopo la scansione riapro la finestra delle cartelle (cambio cartella principale) */
    private var reopenFolders = false
    // sfondi delle celle della griglia dei brani, ricreati col colore del tema
    private var cellOdd: GradientDrawable? = null
    private var cellEven: GradientDrawable? = null
    private var cellCur: GradientDrawable? = null

    private var svc: PlaybackService? = null
    private var library: List<Track> = emptyList()
    private var shown: List<Track> = emptyList()
    private var folder: String? = null
    private var viewFavs = false
    private var favSet: Set<String> = emptySet()
    private var restored = false
    private var userSeeking = false
    private var overlayPrompted = false
    /** accenti ignorati dalla ricerca: «perche» trova anche «Perché» */
    private val marks = "\\p{Mn}+".toRegex()
    // dopo un salto la barra resta ferma sul punto scelto finché il motore non ci arriva
    private var seekTarget = -1
    private var seekTargetAt = 0L
    private var lastCover: Bitmap? = null
    private var lastShownPath: String? = null
    private var bgColor = 0
    // striscia del volume: non la riallineo mentre il dito la trascina
    private var volTouchAt = 0L
    // download dell'APK nuovo: a fine scaricamento si apre l'installazione
    private var updateDownloadId = -1L

    private lateinit var root: View
    private lateinit var disc: DiscView
    private lateinit var tvTitle: TextView
    private lateinit var tvArtist: TextView
    private lateinit var tvQueueInfo: TextView
    private lateinit var tvPos: TextView
    private lateinit var tvDur: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvBrand: TextView
    private lateinit var tabFolder: TextView
    private lateinit var tabFavs: TextView
    private lateinit var heart: ImageButton
    private lateinit var btnPlay: ImageButton
    private lateinit var btnShuffle: ImageButton
    private lateinit var btnRepeat: ImageButton
    private lateinit var seek: SeekPillBar
    private lateinit var volume: SeekBar
    private lateinit var btnSearch: ImageButton
    private lateinit var telefonoBt: TelefonoBluetoothManager
    /** Ridipinge la sezione Telefono Bluetooth se le impostazioni sono aperte. */
    private var settingsRepaint: (() -> Unit)? = null
    /** Ultimo valore HFP visto: riapplico solo se la sincronizzazione lo cambia. */
    private var lastSyncHfp: Boolean? = null
    /** Valore condiviso cambiato in CarLauncherCP (o stato sincronizzazione). */
    private val syncListener: () -> Unit = {
        if (::telefonoBt.isInitialized) {
            val now = telefonoBt.enabled
            if (lastSyncHfp != null && now != lastSyncHfp) telefonoBt.onSyncedValue()
            lastSyncHfp = now
        }
        settingsRepaint?.invoke()
    }
    // avviso fine brano cercato: pannello non bloccante in basso
    private var searchPanel: LinearLayout? = null
    private var searchPanelTitle: TextView? = null
    private var searchPanelReturn: Button? = null
    private var searchPanelContinue: Button? = null
    private var searchPanelKey = ""
    private var lastContextToken = 0
    private lateinit var list: ListView
    private lateinit var eq: EqView
    private lateinit var strip: HorizontalScrollView
    private lateinit var stripBox: LinearLayout
    private val adapter = TrackAdapter()
    private val ui = Handler(Looper.getMainLooper())
    /** Aggiorna audio scratch circa ogni 50 ms anche a mano ferma (velocità cala). */
    private val scratchTick = object : Runnable {
        override fun run() {
            if (!scratching) return
            val now = System.currentTimeMillis()
            if (now - scratchLastMoveAt > 80L) scratchSpeed *= 0.55f
            svc?.scratchTo(scratchTargetPos, scratchSpeed)
            scratchLastSentAt = now
            ui.postDelayed(this, 50L)
        }
    }

    // ---- pannello di destra: si nasconde con uno swipe e la parte restante si allarga
    private var rightCol: View? = null
    private var centerCol: View? = null
    private var discCol: View? = null
    private var showList: View? = null
    private var listHidden = false
    private var downX = 0f
    private var downY = 0f
    private var downInList = false
    private var downInSeek = false

    // ---- striscia di miniature: finestra di al massimo 81 brani attorno a quello in esecuzione
    private var stripQueue: List<Track>? = null
    private var stripFrom = 0
    private var stripTo = 0
    private var stripCur = -1
    private var stripTouchAt = 0L

    @Volatile
    private var wanted: Set<String> = emptySet()
    private val thumbs = object : LinkedHashMap<String, Bitmap>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap>?): Boolean =
            size > 100
    }
    private val noThumb = HashSet<String>()
    private val loading = HashSet<String>()
    private val thumbExec = Executors.newSingleThreadExecutor()
    private val dp: Float get() = resources.displayMetrics.density
    private val am by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var listFont: android.graphics.Typeface? = null

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(n: ComponentName?, b: IBinder?) {
            val s = (b as PlaybackService.LocalBinder).get()
            svc = s
            s.listener = this@MainActivity
            s.setUiVisible(true)
            tryRestore()
            render()
        }

        override fun onServiceDisconnected(n: ComponentName?) { svc = null }
    }

    private val ticker = object : Runnable {
        override fun run() {
            val s = svc
            if (s != null && !userSeeking) {
                val p = s.positionMs
                val settled = seekTarget < 0 || abs(p - seekTarget) < 2000 ||
                    System.currentTimeMillis() - seekTargetAt > 3000
                if (settled) {
                    seekTarget = -1
                    seek.progress = p
                    tvPos.text = fmt(p)
                }
            }
            if (::volume.isInitialized) syncVolume()
            updateSearchPanel()
            ui.postDelayed(this, 500)
        }
    }

    /** A fine download dell'APK nuovo si apre il programma di installazione. */
    private val downloadsDone = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) {
            if (i?.action != DownloadManager.ACTION_DOWNLOAD_COMPLETE) return
            val id = i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L)
            if (id <= 0 || id != updateDownloadId) return
            updateDownloadId = -1L
            val f = Updater.downloadedFile(this@MainActivity)
            if (f == null || !f.exists()) {
                toast(L.t("Download non riuscito"))
                return
            }
            if (!Updater.install(this@MainActivity, f)) {
                toast(L.t("Consenti l'installazione delle app da CarPlayer, poi riprova"))
            }
        }
    }

    // ---------------------------------------------------------------- ciclo di vita

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(L.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        accent = Themes.accent(this)
        bgStyle = Themes.bgStyleIndex(this)
        val style = Themes.BACKGROUNDS[bgStyle]
        baseBg = style.end
        bgColor = style.start
        styleStart = style.start
        setContentView(R.layout.activity_main)

        root = findViewById(R.id.root)
        disc = findViewById(R.id.disc)
        tvTitle = findViewById(R.id.tvTitle)
        tvArtist = findViewById(R.id.tvArtist)
        tvQueueInfo = findViewById(R.id.tvQueueInfo)
        tvPos = findViewById(R.id.tvPos)
        tvDur = findViewById(R.id.tvDur)
        tvEmpty = findViewById(R.id.tvEmpty)
        tvStatus = findViewById(R.id.tvStatus)
        tvBrand = findViewById(R.id.tvBrand)
        tabFolder = findViewById(R.id.tabFolder)
        tabFavs = findViewById(R.id.tabFavs)
        heart = findViewById(R.id.btnHeart)
        btnPlay = findViewById(R.id.btnPlay)
        btnShuffle = findViewById(R.id.btnShuffle)
        btnRepeat = findViewById(R.id.btnRepeat)
        seek = findViewById(R.id.seek)
        volume = findViewById(R.id.volume)
        btnSearch = findViewById(R.id.btnSearch)
        list = findViewById(R.id.list)
        eq = findViewById(R.id.eq)
        strip = findViewById(R.id.strip)
        stripBox = findViewById(R.id.stripBox)
        rightCol = findViewById(R.id.rightCol)
        centerCol = findViewById(R.id.centerCol)
        discCol = findViewById(R.id.discCol)
        showList = findViewById(R.id.showList)

        // animazione laterale scelta nelle impostazioni (disco, cassetta, …)
        sideAnim = Prefs.int(this, "sideAnim", DiscView.STYLE_VINYL)
        disc.setStyle(sideAnim)
        // scratch solo locale a CarPlayer: non sincronizzato con CarLauncherCP
        scratchEnabled = Prefs.bool(this, "scratchDj", false)
        // il fumo colorato prende il ritmo dal livello del suono del servizio
        disc.levelProvider = { svc?.level ?: 0f }

        // carattere robotico per titolo, tempi, barra superiore e orologio
        val robo = Fonts.display(this)
        val roboViews = listOf<TextView>(
            tvTitle, tvPos, tvDur, tvStatus, tvBrand,
            findViewById(R.id.clock), findViewById(R.id.dateClock)
        )
        for (v in roboViews) v.typeface = robo
        // schede, lista e didascalie in Barlow Bold: largo e leggibile, non condensato
        val read = Fonts.legible(this)
        tabFolder.typeface = read
        tabFavs.typeface = read
        listFont = read
        findViewById<View>(R.id.dateClock).visibility =
            if (resources.getBoolean(R.bool.show_date)) View.VISIBLE else View.GONE

        list.adapter = adapter
        // le linee di confine le disegna ogni cella: niente divisori del ListView
        list.divider = null
        list.dividerHeight = 0
        list.setOnItemClickListener { _, _, pos, _ -> playFromList(pos) }
        // le righe non devono prendere il focus: il tocco deve arrivare alla lista
        list.setItemsCanFocus(false)
        list.isClickable = true
        strip.setOnTouchListener { _, _ -> stripTouchAt = System.currentTimeMillis(); false }
        showList?.setOnClickListener { setListHidden(false) }

        disc.setOnClickListener { svc?.togglePlay() }
        setupDiscScratch()
        btnPlay.setOnClickListener { svc?.togglePlay() }
        findViewById<View>(R.id.btnNext).setOnClickListener { svc?.next() }
        findViewById<View>(R.id.btnPrev).setOnClickListener { svc?.prev() }
        btnShuffle.setOnClickListener { svc?.toggleShuffle(); render() }
        tvQueueInfo.setOnClickListener { showQueueDetail() }
        btnRepeat.setOnClickListener { svc?.cycleRepeat(); render() }
        heart.setOnClickListener { toggleFavorite() }
        tabFavs.setOnClickListener { setView(true) }
        tabFolder.setOnClickListener { if (viewFavs) setView(false) else chooseFolder() }
        tvEmpty.setOnClickListener { if (library.isEmpty()) ensurePermission() }
        // impostazioni: tema con palette colori e uscita audio
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        // lente: cerca un brano fra tutte le cartelle di musica
        btnSearch.setOnClickListener { showSearch() }
        // Telefono Bluetooth: interruttore discreto nelle impostazioni per
        // disattivare le chiamate (HFP) lasciando la musica Bluetooth.
        // Niente tasto in schermata, niente pannello, niente timer.
        telefonoBt = TelefonoBluetoothManager(this) { settingsRepaint?.invoke() }
        telefonoBt.start()
        // Audio telefono nelle casse: stesso interruttore e stessa logica di
        // CarLauncherCP. Gli agganci pausa/ripresa li fornisce PlaybackService.
        AudioTelefono.init(this, "carplayer", null)
        AudioTelefono.onChanged = { settingsRepaint?.invoke() }
        AudioTelefono.attachActivity(this)
        // Sincronizzazione con CarLauncherCP: se un interruttore condiviso
        // cambia là, qui si allineano preferenza, effetto e impostazioni
        // aperte. Riconciliazione subito e a ogni ritorno in primo piano,
        // così un invio perso (app chiusa dall'autoradio) si recupera.
        lastSyncHfp = telefonoBt.enabled
        SincronizzazioneCP.addListener(syncListener)
        SincronizzazioneCP.reconcileAsync(this)
        createSearchPanel()
        setupVolume()
        val dlFilter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(downloadsDone, dlFilter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(downloadsDone, dlFilter)
        }
        // tocco sullo stato in alto: cambia al volo l'uscita audio
        tvStatus.setOnClickListener {
            val s = svc ?: return@setOnClickListener
            android.widget.Toast.makeText(
                this, L.t("Uscita: ") + s.cycleOutput(), android.widget.Toast.LENGTH_SHORT
            ).show()
        }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                // la nuova barra sposta l'avanzamento anche col solo tocco
                if (fromUser || userSeeking) tvPos.text = fmt(p)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) { }
            override fun onStopTrackingTouch(sb: SeekBar?) { }
        })

        // gesto sulla barra: ferma l'aggiornamento, poi salta al punto toccato
        seek.onTrackStart = { userSeeking = true }
        seek.onTrackEnd = {
            userSeeking = false
            val p = seek.progress
            seekTarget = p
            seekTargetAt = System.currentTimeMillis()
            tvPos.text = fmt(p)
            svc?.seekTo(p)
        }

        applyTheme()

        viewFavs = Prefs.str(this, "view", "folder") == "favs"
        folder = Prefs.str(this, "folder", null)
        loadFavs()

        val i = Intent(this, PlaybackService::class.java)
        startService(i)
        bindService(i, conn, Context.BIND_AUTO_CREATE)

        ensurePermission()
    }

    override fun onStart() {
        super.onStart()
        AudioTelefono.setForeground(true)
        AudioTelefono.refresh()
        ui.post(ticker)
        svc?.setUiVisible(true)
        if (::telefonoBt.isInitialized) telefonoBt.refresh()
        SincronizzazioneCP.reconcileAsync(this)
        if (library.isNotEmpty()) loadLibrary() // aggiorna se hai aggiunto brani
        if (hasPermission()) ui.postDelayed({ maybeOfferOverlay() }, 1800)
    }

    override fun onStop() {
        endScratchGesture()
        AudioTelefono.setForeground(false)
        ui.removeCallbacks(ticker)
        svc?.setUiVisible(false)
        svc?.savePosition()
        super.onStop()
    }

    override fun onDestroy() {
        endScratchGesture()
        // L'impostazione Telefono Bluetooth è persistente: alla chiusura non
        // si riattiva niente, si smettono solo ascolti e verifiche.
        SincronizzazioneCP.removeListener(syncListener)
        if (::telefonoBt.isInitialized) telefonoBt.close()
        searchPanel?.let { (it.parent as? ViewGroup)?.removeView(it) }
        searchPanel = null
        svc?.listener = null
        try { unbindService(conn) } catch (e: Exception) { }
        try { unregisterReceiver(downloadsDone) } catch (e: Exception) { }
        thumbExec.shutdownNow()
        super.onDestroy()
    }

    override fun onPlaybackChanged() = render()

    // ---------------------------------------------------------------- tema

    /** Applica il colore principale e lo sfondo scelti dall'ingranaggio. */
    private fun applyTheme() {
        window.statusBarColor = baseBg
        window.navigationBarColor = baseBg
        root.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR, intArrayOf(bgColor, baseBg)
        )
        tvBrand.setTextColor(accent)
        eq.setAccent(accent)
        disc.setAccent(accent)
        volume.progressTintList = ColorStateList.valueOf(accent)
        volume.thumbTintList = ColorStateList.valueOf(accent)
        btnSearch.imageTintList = ColorStateList.valueOf(accent)
        // pastiglia della lente con bordo nel colore del tema: si vede subito
        btnSearch.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 28 * dp
            setColor(Color.parseColor("#242E3C"))
            setStroke((2 * dp).toInt().coerceAtLeast(2), accent)
        }
        btnPlay.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(accent)
            // bordo bianco pieno come nel launcher: il play si trova a colpo d'occhio
            setStroke((2 * dp).toInt().coerceAtLeast(2), white)
        }
        btnPlay.imageTintList = ColorStateList.valueOf(baseBg)
        seek.accentColor = accent
        showList?.findViewById<ImageView>(R.id.ivHandle)?.imageTintList =
            ColorStateList.valueOf(accent)
        tabFolder.setTextColor(if (viewFavs) soft else accent)
        tabFavs.setTextColor(heartRed)
        // griglia dei brani: ogni traccia è una cella con linee di confine nette
        val line = Color.argb(210, Color.red(accent), Color.green(accent), Color.blue(accent))
        val stroke = (1.5f * dp).toInt().coerceAtLeast(2)
        cellOdd = cell(Color.argb(52, 255, 255, 255), line, stroke)
        cellEven = cell(Color.argb(30, 255, 255, 255), line, stroke)
        cellCur = cell((accent and 0x00FFFFFF) or 0x55000000, line, stroke)
    }

    // ---------------------------------------------------------------- volume

    /** Striscia del volume in alto a sinistra: agisce sul canale multimediale. */
    private fun setupVolume() {
        val max = maxOf(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
        volume.max = max
        volume.progress = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
        volume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                volTouchAt = System.currentTimeMillis()
                try {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, p, 0)
                } catch (e: Exception) { }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                volTouchAt = System.currentTimeMillis()
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                volTouchAt = System.currentTimeMillis()
            }
        })
    }

    /** Tiene la striscia allineata col volume vero (tasti del volante o dell'autoradio). */
    private fun syncVolume() {
        if (volume.isPressed || System.currentTimeMillis() - volTouchAt < 1200) return
        val v = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, volume.max)
        if (volume.progress != v) volume.progress = v
    }

    // ---------------------------------------------------------------- permessi e libreria

    private fun audioPermission() =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
        else Manifest.permission.READ_EXTERNAL_STORAGE

    private fun hasPermission() =
        Build.VERSION.SDK_INT < 23 ||
            checkSelfPermission(audioPermission()) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermission() {
        if (hasPermission()) {
            loadLibrary()
            return
        }
        val perms = if (Build.VERSION.SDK_INT >= 33)
            arrayOf(audioPermission(), Manifest.permission.POST_NOTIFICATIONS)
        else arrayOf(audioPermission())
        requestPermissions(perms, 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (AudioTelefono.onPermissionResult(code, res)) return
        if (::telefonoBt.isInitialized && telefonoBt.onPermissionResult(code, res)) return
        if (code == reqPhone) {
            readSelfNumber()
            return
        }
        if (hasPermission()) {
            loadLibrary()
            ui.postDelayed({ maybeOfferOverlay() }, 800)
        } else {
            showEmpty(L.t("Tocca qui per consentire l'accesso alla musica"))
        }
    }

    private fun loadLibrary() {
        Thread {
            val l = Library.scan(this)
            runOnUiThread { onLibrary(l) }
        }.start()
    }

    /** Cartella principale scelta dall'utente (null = tutte le cartelle di musica). */
    private fun rootPath(): String? = Prefs.str(this, "rootPath", null)

    /** Rifà la scansione della musica; se richiesto riapre la finestra delle cartelle. */
    private fun rescan(showFolders: Boolean) {
        if (!hasPermission()) {
            ensurePermission()
            return
        }
        reopenFolders = showFolders
        toast(L.t("Scansione della musica in corso…"))
        Thread {
            val l = Library.scan(this)
            runOnUiThread { onLibrary(l) }
        }.start()
    }

    /** Selettore di sistema per cambiare la cartella principale (memoria interna o chiavetta). */
    private fun pickRoot() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), reqRoot)
        } catch (e: Exception) {
            toast(L.t("Nessuna app per scegliere la cartella"))
        }
    }

    private fun onLibrary(all: List<Track>) {
        // se è stata scelta una cartella principale, la libreria resta dentro quella
        library = all.filter { Library.under(it.path, rootPath()) }
        if (folder == null || library.none { it.folder == folder }) folder = defaultFolder()
        refreshList()
        tryRestore()
        if (reopenFolders) {
            reopenFolders = false
            chooseFolder()
        }
    }

    private fun defaultFolder(): String? {
        val last = Prefs.str(this, "lastPath", null)
        library.firstOrNull { it.path == last }?.let { return it.folder }
        return library.groupBy { it.folder }.maxByOrNull { it.value.size }?.key
    }

    /**
     * All'avvio riparte subito la musica: l'ultimo brano dal punto in cui l'avevi
     * lasciato, oppure il primo brano della cartella corrente se non ce n'è uno
     * salvato. Non si resta mai in attesa della pressione di play.
     */
    private fun tryRestore() {
        val s = svc ?: return
        if (library.isEmpty() || s.current != null || restored) return
        restored = true
        val last = Prefs.str(this, "lastPath", null)
        val t = last?.let { p -> library.firstOrNull { it.path == p } }
        val queue: List<Track>
        val idx: Int
        if (t != null) {
            queue = library.filter { it.folder == t.folder }
            idx = queue.indexOfFirst { it.path == t.path }
        } else {
            queue = library.filter { it.folder == folder }
            idx = 0
        }
        if (idx !in queue.indices) return
        val pos = if (t != null) Prefs.int(this, "lastPos", 0) else 0
        val ctxFolder = queue.firstOrNull()?.folder ?: folder
        s.setQueue(queue, idx, true, pos, folderContext(ctxFolder))
    }

    // ---------------------------------------------------------------- lista

    private fun loadFavs() { favSet = Favorites.all(this).toHashSet() }

    private fun refreshList() {
        loadFavs()
        shown = if (viewFavs) {
            val byPath = library.associateBy { it.path }
            Favorites.all(this).mapNotNull { byPath[it] }
        } else {
            library.filter { it.folder == folder }
        }
        adapter.notifyDataSetChanged()

        // due sole voci, compatte: ALBUM (in stampatello) e il cuore dei preferiti
        tabFolder.text = "ALBUM"
        tabFavs.text = "♥"
        tabFolder.setTextColor(if (viewFavs) soft else accent)
        tabFavs.setTextColor(heartRed)
        tabFavs.alpha = if (viewFavs) 1f else 0.75f

        when {
            library.isEmpty() ->
                showEmpty(L.t("Nessun brano trovato.\nTocca qui per riprovare."))
            shown.isEmpty() ->
                showEmpty(if (viewFavs) L.t("Tocca il cuore ♥ su un brano\nper aggiungerlo ai preferiti") else L.t("Cartella vuota"))
            else -> { tvEmpty.visibility = View.GONE; list.visibility = View.VISIBLE }
        }
        scrollToCurrent(true)
    }

    private fun showEmpty(msg: String) {
        tvEmpty.text = msg
        tvEmpty.visibility = View.VISIBLE
        list.visibility = View.GONE
    }

    private fun scrollToCurrent(force: Boolean) {
        val path = svc?.current?.path ?: return
        if (!force && path == lastShownPath) return
        lastShownPath = path
        val i = shown.indexOfFirst { it.path == path }
        if (i >= 0) list.setSelection(i)
    }

    /** Tocco sulla lista: il brano parte subito, senza dover premere play. */
    private fun playFromList(pos: Int) {
        val s = svc ?: return
        val t = shown.getOrNull(pos) ?: return
        val qi = s.queue.indexOfFirst { it.path == t.path }
        if (qi >= 0) {
            // brano già in coda: se è quello corrente riprende, altrimenti parte subito
            s.playAt(qi)
        } else {
            s.setQueue(shown, pos, true, 0, shownContext())
        }
    }

    private fun setView(favs: Boolean) {
        viewFavs = favs
        Prefs.putStr(this, "view", if (favs) "favs" else "folder")
        refreshList()
    }

    /**
     * Scelta cartella: finestra quasi a tutto schermo, con righe alte e caratteri
     * grandi per l'uso in auto. Ogni voce mostra solo il nome della cartella (e
     * quello della cartella padre quando è una sottocartella), senza numeri né
     * percorsi. CAMBIA sceglie un'altra cartella principale e rifà la scansione,
     * così compaiono subito le cartelle nuove.
     */
    private fun chooseFolder() {
        val fs = Library.folders(library)
        val root = rootPath()
        // stesso nome su cartelle diverse: mostro anche il genitore per distinguerle
        val dup = fs.map { File(it.first).name.lowercase() }.groupingBy { it }.eachCount()
        val items = fs.map { (path, count) ->
            val name = File(path).name
            val nested = root != null && path.trimEnd('/') != root.trimEnd('/')
            val parent = if (nested || (dup[name.lowercase()] ?: 0) > 1)
                File(path).parentFile?.name else null
            FolderEntry(path, count, name, parent)
        }

        var dlg: AlertDialog? = null
        val pad = (16 * dp).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (12 * dp).toInt(), pad, (12 * dp).toInt())
        }

        box.addView(TextView(this).apply {
            text = L.t("Scegli cartella")
            setTextColor(white)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.folder_title_sp))
            typeface = listFont
        })

        // cartella principale in uso + tasto per cambiarla
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (8 * dp).toInt(), 0, (10 * dp).toInt())
        }
        head.addView(TextView(this).apply {
            text = L.t("Principale: ") + (root?.let { File(it).name } ?: L.t("tutte le cartelle"))
            setTextColor(gray)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.folder_parent_sp))
            typeface = listFont
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(pillButton(L.t("CAMBIA")) {
            dlg?.dismiss()
            pickRoot()
        }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginStart = (12 * dp).toInt() })
        box.addView(head)

        // elenco: una riga alta per cartella, separate da una linea netta
        val lv = ListView(this).apply {
            adapter = FolderAdapter(items)
            divider = ColorDrawable(
                Color.argb(170, Color.red(accent), Color.green(accent), Color.blue(accent))
            )
            dividerHeight = (1 * dp).toInt().coerceAtLeast(1)
            setOnItemClickListener { _, _, pos, _ ->
                val e = items.getOrNull(pos) ?: return@setOnItemClickListener
                folder = e.path
                Prefs.putStr(this@MainActivity, "folder", folder)
                refreshList()
                scrollToCurrent(true)
                dlg?.dismiss()
            }
        }
        if (items.isEmpty()) {
            box.addView(TextView(this).apply {
                text = L.t("Nessuna cartella di musica qui.\nScegli un'altra cartella principale.")
                gravity = Gravity.CENTER
                setTextColor(gray)
                setTextSize(
                    TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.folder_parent_sp)
                )
                typeface = listFont
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
        } else {
            box.addView(lv, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            ))
        }

        // in fondo: torna a tutte le cartelle (se ne hai scelta una) e CHIUDI
        val foot = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, (12 * dp).toInt(), 0, 0)
        }
        if (root != null) {
            foot.addView(pillButton(L.t("TUTTE"), 0x33FFFFFF, white) {
                Prefs.putStr(this, "rootPath", null)
                folder = null
                dlg?.dismiss()
                rescan(true)
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = (12 * dp).toInt() })
        }
        foot.addView(pillButton(L.t("CHIUDI")) { dlg?.dismiss() }, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        box.addView(foot)

        val d = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setView(box)
            .create()
        dlg = d
        d.setOnShowListener {
            // finestra quasi a tutto schermo: in auto si legge e si tocca meglio
            d.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.97f).toInt(),
                (resources.displayMetrics.heightPixels * 0.95f).toInt()
            )
        }
        d.show()
    }

    /** Tasto a pastiglia della finestra delle cartelle. */
    private fun pillButton(
        label: String,
        fill: Int = accent,
        labelColor: Int = baseBg,
        tap: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(labelColor)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.folder_btn_sp))
        typeface = listFont
        setPadding((20 * dp).toInt(), (12 * dp).toInt(), (20 * dp).toInt(), (12 * dp).toInt())
        background = GradientDrawable().apply {
            cornerRadius = 14 * dp
            setColor(fill)
            setStroke((1.5f * dp).toInt().coerceAtLeast(2), 0x73FFFFFF)
        }
        setOnClickListener { tap() }
    }

    /** Sfondo di una cella della griglia dei brani: riempimento tenue e bordo netto. */
    private fun cell(fill: Int, line: Int, width: Int): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        setStroke(width, line)
    }

    // ---------------------------------------------------------------- ricerca

    /**
     * Lente in alto: cerca un brano in tutte le cartelle di musica, per titolo,
     * autore o nome della cartella. Il risultato scelto parte subito, ma senza
     * stravolgere l'ascolto in corso: vedi [playSearchResult].
     */
    private fun showSearch() {
        if (library.isEmpty()) {
            toast(L.t("Nessun brano nella libreria"))
            return
        }
        val v = layoutInflater.inflate(R.layout.dialog_search, null)
        v.findViewById<TextView>(R.id.searchTitle).setTextColor(accent)
        val input = v.findViewById<EditText>(R.id.searchInput)
        val searchButton = v.findViewById<Button>(R.id.searchButton)
        val results = v.findViewById<ListView>(R.id.searchList)
        val emptyView = v.findViewById<TextView>(R.id.searchEmpty)
        var found: List<Track> = emptyList()
        var searchGen = 0
        var dlg: AlertDialog? = null

        // tasto CERCA grande di fianco al campo, col colore del tema come gli altri tasti
        searchButton.apply {
            setTextColor(baseBg)
            typeface = listFont
            background = GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor(accent)
                setStroke((2 * dp).toInt().coerceAtLeast(2), white)
            }
        }

        val ad = object : BaseAdapter() {
            override fun getCount() = found.size
            override fun getItem(position: Int): Any = found[position]
            override fun getItemId(position: Int) = position.toLong()

            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val row = convertView ?: layoutInflater.inflate(R.layout.item_track, parent, false)
                val t = found[position]
                val cur = svc?.current?.path == t.path
                row.findViewById<TextView>(R.id.itTitle).apply {
                    text = smallCaps(t.title)
                    setTextColor(if (cur) accent else white)
                    typeface = listFont
                }
                val where = Library.folderLabel(t.folder, rootPath())
                row.findViewById<TextView>(R.id.itArtist).apply {
                    text = if (t.artist.isBlank()) where else t.artist + "  ·  " + where
                    typeface = listFont
                }
                row.findViewById<ImageView>(R.id.itFav).visibility =
                    if (t.path in favSet) View.VISIBLE else View.GONE
                row.setBackgroundColor(if (cur) (accent and 0x00FFFFFF) or 0x40000000 else 0)
                return row
            }
        }
        results.adapter = ad

        // Niente ricerca in tempo reale: la CPU dell'autoradio è lenta e filtrare
        // a ogni carattere digitato la metteva in ginocchio. Si scrive con calma
        // e la ricerca parte solo col tasto CERCA (o con Invio sulla tastiera).
        // Anche così la ricerca gira su un thread a parte, non sul thread
        // principale, e le forme normalizzate si calcolano una volta sola.
        fun filter(q: String) {
            val gen = ++searchGen
            val lib = library
            val root = rootPath()
            searchButton.isEnabled = false
            emptyView.text = L.t("Ricerca in corso…")
            // se ci sono già risultati in vista restano lì finché arrivano i nuovi
            emptyView.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
            Thread {
                val n = norm(q)
                // etichette delle cartelle normalizzate una volta per cartella,
                // non una volta per brano
                val folderNorm = HashMap<String, String>()
                val hits = ArrayList<Pair<String, Track>>()
                for (t in lib) {
                    val title = norm(t.title)
                    if (n.isEmpty() || title.contains(n) || norm(t.artist).contains(n) ||
                        folderNorm.getOrPut(t.folder) {
                            norm(Library.folderLabel(t.folder, root))
                        }.contains(n)
                    ) hits.add(title to t)
                }
                val list = hits.sortedBy { it.first }.take(400).map { it.second }
                runOnUiThread {
                    // risultato vecchio o finestra già chiusa: si butta via
                    if (gen != searchGen || dlg?.isShowing != true) return@runOnUiThread
                    found = list
                    emptyView.text = L.t("Nessun brano trovato")
                    emptyView.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
                    searchButton.isEnabled = true
                    ad.notifyDataSetChanged()
                }
            }.start()
        }

        fun startSearch() {
            // tastiera giù, così si vedono subito i risultati
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(input.windowToken, 0)
            filter(input.text?.toString().orEmpty())
        }
        searchButton.setOnClickListener { startSearch() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE
            ) {
                startSearch()
                true
            } else false
        }

        val d = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setView(v)
            .setNegativeButton(L.t("Chiudi"), null)
            .create()
        dlg = d
        results.setOnItemClickListener { _, _, pos, _ ->
            playSearchResult(found.getOrNull(pos))
            d.dismiss()
        }
        d.setOnShowListener {
            d.window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.62f).toInt(),
                (resources.displayMetrics.heightPixels * 0.85f).toInt()
            )
            d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            input.requestFocus()
        }
        d.show()
        // all'apertura l'elenco completo, come prima; campo vuoto + CERCA lo ripristina
        filter("")
    }

    /** Contesto di una cartella, col nome come va mostrato all'utente. */
    private fun folderContext(folderPath: String?): PlaybackService.QueueContext {
        val name = folderPath?.let { Library.folderLabel(it, rootPath()) }
            ?.takeIf { it.isNotBlank() } ?: L.t("cartella")
        return PlaybackService.QueueContext(name, folderPath, false)
    }

    /** Contesto della lista mostrata ora: Preferiti oppure cartella corrente. */
    private fun shownContext(): PlaybackService.QueueContext =
        if (viewFavs) PlaybackService.QueueContext(L.t("Preferiti"), null, true)
        else folderContext(folder)

    /** Riallinea vista e preferenze su un contesto (cartella o Preferiti). */
    private fun syncViewToContext(ctx: PlaybackService.QueueContext) {
        if (ctx.isFavs) {
            viewFavs = true
            Prefs.putStr(this, "view", "favs")
        } else {
            viewFavs = false
            if (ctx.folder != null) {
                folder = ctx.folder
                Prefs.putStr(this, "folder", folder)
            }
            Prefs.putStr(this, "view", "folder")
        }
        refreshList()
        scrollToCurrent(true)
    }

    /**
     * Fa partire subito il brano trovato senza stravolgere l'ascolto in corso.
     * Prima la coda e la cartella mostrate diventavano quelle del brano
     * cercato e l'ascolto precedente (es. Preferiti) si perdeva: ora il
     * servizio salva il contesto precedente e a fine brano ci torna, salvo
     * scelta «Continua in…» dall'avviso. Vista e cartella mostrate cambiano
     * solo se non c'era un contesto precedente.
     */
    private fun playSearchResult(t: Track?) {
        val track = t ?: return
        val s = svc ?: return
        val q = library.filter { it.folder == track.folder }
        val result = s.playSearched(track, q, folderContext(track.folder))
        if (result == PlaybackService.SearchedResult.NEW_CONTEXT) {
            syncViewToContext(folderContext(track.folder))
        } else {
            // La lista resta quella del contesto in ascolto; si aggiorna solo
            // l'evidenziazione del brano corrente.
            adapter.notifyDataSetChanged()
            scrollToCurrent(true)
        }
        updateSearchPanel()
        toast(track.title)
    }

    // ------------------------------------------------- avviso fine brano cercato

    /**
     * Pannello non bloccante in basso, sopra l'interfaccia ma senza spostarla:
     * compare negli ultimi ~20 secondi del brano cercato (subito, se il brano
     * è corto) e offre due scelte grandi. «Torno a…» è la predefinita
     * (evidenziata) e vale anche senza toccare niente: a fine brano si torna
     * al contesto precedente. Si aggiorna dal tick di progresso già esistente
     * (500 ms, controlli leggeri), niente polling aggiuntivo.
     */
    private fun createSearchPanel() {
        val title = TextView(this).apply {
            setTextColor(white)
            textSize = 18f
            typeface = Fonts.legible(this@MainActivity)
            gravity = Gravity.CENTER
        }
        fun choiceButton(filled: Boolean, tap: () -> Unit) = Button(this).apply {
            isAllCaps = false
            textSize = 18f
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            typeface = Fonts.legible(this@MainActivity)
            minHeight = (64 * dp).toInt()
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
            setTextColor(if (filled) baseBg else white)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 16 * dp
                setColor(if (filled) accent else Color.parseColor("#242E3C"))
                setStroke((2 * dp).toInt().coerceAtLeast(2), if (filled) white else accent)
            }
            setOnClickListener { tap() }
        }
        val btnReturn = choiceButton(true) {
            val r = svc?.searchReturn
            if (r != null) {
                svc?.chooseSearchReturn()
                toast(L.t("A fine brano torni a ") + r.context.name)
            }
            updateSearchPanel()
        }
        val btnContinue = choiceButton(false) {
            val ctx = svc?.chooseSearchContinue()
            if (ctx != null) {
                syncViewToContext(ctx)
                toast(L.t("Continui in ") + ctx.name)
            }
            updateSearchPanel()
        }
        val buttons = LinearLayout(this).apply {
            orientation = if (resources.displayMetrics.widthPixels < 600 * dp)
                LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val gap = (10 * dp).toInt()
            addView(btnReturn, LinearLayout.LayoutParams(
                if (orientation == LinearLayout.HORIZONTAL) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                if (orientation == LinearLayout.HORIZONTAL) 1f else 0f
            ).apply { if (orientation == LinearLayout.HORIZONTAL) marginEnd = gap else bottomMargin = gap })
            addView(btnContinue, LinearLayout.LayoutParams(
                if (orientation == LinearLayout.HORIZONTAL) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                if (orientation == LinearLayout.HORIZONTAL) 1f else 0f
            ))
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20 * dp
                setColor(0xF2121A26.toInt())
                setStroke((2 * dp).toInt().coerceAtLeast(2), accent)
            }
            setPadding((16 * dp).toInt(), (12 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
            addView(title)
            addView(buttons, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * dp).toInt() })
        }
        searchPanel = panel
        searchPanelTitle = title
        searchPanelReturn = btnReturn
        searchPanelContinue = btnContinue
        val decor = window.decorView as? ViewGroup ?: return
        val screenW = resources.displayMetrics.widthPixels
        val width = minOf(screenW - (24 * dp).toInt(), (920 * dp).toInt())
        decor.addView(panel, FrameLayout.LayoutParams(
            width, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply { bottomMargin = (14 * dp).toInt() })
    }

    /** Mostra/nasconde l'avviso secondo contesto, scelta già fatta e tempo rimasto. */
    private fun updateSearchPanel() {
        val panel = searchPanel ?: return
        val s = svc
        val r = s?.searchReturn
        val dur = s?.durationMs ?: 0
        val remaining = dur - (s?.positionMs ?: 0)
        // Brano corto (≤45 s): avviso subito. Ripeti-brano: il brano si
        // ripete, l'avviso torna quando repeat non è più «brano singolo».
        val threshold = if (dur in 1..45_000) dur else 20_000
        if (s == null || r == null || r.choiceReturn ||
            s.current?.path != r.searchedPath || s.repeat == 2 ||
            dur <= 0 || remaining !in 0..threshold
        ) {
            if (panel.visibility != View.GONE) panel.visibility = View.GONE
            searchPanelKey = ""
            return
        }
        val secs = (remaining / 1000).coerceAtLeast(0)
        val key = r.searchedPath + "|" + r.context.name + "|" + r.searchedName + "|" + secs
        if (key != searchPanelKey) {
            searchPanelKey = key
            searchPanelTitle?.text =
                L.t("Brano cercato: finisce tra ") + secs + L.t(" s. A fine brano dove vado?")
            searchPanelReturn?.text = L.t("Torno a ") + r.context.name
            searchPanelContinue?.text = L.t("Continua in ") + r.searchedName
        }
        if (panel.visibility != View.VISIBLE) panel.visibility = View.VISIBLE
    }

    /** Minuscole e senza accenti: «perche» trova anche «Perché». */
    private fun norm(s: String): String =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(marks, "").trim()

    // ---------------------------------------------------------------- chiamate

    /**
     * All'inizio di una chiamata CarPlayer apre la sua schermata a tutto schermo al
     * posto di quella dell'autoradio; per farlo da un servizio in background serve il
     * permesso «Visualizza sopra altre app». Si chiede una volta sola, al primo avvio.
     */
    private fun maybeOfferOverlay() {
        if (overlayPrompted || isFinishing) return
        if (Prefs.bool(this, "overlayAsked", false)) return
        overlayPrompted = true
        Prefs.putBool(this, "overlayAsked", true)
        if (Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)) return
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(L.t("Schermata di chiamata di CarPlayer"))
            .setMessage(
                L.t("Durante una chiamata l'autoradio apre la sua schermata del telefono a tutto ") +
                    L.t("schermo e copre il player.\n\nCarPlayer può mostrare al suo posto la sua ") +
                    L.t("schermata, con chi chiama, il brano in pausa e il tasto CHIUDI che riporta ") +
                    L.t("alla musica.\n\nServe il permesso «Visualizza sopra altre app».")
            )
            .setPositiveButton(L.t("Consenti")) { _, _ -> openOverlaySettings() }
            .setNegativeButton(L.t("Non ora")) { _, _ -> }
            .show()
    }

    /** Legge il numero dell'autoradio (se lo espone), per non mostrarlo come chiamante. */
    private fun readSelfNumber() {
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
            val n = tm.line1Number
            if (n.isNullOrBlank()) {
                toast(L.t("Numero non disponibile su questa autoradio"))
            } else {
                Prefs.putStr(this, "selfNumber", n)
                toast(L.t("Numero salvato: se la chiamata è sul tuo numero non lo mostro"))
            }
        } catch (e: Exception) {
            toast(L.t("Permesso Telefono non concesso"))
        }
    }

    /** «Accesso alle notifiche» concesso a CarPlayer? */
    private fun notifAccess(): Boolean {
        val flat = try {
            Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        } catch (e: Exception) {
            null
        } ?: return false
        return flat.contains(packageName)
    }

    /** Apre la pagina di sistema dove si concede il permesso delle finestre sopra le app. */
    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + packageName)
                )
            )
        } catch (e: Exception) {
            toast(L.t("Impostazioni > App > CarPlayer > Visualizza sopra altre app"))
        }
    }

    // ---------------------------------------------------------------- preferiti

    private fun toggleFavorite() {
        val t = svc?.current ?: return
        Favorites.toggle(this, t.path)
        loadFavs()
        heart.setImageResource(heartIcon(t))
        heart.imageTintList = ColorStateList.valueOf(
            if (t.path in favSet) accent else white
        )
        heart.animate().scaleX(1.25f).scaleY(1.25f).setDuration(110).withEndAction {
            heart.animate().scaleX(1f).scaleY(1f).setDuration(110).start()
        }.start()
        if (viewFavs) refreshList() else adapter.notifyDataSetChanged()
    }

    private fun heartIcon(t: Track?) =
        if (t != null && t.path in favSet) R.drawable.ic_heart_filled else R.drawable.ic_heart

    // ---------------------------------------------------------------- interfaccia

    /**
     * Riga discreta sotto l'artista: cartella (o Preferiti) in esecuzione e
     * quanti brani restano in coda, in modo onesto per ogni modalità:
     * casuale non ha una coda prefissata (niente numero inventato), ripeti
     * giro ricomincia, ripeti brano resta su questo, brano cercato torna al
     * contesto precedente. Tocco sulla riga: dettaglio completo.
     */
    private fun queueContextName(s: PlaybackService): String {
        val ctx = s.queueContext
        if (ctx != null && ctx.name.isNotBlank()) return ctx.name
        val t = s.current ?: return L.t("cartella")
        val label = Library.folderLabel(t.folder, rootPath())
        return label.ifBlank { L.t("cartella") }
    }

    private fun queueRemainingText(s: PlaybackService): String {
        val n = s.queue.size
        val remaining = (n - 1 - s.index).coerceAtLeast(0)
        val ret = s.searchReturn
        return when {
            s.repeat == 2 -> L.t("ripete questo brano")
            ret != null -> L.t("poi torna a ") + ret.context.name
            s.shuffle && n > 1 -> L.t("casuale · ") + n + L.t(" brani")
            s.repeat == 1 && remaining == 0 -> L.t("ultimo del giro, poi ricomincia")
            s.repeat == 1 -> L.t("ancora ") + remaining + L.t(" in questo giro")
            remaining == 0 -> L.t("ultimo brano")
            remaining == 1 -> L.t("ancora 1 brano")
            else -> L.t("ancora ") + remaining + L.t(" brani")
        }
    }

    private fun queueInfoShort(s: PlaybackService): String {
        if (s.current == null) return ""
        val icon = if (s.queueContext?.isFavs == true) "♥" else "📁"
        var name = queueContextName(s)
        if (name.length > 30) name = name.take(29).trimEnd() + "…"
        return "$icon $name · " + queueRemainingText(s)
    }

    /** Dettaglio al tocco sulla riga cartella/coda. */
    private fun showQueueDetail() {
        val s = svc ?: return
        val t = s.current ?: return
        val ctx = s.queueContext
        val name = queueContextName(s)
        val sb = StringBuilder()
        if (ctx?.isFavs == true) {
            sb.append(L.t("In esecuzione dai Preferiti.\n"))
        } else {
            sb.append(L.t("Cartella in esecuzione: ")).append(name).append("\n")
            val path = ctx?.folder ?: t.folder
            if (path.isNotBlank()) sb.append(path).append("\n")
        }
        sb.append(L.t("\nBrano ")).append(s.index + 1).append(L.t(" di "))
            .append(s.queue.size).append(": ").append(t.title).append("\n")
        val remaining = (s.queue.size - 1 - s.index).coerceAtLeast(0)
        val ret = s.searchReturn
        when {
            s.repeat == 2 -> sb.append(
                L.t("Ripeti brano attivo: questo brano si ripete finché non ") +
                    L.t("cambi modalità o brano.")
            )
            ret != null -> sb.append(
                L.t("Brano trovato con la ricerca: a fine brano si torna a «")
            ).append(ret.context.name).append(
                L.t("», salvo scelta «Continua in…» dall'avviso. In questa ") +
                    L.t("cartella resterebbero ")
            ).append(remaining).append(L.t(" brani dopo questo."))
            s.shuffle && s.queue.size > 1 -> sb.append(
                L.t("Casuale attivo: il prossimo brano viene scelto a caso fra i ")
            ).append(s.queue.size).append(
                L.t(" della coda, senza un ordine prefissato: per questo non ") +
                    L.t("c'è un numero di brani rimasti.")
            )
            s.repeat == 1 -> sb.append(L.t("Ancora ")).append(remaining)
                .append(L.t(" brani in questo giro, poi la coda ricomincia da capo."))
            remaining == 0 -> sb.append(
                L.t("È l'ultimo brano della coda: a fine brano la riproduzione si ferma.")
            )
            else -> sb.append(L.t("Ancora ")).append(remaining)
                .append(if (remaining == 1) L.t(" brano") else L.t(" brani"))
                .append(L.t(" dopo questo, poi la coda finisce."))
        }
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(if (ctx?.isFavs == true) L.t("♥ Preferiti") else "📁 $name")
            .setMessage(sb.toString())
            .setPositiveButton(L.t("Chiudi"), null)
            .show()
    }

    private fun render() {
        val s = svc ?: return
        if (scratching && (s.current?.path != scratchStartPath || !s.scratchActive)) {
            // brano cambiato sotto il dito: chiudi il gesto, niente tap al rilascio
            cancelScratchGesture()
        }
        // Ritorno automatico dal brano cercato (o tocco su un altro brano
        // della sua coda): la vista segue il contesto ora in riproduzione.
        if (s.contextToken != lastContextToken) {
            lastContextToken = s.contextToken
            s.queueContext?.let { syncViewToContext(it) }
        }
        updateSearchPanel()
        val t = s.current

        // titolo grande, su due righe; il corpo si riduce solo se il titolo è molto lungo
        val title = t?.title ?: L.t("Nessun brano")
        tvTitle.text = title
        // dimensione base dalla risorsa dello schermo, ridotta solo se il titolo è molto lungo
        val base = resources.getDimension(R.dimen.title_sp) / resources.displayMetrics.scaledDensity
        val len = when {
            title.length <= 14 -> 1.2f
            title.length <= 26 -> 1f
            else -> 0.8f
        }
        // con la lista nascosta la parte centrale si allarga: titolo un po' più grande
        val wide = if (listHidden) 1.12f else 1f
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, base * len * wide)
        tvArtist.text = t?.artist ?: ""
        tvQueueInfo.text = queueInfoShort(s)
        tvQueueInfo.visibility = if (t == null) View.GONE else View.VISIBLE

        eq.setActive(s.playing)
        // avviso se il volume multimediale dell'autoradio è a zero: è la causa più comune di silenzio
        val silent = s.playing && am.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
        tvStatus.text = when {
            t == null -> L.t("NESSUN BRANO")
            silent -> L.t("VOLUME A ZERO")
            else -> (if (s.playing) L.t("IN RIPRODUZIONE") else L.t("IN PAUSA")) + "   " + (s.index + 1) + "/" + s.queue.size
        }

        btnPlay.setImageResource(if (s.playing) R.drawable.ic_pause else R.drawable.ic_play)
        btnPlay.imageTintList = ColorStateList.valueOf(baseBg)
        disc.setSpinning(s.playing)
        if (s.cover !== lastCover) {
            lastCover = s.cover
            disc.setCover(s.cover)
            tint(s.cover)
        }
        heart.setImageResource(heartIcon(t))
        heart.imageTintList = ColorStateList.valueOf(if (t != null && t.path in favSet) accent else white)
        btnShuffle.alpha = if (s.shuffle) 1f else 0.55f
        btnRepeat.setImageResource(if (s.repeat == 2) R.drawable.ic_repeat_one else R.drawable.ic_repeat)
        btnRepeat.alpha = if (s.repeat == 0) 0.55f else 1f
        val d = s.durationMs
        seek.max = if (d > 0) d else 1
        tvDur.text = fmt(d)
        updateStrip(s)
        adapter.notifyDataSetChanged()
        scrollToCurrent(false)
    }

    /** Sfondo sfumato che prende il colore dalla copertina. */
    private fun tint(b: Bitmap?) {
        val target = if (b == null) {
            styleStart
        } else {
            val px = Bitmap.createScaledBitmap(b, 1, 1, true).getPixel(0, 0)
            val hsv = FloatArray(3)
            Color.colorToHSV(px, hsv)
            hsv[1] = min(hsv[1], 0.5f)
            hsv[2] = 0.24f
            mix(Color.HSVToColor(hsv), styleStart, 0.5f)
        }
        ValueAnimator.ofObject(ArgbEvaluator(), bgColor, target).apply {
            duration = 600
            addUpdateListener {
                bgColor = it.animatedValue as Int
                root.background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR, intArrayOf(bgColor, baseBg)
                )
            }
            start()
        }
    }

    // ---------------------------------------------------------------- pannello di destra

    /**
     * Nasconde o mostra la lista di destra con uno swipe orizzontale: quando è
     * nascosta, disco e parte centrale si allargano e il titolo cresce.
     */
    private fun setListHidden(hide: Boolean) {
        if (hide == listHidden) return
        listHidden = hide
        rightCol?.visibility = if (hide) View.GONE else View.VISIBLE
        showList?.visibility = if (hide) View.VISIBLE else View.GONE
        if (centerCol != null && discCol != null) {
            val d = discCol!!.layoutParams as LinearLayout.LayoutParams
            val c = centerCol!!.layoutParams as LinearLayout.LayoutParams
            d.weight = if (hide) 4f else 3f
            c.weight = if (hide) 8f else 5f
            discCol!!.layoutParams = d
            centerCol!!.layoutParams = c
        }
        render()
    }

    /**
     * Swipe orizzontale: verso destra sulla lista per nasconderla, verso sinistra
     * dal bordo destro (o tocco sulla linguetta) per riportarla.
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (scratching) return super.dispatchTouchEvent(ev) // comanda il disco
        val panel = searchPanel
        if (panel != null && panel.visibility == View.VISIBLE &&
            inside(panel, ev.x, ev.y)
        ) return super.dispatchTouchEvent(ev)
        if (rightCol != null && centerCol != null) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    downInList = !listHidden && ev.x >= (rightCol?.left ?: 0)
                    // il tocco sulla barra di avanzamento non deve chiudere la lista
                    downInSeek = inside(seek, ev.x, ev.y)
                }
                MotionEvent.ACTION_UP -> {
                    val dx = ev.x - downX
                    val dy = ev.y - downY
                    val swipe = !downInSeek && abs(dx) > 60f * dp && abs(dx) > abs(dy) * 1.8f
                    if (swipe) {
                        if (!listHidden && downInList) {
                            setListHidden(true)
                        } else if (listHidden && dx < 0f &&
                            downX > resources.displayMetrics.widthPixels - 90f * dp
                        ) {
                            setListHidden(false)
                        }
                    } else if (!listHidden && !downInList && !downInSeek &&
                        abs(dx) < 14f * dp && abs(dy) < 14f * dp
                    ) {
                        // tocco fuori dal pannello della lista: la tendina si chiude
                        setListHidden(true)
                        // se il tocco cade sul disco chiude solo la tendina:
                        // la musica non si mette in pausa
                        if (inside(disc, ev.x, ev.y)) {
                            // tocco consumato dalla tendina: nessun tap/scratch
                            scratchDown = false
                            scratchCancelled = false
                            return true
                        }
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Vero se il punto del tocco cade dentro la vista (con un piccolo margine). */
    private fun inside(v: View, x: Float, y: Float): Boolean {
        val p = IntArray(2)
        v.getLocationInWindow(p)
        val m = 6f * dp
        return x >= p[0] - m && x <= p[0] + v.width + m &&
            y >= p[1] - m && y <= p[1] + v.height + m
    }

    // ---------------------------------------------------------------- scratch DJ

    /**
     * Scratch opzionale, solo vista disco in vinile: tap breve = play/pausa come
     * sempre; trascinamento in cerchio oltre soglia = scratch (un giro circa
     * 3 s di brano). Cassetta e altri stili non entrano mai qui: il tocco resta
     * il normale click. L'interruttore può restare acceso cambiando stile e
     * si riattiva tornando al disco.
     */
    private fun setupDiscScratch() {
        disc.setOnTouchListener { v, ev ->
            if (!scratchEnabled || disc.currentStyle() != DiscView.STYLE_VINYL ||
                svc?.current == null
            ) {
                if (scratching) endScratchGesture()
                return@setOnTouchListener false // click normale (play/pausa)
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    scratchDown = true
                    scratching = false
                    scratchCancelled = false
                    scratchPointerId = ev.getPointerId(0)
                    // coordinate schermo: quelle locali ruotano col disco
                    scratchDownX = ev.rawX
                    scratchDownY = ev.rawY
                    scratchLastAngle = discAngle(v, ev.x, ev.y)
                    scratchTotalDeg = 0f
                    scratchStartPos = svc?.positionMs ?: 0
                    scratchStartPath = svc?.current?.path
                    scratchTargetPos = scratchStartPos
                    scratchSpeed = 0f
                    scratchLastMoveAt = System.currentTimeMillis()
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // secondo dito: gesto annullato, niente tap al rilascio
                    cancelScratchGesture()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!scratchDown || scratchCancelled) return@setOnTouchListener true
                    val idx = ev.findPointerIndex(scratchPointerId)
                    if (idx < 0) return@setOnTouchListener true
                    val x = ev.getX(idx)
                    val y = ev.getY(idx)
                    val now = System.currentTimeMillis()
                    val angle = discAngle(v, x, y)
                    var deltaDeg = 0f
                    if (angle != null) {
                        val last = scratchLastAngle
                        if (last != null) {
                            deltaDeg = angle - last
                            while (deltaDeg > 180f) deltaDeg -= 360f
                            while (deltaDeg < -180f) deltaDeg += 360f
                            scratchTotalDeg += deltaDeg
                        }
                        scratchLastAngle = angle
                    }
                    val moved = hypot(ev.rawX - scratchDownX, ev.rawY - scratchDownY)
                    if (!scratching &&
                        (moved > 20f * dp || abs(scratchTotalDeg) > 15f)
                    ) {
                        scratching = true
                        disc.beginScratch()
                        svc?.beginScratch()
                        ui.removeCallbacks(scratchTick)
                        ui.postDelayed(scratchTick, 50L)
                    }
                    if (scratching) {
                        val dtMs = (now - scratchLastMoveAt).coerceIn(8L, 120L)
                        if (deltaDeg != 0f) {
                            // giri al secondo * 3 s/giro = velocità di riproduzione
                            val instant = (deltaDeg / 360f) * 3000f / dtMs
                            scratchSpeed = (scratchSpeed * 0.65f + instant * 0.35f)
                                .coerceIn(-4.5f, 4.5f)
                        }
                        scratchLastMoveAt = now
                        disc.scratchTo(scratchTotalDeg)
                        val dur = svc?.durationMs ?: 0
                        var target = scratchStartPos +
                            (scratchTotalDeg / 360f * 3000f).toInt()
                        target = if (dur > 500) target.coerceIn(0, dur - 250)
                        else target.coerceAtLeast(0)
                        scratchTargetPos = target
                        seek.progress = target
                        tvPos.text = fmt(target)
                        if (now - scratchLastSentAt >= 50L) {
                            svc?.scratchTo(target, scratchSpeed)
                            scratchLastSentAt = now
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                    if (ev.getPointerId(ev.actionIndex) != scratchPointerId) {
                        return@setOnTouchListener true
                    }
                    val wasScratching = scratching
                    val wasCancelled = scratchCancelled
                    endScratchGesture()
                    // tap senza trascinamento: play/pausa come prima
                    if (!wasScratching && !wasCancelled) svc?.togglePlay()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    endScratchGesture()
                    true
                }
                else -> true
            }
        }
    }

    /**
     * Angolo del dito attorno al centro del disco, in coordinate schermo:
     * le coordinate locali ruotano insieme alla vista, quindi si somma la
     * rotazione attuale del disco, altrimenti lo scratch andrebbe a metà
     * velocità e un dito fermo sembrerebbe girare. Null vicino al centro.
     */
    private fun discAngle(v: View, x: Float, y: Float): Float? {
        val dx = x - v.width / 2f
        val dy = y - v.height / 2f
        if (hypot(dx, dy) < 24f * dp) return null
        return Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat() + v.rotation
    }

    /** Chiude lo scratch ripristinando volume/velocità e rotazione normale. */
    private fun endScratchGesture() {
        ui.removeCallbacks(scratchTick)
        if (scratching) {
            svc?.endScratch()
            if (::disc.isInitialized) disc.endScratch()
        }
        scratching = false
        scratchDown = false
        scratchCancelled = false
        scratchPointerId = -1
        if (::disc.isInitialized) {
            disc.parent?.requestDisallowInterceptTouchEvent(false)
        }
    }

    /** Annulla il gesto in corso (cambio brano, secondo dito): niente tap dopo. */
    private fun cancelScratchGesture() {
        val wasDown = scratchDown
        val pointer = scratchPointerId
        endScratchGesture()
        if (wasDown) {
            scratchDown = true
            scratchCancelled = true
            scratchPointerId = pointer
        }
    }

    // ---------------------------------------------------------------- impostazioni

    /** Ingranaggio: tema con palette colori e scelta dell'uscita audio. */
    private fun showSettings() {
        val v = layoutInflater.inflate(R.layout.dialog_settings, null)
        val accentPalette = v.findViewById<LinearLayout>(R.id.accentPalette)
        val bgPalette = v.findViewById<LinearLayout>(R.id.bgPalette)
        val animBox = v.findViewById<LinearLayout>(R.id.animBox)
        val langBox = v.findViewById<LinearLayout>(R.id.langBox)
        val outBox = v.findViewById<LinearLayout>(R.id.outputBox)
        val diag = v.findViewById<TextView>(R.id.audioDiag)

        // modifiche in sospeso: entrano in vigore solo toccando L.t("Salva")
        var newAccent = accent
        var newBgStyle = bgStyle
        var newAnim = sideAnim
        var newScratch = scratchEnabled
        var newOutput = svc?.outputId ?: 0
        var newLang = L.language(this)

        val dlg = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setView(v)
            .setNegativeButton(L.t("Annulla"), null)
            .setPositiveButton(L.t("Salva"), null)
            .create()

        fun paintPalettes() {
            accentPalette.removeAllViews()
            for (c in Themes.ACCENTS) {
                accentPalette.addView(swatch(c, c == newAccent) {
                    newAccent = c
                    paintPalettes()
                })
            }
            bgPalette.removeAllViews()
            for ((i, st) in Themes.BACKGROUNDS.withIndex()) {
                bgPalette.addView(bgSwatch(st, i == newBgStyle) {
                    newBgStyle = i
                    paintPalettes()
                })
            }
        }

        fun paintOutputs() {
            outBox.removeAllViews()
            for ((id, name) in svc?.outputOptions() ?: listOf(0 to L.t("Automatico (consigliato)"))) {
                val tv = TextView(this)
                tv.text = (if (id == newOutput) "●  " else "○  ") + name
                tv.setTextColor(if (id == newOutput) newAccent else gray)
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                tv.typeface = listFont
                tv.setPadding(0, (10 * dp).toInt(), 0, (10 * dp).toInt())
                tv.setOnClickListener {
                    newOutput = id
                    paintOutputs()
                }
                outBox.addView(tv)
            }
        }

        // animazione laterale: disco, cassetta, equalizzatore, onda o fumo colorato
        fun paintAnims() {
            animBox.removeAllViews()
            for ((id, name) in DiscView.STYLE_NAMES.withIndex()) {
                val tv = TextView(this)
                tv.text = (if (id == newAnim) "●  " else "○  ") + name
                tv.setTextColor(if (id == newAnim) newAccent else gray)
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                tv.typeface = listFont
                tv.setPadding(0, (10 * dp).toInt(), 0, (10 * dp).toInt())
                tv.setOnClickListener {
                    newAnim = id
                    paintAnims()
                }
                animBox.addView(tv)
            }
        }

        // lingua dell'interfaccia: Italiano o English, applicata con Salva
        fun paintLangs() {
            langBox.removeAllViews()
            for ((tag, name) in listOf(L.IT to "Italiano", L.EN to "English")) {
                val tv = TextView(this)
                tv.text = (if (tag == newLang) "●  " else "○  ") + name
                tv.setTextColor(if (tag == newLang) newAccent else gray)
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                tv.typeface = listFont
                tv.setPadding(0, (10 * dp).toInt(), 0, (10 * dp).toInt())
                tv.setOnClickListener {
                    newLang = tag
                    paintLangs()
                }
                langBox.addView(tv)
            }
        }

        fun paintDiag() {
            val s = svc
            val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val mode = when (am.mode) {
                AudioManager.MODE_IN_CALL -> L.t("chiamata")
                AudioManager.MODE_IN_COMMUNICATION -> L.t("comunicazione")
                AudioManager.MODE_RINGTONE -> L.t("suoneria")
                else -> L.t("normale")
            }
            val err = s?.lastError?.takeIf { it.isNotBlank() }
            diag.text = L.t("Volume ") + vol + "/" + max + L.t(" · modo ") + mode + L.t(" · motore ExoPlayer\n") +
                (if (err != null) L.t("Ultimo errore: ") + err else L.t("Nessun errore del motore"))
        }

        paintPalettes()
        paintAnims()
        paintLangs()
        paintOutputs()
        paintDiag()

        // Scratch DJ: interruttore in sospeso come animazione/lingua, entra
        // in vigore con Salva. Solo locale, non sincronizzato col launcher.
        val scratchSwitch = v.findViewById<Switch>(R.id.switchScratch)
        scratchSwitch.typeface = listFont
        if (Build.VERSION.SDK_INT >= 23) {
            scratchSwitch.thumbTintList = ColorStateList.valueOf(accent)
            scratchSwitch.trackTintList = ColorStateList.valueOf(
                (accent and 0x00FFFFFF) or 0x66000000
            )
        }
        scratchSwitch.isChecked = newScratch
        scratchSwitch.setOnCheckedChangeListener { _, want -> newScratch = want }

        // Telefono Bluetooth: interruttore persistente, applicato subito
        // (non aspetta «Salva», come la schermata chiamata). Stato reale e
        // diagnostica si ridipingono a ogni cambiamento, anche a verifica
        // finita o al collegamento del telefono.
        val hfpSwitch = v.findViewById<Switch>(R.id.switchHfpOff)
        val hfpStatus = v.findViewById<TextView>(R.id.hfpStatus)
        val hfpDiag = v.findViewById<TextView>(R.id.hfpDiag)
        hfpSwitch.typeface = listFont
        if (Build.VERSION.SDK_INT >= 23) {
            hfpSwitch.thumbTintList = ColorStateList.valueOf(accent)
            hfpSwitch.trackTintList = ColorStateList.valueOf(
                (accent and 0x00FFFFFF) or 0x66000000
            )
        }
        var paintingHfp = false
        fun paintHfp() {
            paintingHfp = true
            hfpSwitch.isChecked = telefonoBt.enabled
            hfpSwitch.isEnabled = !telefonoBt.busy
            paintingHfp = false
            hfpStatus.text = telefonoBt.statusText()
            val diagText = telefonoBt.diagnosticText()
            hfpDiag.text = diagText.orEmpty()
            hfpDiag.visibility = if (diagText.isNullOrBlank()) View.GONE else View.VISIBLE
        }
        hfpSwitch.setOnCheckedChangeListener { _, want ->
            if (!paintingHfp) telefonoBt.setEnabled(want)
            paintHfp()
        }
        // Audio telefono nelle casse: interruttore persistente, applicato
        // subito come quello HFP, con stato e diagnostica propri.
        val audioTelSwitch = v.findViewById<Switch>(R.id.switchAudioTelefono)
        val audioTelStatus = v.findViewById<TextView>(R.id.audioTelefonoStatus)
        val audioTelDiag = v.findViewById<TextView>(R.id.audioTelefonoDiag)
        // Overlay messaggio vocale: stato del permesso «Visualizza sopra
        // altre app» e pulsante per concederlo. Si ridipinge con
        // paintAudioTel (anche al ritorno dalle impostazioni di sistema,
        // via onStart -> AudioTelefono.refresh -> settingsRepaint).
        val overlayTelStatus = v.findViewById<TextView>(R.id.overlayTelefonoStatus)
        val btnOverlayTel = v.findViewById<TextView>(R.id.btnOverlayTelefono)
        btnOverlayTel.typeface = listFont
        fun paintOverlayTel() {
            val perm = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)
            overlayTelStatus.text = if (perm) {
                L.t("Overlay messaggio vocale: attivo. Durante il vocale ") +
                    L.t("CarPlayer copre l'app Bluetooth dell'autoradio con una ") +
                    L.t("schermata grande (titolo della traccia se disponibile, ") +
                    L.t("altrimenti «Messaggio vocale in riproduzione», ") +
                    L.t("animazione e tasto Torna).")
            } else {
                L.t("Overlay messaggio vocale: non attivo, manca il permesso ") +
                    L.t("«Visualizza sopra altre app». Senza permesso, durante ") +
                    L.t("il vocale si vede l'app Bluetooth dell'autoradio e il ") +
                    L.t("ritorno è solo automatico a fine audio.")
            }
            btnOverlayTel.text = if (perm) {
                L.t("●  Overlay messaggio vocale attivo")
            } else {
                L.t("○  Consenti overlay")
            }
            btnOverlayTel.setTextColor(if (perm) gray else accent)
        }
        btnOverlayTel.setOnClickListener {
            val perm = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)
            if (!perm) {
                toast(L.t("Concedi «Visualizza sopra altre app» a CarPlayer, poi torna indietro"))
            }
            // Non chiudo le impostazioni: al ritorno la riga si aggiorna da sola.
            openOverlaySettings()
        }
        audioTelSwitch.typeface = listFont
        if (Build.VERSION.SDK_INT >= 23) {
            audioTelSwitch.thumbTintList = ColorStateList.valueOf(accent)
            audioTelSwitch.trackTintList = ColorStateList.valueOf(
                (accent and 0x00FFFFFF) or 0x66000000
            )
        }
        var paintingAudioTel = false
        fun paintAudioTel() {
            paintingAudioTel = true
            audioTelSwitch.isChecked = AudioTelefono.enabled
            paintingAudioTel = false
            audioTelStatus.text = AudioTelefono.statusText()
            val diagText = AudioTelefono.diagnosticText()
            audioTelDiag.text = diagText.orEmpty()
            audioTelDiag.visibility = if (diagText.isNullOrBlank()) View.GONE else View.VISIBLE
            paintOverlayTel()
        }
        audioTelSwitch.setOnCheckedChangeListener { _, want ->
            if (!paintingAudioTel) AudioTelefono.setEnabled(want)
            paintAudioTel()
        }
        val syncStatus = v.findViewById<TextView>(R.id.syncStatus)
        fun paintSync() {
            syncStatus.text = SincronizzazioneCP.statusText(this)
        }
        settingsRepaint = { paintHfp(); paintAudioTel(); paintSync() }
        dlg.setOnDismissListener { settingsRepaint = null }
        telefonoBt.refresh()
        AudioTelefono.refresh()
        SincronizzazioneCP.reconcileAsync(this, force = true)
        paintHfp()
        paintAudioTel()
        paintSync()
        // controllo del brano in corso: dice se il file si apre e se esiste il decoder
        Thread {
            val t = svc?.current ?: return@Thread
            val line = "\n" + probeTrack(t)
            runOnUiThread { diag.append(line) }
        }.start()
        // schermata di chiamata a tutto schermo
        val callScreen = v.findViewById<TextView>(R.id.btnCallScreen)
        fun paintCallScreen() {
            val on = Prefs.bool(this, "callScreen", true)
            val perm = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)
            callScreen.text = (if (on) "●  " else "○  ") +
                L.t("Schermata chiamata a tutto schermo") +
                if (on && !perm) L.t("  (manca il permesso)") else ""
            callScreen.setTextColor(if (on) accent else gray)
        }
        paintCallScreen()
        callScreen.setOnClickListener {
            val on = Prefs.bool(this, "callScreen", true)
            Prefs.putBool(this, "callScreen", !on)
            if (!on) {
                Prefs.putBool(this, "overlayAsked", true)
                if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
                    dlg.dismiss()
                    openOverlaySettings()
                    toast(L.t("Concedi «Visualizza sopra altre app», poi torna in CarPlayer"))
                    return@setOnClickListener
                }
            }
            paintCallScreen()
        }

        // nome e numero dalla notifica della chiamata
        val callName = v.findViewById<TextView>(R.id.btnCallName)
        fun paintCallName() {
            val on = notifAccess()
            callName.text = (if (on) "●  " else "○  ") + L.t("Nome e numero della chiamata") +
                if (on) "" else L.t("  (accesso notifiche)")
            callName.setTextColor(if (on) accent else gray)
        }
        paintCallName()
        callName.setOnClickListener {
            try {
                dlg.dismiss()
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                toast(L.t("Attiva CarPlayer in «Accesso alle notifiche»"))
            } catch (e: Exception) {
                toast(L.t("Impostazioni > Notifiche > Accesso alle notifiche"))
            }
        }

        // numero personale da nascondere
        val callOwn = v.findViewById<TextView>(R.id.btnCallOwn)
        fun paintCallOwn() {
            val on = Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(Manifest.permission.READ_PHONE_STATE) ==
                PackageManager.PERMISSION_GRANTED
            callOwn.text = (if (on) "●  " else "○  ") + L.t("Nascondi il mio numero")
            callOwn.setTextColor(if (on) accent else gray)
        }
        paintCallOwn()
        callOwn.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(Manifest.permission.READ_PHONE_STATE) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(Manifest.permission.READ_PHONE_STATE), reqPhone)
            } else {
                readSelfNumber()
                paintCallOwn()
            }
        }

        v.findViewById<TextView>(R.id.btnExport).setOnClickListener {
            dlg.dismiss()
            exportFavorites()
        }
        v.findViewById<TextView>(R.id.btnImport).setOnClickListener {
            dlg.dismiss()
            importFavorites()
        }

        // aggiornamento dall'interno dell'app: controllo, download e installazione
        val updateInfo = v.findViewById<TextView>(R.id.updateInfo)
        val btnUpdate = v.findViewById<TextView>(R.id.btnUpdate)
        var updateNote = ""
        var updateUrl: String? = null
        var updateVer = ""
        var downloading = false

        fun paintUpdate() {
            updateInfo.text = L.t("Versione installata: ") + Updater.installedVersion(this) +
                if (updateNote.isBlank()) "" else "\n" + updateNote
            btnUpdate.text = when {
                downloading -> L.t("Download in corso…")
                updateUrl != null -> L.t("⬇ Scarica e installa la versione ") + updateVer
                else -> L.t("⟳ Controlla aggiornamenti")
            }
            btnUpdate.setTextColor(if (updateUrl != null) accent else gray)
        }
        paintUpdate()

        btnUpdate.setOnClickListener {
            if (downloading) return@setOnClickListener
            val url = updateUrl
            if (url != null) {
                downloading = true
                updateNote = L.t("Download avviato: a fine scaricamento si apre l'installazione.")
                paintUpdate()
                Thread {
                    val id = try { Updater.download(this, url) } catch (e: Exception) { -1L }
                    runOnUiThread {
                        if (id > 0) {
                            updateDownloadId = id
                        } else {
                            downloading = false
                            updateNote = L.t("Download non riuscito: controlla la connessione.")
                            paintUpdate()
                        }
                    }
                }.start()
                return@setOnClickListener
            }
            updateNote = L.t("Controllo in corso…")
            paintUpdate()
            Thread {
                val r = Updater.latest()
                runOnUiThread {
                    when {
                        r == null ->
                            updateNote = L.t("Controllo non riuscito: controlla la connessione.")
                        !Updater.newer(r.version, Updater.installedVersion(this)) ->
                            updateNote = L.t("Hai già l'ultima versione.")
                        r.apkUrl == null ->
                            updateNote = L.t("La versione ") + r.version +
                                L.t(" esiste ma l'APK non è ancora allegato. Riprova più tardi.")
                        else -> {
                            updateUrl = r.apkUrl
                            updateVer = r.version
                            updateNote = L.t("Nuova versione ") + r.version + L.t(" disponibile.")
                        }
                    }
                    paintUpdate()
                }
            }.start()
        }
        v.findViewById<TextView>(R.id.btnDonate).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://paypal.me/PeppeCP")))
            } catch (e: Exception) {
                toast(L.t("Nessun browser disponibile"))
            }
        }
        v.findViewById<TextView>(R.id.btnTest).setOnClickListener {
            playTestTone()
            diag.postDelayed({ paintDiag() }, 300)
        }
        dlg.setOnShowListener {
            val w = (resources.displayMetrics.widthPixels * 0.55f).toInt()
            dlg.window?.setLayout(w, ViewGroup.LayoutParams.WRAP_CONTENT)
            // L.t("Salva"): memorizza tema e uscita scelti
            dlg.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                Prefs.putInt(this, "accent", newAccent)
                Prefs.putInt(this, "bgStyle", newBgStyle)
                if (newAnim != sideAnim) {
                    endScratchGesture()
                    sideAnim = newAnim
                    Prefs.putInt(this, "sideAnim", newAnim)
                    disc.setStyle(newAnim)
                }
                if (newScratch != scratchEnabled) {
                    endScratchGesture()
                    scratchEnabled = newScratch
                    Prefs.putBool(this, "scratchDj", newScratch)
                }
                svc?.setOutput(newOutput)
                val langChanged = newLang != L.language(this)
                if (langChanged) L.setLanguage(this, newLang)
                dlg.dismiss()
                if (langChanged || newAccent != accent || newBgStyle != bgStyle) recreate()
            }
        }
        dlg.show()
    }

    /**
     * Controllo del brano corrente: apre il file (via URI), legge la traccia audio
     * e cerca un decoder. Serve a capire subito se mancano i codec o l'accesso.
     */
    private fun probeTrack(t: Track): String = try {
        val uri = Uri.parse(t.playUri)
        val afd = if (uri.scheme == "content") contentResolver.openAssetFileDescriptor(uri, "r") else null
        val ex = MediaExtractor()
        if (afd != null) ex.setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
        else ex.setDataSource(t.playUri)
        var fmt: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            val m = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (m.startsWith("audio/")) { fmt = f; break }
        }
        try { ex.release() } catch (e: Exception) { }
        try { afd?.close() } catch (e: Exception) { }
        if (fmt == null) {
            L.t("Brano: nessuna traccia audio nel file")
        } else {
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: "?"
            val dec = try { MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(fmt) }
            catch (e: Exception) { null }
            L.t("Brano: ") + mime + L.t(" · decoder ") + (dec ?: L.t("ASSENTE")) + L.t(" · file leggibile")
        }
    } catch (e: Exception) {
        L.t("Brano: apertura fallita (") + e.javaClass.simpleName + ": " +
            (e.message ?: "").take(60) + ")"
    }

    /** Tono di 1,5 s su AudioTrack: dice subito se l'uscita audio funziona. */
    private fun playTestTone() {
        if (Build.VERSION.SDK_INT < 23) return
        Thread {
            var at: AudioTrack? = null
            try {
                val rate = 44100
                val frames = rate * 3 / 2
                val buf = ShortArray(frames * 2)
                for (i in 0 until frames) {
                    val v = (sin(2.0 * PI * 440.0 * i / rate) * 11000).toInt().toShort()
                    buf[i * 2] = v
                    buf[i * 2 + 1] = v
                }
                val min = AudioTrack.getMinBufferSize(
                    rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
                )
                at = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(maxOf(min, 16384))
                    .build()
                at.play()
                at.write(buf, 0, buf.size)
                Thread.sleep(150)
                at.stop()
            } catch (e: Exception) {
            } finally {
                try { at?.release() } catch (e: Exception) { }
            }
        }.start()
    }

    private fun swatch(color: Int, selected: Boolean, tap: () -> Unit): View {
        val s = (52 * dp).toInt()
        val v = View(this)
        val lp = LinearLayout.LayoutParams(s, s)
        lp.marginEnd = (12 * dp).toInt()
        v.layoutParams = lp
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
            // bordo sempre visibile; anello spesso e bianco sul selezionato, come nel launcher
            if (selected) setStroke((4 * dp).toInt().coerceAtLeast(4), white)
            else setStroke((1.5f * dp).toInt().coerceAtLeast(2), 0x59FFFFFF)
        }
        v.setOnClickListener { tap() }
        return v
    }

    // ---------------------------------------------------------------- sfondi e playlist

    /** Campione di sfondo sfumato nella palette delle impostazioni. */
    private fun bgSwatch(st: BgStyle, selected: Boolean, tap: () -> Unit): View {
        val v = View(this)
        val lp = LinearLayout.LayoutParams((60 * dp).toInt(), (50 * dp).toInt())
        lp.marginEnd = (10 * dp).toInt()
        v.layoutParams = lp
        v.background = GradientDrawable(
            GradientDrawable.Orientation.TL_BR, intArrayOf(st.start, st.end)
        ).apply {
            cornerRadius = 12 * dp
            if (selected) setStroke((4 * dp).toInt().coerceAtLeast(4), white)
            else setStroke((1.5f * dp).toInt().coerceAtLeast(2), 0x59FFFFFF)
        }
        v.setOnClickListener { tap() }
        return v
    }

    /** Salva i preferiti in un file .m3u scelto dall'utente, recuperabile dopo la disinstallazione. */
    private fun exportFavorites() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/x-mpegurl"
            putExtra(Intent.EXTRA_TITLE, "CarPlayer-preferiti.m3u")
        }
        try {
            startActivityForResult(i, reqExport)
        } catch (e: Exception) {
            toast(L.t("Nessuna app per salvare il file"))
        }
    }

    /** Ripristina i preferiti da un file .m3u, tenendo solo i brani presenti nella libreria. */
    private fun importFavorites() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            startActivityForResult(i, reqImport)
        } catch (e: Exception) {
            toast(L.t("Nessuna app per aprire il file"))
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == reqRoot) {
            // nuova cartella principale: salvo il percorso e rifaccio la scansione
            val path = Library.treePath(uri)
            if (path == null) {
                toast(L.t("Cartella non supportata: scegli la memoria principale o la chiavetta USB"))
                return
            }
            Prefs.putStr(this, "rootPath", path)
            folder = null
            rescan(true)
            return
        }
        when (requestCode) {
            reqExport -> Thread {
                val sb = StringBuilder("#EXTM3U\n# CarPlayer - playlist dei preferiti\n")
                for (p in Favorites.all(this@MainActivity)) sb.append(p).append('\n')
                val ok = try {
                    contentResolver.openOutputStream(uri, "wt")?.use {
                        it.write(sb.toString().toByteArray())
                    }
                    true
                } catch (e: Exception) {
                    false
                }
                runOnUiThread {
                    toast(if (ok) L.t("Playlist dei cuori salvata") else L.t("Salvataggio non riuscito"))
                }
            }.start()

            reqImport -> Thread {
                val lines = try {
                    contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readLines() }
                        ?: emptyList()
                } catch (e: Exception) {
                    emptyList()
                }
                val lib = library
                val wanted = lines.map { it.trim() }
                    .filter { it.isNotEmpty() && !it.startsWith("#") }
                    .filter { p -> lib.any { it.path == p } }
                Favorites.addAll(this@MainActivity, wanted)
                runOnUiThread {
                    loadFavs()
                    refreshList()
                    toast(L.t("Ripristinati ") + wanted.size + L.t(" preferiti"))
                }
            }.start()
        }
    }

    private fun toast(s: String) =
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show()

    /** Mescola due colori: tiene il gradiente scelto anche con la tinta della copertina. */
    private fun mix(a: Int, b: Int, f: Float): Int {
        fun ch(x: Int, y: Int) = (x + (y - x) * f).toInt().coerceIn(0, 255)
        return Color.rgb(
            ch(Color.red(a), Color.red(b)),
            ch(Color.green(a), Color.green(b)),
            ch(Color.blue(a), Color.blue(b))
        )
    }

    // ---------------------------------------------------------------- striscia miniature

    private fun updateStrip(s: PlaybackService) {
        val q = s.queue
        val cur = s.index
        if (q.isEmpty() || cur !in q.indices) {
            stripBox.removeAllViews()
            stripQueue = null
            stripCur = -1
            return
        }
        val rebuild = q !== stripQueue || cur < stripFrom || cur >= stripTo
        if (rebuild) buildStrip(q, cur)
        markStrip(cur)
        // se stai scorrendo col dito, non ti riporto indietro di colpo
        val recentTouch = System.currentTimeMillis() - stripTouchAt < 4000
        if (rebuild) centerStrip(cur, smooth = false, afterLayout = true)
        else if (cur != stripCur && !recentTouch) centerStrip(cur, smooth = true, afterLayout = false)
        stripCur = cur
    }

    private fun buildStrip(q: List<Track>, cur: Int) {
        stripQueue = q
        stripFrom = maxOf(0, cur - 40)
        stripTo = minOf(q.size, cur + 41)
        stripBox.removeAllViews()
        wanted = (stripFrom until stripTo).map { q[it].path }.toHashSet()
        for (i in stripFrom until stripTo) {
            val v = layoutInflater.inflate(R.layout.item_thumb, stripBox, false)
            v.findViewById<TextView>(R.id.thTitle).apply {
                text = q[i].title
                typeface = listFont
            }
            v.setOnClickListener {
                stripTouchAt = 0L
                // tocco sulla copertina: il brano parte subito, mai solo selezionato
                svc?.playAt(i)
            }
            stripBox.addView(v)
        }
        // le copertine si caricano una alla volta, partendo da quelle più vicine al brano attuale
        for (i in (stripFrom until stripTo).sortedBy { abs(it - cur) }) {
            val iv = stripBox.getChildAt(i - stripFrom).findViewById<ImageView>(R.id.thImg)
            loadThumb(q[i], iv)
        }
    }

    /** Evidenzia il brano in esecuzione: bordo, titolo colorato e sottolineato. */
    private fun markStrip(cur: Int) {
        for (k in 0 until stripBox.childCount) {
            val v = stripBox.getChildAt(k)
            val isCur = stripFrom + k == cur
            // bordo nel colore vero del tema (prima era verde fisso anche con altri temi)
            v.background = if (isCur) GradientDrawable().apply {
                cornerRadius = 14 * dp
                setColor((accent and 0x00FFFFFF) or 0x40000000)
                setStroke((3 * dp).toInt().coerceAtLeast(3), accent)
            } else null
            v.alpha = if (isCur) 1f else 0.92f
            val tv = v.findViewById<TextView>(R.id.thTitle)
            tv.setTextColor(if (isCur) accent else soft)
            tv.paintFlags = if (isCur) tv.paintFlags or Paint.UNDERLINE_TEXT_FLAG
            else tv.paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv()
        }
    }

    private fun centerStrip(cur: Int, smooth: Boolean, afterLayout: Boolean) {
        val run = Runnable {
            val v = stripBox.getChildAt(cur - stripFrom)
            if (v != null) {
                val x = (v.left - (strip.width - v.width) / 2).coerceAtLeast(0)
                if (smooth) strip.smoothScrollTo(x, 0) else strip.scrollTo(x, 0)
            }
        }
        if (afterLayout) {
            strip.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    strip.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    run.run()
                }
            })
        } else {
            strip.post(run)
        }
    }

    private fun showPlaceholder(iv: ImageView, path: String) {
        val p = (18 * dp).toInt()
        iv.setPadding(p, p, p, p)
        iv.scaleType = ImageView.ScaleType.FIT_CENTER
        iv.background = gradientFor(path)
        iv.setImageResource(R.drawable.ic_note)
    }

    /** Sfumatura casuale (ma sempre uguale per lo stesso brano) quando manca la copertina. */
    private fun gradientFor(path: String): GradientDrawable {
        val h = (abs(path.hashCode()) % 360).toFloat()
        val c1 = Color.HSVToColor(floatArrayOf(h, 0.55f, 0.62f))
        val c2 = Color.HSVToColor(floatArrayOf((h + 42f) % 360f, 0.72f, 0.28f))
        return GradientDrawable(
            GradientDrawable.Orientation.TL_BR, intArrayOf(c1, c2)
        ).apply { cornerRadius = 8 * dp }
    }

    private fun showCover(iv: ImageView, b: Bitmap) {
        iv.setPadding(0, 0, 0, 0)
        iv.scaleType = ImageView.ScaleType.CENTER_CROP
        iv.setImageBitmap(b)
    }

    private fun loadThumb(t: Track, iv: ImageView) {
        val path = t.path
        iv.tag = path
        val b = thumbs[path]
        if (b != null) {
            showCover(iv, b)
            return
        }
        showPlaceholder(iv, path)
        if (path in noThumb || !loading.add(path)) return
        thumbExec.execute {
            val skipped = path !in wanted
            val bmp: Bitmap? = if (skipped) null
            else Covers.load(this, t.playUri, path, 120)?.let { shrink(it) }
            runOnUiThread {
                loading.remove(path)
                if (bmp != null) {
                    thumbs[path] = bmp
                    applyThumbs()
                } else if (!skipped) {
                    noThumb.add(path)
                }
            }
        }
    }

    /** Mette le copertine appena caricate nelle miniature che le aspettavano. */
    private fun applyThumbs() {
        for (k in 0 until stripBox.childCount) {
            val iv = stripBox.getChildAt(k).findViewById<ImageView>(R.id.thImg)
            if (iv.scaleType == ImageView.ScaleType.CENTER_CROP) continue
            val b = (iv.tag as? String)?.let { thumbs[it] } ?: continue
            showCover(iv, b)
        }
    }

    /** Le miniature restano piccole in memoria (max ~128 px). */
    private fun shrink(b: Bitmap): Bitmap {
        val m = min(b.width, b.height)
        if (m <= 128) return b
        val sc = 128f / m
        return Bitmap.createScaledBitmap(
            b,
            (b.width * sc).toInt().coerceAtLeast(1),
            (b.height * sc).toInt().coerceAtLeast(1),
            true
        )
    }

    /** Maiuscoletto: le minuscole diventano maiuscole piccole, le maiuscole restano grandi. */
    private fun smallCaps(s: String): CharSequence {
        val sb = SpannableStringBuilder()
        for (ch in s) {
            val start = sb.length
            sb.append(ch.uppercaseChar())
            if (ch.isLowerCase()) {
                sb.setSpan(RelativeSizeSpan(0.75f), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return sb
    }

    private fun fmt(ms: Int): String {
        val s = ms / 1000
        return "%d:%02d".format(s / 60, s % 60)
    }

    /** Una cartella della finestra di scelta: nome, genitore (se sottocartella) e brani. */
    private data class FolderEntry(
        val path: String,
        val count: Int,
        val name: String,
        val parent: String?
    )

    private inner class FolderAdapter(private val items: List<FolderEntry>) : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_folder, parent, false)
            val e = items[position]
            v.findViewById<ImageView>(R.id.foIcon).imageTintList = ColorStateList.valueOf(accent)
            v.findViewById<TextView>(R.id.foName).apply {
                text = e.name
                typeface = listFont
            }
            v.findViewById<TextView>(R.id.foParent).apply {
                text = e.parent.orEmpty()
                typeface = listFont
                visibility = if (e.parent.isNullOrBlank()) View.GONE else View.VISIBLE
            }
            v.findViewById<TextView>(R.id.foCount).apply {
                text = "(" + e.count + ")"
                typeface = listFont
            }
            return v
        }
    }

    private inner class TrackAdapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int): Any = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: layoutInflater.inflate(R.layout.item_track, parent, false)
            val t = shown[position]
            val cur = svc?.current?.path == t.path
            v.findViewById<TextView>(R.id.itTitle).apply {
                text = smallCaps(t.title)
                setTextColor(if (cur) accent else white)
                // il brano in esecuzione è sottolineato
                paintFlags = if (cur) paintFlags or Paint.UNDERLINE_TEXT_FLAG
                else paintFlags and Paint.UNDERLINE_TEXT_FLAG.inv()
                typeface = listFont
                // scorre solo il brano in esecuzione: la griglia resta ordinata
                ellipsize = if (cur) TextUtils.TruncateAt.MARQUEE else TextUtils.TruncateAt.END
                isSelected = cur
            }
            v.findViewById<TextView>(R.id.itArtist).apply {
                text = t.artist
                typeface = listFont
                ellipsize = if (cur) TextUtils.TruncateAt.MARQUEE else TextUtils.TruncateAt.END
                isSelected = cur
            }
            v.findViewById<ImageView>(R.id.itFav).visibility =
                if (t.path in favSet) View.VISIBLE else View.GONE
            // ogni traccia è una cella della griglia, con il bordo nel colore del tema
            v.background = if (cur) cellCur
            else if (position % 2 == 0) cellEven else cellOdd
            return v
        }
    }
}
