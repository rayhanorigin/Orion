package com.orion.emu.library

import android.content.Context
import androidx.preference.PreferenceManager
import com.orion.emu.container.ContainerManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import org.json.JSONObject

/**
 * A backup of what a reinstall would lose and the phone cannot rebuild: the library (its details and pictures), each container's settings,
 * the shortcuts that point at games kept outside Orion's own storage, Orion's settings and the controls profiles. It is one zip in the Orion
 * folder (which survives an uninstall). Games, Wine and the system packs are not in it, and neither is any sign-in (those are locked to the phone
 * and are asked for again; Steam games are found again after signing in).
 *
 * Restoring only adds: a container, a shortcut or a game that is there is left as it is.
 */
object Backup {
    const val FORMAT = 1
    /** The mark a container carries when Orion made it as the default one (the same text GameLibrary writes). */
    private const val DEFAULT_MARK = "orionDefault"
    private const val LIMIT_ENTRY = 32L shl 20
    private const val LIMIT_ALL = 128L shl 20
    private const val LIMIT_ENTRIES = 20_000

    /** Settings files that go in the backup, by their name. A key that holds a secret never does. */
    private val PREFS = listOf("default", "playtime_stats", "steam", "gog", "epic")
    private val SKIPPED_KEYS = setOf("inputcontrols_app_version", "orion_path_uri")

    /** Container settings that name a version of a component: those may not be on the phone after a reinstall, so a restored container takes the current ones. */
    private val VERSIONED = setOf("id", "name", "wineVersion", "box64Version", "fexcoreVersion", "dxwrapper", "dxwrapperConfig", "extraData")

    class Summary(val created: Long, val appVersion: String, val containers: Int, val games: Int, val parts: Set<Part> = Part.values().toSet())

    class Report(
        var containersMade: Int = 0, var containersKept: Int = 0, var gamesAdded: Int = 0, var gamesMissing: Int = 0,
        var steamLeft: Int = 0, var settings: Int = 0, var profiles: Int = 0, var containerFiles: Int = 0, var containersNotOverwritten: Int = 0,
    )

    // ---- the zip itself (pure) ----

    /** A name inside a backup: relative, with no `..`, no empty parts and nothing a file system treats specially. */
    fun safeName(name: String): Boolean {
        if (name.isEmpty() || name.length > 300 || name.startsWith("/") || name.contains('\\') || name.any { it.code < 0x20 }) return false
        return name.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }

    fun write(out: OutputStream, entries: Map<String, ByteArray>) {
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                require(safeName(name)) { "bad name $name" }
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    /** Every entry of a backup, bounded in size and number; an entry with an unsafe name or a backup that is too big is an error. */
    fun read(input: InputStream): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                if (!safeName(entry.name)) throw IOException("The backup holds a name Orion will not use")
                if (out.size >= LIMIT_ENTRIES) throw IOException("The backup holds too many files")
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(32 * 1024)
                var size = 0L
                while (true) {
                    val n = zip.read(buffer)
                    if (n < 0) break
                    size += n
                    total += n
                    if (size > LIMIT_ENTRY || total > LIMIT_ALL) throw IOException("The backup is larger than Orion expects")
                    bytes.write(buffer, 0, n)
                }
                out[entry.name] = bytes.toByteArray()
            }
        }
        if (!out.containsKey("manifest.json")) throw IOException("This is not an Orion backup")
        return out
    }

    fun summary(entries: Map<String, ByteArray>): Summary? = runCatching {
        val m = JSONObject(String(entries.getValue("manifest.json")))
        if (m.getInt("format") > FORMAT) return null
        val games = m.getJSONArray("games").length()
        val containers = m.getJSONArray("containers").length()
        // only what the zip really holds can be chosen on restoring
        val parts = buildSet {
            if (games > 0 || entries.keys.any { it.startsWith("library/") || it.endsWith(".desktop") }) add(Part.GAMES)
            if (containers > 0) add(Part.CONTAINERS)
            if (entries.keys.any { it.startsWith("settings/") }) add(Part.SETTINGS)
            if (entries.keys.any { it.startsWith("profiles/") }) add(Part.CONTROLS)
        }
        Summary(m.getLong("created"), m.optString("app"), containers, games, parts)
    }.getOrNull()

    // ---- settings (pure) ----

    /** A settings file as JSON that keeps each value's type; secrets and per-install keys are left out. */
    fun prefsToJson(all: Map<String, *>): JSONObject {
        val out = JSONObject()
        for ((key, value) in all) {
            if (key in SKIPPED_KEYS || secret(key)) continue
            val typed = when (value) {
                is Boolean -> JSONArray().put("b").put(value)
                is Int -> JSONArray().put("i").put(value)
                is Long -> JSONArray().put("l").put(value)
                is Float -> JSONArray().put("f").put(value.toDouble())
                is String -> JSONArray().put("s").put(value)
                else -> continue
            }
            out.put(key, typed)
        }
        return out
    }

    class Value(val type: Char, val value: Any)

    fun prefsFromJson(json: JSONObject): Map<String, Value> {
        val out = LinkedHashMap<String, Value>()
        for (key in json.keys()) {
            if (key in SKIPPED_KEYS || secret(key)) continue
            val a = json.optJSONArray(key) ?: continue
            val type = a.optString(0).singleOrNull() ?: continue
            val value: Any = when (type) {
                'b' -> a.optBoolean(1)
                'i' -> a.optInt(1)
                'l' -> a.optLong(1)
                'f' -> a.optDouble(1).toFloat()
                's' -> a.optString(1)
                else -> continue
            }
            out[key] = Value(type, value)
        }
        return out
    }

    private fun secret(key: String) = key.lowercase().let { "token" in it || "password" in it || "secret" in it || "cookie" in it }

    /** The overlay a restored container takes from its backed-up settings: everything but what names a component version. */
    fun containerOverlay(saved: JSONObject): JSONObject {
        val out = JSONObject()
        for (key in saved.keys()) if (key !in VERSIONED) out.put(key, saved.get(key))
        return out
    }

    // ---- what goes in ----

    /** The kinds of thing a backup holds, each of which can be left out. */
    enum class Part(val title: String) {
        GAMES("Games and shortcuts"), CONTAINER_FILES("Backup container as well"), CONTAINERS("Container settings"), SETTINGS("Orion's settings"), CONTROLS("Controls")
    }

    /** What a new backup holds unless told otherwise: whole containers can be many gigabytes, so they are only taken when asked for. */
    val DEFAULT_PARTS: Set<Part> = Part.values().toSet() - Part.CONTAINER_FILES

    // ---- whole containers ----
    // A container is thousands of files and often more than a gigabyte, so it does not go through the in-memory zip above: each one is
    // streamed into a zip of its own that sits next to the backup, named after it.

    private fun companionBase(file: File) = "Orion-container-" + file.name.removePrefix("Orion-backup-").removeSuffix(".zip")

    /** The zips of whole containers that belong to [file], one for each container. */
    fun companions(file: File): List<File> =
        file.parentFile?.listFiles { f -> f.isFile && f.name.startsWith(companionBase(file) + "__") && f.name.endsWith(".zip") }.orEmpty().sortedBy { it.name }

    private fun isLink(file: File) = java.nio.file.Files.isSymbolicLink(file.toPath())

    /** Streams everything in a container's folder into [target]. Links are left out (a zip cannot hold them); the container's settings are in the backup itself. */
    private fun writeContainer(container: com.orion.emu.container.Container, target: File) {
        val root = container.rootDir
        val part = File(target.parentFile, target.name + ".part")
        try {
            ZipOutputStream(part.outputStream().buffered(256 * 1024)).use { zip ->
                // quick rather than small: it is already a lot of data, and a long wait is what a person notices
                zip.setLevel(1)
                val buffer = ByteArray(128 * 1024)
                root.walkTopDown().onEnter { !isLink(it) }.forEach { file ->
                    if (!file.isFile || isLink(file) || file == container.configFile) return@forEach
                    val name = file.relativeTo(root).invariantSeparatorsPath
                    if (!safeName(name)) return@forEach
                    // a file that is being written or has gone is skipped, not the whole backup
                    runCatching {
                        file.inputStream().use { input ->
                            zip.putNextEntry(ZipEntry(name))
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                zip.write(buffer, 0, n)
                            }
                            zip.closeEntry()
                        }
                    }
                }
            }
            if (!part.renameTo(target)) throw IOException("The container could not be saved")
        } finally {
            part.delete()
        }
    }

    /** Unpacks a container's zip into [container]; a name that would land outside it is not used. Returns the number of files. */
    private fun readContainer(zipFile: File, container: com.orion.emu.container.Container): Int {
        val root = container.rootDir.canonicalFile
        var count = 0
        ZipInputStream(zipFile.inputStream().buffered(256 * 1024)).use { zip ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory || !safeName(entry.name)) continue
                val target = File(root, entry.name).canonicalFile
                if (!target.path.startsWith(root.path + File.separator) || target == container.configFile.canonicalFile) continue
                target.parentFile?.mkdirs()
                target.outputStream().use { out ->
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                }
                count++
            }
        }
        return count
    }

    /** The entries of [parts]. A shortcut lives in a container, so games bring the containers with them. */
    fun only(entries: Map<String, ByteArray>, parts: Set<Part>): Map<String, ByteArray> = entries.filterKeys { name ->
        when {
            name.startsWith("library/") || name.endsWith(".desktop") -> Part.GAMES in parts
            name.startsWith("containers/") -> Part.CONTAINERS in parts || Part.GAMES in parts
            name.startsWith("settings/") -> Part.SETTINGS in parts
            name.startsWith("profiles/") -> Part.CONTROLS in parts
            else -> true
        }
    }

    // ---- on the phone ----

    fun folder(context: Context): File = File(OrionFolder(context).path(), "backup")

    /** The backups in the Orion folder, newest first. */
    fun list(context: Context): List<File> =
        folder(context).listFiles { f -> f.isFile && f.name.endsWith(".zip") && f.name.startsWith("Orion-backup-") }.orEmpty().sortedByDescending { it.name }

    fun summaryOf(file: File): Summary? = runCatching {
        file.inputStream().use { summary(read(it)) }?.let { s ->
            if (companions(file).isEmpty()) s else Summary(s.created, s.appVersion, s.containers, s.games, s.parts + Part.CONTAINER_FILES)
        }
    }.getOrNull()

    /** Collects what a backup holds from the phone. */
    fun snapshot(context: Context, now: Long = System.currentTimeMillis(), parts: Set<Part> = DEFAULT_PARTS): Map<String, ByteArray> {
        val app = context.applicationContext
        val entries = LinkedHashMap<String, ByteArray>()
        val containerIds = JSONArray()
        val gameIds = JSONArray()
        val manager = ContainerManager(app)
        for (container in manager.containers) {
            val config = runCatching { container.configFile.readText() }.getOrNull() ?: continue
            entries["containers/${container.id}/config.json"] = config.toByteArray()
            containerIds.put(container.id)
            container.desktopDir.listFiles { f -> f.isFile && f.name.endsWith(".desktop") }.orEmpty().forEach { file ->
                if (file.length() in 1..65_536) entries["containers/${container.id}/desktop/${file.name}"] = file.readBytes()
            }
        }
        val library = File(app.filesDir, "library")
        // only games that are on the phone: the pictures and details kept for the store games still to install are fetched again anyway
        val onPhone = runCatching { GameLibrary(app).games().map { it.id }.toSet() }.getOrNull()
        library.listFiles { f -> f.isDirectory && (onPhone == null || f.name in onPhone) }.orEmpty().forEach { dir ->
            if (!dir.name.all { it.isLetterOrDigit() || it == '-' }) return@forEach
            dir.listFiles { f -> f.isFile && f.length() <= 8L shl 20 }.orEmpty().forEach { f ->
                if (safeName(f.name)) entries["library/${dir.name}/${f.name}"] = f.readBytes()
            }
            gameIds.put(dir.name)
        }
        for (name in PREFS) {
            val prefs = if (name == "default") PreferenceManager.getDefaultSharedPreferences(app) else app.getSharedPreferences(name, Context.MODE_PRIVATE)
            val json = prefsToJson(prefs.all)
            if (json.length() > 0) entries["settings/$name.json"] = json.toString().toByteArray()
        }
        File(app.filesDir, "profiles").listFiles { f -> f.isFile && f.length() <= 4L shl 20 }.orEmpty().forEach { f ->
            if (safeName(f.name)) entries["profiles/${f.name}"] = f.readBytes()
        }
        val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()
        entries["manifest.json"] = JSONObject().put("format", FORMAT).put("created", now).put("app", version)
            .put("containers", if (Part.CONTAINERS in parts || Part.GAMES in parts) containerIds else JSONArray())
            .put("games", if (Part.GAMES in parts) gameIds else JSONArray()).toString().toByteArray()
        return only(entries, parts)
    }

    /** Writes a new backup into the Orion folder and returns it. The file is complete or absent. */
    fun create(context: Context, now: Long = System.currentTimeMillis(), parts: Set<Part> = DEFAULT_PARTS): File {
        val folder = folder(context)
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("The Orion folder cannot be written. Allow Orion to manage files in its settings.")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date(now))
        var file = File(folder, "Orion-backup-$stamp.zip")
        var n = 2
        while (file.exists()) file = File(folder, "Orion-backup-$stamp-${n++}.zip")
        val part = File(folder, file.name + ".part")
        part.outputStream().use { write(it, snapshot(context, now, parts)) }
        if (!part.renameTo(file)) throw IOException("The backup could not be saved")
        // whole containers, when asked for: they belong to the games, so without games there is nothing to take them for
        if (Part.CONTAINER_FILES in parts && Part.GAMES in parts) {
            for (container in ContainerManager(context.applicationContext).containers) {
                try {
                    writeContainer(container, File(folder, "${companionBase(file)}__${container.id}.zip"))
                } catch (e: IOException) {
                    throw IOException("The backup is saved, but container ${container.name} could not be: ${e.message}")
                }
            }
        }
        // five backups are kept, so that the folder does not grow without end
        list(context).drop(5).forEach { old -> companions(old).forEach { it.delete() }; old.delete() }
        return file
    }

    /**
     * Puts a backup back. A container with the name of a backed-up one is kept as it is and the shortcuts are added to it; the others are made
     * again with the current Wine and the backed-up settings. A game whose program is no longer on the phone is not restored, and one from Steam is
     * found again after signing in to Steam.
     */
    suspend fun restore(context: Context, file: File, games: GameLibrary, parts: Set<Part> = Part.values().toSet()): Report {
        val app = context.applicationContext
        val all = file.inputStream().use { read(it) }
        if (summary(all) == null) throw IOException("This backup is from a newer Orion")
        val entries = only(all, parts)
        val report = Report()

        // settings
        for (name in PREFS) {
            val json = entries["settings/$name.json"]?.let { runCatching { JSONObject(String(it)) }.getOrNull() } ?: continue
            val prefs = if (name == "default") PreferenceManager.getDefaultSharedPreferences(app) else app.getSharedPreferences(name, Context.MODE_PRIVATE)
            val editor = prefs.edit()
            for ((key, v) in prefsFromJson(json)) {
                when (v.type) {
                    'b' -> editor.putBoolean(key, v.value as Boolean)
                    'i' -> editor.putInt(key, v.value as Int)
                    'l' -> editor.putLong(key, v.value as Long)
                    'f' -> editor.putFloat(key, v.value as Float)
                    's' -> editor.putString(key, v.value as String)
                }
                report.settings++
            }
            editor.apply()
        }

        // controls profiles that are not there
        val profiles = File(app.filesDir, "profiles").apply { mkdirs() }
        for ((name, bytes) in entries) {
            if (!name.startsWith("profiles/")) continue
            val target = File(profiles, name.removePrefix("profiles/"))
            if (!target.exists()) { target.writeBytes(bytes); report.profiles++ }
        }

        // containers
        val savedIds = entries.keys.mapNotNull { Regex("""containers/(\d+)/config\.json""").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }.sorted()
        val mapped = HashMap<Int, com.orion.emu.container.Container>()
        // the containers made by this restore: only those are filled from a whole-container zip, so that a container already on the phone is never overwritten
        val made = HashSet<Int>()
        for (id in savedIds) {
            val saved = runCatching { JSONObject(String(entries.getValue("containers/$id/config.json"))) }.getOrNull() ?: continue
            val name = saved.optString("name").ifBlank { "Container-$id" }
            val isDefault = saved.optJSONObject("extraData")?.optString(DEFAULT_MARK) == "1"
            val manager = ContainerManager(app)
            val existing = (if (isDefault) manager.containers.firstOrNull { it.getExtra(DEFAULT_MARK) == "1" } else null)
                ?: manager.containers.firstOrNull { it.name == name }
            if (existing != null) {
                mapped[id] = existing
                report.containersKept++
                continue
            }
            val created = try {
                games.resolve(ContainerChoice.New(name, saved.optString("wineVersion").ifBlank { null }))
            } catch (e: Exception) {
                // the Wine it was made with is not on the phone: the current one is used
                runCatching { games.resolve(ContainerChoice.New(name)) }.getOrNull()
            } ?: continue
            runCatching {
                created.loadData(containerOverlay(saved).put("wineVersion", created.wineVersion).put("name", created.name))
                created.saveData()
            }
            mapped[id] = created
            made += id
            report.containersMade++
        }

        // shortcuts and what the library knows about each game
        val libraryRoot = File(app.filesDir, "library")
        for ((name, bytes) in entries) {
            val m = Regex("""containers/(\d+)/desktop/(.+\.desktop)""").matchEntire(name) ?: continue
            val container = mapped[m.groupValues[1].toInt()] ?: continue
            val text = String(bytes)
            if (text.lineSequence().any { it.startsWith("steamAppId=") }) { report.steamLeft++; continue }
            val uuid = text.lineSequence().firstOrNull { it.startsWith("uuid=") }?.removePrefix("uuid=")?.trim().orEmpty()
            if (uuid.isEmpty() || !uuid.all { it.isLetterOrDigit() || it == '-' }) continue
            val info = entries["library/$uuid/info.json"]?.let { runCatching { JSONObject(String(it)) }.getOrNull() }
            val program = info?.optString("program").orEmpty()
            if (program.isEmpty() || !File(program).isFile) { report.gamesMissing++; continue }
            val desktop = container.desktopDir.apply { mkdirs() }
            val target = File(desktop, m.groupValues[2])
            if (target.exists() || File(libraryRoot, uuid).isDirectory) continue
            target.writeBytes(bytes)
            File(libraryRoot, uuid).mkdirs()
            for ((entry, data) in entries) {
                if (entry.startsWith("library/$uuid/")) File(libraryRoot, uuid).resolve(entry.removePrefix("library/$uuid/")).also { if (!it.exists()) it.writeBytes(data) }
            }
            report.gamesAdded++
        }

        // whole containers, last: what they hold may already be there from the steps above, and theirs is the fuller copy
        if (Part.CONTAINER_FILES in parts) {
            for (zip in companions(file)) {
                val id = Regex("__(\\d+)\\.zip$").find(zip.name)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                val container = mapped[id] ?: continue
                if (id in made) report.containerFiles += readContainer(zip, container) else report.containersNotOverwritten++
            }
        }
        return report
    }
}
