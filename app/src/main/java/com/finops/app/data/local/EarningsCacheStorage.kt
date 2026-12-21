package com.finops.app.data.local

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** Stockage brut (texte JSON) du cache du calendrier des résultats ; abstrait pour les tests. */
interface EarningsCacheStorage {
    fun read(): String?
    fun write(text: String)
}

/** Fichier du dossier cache de l'application : hors sauvegarde Android, effaçable par le système sans perte. */
@Singleton
class FileEarningsCacheStorage @Inject constructor(@ApplicationContext context: Context) : EarningsCacheStorage {
    private val file = File(context.cacheDir, "earnings_calendar.json")

    override fun read(): String? = file.takeIf { it.exists() }?.runCatching { readText() }?.getOrNull()

    /** Écriture atomique : fichier temporaire puis renommage. */
    override fun write(text: String) {
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }
}
