package com.fusionav.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer

/**
 * Assemble la piste vidéo d'un fichier et la piste audio d'un autre dans un MP4,
 * en copiant les données telles quelles (aucune recompression, aucune perte).
 */
object Merger {
    class Info(val durationUs: Long, val label: String)

    private fun track(ex: MediaExtractor, prefix: String): Int {
        for (i in 0 until ex.trackCount) {
            if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) return i
        }
        return -1
    }

    /** Durée et description d'un fichier (vidéo ou audio), ou null s'il n'a pas la piste voulue. */
    fun probe(ctx: Context, uri: Uri, video: Boolean): Info? = runCatching {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, uri, null)
            val t = track(ex, if (video) "video/" else "audio/")
            if (t < 0) return@runCatching null
            val f = ex.getTrackFormat(t)
            val d = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            val label = if (video) {
                val w = f.getInteger(MediaFormat.KEY_WIDTH); val h = f.getInteger(MediaFormat.KEY_HEIGHT)
                "${w}×${h} · " + mime.removePrefix("video/").uppercase()
            } else {
                val sr = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 0
                val ch = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 0
                mime.removePrefix("audio/").replace("mp4a-latm", "AAC").uppercase() + (if (sr > 0) " · ${sr / 1000.0} kHz" else "") + (if (ch == 2) " · stéréo" else if (ch == 1) " · mono" else "")
            }
            Info(d, label)
        } finally { ex.release() }
    }.getOrNull()

    /**
     * [offsetUs] > 0 : le son commence plus tard ; < 0 : le début du son est coupé.
     * Le son est arrêté à la fin de la vidéo. [progress] reçoit 0..1. Lève une exception en cas d'échec.
     */
    fun merge(ctx: Context, video: Uri, audio: Uri, offsetUs: Long, out: File, progress: (Float) -> Unit) {
        val vEx = MediaExtractor(); val aEx = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            vEx.setDataSource(ctx, video, null)
            aEx.setDataSource(ctx, audio, null)
            val vt = track(vEx, "video/"); val at = track(aEx, "audio/")
            require(vt >= 0) { "Aucune piste vidéo dans le fichier vidéo" }
            require(at >= 0) { "Aucune piste audio dans le fichier audio" }
            vEx.selectTrack(vt); aEx.selectTrack(at)
            val vf = vEx.getTrackFormat(vt); val af = aEx.getTrackFormat(at)
            val vDur = if (vf.containsKey(MediaFormat.KEY_DURATION)) vf.getLong(MediaFormat.KEY_DURATION) else Long.MAX_VALUE

            val m = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            if (vf.containsKey(MediaFormat.KEY_ROTATION)) m.setOrientationHint(vf.getInteger(MediaFormat.KEY_ROTATION))
            val mv = m.addTrack(vf)
            val ma = try { m.addTrack(af) } catch (e: Exception) {
                throw IllegalArgumentException("Ce format audio ne peut pas aller dans un MP4. Utilise un fichier AAC, M4A ou Opus.")
            }
            m.start()

            val size = maxOf(
                if (vf.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) vf.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0,
                if (af.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) af.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0,
                8 shl 20,
            )
            val buf = ByteBuffer.allocateDirect(size)
            val info = MediaCodec.BufferInfo()

            // Les deux pistes sont écrites en alternance, dans l'ordre du temps (fichier bien entrelacé).
            var vDone = false; var aDone = false
            var lastV = 0L
            while (!vDone || !aDone) {
                val vt0 = if (vDone) Long.MAX_VALUE else vEx.sampleTime
                val at0 = if (aDone) Long.MAX_VALUE else aEx.sampleTime.let { if (it < 0) Long.MAX_VALUE else it + offsetUs }
                if (!vDone && vt0 < 0) { vDone = true; continue }
                if (vt0 <= at0) {
                    buf.clear()
                    val n = vEx.readSampleData(buf, 0)
                    if (n < 0) { vDone = true; continue }
                    info.set(0, n, vt0, if (vEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    m.writeSampleData(mv, buf, info)
                    lastV = vt0
                    if (vDur != Long.MAX_VALUE && vDur > 0) progress((vt0.toFloat() / vDur).coerceIn(0f, 1f))
                    vEx.advance()
                } else {
                    if (at0 == Long.MAX_VALUE) { aDone = true; continue }
                    if (vDur != Long.MAX_VALUE && at0 > vDur) { aDone = true; continue }   // son plus long que le film : coupé
                    buf.clear()
                    val n = aEx.readSampleData(buf, 0)
                    if (n < 0) { aDone = true; continue }
                    if (at0 >= 0) {
                        info.set(0, n, at0, if (aEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        m.writeSampleData(ma, buf, info)
                    }
                    aEx.advance()
                }
            }
            m.stop()
            progress(1f)
        } finally {
            runCatching { muxer?.release() }
            vEx.release(); aEx.release()
        }
    }
}
