package com.orion.emu.library

import android.content.Context
import coil.annotation.ExperimentalCoilApi
import coil.imageLoader
import java.io.File

/** Frees space taken by things Orion can fetch or make again. Games, saves, settings and sign-ins are never touched. */
object Cleanup {

    /** Folders in the cache that are only ever copies. Others may hold work in progress, such as a cloud save being sent. */
    private val TEMPORARY = listOf("image_cache", "epic-art", "gog-art", "steam-art", "about")

    private fun temporary(context: Context) = TEMPORARY.map { File(context.cacheDir, it) }

    private fun size(files: List<File>): Long = files.sumOf { root -> root.walkBottomUp().filter { it.isFile }.sumOf { it.length() } }

    fun temporarySize(context: Context): Long = size(temporary(context))

    @OptIn(ExperimentalCoilApi::class)
    fun clearTemporary(context: Context) {
        // the image loader keeps an index of its own cache, so it empties that one itself
        context.imageLoader.diskCache?.clear()
        context.imageLoader.memoryCache?.clear()
        temporary(context).filter { it.name != "image_cache" }.forEach { it.deleteRecursively() }
    }

    /** Games whose pictures came from a store. Pictures the user chose, and program icons, are not listed. */
    private fun downloaded(context: Context, store: LibraryStore): List<String> =
        File(context.filesDir, "library").listFiles().orEmpty()
            .filter { folder -> folder.isDirectory && folder.name.all { it.isLetterOrDigit() || it == '-' } }
            .map { it.name }
            .filter { store.read(it).artState == LibraryStore.ArtState.FOUND }

    private fun pictures(store: LibraryStore, id: String) = LibraryStore.Art.entries.mapNotNull { store.art(id, it) }

    fun coversSize(context: Context, store: LibraryStore): Long = size(downloaded(context, store).flatMap { pictures(store, it) })

    /** Removes downloaded pictures and marks those games as not yet looked up, so that they are fetched again. */
    fun clearCovers(context: Context, store: LibraryStore) {
        for (id in downloaded(context, store)) {
            pictures(store, id).forEach { it.delete() }
            store.update(id) { it.copy(artState = LibraryStore.ArtState.NONE, heroRule = 0) }
        }
    }
}
