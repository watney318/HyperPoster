package com.hyper.poster.ipc

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import com.hyper.poster.HyperPosterEngineHub

/**
 * Debug-only read-only status provider for instant `adb shell content call` inspection.
 */
class HyperPosterStatusProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        when (method) {
            "import_file" -> {
                val path = arg?.trim().orEmpty()
                val res = com.hyper.poster.library.PosterLibraryRepository.importFromFile(
                    java.io.File(path),
                    forcedId = extras?.getString("id"),
                    activateImmediately = extras?.getBoolean("activate", false) ?: false,
                )
                return Bundle().apply {
                    putBoolean("ok", res.isSuccess)
                    putString("detail", res.getOrNull()?.let { "${it.id}:${it.name}:${it.subtitle}" }
                        ?: res.exceptionOrNull()?.message.orEmpty())
                }
            }
            "select" -> {
                val ok = arg?.let { com.hyper.poster.library.PosterLibraryRepository.selectPoster(it) } ?: false
                return Bundle().apply { putBoolean("ok", ok) }
            }
            "list" -> {
                val list = com.hyper.poster.library.PosterLibraryRepository.items.value
                    .joinToString("\n") { "${it.id} | ${it.name} | ${it.subtitle}" }
                return Bundle().apply {
                    putString("active", com.hyper.poster.library.PosterLibraryRepository.activeId.value)
                    putString("items", list)
                }
            }
        }
        val d = HyperPosterEngineHub.diagnostics.value
        return Bundle().apply {
            putString("json", HyperPosterEngineHub.buildStatusJson())
            putString("logs", d.recentLogs.takeLast(15).joinToString("\n"))
            putString("activePoster", com.hyper.poster.library.PosterLibraryRepository.activeId.value)
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
