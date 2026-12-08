package com.titanplayer.core

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import java.io.File

class LibraryStore(val root: File) {
    private val pretty: Gson = GsonBuilder().setPrettyPrinting().create()
    private val compact: Gson = Gson()

    private val ioLock = Any()

    init {
        root.mkdirs()
    }

    fun hasSources(): Boolean {
        val file = File(root, "library.json")
        if (!file.exists()) return false
        return load().sourceList().isNotEmpty()
    }

    fun load(): Library = synchronized(ioLock) {
        val file = File(root, "library.json")
        val data = try {
            if (!file.exists()) {
                Library()
            } else {
                file.bufferedReader().use { pretty.fromJson(it, Library::class.java) } ?: Library()
            }
        } catch (_: Exception) {
            Library()
        }
        data.ready()
        data
    }

    fun save(data: Library) = synchronized(ioLock) {
        data.ready()
        val file = File(root, "library.json")
        val temp = File(root, "library.json.tmp")
        temp.bufferedWriter().use { pretty.toJson(data, it) }
        replaceFile(temp, file)
    }

    fun loadCatalog(sourceId: String): SourceCatalog? {
        val file = File(root, "catalog-$sourceId.json")
        return try {
            if (!file.exists()) {
                null
            } else {
                file.bufferedReader().use { compact.fromJson(it, SourceCatalog::class.java) }?.also {
                    it.channelList()
                    it.movieList()
                    it.seriesList()
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun saveCatalog(catalog: SourceCatalog) {
        val id = catalog.sourceId.orEmpty()
        if (id.isEmpty()) return
        val file = File(root, "catalog-$id.json")
        val temp = File(root, "catalog-$id.json.tmp")
        temp.bufferedWriter().use { compact.toJson(catalog, it) }
        replaceFile(temp, file)
    }

    private fun replaceFile(temp: File, target: File) {
        if (temp.renameTo(target)) return
        temp.inputStream().use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        temp.delete()
    }
}
