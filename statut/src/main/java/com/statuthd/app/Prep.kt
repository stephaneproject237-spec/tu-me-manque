package com.statuthd.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaCodecInfo
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.effect.Contrast
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.HslAdjustment
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Un média choisi par l'utilisateur. */
class Media(val uri: Uri, val name: String, val video: Boolean, val durationMs: Long, val width: Int, val height: Int, val hdr: Boolean = false)

/**
 * Réglages de préparation. Par défaut : les mêmes que la vidéo de référence qui reste nette en statut
 * (H.264 High, 1920 px sur le grand côté, ~3,8 Mb/s variable, 30 images/s, AAC).
 */
data class Settings(
    /** 0 = moteur « Pure » (x264, comme la vidéo de référence) ; 1 = encodeur rapide du téléphone. */
    val engine: Int = 0,
    /** Format identique à Pure : 1152 × 1920 (vertical) ou 1920 × 1152 (horizontal), image agrandie sans déformation puis recadrée au centre. */
    val exactFrame: Boolean = true,
    val longSide: Int = 1920,
    val bitrate: Int = 3_800_000,
    val fps: Int = 30,
    val high: Boolean = true,
    val vbr: Boolean = true,
    val keyframeSec: Int = 4,
    val vivid: Boolean = false,
    val segmentSec: Int = 30,
)

/** Prépare les vidéos et photos pour les statuts WhatsApp, et découpe les longues vidéos en parts égales. */
class Prep(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val dir = File(ctx.cacheDir, "statuts")
    private var transformer: Transformer? = null
    @Volatile private var cancelled = false

    private class Job(val media: Media, val startMs: Long, val endMs: Long, val out: File)

    companion object {
        /** Taille maximale par statut vidéo : au-delà, WhatsApp réencode lui-même la vidéo. */
        const val MAX_BYTES = 15L * 1024 * 1024
        const val AUDIO_BPS = 130_000
        const val MAX_PHOTO_SIDE = 1920

        fun describe(ctx: Context, uri: Uri): Media? = runCatching {
            val type = ctx.contentResolver.getType(uri) ?: ""
            var name = "media"
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) name = c.getString(0) ?: name
            }
            val video = type.startsWith("video/") || name.lowercase().matches(Regex(".*\\.(mp4|mov|m4v|3gp|mkv|webm)$"))
            if (!video) return@runCatching Media(uri, name, false, 0, 0, 0)
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(ctx, uri)
                val d = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                var w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                var h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
                val tr = if (android.os.Build.VERSION.SDK_INT >= 30) r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_COLOR_TRANSFER)?.toIntOrNull() ?: 0 else 0
                Media(uri, name, true, d, w, h, hdr = tr == 6 || tr == 7)
            } finally { runCatching { r.release() } }
        }.getOrNull()

        /** Nombre de statuts produits par une vidéo (découpage en parts égales). */
        fun parts(m: Media, segmentSec: Int): Int =
            if (!m.video) 1 else max(1, ceil(m.durationMs / (segmentSec * 1000.0) - 0.02).toInt())

        /** Débit vidéo réellement utilisé : celui choisi, sauf s'il ferait dépasser ~15 Mo pour un statut. */
        fun effectiveBitrate(wanted: Int, partMs: Long): Int {
            val budget = (MAX_BYTES * 8 * 1000 / max(1000L, partMs) - AUDIO_BPS).toInt()
            return max(600_000, min(wanted, budget))
        }

        /** Dimensions de sortie : grand côté = [longSide] (sans jamais agrandir), nombres pairs. */
        fun outSize(m: Media, longSide: Int): Pair<Int, Int> {
            if (m.width <= 0 || m.height <= 0) return 0 to 0
            val k = min(1.0, longSide.toDouble() / max(m.width, m.height))
            val w = (m.width * k).roundToInt().let { it - it % 2 }
            val h = (m.height * k).roundToInt().let { it - it % 2 }
            return w to h
        }
    }

    fun run(items: List<Media>, s: Settings, onProgress: (Float, String) -> Unit, onDone: (List<File>, String?) -> Unit) {
        cancelled = false
        dir.deleteRecursively(); dir.mkdirs()
        val jobs = ArrayList<Job>()
        val photos = ArrayList<Pair<Media, File>>()
        val order = ArrayList<File>()
        var n = 0
        for (m in items) {
            if (m.video) {
                val p = parts(m, s.segmentSec)
                val len = m.durationMs / p
                for (i in 0 until p) {
                    val f = File(dir, "statut_%02d.mp4".format(++n))
                    jobs.add(Job(m, i * len, if (i == p - 1) m.durationMs else (i + 1) * len, f))
                    order.add(f)
                }
            } else {
                val f = File(dir, "statut_%02d.jpg".format(++n))
                photos.add(m to f)
                order.add(f)
            }
        }
        val total = jobs.size + photos.size
        Thread {
            var err: String? = null
            photos.forEachIndexed { i, (m, f) ->
                if (cancelled) return@forEachIndexed
                main.post { onProgress(i.toFloat() / total, "Photo ${i + 1} / ${photos.size}") }
                try { photo(m, f) } catch (e: Exception) { err = "Photo « ${m.name} » : ${e.message}" }
            }
            main.post {
                if (err != null) { onDone(emptyList(), err); return@post }
                if (s.engine == 0 && Ff.available) x264All(jobs, photos.size, total, s, order, onProgress, onDone)
                else nextVideo(jobs, 0, photos.size, total, s, order, onProgress, onDone)
            }
        }.start()
    }

    private fun sec(ms: Long) = "%.3f".format(java.util.Locale.US, ms / 1000.0)

    /** Copie la vidéo choisie dans l'appli (FFmpeg lit un fichier ordinaire). */
    private fun local(m: Media, n: Int): File {
        val ext = m.name.substringAfterLast('.', "mp4").lowercase().take(5)
        val f = File(dir, "source_$n.$ext")
        ctx.contentResolver.openInputStream(m.uri)!!.use { i -> FileOutputStream(f).use { o -> i.copyTo(o, 1 shl 20) } }
        return f
    }

    /**
     * Moteur « Pure » : exactement la compression de la vidéo de référence (x264 preset medium, CRF 23,
     * débit plafonné à 3,8 Mb/s, tampon 5,7 Mb, mbtree désactivé, 1152 × 1920, 29,97 i/s, AAC 128 kb/s 44,1 kHz).
     */
    private fun x264All(
        jobs: List<Job>, doneBefore: Int, total: Int, s: Settings, order: List<File>,
        onProgress: (Float, String) -> Unit, onDone: (List<File>, String?) -> Unit,
    ) = Thread {
        val sources = HashMap<Uri, File>()
        for ((i, j) in jobs.withIndex()) {
            if (cancelled) { main.post { onDone(emptyList(), "Annulé.") }; return@Thread }
            val m = j.media
            val label = "Vidéo : statut ${i + 1} / ${jobs.size}"
            main.post { onProgress((doneBefore + i).toFloat() / total, "$label · préparation") }
            val src = try { sources.getOrPut(m.uri) { local(m, sources.size + 1) } } catch (e: Exception) {
                main.post { onDone(emptyList(), "« ${m.name} » : lecture impossible") }; return@Thread
            }
            val durMs = max(500L, j.endMs - j.startMs)
            val (w, h) = if (s.exactFrame) (if (m.width == 0 || m.width <= m.height) 1152 to 1920 else 1920 to 1152)
                else outSize(m, s.longSide).let { if (it.first > 0) it else (1080 to 1920) }
            val fps = if (s.fps == 30) "30000/1001" else s.fps.toString()
            val vivid = if (s.vivid) ",eq=contrast=1.08:saturation=1.1" else ""
            val tonemap = "zscale=t=linear:npl=100,format=gbrpf32le,zscale=p=bt709,tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv,format=yuv420p,"
            val maxrate = effectiveBitrate(s.bitrate, durMs) / 1000
            val prog = File(dir, "progression.txt")

            fun args(withTonemap: Boolean): Array<String> {
                val a = arrayListOf(
                    "-y", "-hide_banner", "-nostdin",
                    "-ss", sec(j.startMs), "-t", sec(durMs), "-i", src.absolutePath,
                    // Comme Pure : agrandir sans déformer jusqu'à remplir 1152 × 1920, puis recadrer au centre.
                    "-vf", (if (withTonemap) tonemap else "") +
                        (if (s.exactFrame) "scale=$w:$h:force_original_aspect_ratio=increase:flags=bicubic,crop=$w:$h"
                        else "scale=$w:$h:flags=bicubic") + ",setsar=1,fps=$fps$vivid",
                    "-c:v", "libx264", "-preset", "medium", "-crf", "23",
                    "-maxrate", "${maxrate}k", "-bufsize", "${maxrate * 3 / 2}k",
                    "-x264-params", if (s.exactFrame) "mbtree=0" else "mbtree=0:keyint=${s.keyframeSec * 30}",
                    "-profile:v", "high", "-level", "4.2", "-pix_fmt", "yuv420p",
                    "-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709",
                    "-c:a", "aac", "-b:a", "128k", "-ar", "44100", "-ac", "2",
                    "-movflags", "+faststart", "-progress", prog.absolutePath, j.out.absolutePath,
                )
                return a.toTypedArray()
            }

            val running = java.util.concurrent.atomic.AtomicBoolean(true)
            val poll = Thread {
                while (running.get()) {
                    val t = runCatching { prog.readLines().lastOrNull { it.startsWith("out_time_us=") || it.startsWith("out_time_ms=") } }
                        .getOrNull()?.substringAfter('=')?.toLongOrNull() ?: 0L
                    val p = min(1f, t / 1000f / durMs)
                    main.post { if (!cancelled) onProgress((doneBefore + i + p) / total, "$label · ${(p * 100).toInt()} %") }
                    try { Thread.sleep(400) } catch (e: InterruptedException) { break }
                }
            }
            prog.delete(); poll.start()
            var err = Ff.run(args(m.hdr))
            if (err != null && m.hdr && !cancelled) { prog.delete(); err = Ff.run(args(false)) }
            running.set(false); poll.interrupt()
            if (err != null) {
                main.post { onDone(emptyList(), if (cancelled) "Annulé." else "« ${m.name} » : $err") }
                return@Thread
            }
        }
        sources.values.forEach { it.delete() }
        main.post { onProgress(1f, "Terminé"); onDone(order.filter { it.exists() && it.length() > 0 }, null) }
    }.start()

    fun cancel() {
        cancelled = true
        runCatching { transformer?.cancel() }
        Ff.cancel()
    }

    private fun photo(m: Media, out: File) {
        val src = ImageDecoder.createSource(ctx.contentResolver, m.uri)
        val bmp = ImageDecoder.decodeBitmap(src) { dec, info, _ ->
            dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width; val h = info.size.height
            val k = min(1.0, MAX_PHOTO_SIDE.toDouble() / max(w, h))
            if (k < 1.0) dec.setTargetSize((w * k).roundToInt(), (h * k).roundToInt())
        }
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        bmp.recycle()
    }

    private fun nextVideo(
        jobs: List<Job>, i: Int, doneBefore: Int, total: Int, s: Settings, order: List<File>,
        onProgress: (Float, String) -> Unit, onDone: (List<File>, String?) -> Unit,
    ) {
        if (cancelled) { onDone(emptyList(), "Annulé."); return }
        if (i >= jobs.size) { onProgress(1f, "Terminé"); onDone(order.filter { it.exists() && it.length() > 0 }, null); return }
        val j = jobs[i]
        val m = j.media
        val bitrate = effectiveBitrate(s.bitrate, j.endMs - j.startMs)

        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(j.startMs)
            .setEndPositionMs(j.endMs)
            .build()
        val item = MediaItem.Builder().setUri(m.uri).setClippingConfiguration(clip).build()

        val video = ArrayList<Effect>()
        val (w, h) = outSize(m, s.longSide)
        video.add(if (w > 0) Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT) else Presentation.createForHeight(s.longSide))
        video.add(FrameDropEffect.createDefaultFrameDropEffect(s.fps.toFloat()))
        if (s.vivid) {
            video.add(Contrast(0.08f))
            video.add(HslAdjustment.Builder().adjustSaturation(10f).build())
        }
        val edited = EditedMediaItem.Builder(item).setEffects(Effects(listOf<AudioProcessor>(), video)).build()
        val composition = Composition.Builder(listOf(EditedMediaItemSequence(listOf(edited))))
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

        val enc = VideoEncoderSettings.Builder()
            .setBitrate(bitrate)
            .setBitrateMode(if (s.vbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            .setiFrameIntervalSeconds(s.keyframeSec.toFloat())
        if (s.high) enc.setEncodingProfileLevel(MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
        val encoders = DefaultEncoderFactory.Builder(ctx)
            .setRequestedVideoEncoderSettings(enc.build())
            .setEnableFallback(true)
            .build()

        val label = "Vidéo : statut ${i + 1} / ${jobs.size}"
        val holder = ProgressHolder()
        val t = Transformer.Builder(ctx)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setEncoderFactory(encoders)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    transformer = null
                    nextVideo(jobs, i + 1, doneBefore, total, s, order, onProgress, onDone)
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    transformer = null
                    if (cancelled) onDone(emptyList(), "Annulé.")
                    else onDone(emptyList(), "« ${m.name} » : ${exportException.errorCodeName}")
                }
            })
            .build()
        transformer = t
        t.start(composition, j.out.absolutePath)

        val tick = object : Runnable {
            override fun run() {
                if (transformer !== t) return
                val p = if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) holder.progress / 100f else 0f
                onProgress((doneBefore + i + p) / total, label)
                main.postDelayed(this, 250)
            }
        }
        main.post(tick)
    }
}
