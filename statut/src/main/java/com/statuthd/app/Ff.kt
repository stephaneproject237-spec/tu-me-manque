package com.statuthd.app

/**
 * Accès à FFmpeg (x264) embarqué. Appelé par réflexion pour fonctionner quel que soit le nom de paquet
 * de la bibliothèque FFmpegKit (version d'origine ou version maintenue).
 */
object Ff {
    private val kit: Class<*>? by lazy {
        listOf("com.arthenica.ffmpegkit.FFmpegKit", "com.antonkarpenko.ffmpegkit.FFmpegKit")
            .firstNotNullOfOrNull { runCatching { Class.forName(it) }.getOrNull() }
    }

    val available: Boolean get() = kit != null

    /** Lance une commande FFmpeg (bloquant). Renvoie null si tout va bien, sinon la fin du journal d'erreur. */
    fun run(args: Array<String>): String? {
        val k = kit ?: return "FFmpeg absent de l'appli"
        val session = k.getMethod("executeWithArguments", Array<String>::class.java).invoke(null, args as Any)
            ?: return "FFmpeg n'a pas démarré"
        val rc = runCatching { session.javaClass.getMethod("getReturnCode").invoke(session) }.getOrNull()
        val ok = rc != null && runCatching { rc.javaClass.getMethod("isValueSuccess").invoke(rc) as Boolean }.getOrDefault(false)
        if (ok) return null
        val cancel = rc != null && runCatching { rc.javaClass.getMethod("isValueCancel").invoke(rc) as Boolean }.getOrDefault(false)
        if (cancel) return "Annulé."
        val log = runCatching { session.javaClass.getMethod("getAllLogsAsString").invoke(session) as String }
            .recoverCatching { session.javaClass.getMethod("getOutput").invoke(session) as String }
            .getOrDefault("")
        return log.trim().lines().takeLast(3).joinToString(" ").take(300).ifEmpty { "erreur FFmpeg" }
    }

    fun cancel() {
        runCatching { kit?.getMethod("cancel")?.invoke(null) }
    }
}
