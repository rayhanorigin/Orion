package com.orion.emu.library

import android.content.Context
import com.orion.emu.BuildConfig
import java.io.File
import java.io.IOException
import java.security.PublicKey

/**
 * The signed list of downloads, fetched from the servers that the app was built with and kept on the phone, so that
 * what is already downloaded keeps working with no connection.
 */
object ManifestStore {
    private const val LIMIT = 2L shl 20

    private fun addresses(): List<String> = BuildConfig.MANIFEST_URLS.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /** The keys that may sign it, as the app was built with them. */
    private fun keys(): Map<String, PublicKey> = Manifests.keys(
        BuildConfig.MANIFEST_KEYS.split(';').filter { '=' in it }.associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() },
    )

    private fun file(context: Context) = File(context.filesDir, "manifest/${BuildConfig.MANIFEST_CHANNEL}.json")

    private fun prefs(context: Context) = context.getSharedPreferences("manifest", Context.MODE_PRIVATE)

    /**
     * This phone's place among 100, drawn once and kept: a release that goes to a share of phones goes to those with a
     * lower number. It never leaves the phone.
     */
    fun bucket(context: Context): Int {
        val prefs = prefs(context)
        if (!prefs.contains("bucket")) prefs.edit().putInt("bucket", java.security.SecureRandom().nextInt(100)).apply()
        return prefs.getInt("bucket", 0)
    }

    /** Whether this build knows where to look. A build without an address works only with what it brings. */
    fun configured(): Boolean = addresses().isNotEmpty()

    /** The manifest kept from the last time, checked again, or null. Its age does not matter: it only says what is needed. */
    fun cached(context: Context): Manifest? = try {
        val kept = file(context)
        if (kept.isFile) Manifests.open(kept.readBytes(), keys(), last = 0, now = 0) else null
    } catch (e: IOException) {
        null
    } catch (e: RuntimeException) {
        null
    }

    /**
     * Fetches the newest manifest and keeps it. Throws an [IOException] that can be shown. Call off the main thread.
     * One at a time: the first start asks from two places, and two fetches share one file to download into.
     */
    @Synchronized
    fun refresh(context: Context): Manifest {
        if (!configured()) throw IOException("This version of Orion does not know where to download from")
        val target = File(file(context).path + ".new").apply { parentFile?.mkdirs() }
        val last = prefs(context).getLong("serial_${BuildConfig.MANIFEST_CHANNEL}", 0)
        try {
            Downloader().fetch(Download(addresses(), target, limit = LIMIT))
            val manifest = Manifests.open(target.readBytes(), keys(), last, System.currentTimeMillis())
            // only what was trusted is kept
            file(context).delete()
            if (!target.renameTo(file(context))) throw IOException("The list of downloads could not be saved")
            prefs(context).edit().putLong("serial_${BuildConfig.MANIFEST_CHANNEL}", manifest.serial).apply()
            return manifest
        } finally {
            target.delete()
        }
    }
}
