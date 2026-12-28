package com.fusionav.app

import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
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
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import kotlin.math.abs

class MainActivity : ComponentActivity() {
    private val acc = Color.parseColor("#FF8A3D")
    private val card = Color.parseColor("#161C25")
    private val line = Color.parseColor("#263040")
    private val txt = Color.parseColor("#EEF2F8")
    private val dim = Color.parseColor("#8E9AAD")

    private var video: Uri? = null
    private var audio: Uri? = null
    private var videoName = "film"
    private var vInfo: Merger.Info? = null
    private var aInfo: Merger.Info? = null
    private var offsetMs = 0L
    private var result: Uri? = null
    private var busy = false

    private lateinit var vText: TextView
    private lateinit var aText: TextView
    private lateinit var offText: TextView
    private lateinit var goBtn: Button
    private lateinit var bar: ProgressBar
    private lateinit var status: TextView
    private lateinit var resBox: LinearLayout

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) setVideo(u) }
    private val pickAudio = registerForActivityResult(ActivityResultContracts.OpenDocument()) { u -> if (u != null) setAudio(u) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        refresh()
    }

    // ---------------- interface ----------------

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(c: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply { setColor(c); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke) }
    private fun tv(t: String, s: Float, c: Int = txt, bold: Boolean = false) = TextView(this).apply { text = t; textSize = s; setTextColor(c); if (bold) typeface = Typeface.DEFAULT_BOLD }
    private fun btn(t: String, primary: Boolean, click: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 16f; stateListAnimator = null
        setTextColor(if (primary) Color.parseColor("#2A1203") else txt)
        background = round(if (primary) acc else Color.TRANSPARENT, 14, if (primary) 0 else line)
        setPadding(dp(14), dp(13), dp(14), dp(13))
        setOnClickListener { click() }
    }
    private fun LinearLayout.add(v: View, top: Int = 0, w: Int = ViewGroup.LayoutParams.MATCH_PARENT) =
        addView(v, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })
    private fun box() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = round(card, 18, line); setPadding(dp(16), dp(16), dp(16), dp(16)) }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(22), dp(18), dp(28)) }
        root.add(tv("Fusion", 28f, bold = true))
        root.add(tv("Ajoute un fichier audio à une vidéo sans son. Rien n'est recompressé : l'image et le son gardent leur qualité d'origine.", 14f, dim), 4)

        val c1 = box()
        c1.add(tv("1. Le film (vidéo)", 16f, bold = true))
        vText = tv("", 13.5f, dim); c1.add(vText, 4)
        c1.add(btn("Choisir la vidéo", false) { if (!busy) pickVideo.launch(arrayOf("video/*")) }, 10)
        root.add(c1, 18)

        val c2 = box()
        c2.add(tv("2. Le son (AAC, M4A…)", 16f, bold = true))
        aText = tv("", 13.5f, dim); c2.add(aText, 4)
        c2.add(btn("Choisir le fichier audio", false) { if (!busy) pickAudio.launch(arrayOf("audio/*", "application/octet-stream", "video/mp4")) }, 10)
        root.add(c2, 12)

        val c3 = box()
        c3.add(tv("3. Synchronisation", 16f, bold = true))
        c3.add(tv("Si le son est en avance ou en retard sur l'image, décale-le ici.", 13f, dim), 4)
        offText = tv("", 18f, bold = true).apply { gravity = Gravity.CENTER }
        c3.add(offText, 10)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, d) in listOf("−1 s" to -1000L, "−0,1" to -100L, "0" to 0L, "+0,1" to 100L, "+1 s" to 1000L)) {
            row.addView(Button(this).apply {
                text = label; isAllCaps = false; textSize = 14f; stateListAnimator = null
                setTextColor(txt); background = round(Color.TRANSPARENT, 12, line)
                setOnClickListener { if (!busy) { offsetMs = if (d == 0L) 0 else (offsetMs + d).coerceIn(-60_000, 60_000); refresh() } }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        }
        c3.add(row, 8)
        root.add(c3, 12)

        val c4 = box()
        goBtn = btn("Fusionner", true) { merge() }
        c4.add(goBtn)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        c4.add(bar, 10)
        status = tv("", 13.5f, dim); c4.add(status, 4)
        resBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        resBox.add(btn("▶  Lire le film", true) { open() }, 8)
        resBox.add(btn("Partager", false) { share() }, 8)
        c4.add(resBox)
        root.add(c4, 12)

        setContentView(ScrollView(this).apply { isFillViewport = true; addView(root) })
    }

    private fun fmt(us: Long): String { val s = us / 1_000_000; return "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60).removePrefix("0:") }

    private fun refresh() {
        vText.text = vInfo?.let { "✓ $videoName\n${fmt(it.durationUs)} · ${it.label}" } ?: "Aucune vidéo choisie"
        aText.text = aInfo?.let { "✓ ${fmt(it.durationUs)} · ${it.label}" } ?: "Aucun son choisi"
        offText.text = when {
            offsetMs == 0L -> "Son calé sur le début du film"
            offsetMs > 0 -> "Son retardé de %.1f s".format(offsetMs / 1000.0)
            else -> "Son avancé de %.1f s".format(abs(offsetMs) / 1000.0)
        }
        val v = vInfo; val a = aInfo
        if (v != null && a != null && !busy && result == null) {
            val diff = (a.durationUs + offsetMs * 1000 - v.durationUs) / 1_000_000.0
            status.text = when {
                abs(diff) < 1 -> "Les durées correspondent ✓"
                diff > 0 -> "Le son dure %.0f s de plus que le film : la fin sera coupée.".format(diff)
                else -> "Le son dure %.0f s de moins que le film : la fin du film sera muette.".format(-diff)
            }
        }
        goBtn.isEnabled = !busy && video != null && audio != null
        goBtn.alpha = if (goBtn.isEnabled) 1f else 0.45f
        goBtn.text = if (busy) "Fusion en cours…" else "Fusionner"
        resBox.visibility = if (result != null && !busy) View.VISIBLE else View.GONE
    }

    private fun nameOf(u: Uri): String = runCatching {
        contentResolver.query(u, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull() ?: "film"

    private fun setVideo(u: Uri) {
        Thread {
            val i = Merger.probe(this, u, true)
            runOnUiThread {
                if (i == null) { Toast.makeText(this, "Ce fichier n'a pas d'image vidéo lisible.", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                video = u; vInfo = i; videoName = nameOf(u); result = null; refresh()
            }
        }.start()
    }

    private fun setAudio(u: Uri) {
        Thread {
            val i = Merger.probe(this, u, false)
            runOnUiThread {
                if (i == null) { Toast.makeText(this, "Ce fichier n'a pas de son lisible.", Toast.LENGTH_LONG).show(); return@runOnUiThread }
                audio = u; aInfo = i; result = null; refresh()
            }
        }.start()
    }

    // ---------------- fusion ----------------

    private fun merge() {
        val v = video ?: return; val a = audio ?: return
        busy = true; result = null; bar.progress = 0; status.text = "Fusion…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        refresh()
        Thread {
            val tmp = File(cacheDir, "fusion.mp4").apply { delete() }
            try {
                Merger.merge(this, v, a, offsetMs * 1000, tmp) { p -> runOnUiThread { bar.progress = (p * 1000).toInt() } }
                val uri = saveToGallery(tmp)
                runOnUiThread {
                    result = uri; busy = false
                    status.text = "Terminé ✓ Enregistré dans Galerie › Films › Fusion (%.1f Mo)".format(tmp.length() / 1e6)
                    tmp.delete()
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    refresh()
                }
            } catch (e: Exception) {
                tmp.delete()
                runOnUiThread {
                    busy = false; bar.progress = 0
                    status.text = "Échec : ${e.message ?: "erreur inconnue"}"
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    refresh()
                }
            }
        }.start()
    }

    private fun saveToGallery(f: File): Uri {
        val base = videoName.substringBeforeLast('.').ifEmpty { "film" }
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$base avec son.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Fusion")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv)
            ?: error("Impossible d'enregistrer le film")
        contentResolver.openOutputStream(uri)!!.use { o -> f.inputStream().use { it.copyTo(o, 1 shl 20) } }
        contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri
    }

    private fun open() {
        val u = result ?: return
        runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
    }

    private fun share() {
        val u = result ?: return
        runCatching {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, u).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Partager le film"))
        }
    }
}
