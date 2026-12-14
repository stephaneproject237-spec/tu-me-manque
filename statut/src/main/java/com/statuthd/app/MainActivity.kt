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
import android.widget.HorizontalScrollView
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
    /** Réglage unique : la compression de la vidéo de référence (Pure Statut HD). */
    private val cfg = Settings()
    private val prep by lazy { Prep(this) }

    private lateinit var list: LinearLayout
    private lateinit var summary: TextView
    private lateinit var prepBtn: Button
    private lateinit var bar: ProgressBar
    private lateinit var status: TextView
    private lateinit var shareBox: LinearLayout

    /** Un groupe de choix (débit, résolution…) : valeurs, lecture et écriture dans [cfg]. */
    private class Group(val get: () -> Int, val set: (Int) -> Unit) { val buttons = ArrayList<Pair<Int, Button>>() }
    private val groups = ArrayList<Group>()

    private val picker = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { uris ->
        if (uris.isNotEmpty()) load(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        handleShare(intent)
        // Comme Free tune : vérification discrète au lancement, fenêtre seulement s'il y a une nouvelle version.
        Updater.check { r, _ -> if (r != null && r.code > Updater.currentCode(this) && !isFinishing) offerUpdate(r) }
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

    private fun group(parent: LinearLayout, title: String, hint: String, values: List<Pair<Int, String>>, get: () -> Int, set: (Int) -> Unit) {
        parent.add(tv(title, 15f, bold = true), 16)
        if (hint.isNotEmpty()) parent.add(tv(hint, 12.5f, pale), 2)
        val g = Group(get, set)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((v, label) in values) {
            val b = Button(this).apply {
                text = label; isAllCaps = false; textSize = 14f; stateListAnimator = null
                minWidth = dp(64); minimumWidth = dp(64)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setOnClickListener { if (!busy) { g.set(v); saveCfg(); paintChips() } }
            }
            g.buttons.add(v to b)
            row.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(6) })
        }
        groups.add(g)
        val sc = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(row) }
        parent.add(sc, 8)
    }

    private fun paintChips() {
        for (g in groups) { val cur = g.get(); for ((v, b) in g.buttons) style(b, v == cur) }
        refresh()
    }

    private fun loadCfg(): Settings {
        val p = getSharedPreferences("reglages", MODE_PRIVATE)
        val d = Settings()
        return Settings(
            engine = p.getInt("engine", d.engine), exactFrame = p.getBoolean("exactFrame", d.exactFrame),
            longSide = p.getInt("longSide", d.longSide), bitrate = p.getInt("bitrate", d.bitrate),
            fps = p.getInt("fps", d.fps), high = p.getBoolean("high", d.high), vbr = p.getBoolean("vbr", d.vbr),
            keyframeSec = p.getInt("keyframe", d.keyframeSec), vivid = p.getBoolean("vivid", d.vivid),
            segmentSec = p.getInt("segment", d.segmentSec),
        )
    }

    private fun saveCfg() {
        getSharedPreferences("reglages", MODE_PRIVATE).edit()
            .putInt("longSide", cfg.longSide).putInt("bitrate", cfg.bitrate).putInt("fps", cfg.fps)
            .putBoolean("high", cfg.high).putBoolean("vbr", cfg.vbr).putInt("keyframe", cfg.keyframeSec)
            .putBoolean("vivid", cfg.vivid).putInt("segment", cfg.segmentSec)
            .putInt("engine", cfg.engine).putBoolean("exactFrame", cfg.exactFrame).apply()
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
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(tv("Statut HD", 28f, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(Button(this).apply {
            text = "⚙  Paramètres"; isAllCaps = false; textSize = 14f; stateListAnimator = null
            setTextColor(texte); background = round(Color.TRANSPARENT, 12, ligne)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener { settings() }
        })
        root.add(top)
        root.add(tv("Tes statuts WhatsApp en haute qualité : la vidéo est préparée au format que WhatsApp garde net, puis publiée directement.", 14f, pale), 4)

        val c1 = card()
        c1.add(btn("Choisir vidéos et photos", true) {
            picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
        })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c1.add(list, 6)
        root.add(c1, 18)

        root.add(tv("Compression Pure HD : 1200 × 2000 · x264 · 3,8 Mb/s max · statuts de 30 s.", 13f, pale), 12)

        val c3 = card()
        summary = tv("", 14f, pale)
        c3.add(summary)
        prepBtn = btn("Préparer en HD", true) { if (busy) cancel() else start() }
        c3.add(prepBtn, 10)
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
                val p = Prep.parts(m, cfg.segmentSec)
                val s = m.durationMs / 1000
                "🎬 %d:%02d".format(s / 60, s % 60) + (if (m.height > 0) " · ${minOf(m.width, m.height)}p" else "") + " → $p statut" + (if (p > 1) "s" else "")
            } else "🖼️ photo → 1 statut"
            val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
            row.add(tv(m.name, 15f).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE })
            row.add(tv(info, 13f, pale))
            list.add(row)
        }
        val n = items.sumOf { Prep.parts(it, cfg.segmentSec) }
        summary.text = if (items.isEmpty()) "Choisis au moins une vidéo ou une photo." else "${items.size} fichier(s) → $n statut(s) WhatsApp"
        prepBtn.isEnabled = busy || items.isNotEmpty()
        prepBtn.alpha = if (prepBtn.isEnabled) 1f else 0.45f
        prepBtn.text = if (busy) "Annuler" else "Préparer en HD"

        shareBox.removeAllViews()
        if (ready.isNotEmpty() && !busy) {
            shareBox.visibility = View.VISIBLE
            val wa = installed("com.whatsapp")
            val wb = installed("com.whatsapp.w4b")
            // Méthode Pure : la vidéo part d'abord dans une discussion, puis on la transfère en statut
            // (WhatsApp ne la recompresse pas au transfert, contrairement à une publication directe).
            if (wa) shareBox.add(btn("Envoyer dans WhatsApp (méthode Pure)", true) { methodePure("com.whatsapp") }, 8)
            if (wb) shareBox.add(btn("Envoyer dans WA Business (méthode Pure)", wa.not()) { methodePure("com.whatsapp.w4b") }, 8)
            if (!wa && !wb) shareBox.add(btn("Partager…", true) { share(null) }, 8)
            shareBox.add(btn(if (myNumber().isEmpty()) "Ajouter mon numéro (envoi direct dans ma discussion)" else "Mon numéro : +${myNumber()}", false) { askNumber() }, 8)
            if (wa || wb) shareBox.add(tv("Publication directe en statut (moins nette) :", 12.5f, pale), 14)
            if (wa) shareBox.add(btn("Statut direct WhatsApp", false) { share("com.whatsapp") }, 6)
            if (wb) shareBox.add(btn("Statut direct WA Business", false) { share("com.whatsapp.w4b") }, 6)
        } else shareBox.visibility = View.GONE
    }

    private fun start() {
        if (items.isEmpty()) return
        busy = true; ready = emptyList()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        refresh()
        prep.run(items, cfg,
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

    // ---------------- paramètres et mises à jour ----------------

    private fun settings() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(8), dp(22), dp(4)) }
        box.add(tv("Version ${Updater.currentName(this)}", 15f, Color.BLACK))
        val info = tv("", 14f, Color.DKGRAY)
        box.add(info, 10)
        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("Paramètres")
            .setView(box)
            .setPositiveButton("Rechercher une mise à jour", null)
            .setNegativeButton("Fermer", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                info.text = "Recherche…"
                Updater.check { r, err ->
                    when {
                        r != null && r.code > Updater.currentCode(this) -> { dlg.dismiss(); offerUpdate(r) }
                        r != null -> info.text = "Ton appli est à jour ✓"
                        else -> info.text = err ?: "Aucune version publiée pour l'instant."
                    }
                }
            }
        }
        dlg.show()
    }

    private fun offerUpdate(r: Release) {
        android.app.AlertDialog.Builder(this)
            .setTitle("Mise à jour disponible")
            .setMessage("Statut HD ${r.name}")
            .setPositiveButton("Installer la mise à jour") { _, _ -> installUpdate(r) }
            .setNegativeButton("Plus tard", null)
            .show()
    }

    private fun installUpdate(r: Release) {
        if (!packageManager.canRequestPackageInstalls()) {
            Toast.makeText(this, "Autorise Statut HD à installer des applis, puis relance la mise à jour.", Toast.LENGTH_LONG).show()
            runCatching {
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            }
            return
        }
        val bar2 = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; setPadding(dp(22), dp(16), dp(22), dp(8)) }
        val dlg = android.app.AlertDialog.Builder(this).setTitle("Téléchargement de la mise à jour…").setView(bar2).setCancelable(false).show()
        Updater.download(this, r, progress = { bar2.progress = (it * 1000).toInt() }) { err ->
            dlg.dismiss()
            if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show()
        }
    }

    private fun myNumber() = getSharedPreferences("reglages", MODE_PRIVATE).getString("numero", "") ?: ""

    private fun askNumber() {
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            hint = "237 6XX XX XX XX"
            setText(myNumber())
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Ton numéro WhatsApp")
            .setMessage("Avec l'indicatif du pays, sans le +. Les vidéos partiront directement dans ta propre discussion (« Moi »).")
            .setView(input)
            .setPositiveButton("Enregistrer") { _, _ ->
                val n = input.text.toString().filter { it.isDigit() }.removePrefix("00")
                getSharedPreferences("reglages", MODE_PRIVATE).edit().putString("numero", n).apply()
                refresh()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    /** Méthode de Pure Statut HD : envoi en discussion, puis transfert en statut. */
    private fun methodePure(pkg: String) {
        val direct = myNumber().isNotEmpty()
        android.app.AlertDialog.Builder(this)
            .setTitle("Méthode Pure")
            .setMessage((if (direct) "1. WhatsApp s'ouvre sur ta propre discussion. Envoie les vidéos.\n\n"
                else "1. Choisis ta propre discussion (ton nom, « Moi ») ou un contact, puis envoie.\n\n") +
                "2. Si WhatsApp propose « HD », choisis-le.\n\n" +
                "3. Dans la discussion, appuie longuement sur la vidéo → Transférer → « Mon statut ».\n\n" +
                "Le statut garde alors toute la netteté.")
            .setPositiveButton("Envoyer") { _, _ -> share(pkg, toSelf = direct) }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun share(pkg: String?, toSelf: Boolean = false) {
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
            if (toSelf && pkg != null) putExtra("jid", myNumber() + "@s.whatsapp.net")
        }
        try {
            startActivity(if (pkg == null) Intent.createChooser(i, "Publier en statut") else i)
            Toast.makeText(this, if (toSelf) "Envoie, puis transfère la vidéo en statut" else "Choisis la discussion ou « Mon statut »", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Impossible d'ouvrir WhatsApp", Toast.LENGTH_LONG).show()
        }
    }
}
