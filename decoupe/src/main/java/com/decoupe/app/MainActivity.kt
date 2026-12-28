package com.decoupe.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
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
import androidx.activity.result.contract.ActivityResultContracts

class MainActivity : ComponentActivity() {
    private val acc = Color.parseColor("#2EC4B6")
    private val card = Color.parseColor("#151D20")
    private val line = Color.parseColor("#233236")
    private val txt = Color.parseColor("#EAF6F5")
    private val dim = Color.parseColor("#8BA3A6")

    private var film: Uri? = null
    private var name = "film"
    private var info: Splitter.Info? = null
    private var parts = 2
    private var busy = false
    private val results = ArrayList<Uri>()

    private lateinit var fText: TextView
    private lateinit var plan: TextView
    private lateinit var goBtn: Button
    private lateinit var bar: ProgressBar
    private lateinit var status: TextView
    private lateinit var resBox: LinearLayout
    private val chips = ArrayList<Pair<Int, Button>>()

    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) setFilm(u) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi(); refresh()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(c: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply { setColor(c); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }
    private fun tv(t: String, s: Float, c: Int = txt, bold: Boolean = false) = TextView(this).apply { text = t; textSize = s; setTextColor(c); if (bold) typeface = Typeface.DEFAULT_BOLD }
    private fun btn(t: String, primary: Boolean, click: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 16f; stateListAnimator = null
        setTextColor(if (primary) Color.parseColor("#04201D") else txt)
        background = round(if (primary) acc else Color.TRANSPARENT, 14, if (primary) 0 else line)
        setPadding(dp(14), dp(13), dp(14), dp(13))
        setOnClickListener { click() }
    }
    private fun LinearLayout.add(v: View, top: Int = 0) =
        addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })
    private fun box() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = round(card, 18, line); setPadding(dp(16), dp(16), dp(16), dp(16)) }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(22), dp(18), dp(28)) }
        root.add(tv("Découpe", 28f, bold = true))
        root.add(tv("Coupe un film trop lourd en parties égales, sans recompression : image et son restent en qualité d'origine.", 14f, dim), 4)

        val c1 = box()
        c1.add(tv("1. Le film", 16f, bold = true))
        fText = tv("", 13.5f, dim); c1.add(fText, 4)
        c1.add(btn("Choisir le film", false) { if (!busy) pick.launch(arrayOf("video/*")) }, 10)
        root.add(c1, 18)

        val c2 = box()
        c2.add(tv("2. Nombre de parties", 16f, bold = true))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (n in listOf(2, 3, 4)) {
            val b = Button(this).apply {
                text = "$n parties"; isAllCaps = false; textSize = 14f; stateListAnimator = null
                setOnClickListener { if (!busy) { parts = n; refresh() } }
            }
            chips.add(n to b)
            row.addView(b, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
        }
        c2.add(row, 8)
        plan = tv("", 13.5f, dim); c2.add(plan, 10)
        root.add(c2, 12)

        val c3 = box()
        goBtn = btn("Découper", true) { split() }
        c3.add(goBtn)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        c3.add(bar, 10)
        status = tv("", 13.5f, dim); c3.add(status, 4)
        resBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        c3.add(resBox, 4)
        root.add(c3, 12)

        setContentView(ScrollView(this).apply { isFillViewport = true; addView(root) })
    }

    private fun fmt(us: Long): String { val s = us / 1_000_000; return if (s >= 3600) "%d h %02d min %02d s".format(s / 3600, s / 60 % 60, s % 60) else "%d min %02d s".format(s / 60, s % 60) }
    private fun mo(b: Long) = if (b >= 1e9) "%.2f Go".format(b / 1e9) else "%.0f Mo".format(b / 1e6)

    private fun refresh() {
        val i = info
        fText.text = if (i == null) "Aucun film choisi" else "✓ $name\n${fmt(i.durationUs)} · ${mo(i.sizeBytes)} · ${i.label}"
        for ((n, b) in chips) {
            val on = n == parts
            b.background = round(if (on) acc else Color.TRANSPARENT, 12, if (on) 0 else line)
            b.setTextColor(if (on) Color.parseColor("#04201D") else txt)
        }
        plan.text = if (i == null) "" else "≈ ${fmt(i.durationUs / parts)} et ${mo(i.sizeBytes / parts)} par partie.\nLa coupe se fait sur l'image clé la plus proche : les parties sont égales à une ou deux secondes près."
        goBtn.isEnabled = !busy && film != null
        goBtn.alpha = if (goBtn.isEnabled) 1f else 0.45f
        goBtn.text = if (busy) "Découpe en cours…" else "Découper"
        resBox.removeAllViews()
        if (!busy) results.forEachIndexed { k, u -> resBox.add(btn("▶  Lire la partie ${k + 1}", k == 0) { play(u) }, 8) }
        if (!busy && results.isNotEmpty()) resBox.add(btn("Partager les ${results.size} parties", false) { shareAll() }, 8)
    }

    private fun setFilm(u: Uri) {
        Thread {
            var n = "film"; var size = 0L
            runCatching {
                contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst()) { n = c.getString(0) ?: n; size = c.getLong(1) }
                }
            }
            val i = Splitter.probe(this, u, size)
            runOnUiThread {
                if (i == null) { Toast.makeText(this, "Ce fichier n'a pas d'image vidéo lisible.", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                film = u; name = n; info = i; results.clear(); status.text = ""; bar.progress = 0; refresh()
            }
        }.start()
    }

    private fun split() {
        val u = film ?: return
        val i = info ?: return
        val free = runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(Long.MAX_VALUE)
        if (i.sizeBytes > 0 && free < i.sizeBytes + 50_000_000L) {
            status.text = "Pas assez d'espace : il faut ${mo(i.sizeBytes)} libres, il en reste ${mo(free)}."; return
        }
        busy = true; results.clear(); bar.progress = 0; status.text = "Recherche des points de coupe…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        refresh()
        val n = parts
        Thread {
            val made = ArrayList<Uri>()
            try {
                val cuts = Splitter.cutPoints(this, u, n)
                val count = cuts.size - 1
                val base = name.substringBeforeLast('.').ifEmpty { "film" }
                for (k in 0 until count) {
                    runOnUiThread { status.text = "Partie ${k + 1} / $count…" }
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "$base - partie ${k + 1}.mp4")
                        put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Découpe")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val out = contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv)
                        ?: error("Impossible de créer la partie ${k + 1}")
                    made.add(out)
                    contentResolver.openFileDescriptor(out, "rw")!!.use { pfd ->
                        Splitter.writePart(this, u, cuts[k], cuts[k + 1], k == count - 1, pfd.fileDescriptor) { p ->
                            runOnUiThread { bar.progress = (((k + p) / count) * 1000).toInt() }
                        }
                    }
                    contentResolver.update(out, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                }
                runOnUiThread {
                    results.addAll(made); busy = false; bar.progress = 1000
                    status.text = "Terminé ✓ ${made.size} parties dans Galerie › Films › Découpe."
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    refresh()
                }
            } catch (e: Exception) {
                made.forEach { runCatching { contentResolver.delete(it, null, null) } }
                runOnUiThread {
                    busy = false; bar.progress = 0
                    status.text = "Échec : ${e.message ?: "erreur inconnue"}"
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    refresh()
                }
            }
        }.start()
    }

    private fun play(u: Uri) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
    }

    private fun shareAll() {
        runCatching {
            startActivity(Intent.createChooser(
                Intent(Intent.ACTION_SEND_MULTIPLE).setType("video/mp4").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(results))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Partager les parties"))
        }
    }
}
