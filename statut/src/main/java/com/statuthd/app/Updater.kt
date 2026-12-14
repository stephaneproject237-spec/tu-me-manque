package com.statuthd.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Une version annoncée dans statut-android.json. */
class Release(val code: Int, val name: String, val apk: String)

/**
 * Mises à jour de Statut HD, comme Free tune : l'appli lit l'annonce (deux adresses, au cas où l'une serait
 * bloquée sur ce réseau), télécharge l'APK publié sur GitHub et l'installe elle-même.
 */
object Updater {
    private const val REPO = "https://github.com/stephaneproject237-spec/tu-me-manque/"
    private val main = Handler(Looper.getMainLooper())

    fun currentCode(ctx: Context): Int = runCatching {
        val i = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) i.longVersionCode.toInt() else @Suppress("DEPRECATION") i.versionCode
    }.getOrDefault(0)

    fun currentName(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" }.getOrDefault("")

    private fun fetchOne(url: String): Release? {
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8000; c.readTimeout = 8000; c.useCaches = false
            if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val code = j.optInt("versionCode", 0)
            val apk = j.optString("apk", "")
            if (code <= 0 || !apk.startsWith(REPO)) return null
            return Release(code, j.optString("versionName", "1.$code"), apk)
        } finally { c.disconnect() }
    }

    /** Cherche la dernière version annoncée (en arrière-plan). [done] reçoit la version, ou null + un message. */
    fun check(done: (Release?, String?) -> Unit) {
        Thread {
            val t = System.currentTimeMillis()
            val urls = listOf(
                "https://tu-me-manque.vercel.app/statut-hd/update.json?t=$t",
                "https://raw.githubusercontent.com/stephaneproject237-spec/tu-me-manque/main/tools/statut-android.json?t=$t",
            )
            val results = urls.map { u -> runCatching { fetchOne(u) } }
            val best = results.mapNotNull { it.getOrNull() }.maxByOrNull { it.code }
            val err = if (results.all { it.isFailure }) "Pas de connexion au serveur de mises à jour." else null
            main.post { done(best, err) }
        }.start()
    }

    /** Télécharge l'APK puis lance l'installation. [progress] 0..1 ; [done] reçoit un message d'erreur ou null. */
    fun download(ctx: Context, r: Release, progress: (Float) -> Unit, done: (String?) -> Unit) {
        Thread {
            val dir = File(ctx.cacheDir, "maj").apply { mkdirs() }
            val f = File(dir, "statut-hd-${r.code}.apk")
            try {
                var url = URL(r.apk)
                var c: HttpURLConnection
                var hops = 0
                while (true) {
                    c = url.openConnection() as HttpURLConnection
                    c.connectTimeout = 15000; c.readTimeout = 30000; c.instanceFollowRedirects = false
                    val code = c.responseCode
                    if (code in 300..399 && hops++ < 5) { url = URL(url, c.getHeaderField("Location")); c.disconnect(); continue }
                    if (code !in 200..299) throw IOException("HTTP $code")
                    break
                }
                val total = c.contentLengthLong
                c.inputStream.use { i ->
                    FileOutputStream(f).use { o ->
                        val buf = ByteArray(1 shl 16); var n: Int; var got = 0L; var last = 0L
                        while (i.read(buf).also { n = it } > 0) {
                            o.write(buf, 0, n); got += n
                            val now = System.currentTimeMillis()
                            if (total > 0 && now - last > 200) { last = now; val p = got.toFloat() / total; main.post { progress(p) } }
                        }
                    }
                }
                c.disconnect()
                ctx.getSharedPreferences("maj", Context.MODE_PRIVATE).edit().putString("file", f.absolutePath).apply()
                val ok = install(ctx, f)
                if (!ok) viewFallback(ctx, f)
                main.post { done(null) }
            } catch (e: Exception) {
                f.delete()
                main.post { done("Téléchargement impossible : ${e.message}") }
            }
        }.start()
    }

    private fun install(ctx: Context, f: File): Boolean = try {
        val pi = ctx.packageManager.packageInstaller
        val p = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        p.setAppPackageName(ctx.packageName)
        if (Build.VERSION.SDK_INT >= 31) p.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        val id = pi.createSession(p)
        pi.openSession(id).use { s ->
            f.inputStream().use { i -> s.openWrite("app.apk", 0, f.length()).use { o -> i.copyTo(o); s.fsync(o) } }
            val intent = Intent(ctx, InstallResultReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
        }
        true
    } catch (e: Exception) { false }

    fun viewFallback(ctx: Context, f: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".fichiers", f)
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

/** Résultat de l'installation envoyé par Android. */
class InstallResultReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_SUCCESS -> {}
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                runCatching { context.startActivity(confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            else -> {
                val f = File(context.getSharedPreferences("maj", Context.MODE_PRIVATE).getString("file", "") ?: "")
                if (f.exists()) Updater.viewFallback(context, f)
            }
        }
    }
}

/** Mise à jour installée : on rouvre l'appli. */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        runCatching { context.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}
