package com.statuthd.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import android.graphics.Color
import android.text.SpannableString
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.TextOverlay
import androidx.media3.effect.TextureOverlay
import com.google.common.collect.ImmutableList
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
class Media(val uri: Uri, val name: String, val video: Boolean, val durationMs: Long, val width: Int, val height: Int)

/** Réglages de préparation. */
class Settings(val shortSide: Int, val segmentSec: Int)

/**
 * Prépare les vidéos et photos au format que WhatsApp accepte pour les statuts sans les recompresser fortement :
 * H.264 + AAC en MP4, 720p (ou 1080p), 30 images/s, débit calculé pour rester sous ~15 Mo par statut,
 * découpage en parts égales de 30 / 60 / 90 s maximum. Photos : JPEG haute qualité, 1920 px max.
 */
class Prep(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val dir = File(ctx.cacheDir, "statuts")
    private var transformer: Transformer? = null
    @Volatile private var cancelled = false

    private class Job(val media: Media, val startMs: Long, val endMs: Long, val out: File,
                      val shortSide: Int = 0, val bitrate: Int = 0, val label: String = "")

    companion object {
        /** Taille maximale visée par statut vidéo (WhatsApp refuse / recompresse au-delà). */
        const val MAX_BYTES = 15L * 1024 * 1024
        const val MAX_PHOTO_SIDE = 1920
        /** Débit vidéo des statuts (gagnant du mode test : version A). */
        const val STATUS_BITRATE = 1_200_000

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
                Media(uri, name, true, d, w, h)
            } finally { runCatching { r.release() } }
        }.getOrNull()

        /** Nombre de statuts produits par une vidéo (découpage en parts égales). */
        fun parts(m: Media, segmentSec: Int): Int =
            if (!m.video) 1 else max(1, ceil(m.durationMs / (segmentSec * 1000.0) - 0.02).toInt())
    }

    /**
     * Lance la préparation. [onProgress] (0..1, texte) et [onDone] (fichiers prêts, ou message d'erreur)
     * sont appelés sur le fil principal.
     */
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
        // Photos d'abord (rapides), en arrière-plan.
        Thread {
            var err: String? = null
            photos.forEachIndexed { i, (m, f) ->
                if (cancelled) return@forEachIndexed
                main.post { onProgress(i.toFloat() / total, "Photo ${i + 1} / ${photos.size}") }
                try { photo(m, f) } catch (e: Exception) { err = "Photo « ${m.name} » : ${e.message}" }
            }
            main.post {
                if (err != null) { onDone(emptyList(), err); return@post }
                nextVideo(jobs, 0, photos.size, total, s, order, onProgress, onDone)
            }
        }.start()
    }

    /** Variantes du mode test : (petit côté, débit vidéo, étiquette incrustée). */
    val variants = listOf(
        Triple(720, 1_200_000, "A · 720p · 1,2 Mb/s"),
        Triple(720, 1_600_000, "B · 720p · 1,6 Mb/s"),
        Triple(720, 2_200_000, "C · 720p · 2,2 Mb/s"),
        Triple(720, 3_500_000, "D · 720p · 3,5 Mb/s"),
        Triple(540, 1_200_000, "E · 540p · 1,2 Mb/s"),
    )

    /** Mode test : 10 s de la vidéo, encodées en plusieurs variantes marquées A, B, C… */
    fun runTest(m: Media, onProgress: (Float, String) -> Unit, onDone: (List<File>, String?) -> Unit) {
        cancelled = false
        dir.deleteRecursively(); dir.mkdirs()
        val start = if (m.durationMs > 14_000) (m.durationMs / 2 - 5_000) else 0L
        val end = min(m.durationMs, start + 10_000)
        val jobs = variants.mapIndexed { i, (side, rate, label) ->
            Job(m, start, end, File(dir, "test_${'A' + i}.mp4"), side, rate, label)
        }
        nextVideo(jobs, 0, 0, jobs.size, Settings(720, 30), jobs.map { it.out }, onProgress, onDone)
    }

    fun cancel() {
        cancelled = true
        runCatching { transformer?.cancel() }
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

    /** Grande étiquette blanche en haut de l'image (« A · 720p · 1,2 Mb/s ») pour reconnaître chaque version. */
    private fun labelEffect(text: String): Effect {
        val sp = SpannableString(text)
        sp.setSpan(ForegroundColorSpan(Color.WHITE), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sp.setSpan(AbsoluteSizeSpan(64), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sp.setSpan(BackgroundColorSpan(Color.argb(170, 0, 0, 0)), 0, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val settings = OverlaySettings.Builder().setBackgroundFrameAnchor(0f, 0.8f).build()
        val overlay = TextOverlay.createStaticTextOverlay(sp, settings)
        return OverlayEffect(ImmutableList.of<TextureOverlay>(overlay))
    }

    /** Redimensionne pour que le petit côté fasse [shortSide] pixels, en gardant les proportions. */
    private fun presentation(m: Media, shortSide: Int): Presentation {
        if (m.width <= 0 || m.height <= 0) return Presentation.createForHeight(shortSide)
        val k = shortSide.toDouble() / min(m.width, m.height)
        val w = (m.width * k).roundToInt().let { it - it % 2 }
        val h = (m.height * k).roundToInt().let { it - it % 2 }
        return Presentation.createForWidthAndHeight(w, h, Presentation.LAYOUT_SCALE_TO_FIT)
    }

    private fun nextVideo(
        jobs: List<Job>, i: Int, doneBefore: Int, total: Int, s: Settings, order: List<File>,
        onProgress: (Float, String) -> Unit, onDone: (List<File>, String?) -> Unit,
    ) {
        if (cancelled) { onDone(emptyList(), "Annulé."); return }
        if (i >= jobs.size) { onProgress(1f, "Terminé"); onDone(order.filter { it.exists() && it.length() > 0 }, null); return }
        val j = jobs[i]
        val durMs = max(1000L, j.endMs - j.startMs)
        val m = j.media
        val srcShort = if (m.width > 0 && m.height > 0) min(m.width, m.height) else s.shortSide
        val shortSide = min(if (j.shortSide > 0) j.shortSide else s.shortSide, srcShort).let { it - it % 2 }
        // Débit vidéo : le plus haut possible sans dépasser ~15 Mo pour ce statut (audio 128 kb/s déduit).
        val budget = (MAX_BYTES * 8 * 1000 / durMs - 160_000).toInt()
        // Débit retenu après les tests sur les statuts : 1,2 Mb/s en 720p, que WhatsApp laisse passer net.
        val bitrate = if (j.bitrate > 0) j.bitrate else min(STATUS_BITRATE, max(900_000, budget))

        val clip = MediaItem.ClippingConfiguration.Builder()
            .setStartPositionMs(j.startMs)
            .setEndPositionMs(j.endMs)
            .build()
        val item = MediaItem.Builder().setUri(m.uri).setClippingConfiguration(clip).build()
        val effects = Effects(
            listOf<AudioProcessor>(),
            ArrayList<Effect>().apply {
                add(presentation(m, shortSide))
                add(FrameDropEffect.createDefaultFrameDropEffect(30f))
                if (j.label.isNotEmpty()) add(labelEffect(j.label))
            },
        )
        val edited = EditedMediaItem.Builder(item).setEffects(effects).build()
        val composition = Composition.Builder(listOf(EditedMediaItemSequence(listOf(edited))))
            .setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL)
            .build()

        val encoders = DefaultEncoderFactory.Builder(ctx)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
            .setEnableFallback(true)
            .build()

        val label = if (j.label.isNotEmpty()) "Test : version ${j.label.substringBefore(' ')}" else "Vidéo : statut ${i + 1} / ${jobs.size}"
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
