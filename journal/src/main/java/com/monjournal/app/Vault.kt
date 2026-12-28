package com.monjournal.app

import android.content.Context
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Coffre du journal. Tout est chiffré en AES-256-GCM avec une clé aléatoire K :
 *  - K est protégée par le mot de passe (PBKDF2) sur le téléphone et dans la sauvegarde (cle_mdp) ;
 *  - une copie de secours de K (cle_secours) est rangée dans le dossier privé Google Drive de l'appli, pour pouvoir
 *    choisir un nouveau mot de passe avec son compte Gmail en cas d'oubli.
 * Le journal (journal.enc) et chaque fichier joint (media/…) sont chiffrés séparément.
 */
object Vault {
    private const val ITER = 120_000
    private val rnd = SecureRandom()
    lateinit var root: File
    private lateinit var app: Context
    @Volatile private var key: ByteArray? = null
    private var cache: JSONArray? = null

    val media: File get() = File(root, "media").apply { mkdirs() }
    val journalFile: File get() = File(root, "journal.enc")
    val unlocked: Boolean get() = key != null

    fun init(c: Context) {
        app = c.applicationContext
        root = File(app.filesDir, "journal").apply { mkdirs() }
    }

    private val prefs get() = app.getSharedPreferences("coffre", Context.MODE_PRIVATE)

    fun hasPassword() = prefs.contains("cle")

    /** Clé K protégée par le mot de passe : sel(16) + iv(12) + chiffré. */
    fun wrappedKey(): ByteArray? = prefs.getString("cle", null)?.let { Base64.decode(it, Base64.NO_WRAP) }

    fun rawKey(): ByteArray? = key?.copyOf()

    // ---------------- mot de passe ----------------

    private fun derive(pw: String, salt: ByteArray): ByteArray {
        val f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return f.generateSecret(PBEKeySpec(pw.toCharArray(), salt, ITER, 256)).encoded
    }

    fun wrap(k: ByteArray, pw: String): ByteArray {
        val salt = ByteArray(16).also { rnd.nextBytes(it) }
        return salt + seal(derive(pw, salt), k)
    }

    /** Renvoie K si le mot de passe ouvre ce paquet, sinon null. */
    fun unwrap(wrapped: ByteArray, pw: String): ByteArray? = runCatching {
        open(derive(pw, wrapped.copyOfRange(0, 16)), wrapped.copyOfRange(16, wrapped.size))
    }.getOrNull()

    @Synchronized fun create(pw: String) {
        val k = ByteArray(32).also { rnd.nextBytes(it) }
        install(k, pw)
        if (!journalFile.exists()) save(JSONArray())
    }

    @Synchronized fun unlock(pw: String): Boolean {
        val w = wrappedKey() ?: return false
        val k = unwrap(w, pw) ?: return false
        key = k; cache = null
        return true
    }

    /** Installe une clé (nouvelle, restaurée ou récupérée via Gmail) avec un mot de passe. */
    @Synchronized fun install(k: ByteArray, pw: String) {
        prefs.edit().putString("cle", Base64.encodeToString(wrap(k, pw), Base64.NO_WRAP)).apply()
        key = k; cache = null
    }

    /** Installe un paquet clé déjà protégé (restauration) puis l'ouvre avec le mot de passe. */
    @Synchronized fun installWrapped(w: ByteArray, pw: String): Boolean {
        val k = unwrap(w, pw) ?: return false
        prefs.edit().putString("cle", Base64.encodeToString(w, Base64.NO_WRAP)).apply()
        key = k; cache = null
        return true
    }

    @Synchronized fun changePassword(old: String, new: String): Boolean {
        val w = wrappedKey() ?: return false
        val k = unwrap(w, old) ?: return false
        install(k, new)
        return true
    }

    @Synchronized fun lock() { key = null; cache = null }

    // ---------------- chiffrement ----------------

    private fun seal(k: ByteArray, data: ByteArray): ByteArray {
        val iv = ByteArray(12).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, iv))
        return iv + c.doFinal(data)
    }

    private fun open(k: ByteArray, blob: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(k, "AES"), GCMParameterSpec(128, blob, 0, 12))
        return c.doFinal(blob, 12, blob.size - 12)
    }

    fun encrypt(data: ByteArray): ByteArray = seal(key ?: error("journal verrouillé"), data)
    fun decrypt(blob: ByteArray): ByteArray = open(key ?: error("journal verrouillé"), blob)

    // ---------------- entrées ----------------

    @Synchronized fun entries(): JSONArray {
        cache?.let { return it }
        val a = if (journalFile.exists()) JSONArray(String(decrypt(journalFile.readBytes()), Charsets.UTF_8)) else JSONArray()
        cache = a
        return a
    }

    @Synchronized fun save(a: JSONArray) {
        val tmp = File(root, "journal.tmp")
        tmp.writeBytes(encrypt(a.toString().toByteArray(Charsets.UTF_8)))
        tmp.renameTo(journalFile)
        cache = a
    }

    @Synchronized fun add(e: JSONObject): JSONObject {
        val a = entries()
        a.put(e)
        save(a)
        return e
    }

    @Synchronized fun remove(id: String) {
        val a = entries()
        val b = JSONArray()
        for (i in 0 until a.length()) {
            val e = a.getJSONObject(i)
            if (e.optString("id") == id) {
                e.optString("media").takeIf { it.isNotEmpty() }?.let { File(media, it).delete() }
            } else b.put(e)
        }
        save(b)
    }

    /** Modifie le texte d'un message ; renvoie l'entrée modifiée ou null. */
    @Synchronized fun update(id: String, text: String): JSONObject? {
        val a = entries()
        for (i in 0 until a.length()) {
            val e = a.getJSONObject(i)
            if (e.optString("id") == id) {
                e.put("text", text).put("edited", System.currentTimeMillis())
                save(a)
                return e
            }
        }
        return null
    }

    fun newId(): String = System.currentTimeMillis().toString(36) + "-" + ByteArray(4).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }

    /** Enregistre un fichier joint chiffré ; renvoie son nom dans le dossier media. */
    fun storeMedia(bytes: ByteArray, ext: String): String {
        val name = newId() + "." + ext.lowercase().filter { it.isLetterOrDigit() }.take(6).ifEmpty { "bin" }
        File(media, name).writeBytes(encrypt(bytes))
        return name
    }

    fun readMedia(name: String): ByteArray? {
        val f = File(media, File(name).name)
        if (!f.exists()) return null
        return runCatching { decrypt(f.readBytes()) }.getOrNull()
    }
}
