package com.monjournal.app

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Dossier privé de l'appli dans Google Drive (« appDataFolder ») : invisible dans Drive, réservé à Mon Journal.
 * Fichiers : cle_mdp.bin, cle_secours.bin, journal.enc, m_<fichier joint>.
 */
class Drive(private val token: String) {
    class Remote(val id: String, val size: Long)

    private fun conn(url: String, method: String = "GET"): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 15000
        c.readTimeout = 60000
        c.setRequestProperty("Authorization", "Bearer $token")
        return c
    }

    private fun HttpURLConnection.body(): ByteArray {
        val code = responseCode
        if (code !in 200..299) {
            val err = runCatching { errorStream?.readBytes()?.toString(Charsets.UTF_8) }.getOrNull() ?: ""
            disconnect()
            throw IOException("Drive $code ${err.take(160)}")
        }
        return inputStream.use { it.readBytes() }.also { disconnect() }
    }

    fun email(): String {
        val j = JSONObject(String(conn("https://www.googleapis.com/drive/v3/about?fields=user(emailAddress)").body()))
        return j.optJSONObject("user")?.optString("emailAddress") ?: ""
    }

    fun list(): Map<String, Remote> {
        val out = HashMap<String, Remote>()
        var page: String? = null
        do {
            val u = "https://www.googleapis.com/drive/v3/files?spaces=appDataFolder&pageSize=1000" +
                "&fields=" + URLEncoder.encode("nextPageToken,files(id,name,size)", "UTF-8") +
                (page?.let { "&pageToken=" + URLEncoder.encode(it, "UTF-8") } ?: "")
            val j = JSONObject(String(conn(u).body()))
            val files = j.optJSONArray("files")
            if (files != null) for (i in 0 until files.length()) {
                val f = files.getJSONObject(i)
                out[f.getString("name")] = Remote(f.getString("id"), f.optString("size", "0").toLongOrNull() ?: 0)
            }
            page = j.optString("nextPageToken").ifEmpty { null }
        } while (page != null)
        return out
    }

    fun download(id: String): ByteArray = conn("https://www.googleapis.com/drive/v3/files/$id?alt=media").body()

    /** Crée le fichier (ou remplace son contenu s'il existe déjà). */
    fun put(name: String, data: ByteArray, existing: Remote?) {
        if (existing != null) {
            // HttpURLConnection ne connaît pas PATCH : Google accepte POST + X-HTTP-Method-Override.
            val c = conn("https://www.googleapis.com/upload/drive/v3/files/${existing.id}?uploadType=media", "POST")
            c.setRequestProperty("X-HTTP-Method-Override", "PATCH")
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setFixedLengthStreamingMode(data.size)
            c.outputStream.use { it.write(data) }
            c.body()
            return
        }
        val boundary = "journal" + System.nanoTime()
        val meta = JSONObject().put("name", name).put("parents", org.json.JSONArray().put("appDataFolder")).toString()
        val bo = ByteArrayOutputStream()
        bo.write("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$meta\r\n--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray())
        bo.write(data)
        bo.write("\r\n--$boundary--\r\n".toByteArray())
        val c = conn("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart", "POST")
        c.doOutput = true
        c.setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
        c.setFixedLengthStreamingMode(bo.size())
        c.outputStream.use { bo.writeTo(it) }
        c.body()
    }

    // ---------------- sauvegarde / restauration ----------------

    /** Envoie ce qui manque : clés, journal, fichiers joints nouveaux. Renvoie le nombre de fichiers envoyés. */
    fun backup(): Int {
        val remote = list()
        var sent = 0
        Vault.wrappedKey()?.let { put("cle_mdp.bin", it, remote["cle_mdp.bin"]); sent++ }
        if (remote["cle_secours.bin"] == null) {
            val k = Vault.rawKey() ?: throw IOException("journal verrouillé")
            put("cle_secours.bin", Base64.encode(k, Base64.NO_WRAP), null); sent++
        }
        for (f in Vault.media.listFiles().orEmpty()) {
            val n = "m_" + f.name
            if (remote[n] == null) { put(n, f.readBytes(), null); sent++ }
        }
        if (Vault.journalFile.exists()) { put("journal.enc", Vault.journalFile.readBytes(), remote["journal.enc"]); sent++ }
        return sent
    }

    /** Une sauvegarde existe-t-elle sur ce compte ? */
    fun hasBackup(remote: Map<String, Remote> = list()) = remote["cle_mdp.bin"] != null && remote["journal.enc"] != null

    fun wrappedKey(remote: Map<String, Remote>): ByteArray? = remote["cle_mdp.bin"]?.let { download(it.id) }

    fun recoveryKey(remote: Map<String, Remote>): ByteArray? =
        remote["cle_secours.bin"]?.let { Base64.decode(download(it.id), Base64.NO_WRAP) }

    /** Télécharge le journal et les fichiers joints absents du téléphone. */
    fun pullData(remote: Map<String, Remote>, progress: (Int, Int) -> Unit) {
        val media = remote.keys.filter { it.startsWith("m_") }
        val total = media.size + 1
        remote["journal.enc"]?.let { r ->
            val tmp = File(Vault.root, "journal.tmp")
            tmp.writeBytes(download(r.id)); tmp.renameTo(Vault.journalFile)
        }
        progress(1, total)
        media.forEachIndexed { i, n ->
            val f = File(Vault.media, n.removePrefix("m_"))
            if (!f.exists()) f.writeBytes(download(remote.getValue(n).id))
            progress(i + 2, total)
        }
    }
}
