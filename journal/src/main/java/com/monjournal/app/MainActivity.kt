package com.monjournal.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())

    /** Vrai pendant qu'on ouvre un écran externe (photos, fichiers, Google…) : on ne verrouille pas le journal. */
    private var external = false
    private var recorder: MediaRecorder? = null
    private var recFile: File? = null
    private var recStart = 0L
    private var cameraFile: File? = null
    private var authCallback: ((String?, String?) -> Unit)? = null
    private val backupRunnable = Runnable { autoBackup() }

    private val prefs get() = getSharedPreferences("compte", MODE_PRIVATE)

    // ---------------- sélecteurs ----------------

    private val pickPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { uris ->
        external = false
        Thread { for (u in uris) importUri(u, "photo") }.start()
    }
    private val pickDocs = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        external = false
        Thread { for (u in uris) importUri(u, "doc") }.start()
    }
    private val takePhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        external = false
        val f = cameraFile
        if (ok && f != null && f.exists()) Thread {
            val name = Vault.storeMedia(f.readBytes(), "jpg"); f.delete()
            added(entry("photo").put("media", name).put("mime", "image/jpeg"))
        }.start()
    }
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        external = false
        js("onMicPermission", JSONObject().put("ok", ok))
    }
    private val authLauncher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        external = false
        val cb = authCallback; authCallback = null
        // Message précis : il dit si Google refuse la configuration (code 10) ou si la fenêtre a été fermée.
        try {
            val r = Identity.getAuthorizationClient(this).getAuthorizationResultFromIntent(res.data)
            cb?.invoke(r.accessToken, if (r.accessToken == null) "Google n'a pas donné d'accès (résultat ${res.resultCode})" else null)
        } catch (e: com.google.android.gms.common.api.ApiException) {
            val code = e.statusCode
            val why = when (code) {
                10 -> "configuration Google Cloud incomplète (identifiant Android ou empreinte SHA-1)"
                16 -> "fenêtre fermée avant la fin"
                12501 -> "connexion annulée"
                7 -> "pas de connexion internet"
                else -> com.google.android.gms.common.api.CommonStatusCodes.getStatusCodeString(code)
            }
            cb?.invoke(null, "Erreur Google $code : $why")
        } catch (e: Exception) {
            cb?.invoke(null, "Connexion annulée (résultat ${res.resultCode}) : ${e.message}")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Journal intime : pas de capture d'écran ni d'aperçu dans les applis récentes.
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        Vault.init(this)

        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/media/", WebViewAssetLoader.PathHandler { path -> mediaResponse(path) })
            .build()

        web = WebView(this)
        web.setBackgroundColor(0xFF15111C.toInt())
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        web.addJavascriptInterface(Bridge(), "J")
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? = loader.shouldInterceptRequest(r.url)
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean = r.url.host != "appassets.androidplatform.net"
        }
        setContentView(web)
        web.loadUrl("https://appassets.androidplatform.net/assets/web/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("window.onBack ? window.onBack() : false") { r ->
                    if (r != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed(); isEnabled = true }
                }
            }
        })
    }

    override fun onStop() {
        super.onStop()
        // Le journal se verrouille dès qu'on quitte l'appli (sauf pour choisir une photo, un fichier…).
        if (!external && !isChangingConfigurations) {
            stopRecording(cancel = true)
            Vault.lock()
            js("onLocked", JSONObject())
        }
    }

    private fun js(fn: String, o: JSONObject) = main.post {
        if (::web.isInitialized) web.evaluateJavascript("window.$fn && window.$fn($o)", null)
    }

    // ---------------- fichiers joints ----------------

    private fun mediaResponse(path: String): WebResourceResponse? {
        if (!Vault.unlocked) return null
        val name = File(path).name
        val bytes = Vault.readMedia(name) ?: return null
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.')) ?: "application/octet-stream"
        return WebResourceResponse(mime, null, ByteArrayInputStream(bytes))
    }

    private fun entry(type: String) = JSONObject().put("id", Vault.newId()).put("ts", System.currentTimeMillis()).put("type", type)

    private fun added(e: JSONObject) {
        Vault.add(e)
        js("onAdded", e)
        scheduleBackup()
    }

    private fun importUri(u: Uri, type: String) {
        try {
            var name = "fichier"; var size = 0L
            contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) { name = c.getString(0) ?: name; size = c.getLong(1) }
            }
            if (size > 80L * 1024 * 1024) { js("onError", JSONObject().put("msg", "« $name » dépasse 80 Mo.")); return }
            val mime = contentResolver.getType(u) ?: "application/octet-stream"
            val ext = name.substringAfterLast('.', "").ifEmpty { MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin" }
            val bytes = contentResolver.openInputStream(u)!!.use { it.readBytes() }
            val stored = Vault.storeMedia(bytes, ext)
            val kind = if (type == "photo" && mime.startsWith("video/")) "video" else if (type == "photo") "photo" else "doc"
            added(entry(kind).put("media", stored).put("name", name).put("mime", mime).put("size", bytes.size))
        } catch (e: Exception) {
            js("onError", JSONObject().put("msg", "Import impossible : ${e.message}"))
        }
    }

    private fun openDoc(id: String) {
        val a = Vault.entries()
        for (i in 0 until a.length()) {
            val e = a.getJSONObject(i)
            if (e.optString("id") != id) continue
            val bytes = Vault.readMedia(e.optString("media")) ?: return
            val dir = File(cacheDir, "ouverts").apply { deleteRecursively(); mkdirs() }
            val f = File(dir, e.optString("name", "document").replace('/', '_'))
            f.writeBytes(bytes)
            val uri = FileProvider.getUriForFile(this, "$packageName.fichiers", f)
            main.post {
                external = true
                runCatching {
                    startActivity(Intent.createChooser(
                        Intent(Intent.ACTION_VIEW).setDataAndType(uri, e.optString("mime", "*/*")).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                        "Ouvrir avec"))
                }.onFailure { external = false }
            }
            return
        }
    }

    // ---------------- audio ----------------

    @Suppress("DEPRECATION")
    private fun startRecording(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            main.post { external = true; micPermission.launch(Manifest.permission.RECORD_AUDIO) }
            return false
        }
        return try {
            val f = File(cacheDir, "enregistrement.m4a")
            val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioEncodingBitRate(96_000)
            r.setAudioSamplingRate(44_100)
            r.setOutputFile(f.absolutePath)
            r.prepare(); r.start()
            recorder = r; recFile = f; recStart = System.currentTimeMillis()
            true
        } catch (e: Exception) { recorder = null; false }
    }

    private fun stopRecording(cancel: Boolean): JSONObject? {
        val r = recorder ?: return null
        recorder = null
        val dur = System.currentTimeMillis() - recStart
        runCatching { r.stop() }
        r.release()
        val f = recFile ?: return null
        if (cancel || dur < 700 || !f.exists()) { f.delete(); return null }
        val name = Vault.storeMedia(f.readBytes(), "m4a"); f.delete()
        val e = entry("audio").put("media", name).put("mime", "audio/mp4").put("dur", dur)
        Vault.add(e)
        scheduleBackup()
        return e
    }

    // ---------------- Google Drive ----------------

    private fun authorize(interactive: Boolean, cb: (String?, String?) -> Unit) {
        val req = AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope("https://www.googleapis.com/auth/drive.appdata"), Scope("email")))
            .build()
        main.post {
            Identity.getAuthorizationClient(this).authorize(req)
                .addOnSuccessListener { r ->
                    if (r.hasResolution()) {
                        if (!interactive) { cb(null, "Reconnecte ton compte Gmail"); return@addOnSuccessListener }
                        authCallback = cb; external = true
                        authLauncher.launch(IntentSenderRequest.Builder(r.pendingIntent!!.intentSender).build())
                    } else cb(r.accessToken, null)
                }
                .addOnFailureListener { e ->
                    val code = (e as? com.google.android.gms.common.api.ApiException)?.statusCode
                    cb(null, "Connexion Google impossible" + (if (code != null) " (code $code)" else "") + " : ${e.message}")
                }
        }
    }

    /** Exécute [work] avec un accès Drive, en arrière-plan. */
    private fun withDrive(interactive: Boolean, fail: (String) -> Unit, work: (Drive) -> Unit) {
        authorize(interactive) { token, err ->
            if (token == null) { fail(err ?: "Connexion Google impossible"); return@authorize }
            Thread {
                try { work(Drive(token)) } catch (e: Exception) { fail(e.message ?: "Erreur réseau") }
            }.start()
        }
    }

    private fun scheduleBackup() {
        if (prefs.getString("email", "").isNullOrEmpty()) return
        main.removeCallbacks(backupRunnable)
        main.postDelayed(backupRunnable, 15_000)
    }

    private fun autoBackup() {
        if (!Vault.unlocked) return
        js("onBackupState", JSONObject().put("state", "running"))
        withDrive(false, { m -> js("onBackupState", JSONObject().put("state", "error").put("msg", m)) }) { d ->
            d.backup()
            val t = System.currentTimeMillis()
            prefs.edit().putLong("last", t).apply()
            js("onBackupState", JSONObject().put("state", "ok").put("last", t))
        }
    }

    // ---------------- passerelle avec l'interface ----------------

    inner class Bridge {
        @JavascriptInterface fun state(): String = JSONObject()
            .put("hasPassword", Vault.hasPassword())
            .put("unlocked", Vault.unlocked)
            .put("email", prefs.getString("email", ""))
            .put("last", prefs.getLong("last", 0))
            .put("version", runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "")
            .toString()

        @JavascriptInterface fun create(pw: String): Boolean = runCatching { Vault.create(pw); true }.getOrDefault(false)
        @JavascriptInterface fun unlock(pw: String): Boolean = Vault.unlock(pw)
        @JavascriptInterface fun lock() { Vault.lock() }
        @JavascriptInterface fun changePassword(old: String, new: String): Boolean =
            Vault.changePassword(old, new).also { if (it) scheduleBackup() }

        @JavascriptInterface fun list(): String = if (Vault.unlocked) Vault.entries().toString() else "[]"

        @JavascriptInterface fun addText(t: String): String =
            if (!Vault.unlocked || t.isBlank()) "" else entry("text").put("text", t).also { Vault.add(it); scheduleBackup() }.toString()

        @JavascriptInterface fun addSticker(s: String): String =
            if (!Vault.unlocked) "" else entry("sticker").put("text", s).also { Vault.add(it); scheduleBackup() }.toString()

        @JavascriptInterface fun edit(id: String, t: String): String =
            if (!Vault.unlocked || t.isBlank()) "" else (Vault.update(id, t)?.also { scheduleBackup() }?.toString() ?: "")

        /** Mises à jour : cherche la dernière version publiée. Réponse dans window.onUpdate. */
        @JavascriptInterface fun checkUpdate() {
            main.post {
                Updater.check { r, err ->
                    val cur = Updater.currentCode(this@MainActivity)
                    val o = JSONObject().put("current", Updater.currentName(this@MainActivity))
                    if (r != null && r.code > cur) o.put("available", r.name).put("code", r.code)
                    else if (r != null) o.put("upToDate", true)
                    else o.put("error", err ?: "Aucune version publiée")
                    js("onUpdate", o)
                }
            }
        }

        @JavascriptInterface fun installUpdate() {
            main.post {
                if (!packageManager.canRequestPackageInstalls()) {
                    external = true
                    js("onUpdate", JSONObject().put("needPermission", true))
                    runCatching { startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))) }
                    return@post
                }
                Updater.check { r, err ->
                    if (r == null) { js("onUpdate", JSONObject().put("error", err ?: "Aucune version publiée")); return@check }
                    external = true
                    Updater.download(this@MainActivity, r, progress = { p -> js("onUpdate", JSONObject().put("progress", p)) }) { e ->
                        js("onUpdate", if (e != null) JSONObject().put("error", e) else JSONObject().put("installing", true))
                    }
                }
            }
        }

        @JavascriptInterface fun remove(id: String) { if (Vault.unlocked) { Vault.remove(id); scheduleBackup() } }

        @JavascriptInterface fun pick(kind: String) {
            main.post {
                external = true
                when (kind) {
                    "photo" -> pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                    "doc" -> pickDocs.launch(arrayOf("*/*"))
                    "camera" -> {
                        val dir = File(cacheDir, "camera").apply { mkdirs() }
                        val f = File(dir, "photo.jpg").also { it.delete(); cameraFile = it }
                        takePhoto.launch(FileProvider.getUriForFile(this@MainActivity, "$packageName.fichiers", f))
                    }
                }
            }
        }

        @JavascriptInterface fun recStart(): Boolean = startRecording()
        @JavascriptInterface fun recStop(): String = stopRecording(cancel = false)?.toString() ?: ""
        @JavascriptInterface fun recCancel() { stopRecording(cancel = true) }
        @JavascriptInterface fun openDoc(id: String) { Thread { this@MainActivity.openDoc(id) }.start() }

        /** Connecte le compte Gmail (sauvegarde) et fait une première sauvegarde. */
        @JavascriptInterface fun connectGoogle() {
            withDrive(true, { m -> js("onGoogle", JSONObject().put("error", m)) }) { d ->
                val email = d.email()
                prefs.edit().putString("email", email).apply()
                js("onGoogle", JSONObject().put("email", email))
                if (Vault.unlocked) {
                    d.backup()
                    val t = System.currentTimeMillis()
                    prefs.edit().putLong("last", t).apply()
                    js("onBackupState", JSONObject().put("state", "ok").put("last", t))
                }
            }
        }

        @JavascriptInterface fun disconnectGoogle() { prefs.edit().remove("email").remove("last").apply() }
        @JavascriptInterface fun backupNow() { main.post { autoBackupInteractive() } }

        /** Nouveau téléphone : cherche une sauvegarde sur le compte Gmail choisi. */
        @JavascriptInterface fun findBackup() {
            withDrive(true, { m -> js("onFound", JSONObject().put("error", m)) }) { d ->
                val email = d.email()
                val remote = d.list()
                js("onFound", JSONObject().put("email", email).put("exists", d.hasBackup(remote)))
            }
        }

        /** Restaure avec le mot de passe du journal. */
        @JavascriptInterface fun restore(pw: String) {
            withDrive(true, { m -> js("onRestore", JSONObject().put("error", m)) }) { d ->
                val remote = d.list()
                val w = d.wrappedKey(remote) ?: throw IllegalStateException("Aucune sauvegarde sur ce compte")
                if (Vault.unwrap(w, pw) == null) { js("onRestore", JSONObject().put("error", "Mot de passe incorrect")); return@withDrive }
                d.pullData(remote) { i, n -> js("onRestore", JSONObject().put("progress", i).put("total", n)) }
                Vault.installWrapped(w, pw)
                prefs.edit().putString("email", d.email()).putLong("last", System.currentTimeMillis()).apply()
                js("onRestore", JSONObject().put("ok", true))
            }
        }

        /** Mot de passe oublié : le compte Gmail permet d'en choisir un nouveau (copie de secours de la clé). */
        @JavascriptInterface fun resetWithGoogle(newPw: String) {
            withDrive(true, { m -> js("onRestore", JSONObject().put("error", m)) }) { d ->
                val remote = d.list()
                val email = d.email()
                val known = prefs.getString("email", "") ?: ""
                if (Vault.hasPassword() && known.isNotEmpty() && !known.equals(email, true)) {
                    js("onRestore", JSONObject().put("error", "Utilise le compte $known, celui de ce journal")); return@withDrive
                }
                val k = d.recoveryKey(remote) ?: throw IllegalStateException("Aucune sauvegarde de ce journal sur $email")
                if (!Vault.journalFile.exists()) d.pullData(remote) { i, n -> js("onRestore", JSONObject().put("progress", i).put("total", n)) }
                else d.pullData(remote.filterKeys { it.startsWith("m_") }) { i, n -> js("onRestore", JSONObject().put("progress", i).put("total", n)) }
                Vault.install(k, newPw)
                prefs.edit().putString("email", email).apply()
                d.backup()
                prefs.edit().putLong("last", System.currentTimeMillis()).apply()
                js("onRestore", JSONObject().put("ok", true))
            }
        }
    }

    private fun autoBackupInteractive() {
        if (!Vault.unlocked) return
        js("onBackupState", JSONObject().put("state", "running"))
        withDrive(true, { m -> js("onBackupState", JSONObject().put("state", "error").put("msg", m)) }) { d ->
            d.backup()
            val t = System.currentTimeMillis()
            prefs.edit().putLong("last", t).apply()
            js("onBackupState", JSONObject().put("state", "ok").put("last", t))
        }
    }
}
