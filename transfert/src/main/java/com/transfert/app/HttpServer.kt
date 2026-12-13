package com.transfert.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * Petit serveur web local : l'iPhone ouvre la page d'envoi dans Safari (même Wi-Fi ou partage de connexion)
 * et envoie ses fichiers d'origine morceau par morceau. L'interface de l'appli passe aussi par lui (127.0.0.1).
 */
class HttpServer(private val ctx: Context) {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile var lastClient = 0L
    val port: Int get() = server?.localPort ?: 0

    fun start() {
        if (server != null) return
        val ss = try { ServerSocket(8765) } catch (e: Exception) { ServerSocket(0) }
        server = ss
        Thread({
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                pool.execute { handle(s) }
            }
        }, "transfert-http").start()
    }

    fun stop() {
        runCatching { server?.close() }
        server = null
    }

    private class Req(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val input: InputStream, val remote: InetAddress)

    private fun handle(s: Socket) {
        s.use { sock ->
            runCatching {
                sock.soTimeout = 60_000
                sock.receiveBufferSize = 1 shl 20
                val input = BufferedInputStream(sock.getInputStream(), 1 shl 16)
                val out = sock.getOutputStream()
                val req = readRequest(input, sock.inetAddress) ?: return
                route(req, out)
                out.flush()
            }
        }
    }

    private fun readRequest(input: InputStream, remote: InetAddress): Req? {
        val head = ByteArrayOutputStream()
        var last4 = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            head.write(b)
            last4 = (last4 shl 8) or b
            if (last4 == 0x0D0A0D0A) break
            if (head.size() > 32 * 1024) return null
        }
        val lines = head.toString("ISO-8859-1").split("\r\n")
        val first = lines[0].split(" ")
        if (first.size < 2) return null
        val target = first[1]
        val path = target.substringBefore('?')
        val q = HashMap<String, String>()
        if (target.contains('?')) {
            for (p in target.substringAfter('?').split('&')) {
                if (p.isEmpty()) continue
                val k = URLDecoder.decode(p.substringBefore('='), "UTF-8")
                val v = URLDecoder.decode(p.substringAfter('=', ""), "UTF-8")
                q[k] = v
            }
        }
        val h = HashMap<String, String>()
        for (l in lines.drop(1)) {
            val i = l.indexOf(':')
            if (i > 0) h[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        return Req(first[0].uppercase(), path, q, h, input, remote)
    }

    private fun route(r: Req, out: OutputStream) {
        val local = r.remote.isLoopbackAddress
        if (!local) lastClient = System.currentTimeMillis()
        when {
            r.method == "OPTIONS" -> send(out, 204, "text/plain", ByteArray(0))
            r.path == "/" || r.path == "/index.html" -> asset(out, "index.html")
            r.path.startsWith("/app/") && local -> asset(out, "app/" + r.path.removePrefix("/app/").ifEmpty { "index.html" })
            r.path == "/ping" -> json(out, JSONObject().put("ok", true).put("name", android.os.Build.MODEL))
            r.path == "/status" -> {
                val rec = Saver.get(r.query["id"] ?: "")
                json(out, JSONObject().put("written", rec?.written ?: 0).put("done", rec?.done ?: false))
            }
            r.path == "/chunk" && r.method == "POST" -> chunk(r, out)
            r.path == "/events" && local -> json(out, Saver.json().put("lastClient", lastClient).put("now", System.currentTimeMillis()))
            r.path == "/clear" && local -> { Saver.clearDone(); json(out, JSONObject().put("ok", true)) }
            r.path == "/addresses" && local -> json(out, JSONObject().put("port", port).put("list", addresses()))
            r.path == "/qr" && local -> qr(out, r.query["d"] ?: "", (r.query["s"] ?: "600").toIntOrNull() ?: 600)
            else -> send(out, 404, "text/plain", "introuvable".toByteArray())
        }
    }

    private fun chunk(r: Req, out: OutputStream) {
        val id = r.query["id"].orEmpty()
        val size = r.query["size"]?.toLongOrNull() ?: -1
        val off = r.query["off"]?.toLongOrNull() ?: -1
        val len = r.headers["content-length"]?.toLongOrNull() ?: -1
        if (id.isEmpty() || size < 0 || off < 0 || len < 0) { json(out, JSONObject().put("error", "requête invalide"), 400); return }
        val rec = Saver.begin(id, r.query["name"].orEmpty(), size, r.query["type"].orEmpty(), r.query["mtime"]?.toLongOrNull() ?: 0)
        val ok = try {
            Saver.write(rec, off, r.input, len)
        } catch (e: Exception) {
            rec.error = e.message ?: "erreur d'écriture"
            false
        }
        if (ok) rec.error = ""
        val body = JSONObject().put("written", rec.written).put("done", rec.done)
        json(out, body, if (ok) 200 else 409)
    }

    private fun asset(out: OutputStream, name: String) {
        val bytes = try { ctx.assets.open(name).use { it.readBytes() } } catch (e: Exception) {
            send(out, 404, "text/plain", "introuvable".toByteArray()); return
        }
        val type = when (name.substringAfterLast('.')) {
            "html" -> "text/html; charset=utf-8"
            "js" -> "application/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "png" -> "image/png"
            "svg" -> "image/svg+xml"
            else -> "application/octet-stream"
        }
        send(out, 200, type, bytes)
    }

    private fun qr(out: OutputStream, data: String, size: Int) {
        val m = QRCodeWriter().encode(data, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1, EncodeHintType.CHARACTER_SET to "UTF-8"))
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m[x, y]) Color.BLACK else Color.WHITE
        val bmp = Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
        val bo = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bo)
        send(out, 200, "image/png", bo.toByteArray())
    }

    private fun json(out: OutputStream, o: JSONObject, code: Int = 200) =
        send(out, code, "application/json; charset=utf-8", o.toString().toByteArray())

    private fun send(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val reason = when (code) { 200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"; 404 -> "Not Found"; 409 -> "Conflict"; else -> "OK" }
        val h = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $type\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
            "Access-Control-Allow-Headers: *\r\n" +
            "Access-Control-Allow-Private-Network: true\r\n" +
            "Connection: close\r\n\r\n"
        out.write(h.toByteArray(Charsets.ISO_8859_1))
        out.write(body)
    }

    companion object {
        /** Adresses IPv4 du téléphone (Wi-Fi, partage de connexion…), avec le nom de l'interface. */
        fun addresses(): JSONArray {
            val a = JSONArray()
            runCatching {
                for (ni in NetworkInterface.getNetworkInterfaces()) {
                    if (!ni.isUp || ni.isLoopback) continue
                    for (ad in ni.inetAddresses) {
                        if (ad is Inet4Address && !ad.isLoopbackAddress) {
                            a.put(JSONObject().put("name", ni.name).put("ip", ad.hostAddress))
                        }
                    }
                }
            }
            return a
        }
    }
}
