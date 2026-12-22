package com.orion.emu.ui

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.orion.emu.library.Choice
import com.orion.emu.library.Game
import com.orion.emu.library.Parts
import com.orion.emu.library.Setup
import com.orion.emu.library.SetupChoices
import com.orion.emu.library.VulkanWrappers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private const val MARK = "orionShortcut"

/** Controller layouts are numbered differently on every phone, so they are not carried. */
private val NOT_CARRIED = setOf("controlsProfile")

/** What names a container or the Wine it runs on: a file never renames a container or changes its Wine. */
private val CONTAINER_OWN = setOf("id", "name", "wineVersion", "extraData")

private fun folder() = File(Environment.getExternalStorageDirectory(), "Orion/Game settings")

private fun fileName(game: Game) = game.name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80) + ".json"

private fun export(game: Game, setup: Setup, container: Setup?): String {
    val settings = JSONObject()
    setup.values.filterKeys { it !in NOT_CARRIED }.forEach { (field, value) -> settings.put(field, value) }
    val out = JSONObject().put(MARK, 1).put("game", game.name).put("settings", settings)
    if (container != null) {
        val own = JSONObject()
        container.values.filterKeys { it !in CONTAINER_OWN }.forEach { (field, value) -> own.put(field, value) }
        out.put("containerName", game.containerName).put("container", own)
    }
    return out.toString(2)
}

private fun parse(text: String): JSONObject {
    val json = JSONObject(text)
    require(json.optInt(MARK) == 1) { "That is not a game settings file" }
    return json
}

/** What [settings] ask to be stored against [base], and a line for each thing they name that this phone does not have. */
private fun read(context: Context, setup: Setup, settings: JSONObject, base: Map<String, String>, skip: Set<String>): Pair<Map<String, String?>, List<String>> {
    val have = SetupChoices(context, setup.arm64ec)
    val missing = mutableListOf<String>()

    fun known(list: List<Choice>) = list.map { it.value }.toSet()
    val whole = mapOf(
        "box64Version" to ("Box64" to known(have.box64)),
        "fexcoreVersion" to ("FEXCore" to known(have.fexcore)),
        "box64Preset" to ("Box64 preset" to known(have.box64Presets)),
        "fexcorePreset" to ("FEXCore preset" to known(have.fexcorePresets)),
        "midiSoundFont" to ("Sound font" to known(have.soundFonts())),
    )
    val parted = mapOf(
        "dxwrapperConfig" to listOf(
            Triple("version", "DXVK", known(have.dxvk)),
            Triple("vkd3dVersion", "VKD3D", known(have.vkd3d)),
            Triple("dxmlVersion", "DXML", known(have.dxml)),
        ),
        "graphicsDriverConfig" to listOf(
            Triple("version", "Graphics driver", known(have.drivers) + Setup.SYSTEM_DRIVER),
            Triple(VulkanWrappers.KEY, "Vulkan wrapper", known(have.wrappers)),
        ),
    )

    val changes = LinkedHashMap<String, String?>()
    for ((field, usual) in base) {
        if (field in skip || !settings.has(field)) continue
        var value = settings.getString(field)
        // a line break would add lines of its own to the file the setting is kept in
        require('\n' !in value && '\r' !in value) { "That settings file is damaged" }
        whole[field]?.let { (label, there) ->
            if (value.isNotEmpty() && value != usual && value !in there) {
                missing += "$label $value"
                value = usual
            }
        }
        parted[field]?.forEach { (part, label, there) ->
            val wanted = Parts.read(field, value)[part].orEmpty()
            val fallback = Parts.read(field, usual)[part]
            if (wanted.isNotEmpty() && wanted != fallback && wanted !in there) {
                missing += "$label $wanted"
                value = Parts.put(field, value, part, fallback)
            }
        }
        changes[field] = value.takeUnless { Parts.same(field, it, usual) }
    }
    return changes to missing
}

/** A file that holds container settings as well, waiting for the answer to whether they are to be used. */
private class Offer(val game: Setup, val container: Setup, val gameChanges: Map<String, String?>, val containerChanges: Map<String, String?>, val missing: List<String>, val containerMissing: List<String>)

/** Saves a game's own settings to a file, with or without its container's, and loads them again. */
@Composable
internal fun ShortcutConfigRows(model: LibraryViewModel, game: Game) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var missing by remember { mutableStateOf<List<String>>(emptyList()) }
    var offer by remember { mutableStateOf<Offer?>(null) }
    var withContainer by remember { mutableStateOf(false) }

    fun setup() = model.library.setup(game.containerId, game) ?: error("The settings could not be read")
    fun containerSetup() = model.library.setup(game.containerId, null) ?: error("The container's settings could not be read")

    fun text(): String = export(game, setup(), if (withContainer) containerSetup() else null)

    fun attempt(work: suspend () -> Unit) {
        scope.launch {
            try { work() } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                model.message = e.message ?: "That did not work"
            }
        }
    }

    val saveAs = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri != null) attempt {
            withContext(Dispatchers.IO) {
                val data = text()
                context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(data.toByteArray()) }
            }
            model.message = "Settings saved"
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) attempt {
            val found = withContext(Dispatchers.IO) {
                val bytes = context.contentResolver.openInputStream(uri)!!.use { input ->
                    val buffer = ByteArray(100_000)
                    var size = 0
                    while (size < buffer.size) {
                        val got = input.read(buffer, size, buffer.size - size)
                        if (got < 0) break
                        size += got
                    }
                    buffer.copyOf(size)
                }
                val json = parse(String(bytes))
                val app = context.applicationContext
                val current = setup()
                val mine = read(app, current, json.getJSONObject("settings"), current.base.orEmpty(), NOT_CARRIED)
                val theirs = json.optJSONObject("container")?.let { block ->
                    val box = containerSetup()
                    box to read(app, box, block, box.values, CONTAINER_OWN + NOT_CARRIED)
                }
                Offer(current, theirs?.first ?: current, mine.first, theirs?.second?.first.orEmpty().filterValues { it != null }, mine.second, theirs?.second?.second.orEmpty()) to (theirs != null)
            }
            val (loaded, hasContainer) = found
            if (hasContainer && loaded.containerChanges.isNotEmpty()) offer = loaded else {
                model.saveSetup(loaded.game, loaded.gameChanges)
                if (loaded.missing.isEmpty()) model.message = "Settings loaded" else missing = loaded.missing
            }
        }
    }

    SettingsGroup("Settings file") {
        SettingRow(
            "Container settings in the file", value = if (withContainer) "On" else "Off", icon = Icons.Disk,
            detail = "Also saves the settings of ${game.containerName}, which every game in it uses",
            onClick = { withContainer = !withContainer },
        )
        SettingRow("Save to Orion folder", detail = "Orion/Game settings, replaces an earlier save of this game", icon = Icons.Disk, onClick = {
            attempt {
                withContext(Dispatchers.IO) {
                    val target = File(folder().apply { mkdirs() }, fileName(game))
                    target.writeText(text())
                }
                model.message = "Saved to Orion/Game settings"
            }
        })
        SettingRow("Save somewhere else", icon = Icons.Folder, onClick = { saveAs.launch(fileName(game)) })
        SettingRow("Load from a file", icon = Icons.Download, onClick = { open.launch(arrayOf("*/*")) })
    }
    Spacer(Modifier.height(18.dp))

    offer?.let { found ->
        val close = { offer = null }
        GlassDialog("This file has container settings too", close) {
            Text(
                "Use them for ${game.containerName}? Every game in that container uses them, and a game's own settings are kept.",
                color = InkSoft, style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(16.dp))
            ButtonRow {
                GlassButton("This game only") {
                    close()
                    model.saveSetup(found.game, found.gameChanges)
                    if (found.missing.isEmpty()) model.message = "Settings loaded" else missing = found.missing
                }
                AccentButton("Game and container") {
                    close()
                    model.saveSetup(found.container, found.containerChanges)
                    model.saveSetup(found.game, found.gameChanges)
                    val lost = found.missing + found.containerMissing
                    if (lost.isEmpty()) model.message = "Settings loaded" else missing = lost.distinct()
                }
            }
        }
    }

    if (missing.isNotEmpty()) GlassDialog("Some things were not found", { missing = emptyList() }) {
        missing.forEach { Text("$it isn't found, default is selected", color = InkSoft, style = MaterialTheme.typography.bodyMedium) }
        Spacer(Modifier.height(16.dp))
        GlassButton("OK", onClick = { missing = emptyList() })
    }
}
