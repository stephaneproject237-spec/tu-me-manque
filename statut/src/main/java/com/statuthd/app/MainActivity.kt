package com.statuthd.app

import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import java.io.File

class MainActivity : ComponentActivity() {
    private val vert = Color.parseColor("#25D366")
    private val carte = Color.parseColor("#14211B")
    private val ligne = Color.parseColor("#22352C")
    private val texte = Color.parseColor("#E9F5EE")
    private val pale = Color.parseColor("#8FA89A")

    private var items = listOf<Media>()
    private var ready = listOf<File>()
    private var busy = false
    private var quality = 720
    private var segment = 30
    private val prep by lazy { Prep(this) }

    private lateinit var list: LinearLayout
    private lateinit var summary: TextView
    private lateinit var prepBtn: Button
    private lateinit var testBtn: Button
    private var testMode = false
    private lateinit var bar: ProgressBar
    private lateinit var status: TextView
    private lateinit var shareBox: LinearLayout
    private val qBtns = ArrayList<Pair<Int, Button>>()
    private val sBtns = ArrayList<Pair<Int, Button>>()

    private val picker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { uris ->
        if (uris.isNotEmpty()) load(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** Vidéos / photos reçues via « Partager » depuis la Galerie. */
    @Suppress("DEPRECATION")
    private fun handleShare(i: Intent?) {
        if (i == null) return
        val uris = ArrayList<Uri>()
        if (i.action == Intent.ACTION_SEND) {
            val u: Uri? = i.getParcelableExtra(Intent.EXTRA_STREAM)
            if (u != null) uris.add(u)
        } else if (i.action == Intent.ACTION_SEND_MULTIPLE) {
            val l: ArrayList<Uri>? = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
            if (l != null) uris.addAll(l)
        }
        if (uris.isNotEmpty()) load(uris)
    }

    private fun load(uris: List<Uri>) {
        if (busy) return
        status.text = "Lecture des fichiers…"
        Thread {
            val m = uris.mapNotNull { Prep.describe(this, it) }
            runOnUiThread { items = m; ready = emptyList(); status.text = ""; bar.progress = 0; refresh() }
        }.start()
    }

    // ---------------- interface ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun round(color: Int, radius: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
        if (stroke != 0) setStroke(dp(1), stroke)
    }

    private fun tv(t: String, size: Float, color: Int = texte, bold: Boolean = false) = TextView(this).apply {
        text = t; textSize = size; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun btn(t: String, primary: Boolean, onClick: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 16f
        setTextColor(if (primary) Color.parseColor("#06210F") else texte)
        background = round(if (primary) vert else Color.TRANSPARENT, 14, if (primary) 0 else ligne)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = round(carte, 18, ligne)
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun LinearLayout.add(v: View, top: Int = 0) {
        addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })
    }

    private fun chips(parent: LinearLayout, values: List<Pair<Int, String>>, store: ArrayList<Pair<Int, Button>>, onPick: (Int) -> Unit) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((v, label) in values) {
            val b = Button(this).apply {
                text = label; isAllCaps = false; textSize = 14f; stateListAnimator = null
                setPadding(dp(6), dp(10), dp(6), dp(10))
                setOnClickListener { if (!busy) { onPick(v); paintChips() } }
            }
            store.add(v to b)
            row.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        }
        parent.add(row, 8)
    }

    private fun paintChips() {
        for ((v, b) in qBtns) style(b, v == quality)
        for ((v, b) in sBtns) style(b, v == segment)
        refresh()
    }

    private fun style(b: Button, on: Boolean) {
        b.background = round(if (on) vert else Color.TRANSPARENT, 12, if (on) 0 else ligne)
        b.setTextColor(if (on) Color.parseColor("#06210F") else texte)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(28))
        }
        root.add(tv("Statut HD", 28f, bold = true))
        root.add(tv("Tes statuts WhatsApp en haute qualité : la vidéo est préparée au format que WhatsApp garde net, puis publiée directement.", 14f, pale), 4)

        val c1 = card()
        c1.add(btn("Choisir vidéos et photos", true) {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c1.add(list, 6)
        root.add(c1, 18)

        val c2 = card()
        c2.add(tv("Qualité", 16f, bold = true))
        chips(c2, listOf(720 to "HD 720p (conseillé)", 1080 to "Full HD 1080p"), qBtns) { quality = it }
        c2.add(tv("Durée maximale de chaque statut", 16f, bold = true), 16)
        chips(c2, listOf(30 to "30 s", 60 to "60 s", 90 to "90 s"), sBtns) { segment = it }
        c2.add(tv("Plus les statuts sont courts, plus chaque seconde reçoit de qualité. Une longue vidéo est coupée en plusieurs statuts qui se suivent.", 13f, pale), 8)
        root.add(c2, 14)

        val c3 = card()
        summary = tv("", 14f, pale)
        c3.add(summary)
        prepBtn = btn("Préparer en HD", true) { if (busy) cancel() else start() }
        c3.add(prepBtn, 10)
        testBtn = btn("Mode test : 5 versions de 10 s", false) { if (!busy) startTest() }
        c3.add(testBtn, 8)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        c3.add(bar, 10)
        status = tv("", 13f, pale)
        c3.add(status, 4)
        shareBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        c3.add(shareBox, 6)
        root.add(c3, 14)

        root.add(tv("Dans WhatsApp, choisis « Mon statut » puis envoie. Les statuts sont publiés dans l'ordre.", 13f, pale).apply { gravity = Gravity.CENTER }, 16)

        val scroll = ScrollView(this).apply { isFillViewport = true; addView(root) }
        setContentView(scroll)
        paintChips()
    }

    @Suppress("DEPRECATION")
    private fun installed(pkg: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= 33) packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
        else packageManager.getPackageInfo(pkg, 0)
        true
    } catch (e: Exception) { false }

    private fun refresh() {
        list.removeAllViews()
        for (m in items) {
            val info = if (m.video) {
                val p = Prep.parts(m, segment)
                val s = m.durationMs / 1000
                "🎬 %d:%02d".format(s / 60, s % 60) + (if (m.height > 0) " · ${minOf(m.width, m.height)}p" else "") + " → $p statut" + (if (p > 1) "s" else "")
            } else "🖼️ photo → 1 statut"
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
            row.add(tv(m.name, 15f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
            row.add(tv(info, 13f, pale))
            list.add(row)
        }
        val n = items.sumOf { Prep.parts(it, segment) }
        summary.text = if (items.isEmpty()) "Choisis au moins une vidéo ou une photo." else "${items.size} fichier(s) → $n statut(s) WhatsApp"
        prepBtn.isEnabled = busy || items.isNotEmpty()
        prepBtn.alpha = if (prepBtn.isEnabled) 1f else 0.45f
        prepBtn.text = if (busy) "Annuler" else "Préparer en HD"
        val hasVideo = items.any { it.video }
        testBtn.isEnabled = !busy && hasVideo
        testBtn.alpha = if (testBtn.isEnabled) 1f else 0.45f

        shareBox.removeAllViews()
        if (ready.isNotEmpty() && !busy) {
            shareBox.visibility = View.VISIBLE
            val wa = installed("com.whatsapp")
            val wb = installed("com.whatsapp.w4b")
            if (wa) shareBox.add(btn("Publier sur WhatsApp", true) { share("com.whatsapp") }, 8)
            if (wb) shareBox.add(btn("Publier sur WhatsApp Business", wa.not()) { share("com.whatsapp.w4b") }, 8)
            if (!wa && !wb) shareBox.add(btn("Partager…", true) { share(null) }, 8)
            if (testMode) shareBox.add(tv("Publie les 5 versions en statut, puis regarde-les depuis un autre téléphone : retiens la lettre (A à E) de la plus nette.", 13f, pale), 10)
            if (wa || wb) shareBox.add(btn("Méthode discussion HD", false) { methodeHd(if (wa) "com.whatsapp" else "com.whatsapp.w4b") }, 8)
        } else shareBox.visibility = View.GONE
    }

    private fun start() {
        if (items.isEmpty()) return
        busy = true; testMode = false; ready = emptyList()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        refresh()
        prep.run(items, Settings(quality, segment),
            onProgress = { p, t -> bar.progress = (p * 1000).toInt(); status.text = t },
            onDone = { files, err ->
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (err != null) { status.text = err; bar.progress = 0 }
                else {
                    ready = files
                    val mo = files.sumOf { it.length() } / 1_000_000.0
                    status.text = "Prêt ✓ ${files.size} statut(s) · %.1f Mo".format(mo)
                }
                refresh()
            })
    }

    private fun startTest() {
        val v = items.firstOrNull { it.video } ?: return
        busy = true; testMode = true; ready = emptyList()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        refresh()
        prep.runTest(v,
            onProgress = { p, t -> bar.progress = (p * 1000).toInt(); status.text = t },
            onDone = { files, err ->
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (err != null) { status.text = err; bar.progress = 0 }
                else {
                    ready = files
                    status.text = "Test prêt ✓ " + files.joinToString("  ") { f -> f.name.removePrefix("test_").removeSuffix(".mp4") + " " + "%.1f".format(f.length() / 1_000_000.0) + " Mo" }
                }
                refresh()
            })
    }

    /** Astuce : envoyer d'abord dans sa propre discussion en HD, puis transférer en statut. */
    private fun methodeHd(pkg: String) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Méthode discussion HD")
            .setMessage("1. Dans WhatsApp, choisis ta propre discussion (ton nom, « Moi » ou « Vous »).\n\n" +
                "2. Avant d'envoyer, touche « HD » en haut et choisis « Qualité HD ».\n\n" +
                "3. Envoie, puis appuie longuement sur la vidéo envoyée → Transférer → « Mon statut ».")
            .setPositiveButton("Ouvrir WhatsApp") { _, _ -> share(pkg) }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun cancel() {
        prep.cancel()
    }

    private fun share(pkg: String?) {
        val uris = ArrayList(ready.map { FileProvider.getUriForFile(this, "$packageName.fichiers", it) })
        if (uris.isEmpty()) return
        val allVideo = ready.all { it.name.endsWith(".mp4") }
        val allPhoto = ready.all { it.name.endsWith(".jpg") }
        val i = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
            type = when { allVideo -> "video/mp4"; allPhoto -> "image/jpeg"; else -> "*/*" }
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris[0]) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            val clip = ClipData.newRawUri("statut", uris[0])
            for (u in uris.drop(1)) clip.addItem(ClipData.Item(u))
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (pkg != null) setPackage(pkg)
        }
        try {
            startActivity(if (pkg == null) Intent.createChooser(i, "Publier en statut") else i)
            Toast.makeText(this, "Choisis « Mon statut » dans WhatsApp", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Impossible d'ouvrir WhatsApp", Toast.LENGTH_LONG).show()
        }
    }
}
