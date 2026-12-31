# CarPlayer

🇬🇧 [English version](README.en.md)

Lettore musicale offline per android con interfaccia semplice e tasti grandi per facilitare l'uso in auto

🌐 **Lingua:** interfaccia in **italiano e inglese**, selezionabile nelle Impostazioni (ingranaggio) > Lingua. Predefinito: italiano.


#### Se vuoi sostenere il mio lavoro, premi il pulsante qui sotto per donare una somma a tua scelta. 
#### Ti ringrazio se lo farai! 😉

<a href="https://paypal.me/PeppeCP"><img src="https://img.shields.io/badge/Donate-PayPal-blue.svg?logo=paypal&style=for-the-badge" alt="Donate via PayPal" width="220"></a>


## Anteprima

![CarPlayer su autoradio Android](preview/anteprima-orizzontale.png)

![Interfaccia di CarPlayer](preview/anteprima-app.png)

Lettore musicale per autoradio Android (e telefoni). L'audio passa da un motore PCM diretto con ripiego su ExoPlayer (AndroidX Media3).

## Cosa fa
- **Sinistra**: animazione scelta dalle impostazioni: **disco in vinile** (predefinito), **cassetta**, **equalizzatore**, **onda** o **fumo colorato** (sbuffi sfumati che salgono e pulsano a ritmo di musica, con i colori del tema). Il vinile gira con la copertina del brano (incorporata nel file, oppure `cover.jpg` / `folder.jpg` nella cartella). Tocca l'animazione per play/pausa.
- **Scratch sul disco (DJ)** (opzionale, **spento di partenza**: ingranaggio → **Scratch sul disco (DJ)** → Salva): funziona solo con la **vista disco in vinile** — trascina il disco in cerchio, un giro vale circa 3 secondi di brano; avanti velocità e tono seguono la mano, indietro è uno scrub con salti ravvicinati (non audio inverso vero). Mentre tieni il disco il volume si abbassa e al rilascio torna normale; il tap breve resta play/pausa e in pausa resti in pausa alla nuova posizione. Cassetta e altre animazioni non cambiano.
- **Centro**: titolo (scorre se lungo), artista, **cuore** per aggiungere/togliere dai preferiti, barra di avanzamento, shuffle, precedente, play/pausa, successivo, ripeti (off / tutti / brano).
- **Cartella e coda**: sotto l'artista una riga piccola e attenuata dice quale cartella (o i Preferiti) è in esecuzione e quanti brani restano in coda (es. «📁 Rock · ancora 12 brani»); toccandola si apre il dettaglio con percorso, posizione e modalità. In casuale non c'è un numero di rimasti (il prossimo è scelto a caso), con ripeti-giro dice quanti mancano a fine giro, e per un brano cercato dice a quale cartella si torna a fine brano.
- **Destra**: elenco brani in una **griglia ordinata**: una cella per traccia, tutte alte uguali, con **linee di confine nette** nel colore del tema e righe alternate leggermente più chiare. Titoli (34sp su 1024x600) e autori grandi, ognuno su **una sola riga** con i puntini se il nome non entra; scorre da solo solo il brano in esecuzione. In alto due voci compatte: **ALBUM** (in stampatello, tocca per cambiare cartella) e il **cuore rosso** dei preferiti. Toccando un brano la riproduzione parte subito, senza premere play. Titolo e autore sono in **Barlow Bold** (largo e leggibile, non condensato). Con uno swipe verso destra la lista si nasconde e disco e testi si allargano; tocca la linguetta `‹` sul bordo destro per riportarla, oppure **tocca fuori dal pannello** per chiuderla: la tendina si chiude e la musica continua, senza andare in pausa.
- **Striscia di miniature** sotto i comandi: scorri col dito tra le copertine dei brani della coda e tocca per cambiare al volo. Il brano in esecuzione è evidenziato (bordo, titolo sottolineato); sottolineato anche nella lista a destra. Mostra fino a 40 brani prima e 40 dopo quello attuale. La didascalia è una **casella su due righe** con carattere più grande; se il brano non ha copertina, al suo posto c'è una **sfumatura di colore casuale** (sempre la stessa per quel brano).
- **Barra superiore**: marchio, **striscia del volume in alto a sinistra** (agisce sul volume multimediale e si riallinea da sola se cambi volume dai tasti del volante), stato ("IN RIPRODUZIONE 4/12") con equalizzatore animato, **lente di ricerca grande** in una pastiglia col bordo del colore del tema, prima di data e ora, e ingranaggio.
- **Bordo del disco sfumato**: il vinile non ha più una linea netta sul contorno, ma una fascia che si dissolve nello sfondo.
- Titolo grande su due righe, in carattere robotico **Orbitron** (licenza OFL, in `app/src/main/assets/fonts/`).
- **Sfondo sfumato**: 7 combinazioni di colori scelte dall'ingranaggio, ritinte dal colore della copertina del brano.
- Continua a suonare in background (navigatore aperto), tasti del volante/Bluetooth, notifica con comandi.
- **Schermata di chiamata a tutto schermo**: sostituisce la barra-pannello delle versioni precedenti. Al posto di quella dell'autoradio CarPlayer ne mostra una sua, con chi chiama (nome o numero; il proprio numero viene nascosto, come nei vocali), il brano in corso con l'animazione «audio in pausa», il vivavoce se la chiamata lo supporta e il tasto grande **CHIUDI E TORNA ALLA MUSICA**; **SCHERMATA TELEFONO** riporta invece all'app del telefono. Il nome/numero si legge dalla notifica di chiamata, quindi serve «Accesso alle notifiche» (ingranaggio → CHIAMATE); il proprio numero si nasconde con il permesso Telefono, dalla stessa sezione. Si chiude da sola a fine chiamata. RISPONDI e CHIUDI mandano lo stesso segnale del tasto dell'auricolare/volante, quindi funzionano solo se l'autoradio o il telefono lo accettano.
- **Telefono Bluetooth sincronizzato con CarLauncherCP**: gli interruttori **Disattiva chiamate (solo musica Bluetooth)** e **Audio telefono nelle casse** (ingranaggio → TELEFONO BLUETOOTH) sono condivisi con CarLauncherCP: cambiandoli in una app cambiano anche nell'altra, se è installata; con una sola app funzionano in locale come prima. Il permesso «Visualizza sopra altre app» per l'overlay del vocale resta da concedere in ciascuna app.
- **Aggiornamento dall'app**: ingranaggio → **AGGIORNAMENTO** → *Controlla aggiornamenti*. CarPlayer legge l'ultima release, scarica l'APK e apre l'installazione di Android, senza passare dal sito GitHub. Al primo aggiornamento Android chiede di consentire l'installazione delle app da CarPlayer.
- **Ricerca**: la **lente grande** in alto, nella pastiglia col bordo colorato e prima di data e ora, cerca un brano in **tutte le cartelle** di musica per titolo, autore o nome della cartella, senza badare ad accenti e maiuscole; toccando un risultato il brano parte subito con la coda della sua cartella.
- **All'avvio la musica parte subito**: riprende l'ultimo brano dal punto in cui l'avevi lasciato (o il primo brano della cartella) senza dover premere play.
- **Scelta cartella (ALBUM)**: finestra **quasi a tutto schermo**, pensata per l'auto, con righe alte e caratteri molto grandi. Ogni voce mostra **solo il nome della cartella** e il numero di brani; per le sottocartelle compare anche il **nome della cartella padre**. **CAMBIA** apre il selettore di sistema per scegliere un'altra **cartella principale** (memoria interna, chiavetta USB) e rifà subito la scansione, così le cartelle nuove compaiono nell'elenco; **TUTTE** torna a mostrare tutte le cartelle di musica.
- Ricorda ultimo brano, posizione, cartella, shuffle/ripeti e preferiti.
- **Ducking**: quando un'altra app chiede il focus audio (vocale di WhatsApp, navigatore, chiamata, assistente vocale) la musica si abbassa da sola al 18% e torna a piena voce quando l'altra fonte ha finito, senza mai mettersi in pausa. Il volume scende e risale con una piccola rampa, così non si sentono scalini.
- **Audio**: due motori in cascata. Prima **PCM diretto** (MediaExtractor + MediaCodec + AudioTrack, lo stesso percorso del «Prova audio» che su queste autoradio si sente), poi **ExoPlayer (AndroidX Media3)** se il PCM non riesce. Tutto avviene su thread dedicati e le scritture audio sono non bloccanti: l'interfaccia non si blocca mai. I brani si aprono tramite l'**URI di MediaStore** (`content://`), non con il percorso file: sulle chiavette USB Android nega il percorso diretto (`EACCES`) e la musica salterebbe subito al brano dopo. Con **Automatico** non si forza nessuna rotta audio (niente `setPreferredDevice`, niente speakerphone, nessun cambio di modalità). Il focus audio non mette in pausa e l'avviso "audio scollegato" non ferma il brano.
- **Comandi sempre visibili**: play, precedente, successivo, shuffle e ripeti stanno fuori dall'area che scorre, quindi non finiscono mai sotto la striscia delle copertine.
- **Ingranaggio** in alto a destra: scegli il **colore principale** (nella palette c'è anche il rosso) e lo **sfondo sfumato**, l'**animazione laterale** (disco in vinile, cassetta, equalizzatore, onda, fumo colorato), lo **scratch sul disco (DJ)** opzionale, l'**uscita audio** (Automatico, cassa interna, USB, Bluetooth…); **Salva** memorizza, **Annulla** scarta. C'è anche la diagnostica (volume, modalità, ultimo errore, **esito del controllo del brano**: apertura file, tipo audio e decoder trovato) e **Prova audio**, che suona un tono di 1,5 s. La sezione **PREFERITI** ha **Salva playlist dei cuori (.m3u)** e **Ripristina**: il file resta anche dopo una disinstallazione. In fondo ci sono la sezione **CHIAMATE** (schermata di chiamata a tutto schermo, nome/numero dalla notifica, nascondi il mio numero) e la sezione **INFO**.

## Come ottenere l'APK
**Android Studio (più semplice):** File > Open > scegli questa cartella, attendi la sincronizzazione, poi
Build > Build Bundle(s) / APK(s) > Build APK(s). L'APK è in `app/build/outputs/apk/`.

**GitHub (senza installare nulla):** carica la cartella in un repository; Actions > "Build APK" > Run workflow.
Scarica l'APK dagli artifact.

Poi copia l'APK sull'autoradio (USB) e installalo (serve consentire le "origini sconosciute").


## Compilare in locale (firma)

La chiave di firma non è nel repository. Per compilare la release sul proprio PC, tieni la tua copia privata del file `.jks` fuori dal progetto e crea nella radice un file `keystore.properties` (mai da pubblicare, già in `.gitignore`) così:

```properties
storeFile=/percorso/privato/carplayer.jks
storePassword=la-tua-password
keyAlias=carplayer
keyPassword=la-tua-password
```

In alternativa usa le variabili ambiente `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS`, `KEY_PASSWORD` (è il modo usato da GitHub Actions con i secret del repository).
