package com.transfert.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null

    private val permHotspot = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res.values.all { it }) startHotspotNow()
        else js("onHotspot", JSONObject().put("error", "Autorise l'accès demandé pour créer le partage de connexion."))
    }
    private val permNotif = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Saver.init(this)
        val srv = TransferService.server(this)
        srv.start()
        runCatching { ContextCompat.startForegroundService(this, Intent(this, TransferService::class.java)) }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) permNotif.launch(Manifest.permission.POST_NOTIFICATIONS)

        web = WebView(this)
        web.setBackgroundColor(0xFF0A0F1A.toInt())
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = false
        }
        web.addJavascriptInterface(Bridge(), "Native")
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                if (r.url.host == "127.0.0.1") return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, r.url)) }
                return true
            }
        }
        setContentView(web)
        web.loadUrl("http://127.0.0.1:${srv.port}/app/index.html")
    }

    override fun onDestroy() {
        runCatching { reservation?.close() }
        reservation = null
        super.onDestroy()
    }

    private fun js(fn: String, o: JSONObject) = main.post {
        if (::web.isInitialized) web.evaluateJavascript("window.$fn && window.$fn(${o})", null)
    }

    private fun startHotspot() {
        val perms = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.ACCESS_FINE_LOCATION)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) permHotspot.launch(missing.toTypedArray()) else startHotspotNow()
    }

    @SuppressLint("MissingPermission")
    private fun startHotspotNow() {
        reservation?.let { sendHotspot(it); return }
        if (Build.VERSION.SDK_INT < 33) {
            val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val on = runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(true)
            if (!on) {
                js("onHotspot", JSONObject().put("error", "Active la localisation du téléphone, puis réessaie."))
                runCatching { startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }
                return
            }
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = res
                    sendHotspot(res)
                }
                override fun onStopped() {
                    reservation = null
                    js("onHotspot", JSONObject().put("stopped", true))
                }
                override fun onFailed(reason: Int) {
                    val msg = if (reason == WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE)
                        "Ton partage de connexion est déjà allumé : connecte l'iPhone dessus, puis scanne le code de l'étape 2."
                    else "Impossible de créer le partage de connexion (code $reason). Allume ton partage de connexion à la main et connecte l'iPhone dessus."
                    js("onHotspot", JSONObject().put("error", msg).put("manual", true))
                }
            }, main)
        } catch (e: Exception) {
            js("onHotspot", JSONObject().put("error", "Partage de connexion indisponible : ${e.message}").put("manual", true))
        }
    }

    @Suppress("DEPRECATION")
    private fun sendHotspot(res: WifiManager.LocalOnlyHotspotReservation) {
        var ssid = ""
        var pass = ""
        if (Build.VERSION.SDK_INT >= 30) {
            val c = res.softApConfiguration
            ssid = c.ssid ?: ""
            pass = c.passphrase ?: ""
        } else {
            val c = res.wifiConfiguration
            ssid = c?.SSID ?: ""
            pass = c?.preSharedKey ?: ""
        }
        ssid = ssid.removeSurrounding("\"")
        pass = pass.removeSurrounding("\"")
        js("onHotspot", JSONObject().put("ssid", ssid).put("pass", pass))
    }

    inner class Bridge {
        @JavascriptInterface fun startHotspot() { main.post { this@MainActivity.startHotspot() } }

        @JavascriptInterface fun stopHotspot() {
            main.post { runCatching { reservation?.close() }; reservation = null }
        }

        @JavascriptInterface fun keepScreen(on: Boolean) {
            main.post {
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        @JavascriptInterface fun openGallery() {
            main.post {
                val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_GALLERY).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { startActivity(i) }
            }
        }

        @JavascriptInterface fun version(): String =
            runCatching { packageManager.getPackageInfo(packageName, 0).versionName ?: "" }.getOrDefault("")

        @JavascriptInterface fun quit() {
            main.post {
                runCatching { reservation?.close() }
                reservation = null
                startService(Intent(this@MainActivity, TransferService::class.java).setAction(TransferService.ACTION_STOP))
                finishAndRemoveTask()
            }
        }
    }
}
