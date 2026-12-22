package com.orion.emu.ui

import android.content.Context
import android.text.Html
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.orion.emu.epic.EpicAccount
import com.orion.emu.epic.EpicCatalog
import com.orion.emu.epic.EpicLibrary
import com.orion.emu.epic.EpicSession
import com.orion.emu.library.Game
import com.orion.emu.library.Store
import com.orion.emu.library.StoreInstalls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

private class About(val text: String, val shots: List<String>, val minimum: String, val recommended: String)

private fun plain(html: String) = Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT).toString().replace("\uFFFC", "").trim()

private fun JSONArray?.entries(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

private fun steamAbout(id: String, body: String): About? {
    val data = JSONObject(body).optJSONObject(id)?.optJSONObject("data") ?: return null
    val needs = data.optJSONObject("pc_requirements")
    return About(
        plain(data.optString("short_description")),
        data.optJSONArray("screenshots").entries().map { it.optString("path_full") }.filter { it.startsWith("https://") },
        plain(needs?.optString("minimum").orEmpty()),
        plain(needs?.optString("recommended").orEmpty()),
    )
}

private fun gogAbout(body: String): About {
    val json = JSONObject(body)
    val embedded = json.optJSONObject("_embedded")
    val windows = embedded?.optJSONArray("supportedOperatingSystems").entries()
        .firstOrNull { it.optJSONObject("operatingSystem")?.optString("name") == "windows" }
    fun needs(type: String) = windows?.optJSONArray("systemRequirements").entries().firstOrNull { it.optString("type") == type }
        ?.optJSONArray("requirements").entries().joinToString("\n") { "${it.optString("name").trimEnd(':')}: ${it.optString("description")}" }
    val shots = embedded?.optJSONArray("screenshots").entries()
        .map { it.optJSONObject("_links")?.optJSONObject("self")?.optString("href").orEmpty().replace("_{formatter}", "") }
        .filter { it.startsWith("https://") }
    return About(plain(json.optString("description")), shots, needs("minimum"), needs("recommended"))
}

/** Epic's catalog entry has a description and artwork, but no PC requirements. */
private fun epicAbout(body: String): About? {
    val reply = JSONObject(body)
    val entry = reply.keys().asSequence().mapNotNull { reply.optJSONObject(it) }.firstOrNull() ?: return null
    val text = entry.optString("longDescription").ifBlank { entry.optString("description") }
    val art = entry.optJSONArray("keyImages").entries()
        .filter { !it.optString("type").contains("Tall") && !it.optString("type").contains("Logo") }
        .map { it.optString("url") }.filter { it.startsWith("https://") }.distinct()
    // the catalog often has nothing but the title where a description belongs
    return About(plain(text).takeUnless { it == entry.optString("title") }.orEmpty(), art, "", "")
}

/** Epic's catalog answers only to the signed-in account. */
private fun epicReply(context: Context, id: String): String {
    val session = EpicSession(EpicAccount(context))
    val item = EpicLibrary(context, session).cachedAll().first { it.id == id }
    return session.api(EpicCatalog.bulkUrl(item.namespace, listOf(item.catalogItemId)))
}

/** Reads the store's page for a game; the answer is kept for a week. Without [network] only what is kept is used, of any age. */
private fun load(context: Context, store: String, id: String, network: Boolean = true): About? {
    val kept = File(context.cacheDir, "about/$store-$id.json")
    fun parse(body: String) = runCatching {
        when (store) { Store.STEAM -> steamAbout(id, body); Store.GOG -> gogAbout(body); else -> epicAbout(body) }
    }.getOrNull()
    fun old() = runCatching { parse(kept.readText()) }.getOrNull()
    if (!network || (kept.isFile && System.currentTimeMillis() - kept.lastModified() < 7 * 86_400_000L)) return old()
    // only the parts that are shown: the whole answer is several times as large, and slower to arrive
    val address = if (store == Store.STEAM) "https://store.steampowered.com/api/appdetails?l=english&filters=basic,screenshots&appids=$id"
    else "https://api.gog.com/v2/games/$id?locale=en-US"
    val body = runCatching {
        if (store == Store.EPIC) return@runCatching epicReply(context, id)
        val link = URL(address).openConnection() as HttpURLConnection
        link.connectTimeout = 10_000
        link.readTimeout = 10_000
        try { link.inputStream.bufferedReader().use { it.readText() } } finally { link.disconnect() }
    }.getOrNull()
    val fresh = body?.let(::parse) ?: return old()
    runCatching { kept.parentFile?.mkdirs(); kept.writeText(body) }
    return fresh
}

/** The Steam game of exactly this title, for a store that says too little about its own; null when there is none. */
private fun steamTwin(context: Context, title: String, network: Boolean = true): String? {
    fun bare(text: String) = text.lowercase().filter { it.isLetterOrDigit() }
    val kept = File(context.cacheDir, "about/twin-${bare(title).take(80)}")
    if (kept.isFile) return kept.readText().ifEmpty { null }
    if (!network) return null
    return runCatching {
        val term = java.net.URLEncoder.encode(title.filter { it != '\u2122' && it != '\u00AE' }, "UTF-8")
        val link = URL("https://store.steampowered.com/api/storesearch/?l=english&cc=US&term=$term").openConnection() as HttpURLConnection
        link.connectTimeout = 10_000
        link.readTimeout = 10_000
        val body = try { link.inputStream.bufferedReader().use { it.readText() } } finally { link.disconnect() }
        // only the same title: a near one could show another game's page
        val id = JSONObject(body).optJSONArray("items").entries().firstOrNull { bare(it.optString("name")) == bare(title) }?.optString("id").orEmpty()
        kept.parentFile?.mkdirs()
        kept.writeText(id)
        id.ifEmpty { null }
    }.getOrNull()
}

/** The page of a game, from what is kept or, with [network], from the store; Epic and GOG fall back to the same title on Steam. */
private fun resolve(context: Context, store: String, id: String, title: String, network: Boolean): About? {
    val own = load(context, store, id, network)
    if (store == Store.STEAM || !own?.text.isNullOrEmpty()) return own
    return steamTwin(context, title, network)?.let { load(context, Store.STEAM, it, network) } ?: own
}

/** Whether what is kept is complete and recent enough that the store need not be asked again. */
private fun settled(context: Context, store: String, id: String, found: About?): Boolean {
    val kept = File(context.cacheDir, "about/$store-$id.json")
    return found != null && found.text.isNotEmpty() && kept.isFile && System.currentTimeMillis() - kept.lastModified() < 7 * 86_400_000L
}

private class AboutState(val about: About?, val done: Boolean)

/** The store's description and pictures, and for Steam and GOG the PC requirements. */
@Composable
internal fun StoreAbout(game: Game) {
    val context = LocalContext.current
    // an imported game has no store of its own: what it was identified as says which page to read
    val imported = game.store == null && game.steamApp == null
    val steam = game.steamApp?.toString() ?: if (game.store == Store.STEAM) storeKey(game) else game.info.steamId.takeIf { imported }
    val gog = if (game.store == Store.GOG) storeKey(game) ?: remember(game.program) { StoreInstalls.of(context, game)?.key }
    else game.info.sourceId.takeIf { imported && steam == null && game.info.source == "GOG" }
    val epic = if (game.store != Store.EPIC) null else storeKey(game) ?: remember(game.program) { StoreInstalls.of(context, game)?.key }
    val store = if (steam != null) Store.STEAM else if (gog != null) Store.GOG else Store.EPIC
    val id = steam ?: gog ?: epic ?: return
    val state by produceState(AboutState(null, false), store, id) {
        value = AboutState(null, false)
        val app = context.applicationContext
        // what is kept is shown at once; the store is asked afterwards, and only when that is missing, thin or old
        val kept = withContext(Dispatchers.IO) { resolve(app, store, id, game.name, false) }
        value = AboutState(kept, false)
        if (withContext(Dispatchers.IO) { settled(app, store, id, kept) }) {
            value = AboutState(kept, true)
        } else {
            val fresh = withContext(Dispatchers.IO) { resolve(app, store, id, game.name, true) }
            value = AboutState(fresh ?: kept, true)
        }
    }
    val page = state.about
    if (page == null) {
        if (state.done) return
        // a place for it from the start, so that the page does not jump when it arrives
        Spacer(Modifier.height(10.dp))
        SettingsGroup("About") {
            Text("Loading details…", Modifier.fillMaxWidth().padding(16.dp), color = InkSoft, style = MaterialTheme.typography.bodySmall)
        }
        return
    }
    var more by remember(id) { mutableStateOf(false) }
    var needs by remember(id) { mutableStateOf(false) }
    var open by remember(id) { mutableStateOf<String?>(null) }
    val body = MaterialTheme.typography.bodySmall

    Spacer(Modifier.height(10.dp))
    SettingsGroup("About") {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (page.text.isNotEmpty()) Text(
                page.text, Modifier.clickable { more = !more }, color = InkSoft, style = body,
                maxLines = if (more) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis,
            )
            if (page.shots.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                page.shots.take(8).forEach { shot ->
                    AsyncImage(shot, "Screenshot", Modifier.size(176.dp, 99.dp).clip(RoundedCornerShape(8.dp)).clickable { open = shot }, contentScale = ContentScale.Crop)
                }
            }
            if (page.minimum.isNotEmpty() || page.recommended.isNotEmpty()) {
                Text(if (needs) "Hide PC requirements" else "Show PC requirements", Modifier.clickable { needs = !needs }.padding(vertical = 6.dp), color = Amber, style = body)
                if (needs) listOf("Minimum" to page.minimum, "Recommended" to page.recommended).filter { it.second.isNotEmpty() }.forEach { (title, specs) ->
                    Text(if (specs.startsWith(title)) specs else "$title\n$specs", color = InkSoft, style = body)
                }
            }
        }
    }
    open?.let { shot ->
        Dialog({ open = null }, DialogProperties(usePlatformDefaultWidth = false)) {
            AsyncImage(shot, "Screenshot", Modifier.fillMaxSize().clickable { open = null }, contentScale = ContentScale.Fit)
        }
    }
}
