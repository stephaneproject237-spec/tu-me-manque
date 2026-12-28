package com.decoupe.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.FileDescriptor
import java.nio.ByteBuffer

/**
 * Découpe un film sans recompression : les images et le son sont recopiés tels quels.
 * Chaque partie commence sur une image clé (seul endroit où l'on peut couper sans réencoder),
 * la plus proche du point de coupe idéal : les parties sont égales à une ou deux secondes près.
 */
object Splitter {
    class Info(val durationUs: Long, val label: String, val sizeBytes: Long)

    private fun durationOf(ex: MediaExtractor): Long {
        var d = 0L
        for (i in 0 until ex.trackCount) {
            val f = ex.getTrackFormat(i)
            if (f.containsKey(MediaFormat.KEY_DURATION)) d = maxOf(d, f.getLong(MediaFormat.KEY_DURATION))
        }
        return d
    }

    private fun videoTrack(ex: MediaExtractor): Int =
        (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: -1

    /** Pistes à garder : la vidéo et tous les sons (plusieurs langues comprises). */
    private fun keptTracks(ex: MediaExtractor): List<Int> = (0 until ex.trackCount).filter {
        val m = ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME) ?: ""
        m.startsWith("video/") || m.startsWith("audio/")
    }

    fun probe(ctx: Context, uri: Uri, size: Long): Info? = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, uri, null)
            val v = videoTrack(ex); if (v < 0) return@runCatching null
            val f = ex.getTrackFormat(v)
            val audios = keptTracks(ex).size - 1
            val label = "${f.getInteger(MediaFormat.KEY_WIDTH)}×${f.getInteger(MediaFormat.KEY_HEIGHT)} · " +
                (f.getString(MediaFormat.KEY_MIME) ?: "").removePrefix("video/").uppercase() +
                (if (audios > 1) " · $audios pistes son" else if (audios == 1) " · son" else " · sans son")
            Info(durationOf(ex), label, size)
        } finally { ex.release() }
    }.getOrNull()

    /** Points de coupe (µs), calés sur les images clés : [0, c1, …, durée]. */
    fun cutPoints(ctx: Context, uri: Uri, parts: Int): List<Long> {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, uri, null)
            val v = videoTrack(ex); require(v >= 0) { "Pas de piste vidéo" }
            ex.selectTrack(v)
            val dur = durationOf(ex)
            val cuts = ArrayList<Long>(); cuts.add(0L)
            for (i in 1 until parts) {
                val target = dur * i / parts
                ex.seekTo(target, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val t = ex.sampleTime
                if (t > cuts.last() && t < dur) cuts.add(t)
            }
            cuts.add(dur)
            return cuts
        } finally { ex.release() }
    }

    /** Écrit la partie [startUs, endUs[ dans [out]. [progress] reçoit 0..1. */
    fun writePart(ctx: Context, uri: Uri, startUs: Long, endUs: Long, last: Boolean, out: FileDescriptor, progress: (Float) -> Unit) {
        val probe = MediaExtractor().apply { setDataSource(ctx, uri, null) }
        val tracks = keptTracks(probe)
        val vIndex = videoTrack(probe)
        val formats = tracks.map { probe.getTrackFormat(it) }
        probe.release()

        // Un lecteur par piste, pour écrire toutes les pistes dans l'ordre du temps.
        val exs = tracks.map { t ->
            MediaExtractor().apply {
                setDataSource(ctx, uri, null); selectTrack(t)
                seekTo(startUs, if (t == vIndex) MediaExtractor.SEEK_TO_CLOSEST_SYNC else MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
        }
        val muxer = MediaMuxer(out, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val vf = formats[tracks.indexOf(vIndex)]
            if (vf.containsKey(MediaFormat.KEY_ROTATION)) muxer.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION))
            val mt = formats.map { f ->
                try { muxer.addTrack(f) } catch (e: Exception) {
                    throw IllegalArgumentException("Une piste (" + (f.getString(MediaFormat.KEY_MIME) ?: "?") + ") ne peut pas aller dans un MP4.")
                }
            }
            muxer.start()
            var size = 8 shl 20
            for (f in formats) if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) size = maxOf(size, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
            val buf = ByteBuffer.allocateDirect(size)
            val info = MediaCodec.BufferInfo()
            val done = BooleanArray(exs.size)
            val span = (endUs - startUs).coerceAtLeast(1)
            var lastP = 0f
            while (true) {
                var k = -1; var best = Long.MAX_VALUE
                for (i in exs.indices) {
                    if (done[i]) continue
                    val t = exs[i].sampleTime
                    if (t < 0) { done[i] = true; continue }
                    if (t < best) { best = t; k = i }
                }
                if (k < 0) break
                val ex = exs[k]
                val isVideo = tracks[k] == vIndex
                val sync = ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                // Fin de la partie : pour la vidéo, à la première image clé après la limite.
                if (!last && best >= endUs && (!isVideo || sync)) { done[k] = true; continue }
                buf.clear()
                val n = ex.readSampleData(buf, 0)
                if (n < 0) { done[k] = true; continue }
                val pts = best - startUs
                if (pts >= 0) {
                    info.set(0, n, pts, if (sync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(mt[k], buf, info)
                }
                ex.advance()
                val p = (pts.toFloat() / span).coerceIn(0f, 1f)
                if (p - lastP > 0.005f) { lastP = p; progress(p) }
            }
            muxer.stop()
            progress(1f)
        } finally {
            runCatching { muxer.release() }
            exs.forEach { it.release() }
        }
    }
}
