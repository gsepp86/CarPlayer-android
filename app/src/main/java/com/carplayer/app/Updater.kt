package com.carplayer.app

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Aggiornamento dall'interno dell'app: legge l'ultima release dal repository
 * GitHub di CarPlayer, scarica l'APK nuovo e apre il programma di installazione
 * di Android. Non serve andare sul sito GitHub col browser.
 */
object Updater {

    /** Repository pubblico da cui arrivano le versioni. */
    const val REPO = "gsepp86/CarPlayer-android"

    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val APK_NAME = "CarPlayer.apk"

    /** Ultima release pubblicata: numero di versione e link dell'APK (se allegato). */
    data class Release(val version: String, val apkUrl: String?)

    /** Versione installata sull'autoradio, per esempio "3.9". */
    fun installedVersion(c: Context): String = try {
        c.packageManager.getPackageInfo(c.packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    /**
     * Legge l'ultima release pubblicata. Va chiamata da un thread secondario:
     * usa la rete e ritorna null se non c'è connessione.
     */
    fun latest(): Release? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "CarPlayer")
            }
            if (conn.responseCode != 200) return null
            val txt = conn.inputStream.bufferedReader().use { it.readText() }
            val o = JSONObject(txt)
            val tag = o.optString("tag_name").trim()
                .removePrefix("v").removePrefix("V").trim()
            if (tag.isEmpty()) return null
            var apk: String? = null
            val assets = o.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val u = assets.optJSONObject(i)?.optString("browser_download_url").orEmpty()
                    if (u.endsWith(".apk", true)) {
                        apk = u
                        break
                    }
                }
            }
            Release(tag, apk)
        } catch (e: Exception) {
            null
        } finally {
            try {
                conn?.disconnect()
            } catch (e: Exception) {
            }
        }
    }

    /** Vero se la versione remota è più nuova di quella installata. */
    fun newer(remote: String, installed: String): Boolean {
        val a = parts(remote)
        val b = parts(installed)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun parts(v: String): List<Int> =
        v.split(".", "-", " ").mapNotNull { it.takeWhile { ch -> ch.isDigit() }.toIntOrNull() }

    /** Cartella dei download dell'app. */
    private fun dir(c: Context): File =
        c.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: c.filesDir

    /** APK già scaricato (o in corso), se c'è. */
    fun downloadedFile(c: Context): File? = File(dir(c), APK_NAME)

    /**
     * Scarica l'APK della nuova versione nell'archivio privato dell'app e mostra
     * l'avanzamento nella tendina delle notifiche di Android.
     */
    fun download(c: Context, url: String): Long {
        val f = downloadedFile(c)
        if (f != null && f.exists()) f.delete()
        val req = DownloadManager.Request(Uri.parse(url))
            .setTitle("CarPlayer")
            .setDescription(L.t("Download della nuova versione"))
            .setMimeType("application/vnd.android.package-archive")
            .setDestinationInExternalFilesDir(c, Environment.DIRECTORY_DOWNLOADS, APK_NAME)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        val dm = c.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return dm.enqueue(req)
    }

    /**
     * Apre il programma di installazione di Android sull'APK scaricato.
     * Ritorna false se CarPlayer non ha ancora il permesso di installare app:
     * in quel caso apre la pagina di sistema dove attivarlo.
     */
    fun install(c: Context, file: File): Boolean {
        if (Build.VERSION.SDK_INT >= 26 && !c.packageManager.canRequestPackageInstalls()) {
            try {
                c.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + c.packageName)
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: Exception) {
            }
            return false
        }
        return try {
            val uri = FileProvider.getUriForFile(c, c.packageName + ".files", file)
            c.startActivity(
                Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        } catch (e: Exception) {
            false
        }
    }
}
