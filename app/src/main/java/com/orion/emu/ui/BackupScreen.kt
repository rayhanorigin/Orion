package com.orion.emu.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import com.orion.emu.i18n.Text
import com.orion.emu.i18n.Tr
import com.orion.emu.i18n.counted
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.dp
import com.orion.emu.library.Backup
import com.orion.emu.library.GameLibrary
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A switch for each kind of thing a backup holds. A whole container can only follow the games, so its switch shows once they are on. */
@Composable
private fun PartRows(on: Set<Backup.Part>, offered: Set<Backup.Part>? = null, restoring: Boolean = false, change: (Set<Backup.Part>) -> Unit) {
    Backup.Part.values().filter { (offered == null || it in offered) && (it != Backup.Part.CONTAINER_FILES || Backup.Part.GAMES in on) }.forEach { part ->
        SettingRow(
            when {
                part == Backup.Part.CONTAINER_FILES && restoring -> "Restore container as well"
                else -> part.title
            },
            value = if (part in on) "On" else "Off", icon = Icons.Save,
            detail = when (part) {
                Backup.Part.GAMES -> "Their containers come with them"
                Backup.Part.CONTAINER_FILES ->
                    if (restoring) "Fills only containers that Orion makes again, never one that is already on the phone"
                    else "The whole container with everything in it. It can be many gigabytes and take a long time"
                else -> null
            },
            onClick = {
                val next = if (part in on) on - part else on + part
                // the container's files belong to the games: without them there is nothing to take them for
                change(if (part == Backup.Part.GAMES && part in on) next - Backup.Part.CONTAINER_FILES else next)
            },
        )
    }
}

/** Backup and restore: what a reinstall would lose, kept in the Orion folder and put back from there. */
@Composable
fun BackupScreen(model: LibraryViewModel, host: Host) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var working by remember { mutableStateOf<String?>(null) }
    var chosen by remember { mutableStateOf<File?>(null) }
    var deleting by remember { mutableStateOf<File?>(null) }
    var keep by remember { mutableStateOf(Backup.DEFAULT_PARTS) }
    var bring by remember { mutableStateOf(Backup.Part.values().toSet()) }
    val found = remember(revision, model.fileAccess) {
        Backup.list(context).map { it to Backup.summaryOf(it) }
    }

    val list = rememberLazyListState()
    val screen = LocalScreenful.current
    val safe = WindowInsets.safeDrawing.asPaddingValues()
    val direction = LocalLayoutDirection.current
    val page = PaddingValues(
        start = safe.calculateStartPadding(direction) + screen.gutter, end = safe.calculateEndPadding(direction) + screen.gutter,
        top = safe.calculateTopPadding() + 10.dp, bottom = safe.calculateBottomPadding() + 16.dp,
    )
    val wide = Modifier.widthIn(max = 620.dp)

    PinnedPage(page, scrolled = { list.canScrollBackward }, header = { ScreenTitle("Backup and restore", modifier = wide, onBack = { model.back() }) }) { inner ->
        LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = inner, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(18.dp)) {
            item {
                SettingsGroup("Back up", wide) {
                    PartRows(keep) { keep = it }
                    if (!model.fileAccess) SettingRow(
                        "Allow Orion to manage files", icon = Icons.Folder, detail = "A backup is saved in the Orion folder, which stays when Orion is uninstalled",
                        onClick = { host.requestFileAccess() },
                    ) else SettingRow(
                        if (working == "backup") "Backing up…" else "Back up now", icon = Icons.Save,
                        detail = if (keep.isEmpty()) "Choose at least one thing above" else if (Backup.Part.CONTAINER_FILES in keep) "Whole containers are large, so this can take a long time" else "Saves what is switched on above",
                        onClick = if (working != null || keep.isEmpty()) null else ({
                            working = "backup"
                            scope.launch {
                                val result = runCatching { withContext(Dispatchers.IO) { Backup.create(context, parts = keep) } }
                                working = null
                                revision++
                                model.message = result.fold({ "Saved ${it.name}" }, { it.message ?: "The backup could not be saved" })
                            }
                        }),
                    )
                }
            }
            item {
                SettingsGroup("Backups", wide) {
                    if (found.isEmpty()) Text(
                        if (model.fileAccess) "No backup yet. Back up now, and Orion keeps the last five in ${Backup.folder(context).path}."
                        else "Orion looks for backups in ${Backup.folder(context).path}.",
                        Modifier.padding(12.dp), color = InkSoft, style = MaterialTheme.typography.bodyMedium,
                    )
                    found.forEach { (file, summary) ->
                        SettingRow(
                            summary?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it.created)) } ?: file.name,
                            icon = Icons.Clock,
                            detail = if (summary == null) "Not readable" else "${counted(summary.containers, "container", "containers")} · ${counted(summary.games, "game", "games")} · ${com.orion.emu.core.StringUtils.formatBytes(file.length())}",
                            onClick = if (summary != null && working == null) ({ bring = summary.parts; chosen = file }) else null,
                        )
                    }
                }
            }
            item {
                Text(
                    "A backup holds no games, Wine or system files, and no sign-in: Steam, GOG and Epic ask for it again, and Steam games left on the phone are found again once you sign in.",
                    wide.padding(horizontal = 8.dp), color = InkFaint, style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }

    chosen?.let { file ->
        val summary = found.firstOrNull { it.first == file }?.second
        GlassDialog(summary?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it.created)) } ?: file.name, { chosen = null }) {
            Text(
                "Restore adds what is missing and changes nothing that is there. Containers are made again with the current Wine and their saved settings (component versions are not restored). " +
                    "Games come back when their files are still on the phone.",
                Modifier.padding(horizontal = 8.dp, vertical = 4.dp), color = InkSoft, style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(14.dp))
            PartRows(bring, summary?.parts, restoring = true) { bring = it }
            Spacer(Modifier.height(14.dp))
            ButtonRow {
                GlassButton("Cancel") { chosen = null }
                GlassButton("Delete", tint = Danger) { deleting = file; chosen = null }
                AccentButton("Restore") {
                    if (bring.isEmpty()) return@AccentButton
                    chosen = null
                    working = "restore"
                    scope.launch {
                        val result = runCatching { withContext(Dispatchers.IO) { Backup.restore(context, file, GameLibrary(context), bring) } }
                        working = null
                        model.refresh()
                        model.message = result.fold(
                            { r ->
                                buildString {
                                    val restored = listOf(
                                        counted(r.containersMade, "container", "containers").takeIf { r.containersMade > 0 },
                                        counted(r.gamesAdded, "game", "games").takeIf { r.gamesAdded > 0 },
                                        "settings".takeIf { r.settings > 0 },
                                        "controls".takeIf { r.profiles > 0 },
                                        counted(r.containerFiles, "container file", "container files").takeIf { r.containerFiles > 0 },
                                    ).filterNotNull().map { Tr.t(it) }.joinToString(", ").ifEmpty { Tr.t("nothing was missing") }
                                    val line = Tr.t("Restored: {1}")
                                    append(line.replace("{1}", restored))
                                    if (r.gamesMissing > 0) append(". ", Tr.t("${counted(r.gamesMissing, "game", "games")} not on the phone any more"))
                                    if (r.containersNotOverwritten > 0) append(". ", Tr.t("${counted(r.containersNotOverwritten, "container", "containers")} already on the phone, so their files were left as they are"))
                                    if (r.steamLeft > 0) append(". ", Tr.t("Steam games come back after you sign in to Steam"))
                                }
                            },
                            { it.message ?: "The backup could not be restored" },
                        )
                    }
                }
            }
        }
    }
    deleting?.let { file ->
        GlassDialog("Delete this backup?", { deleting = null }) {
            Text(file.name, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), color = InkSoft, style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(14.dp))
            ButtonRow {
                GlassButton("Cancel") { deleting = null }
                GlassButton("Delete", tint = Danger) {
                    file.delete()
                    deleting = null
                    revision++
                }
            }
        }
    }
}

