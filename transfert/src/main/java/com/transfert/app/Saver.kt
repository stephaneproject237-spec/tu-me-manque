package com.transfert.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/** Un fichier en cours de réception. Les octets sont écrits tels quels : aucune conversion, aucune compression. */
class Reception(
    val id: String,
    val name: String,
    val size: Long,
    val mime: String,
    val mtime: Long,
) {
    @Volatile var written = 0L
    @Volatile var done = false
    @Volatile var error = ""
    var started = System.currentTimeMillis()
    var finished = 0L
    var out: OutputStream? = null
    var uri: Uri? = null
    var file: File? = null
    val video get() = mime.startsWith("video/")
}

object Saver {
    const val DOSSIER = "Transfert iPhone"
    private val list = LinkedHashMap<String, Reception>()
    lateinit var app: Context

    fun init(c: Context) { app = c.applicationContext }

    @Synchronized fun get(id: String): Reception? = list[id]

    @Synchronized fun begin(id: String, name: String, size: Long, type: String, mtime: Long): Reception {
        list[id]?.let { return it }
        val clean = name.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]"), "_").trim().ifEmpty { "fichier" }
        val r = Reception(id, clean, size, mimeOf(clean, type), mtime)
        list[id] = r
        return r
    }

    /** Ajoute des octets à la position [off]. Renvoie faux si la position ne correspond pas (le client doit reprendre). */
    fun write(r: Reception, off: Long, input: java.io.InputStream, len: Long): Boolean {
        synchronized(r) {
            if (r.done) return true
            if (off != r.written) return false
            val o = r.out ?: open(r).also { r.out = it }
            val buf = ByteArray(256 * 1024)
            var left = len
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                o.write(buf, 0, n)
                left -= n
                r.written += n
            }
            if (r.written >= r.size) finish(r)
            return left == 0L
        }
    }

    private fun open(r: Reception): OutputStream {
        if (Build.VERSION.SDK_INT >= 29) {
            val image = r.mime.startsWith("image/")
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, r.name)
                put(MediaStore.MediaColumns.MIME_TYPE, r.mime)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
                if (image || r.video) put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + DOSSIER)
                else put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + DOSSIER)
                if (r.mtime > 0 && (image || r.video)) put(MediaStore.MediaColumns.DATE_TAKEN, r.mtime)
            }
            val vol = MediaStore.VOLUME_EXTERNAL_PRIMARY
            val coll = when {
                r.video -> MediaStore.Video.Media.getContentUri(vol)
                image -> MediaStore.Images.Media.getContentUri(vol)
                else -> MediaStore.Downloads.getContentUri(vol)
            }
            val uri = app.contentResolver.insert(coll, cv) ?: error("Impossible de créer le fichier")
            r.uri = uri
            return app.contentResolver.openOutputStream(uri, "w") ?: error("Impossible d'écrire le fichier")
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), DOSSIER)
        dir.mkdirs()
        var f = File(dir, r.name)
        var i = 1
        while (f.exists()) { f = File(dir, r.name.substringBeforeLast('.') + " ($i)." + r.name.substringAfterLast('.', "bin")); i++ }
        r.file = f
        return FileOutputStream(f)
    }

    private fun finish(r: Reception) {
        runCatching { r.out?.flush(); r.out?.close() }
        r.out = null
        r.uri?.let { u ->
            val cv = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            runCatching { app.contentResolver.update(u, cv, null, null) }
        }
        r.file?.let { f ->
            if (r.mtime > 0) f.setLastModified(r.mtime)
            MediaScannerConnection.scanFile(app, arrayOf(f.absolutePath), arrayOf(r.mime), null)
        }
        r.done = true
        r.finished = System.currentTimeMillis()
    }

    @Synchronized fun json(): JSONObject {
        val a = JSONArray()
        for (r in list.values.reversed()) {
            a.put(JSONObject().apply {
                put("id", r.id); put("name", r.name); put("size", r.size); put("written", r.written)
                put("done", r.done); put("video", r.video); put("error", r.error)
                put("started", r.started); put("finished", r.finished)
            })
        }
        return JSONObject().put("files", a)
    }

    @Synchronized fun clearDone() {
        val it = list.entries.iterator()
        while (it.hasNext()) if (it.next().value.done) it.remove()
    }

    private fun mimeOf(name: String, given: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        val known = mapOf(
            "heic" to "image/heic", "heif" to "image/heif", "jpg" to "image/jpeg", "jpeg" to "image/jpeg",
            "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp", "dng" to "image/x-adobe-dng",
            "mov" to "video/quicktime", "mp4" to "video/mp4", "m4v" to "video/x-m4v", "hevc" to "video/hevc",
        )
        known[ext]?.let { return it }
        if (given.contains('/') && given != "application/octet-stream") return given
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }
}
