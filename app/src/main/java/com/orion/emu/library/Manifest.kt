package com.orion.emu.library

import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A file that the manifest lists: where it is, and what it must be. */
class Asset(val urls: List<String>, val size: Long, val sha256: String, val unpacked: Long = 0) {
    /** The file as a download into [target]; what is made from it needs room too. */
    fun download(target: File) = Download(urls, target, size, sha256, unpacked)
}

/** One piece of the system that is not in the app: the Linux files, the container patterns, the Vulkan wrapper. */
class Pack(
    val id: String,
    val version: Int,
    val asset: Asset,
    val optional: Boolean,
    val needs: Int,
    /** What the player is told it is, and what is new in this version. Either may be empty. */
    val name: String = "",
    val changes: String = "",
) {
    /** The name to show: the one the list gives, or else made from the file's name. */
    val title: String
        get() = name.ifBlank { id.substringAfterLast('/').removeSuffix(".tzst").replace('_', ' ').replace('-', ' ').replaceFirstChar { it.uppercase() } }
}

/** A part that the player may choose, and that can be updated by itself: Wine, DXVK, a driver, the BCn layer. */
class Part(
    val type: String,
    val name: String,
    val code: Int,
    val asset: Asset,
    /** For a Wine: the Windows folder a container is made from, when it does not come inside. */
    val prefix: Asset?,
    val changes: String,
    val needsApp: Int,
    val needsBase: Int,
    val standard: Boolean,
    val rollout: Int,
    val withdrawn: Boolean,
)

/** A newer Orion. */
class Release(
    val code: Int,
    val name: String,
    val minSdk: Int,
    val asset: Asset,
    val changes: String,
    val needsBase: Int,
    val rollout: Int,
    val withdrawn: Boolean,
)

/**
 * What is to be had online: the newest Orion, the system packs it needs, and the parts that can be added or updated.
 * [serial] only goes up, so that an old manifest that was kept is not accepted as the newest.
 */
class Manifest(
    val serial: Long,
    val channel: String,
    val issued: Long,
    val expires: Long,
    val release: Release?,
    val baseLevel: Int,
    val packs: List<Pack>,
    val parts: List<Part>,
) {
    /** Where Orion's own downloads come from, so that a package from elsewhere is not taken for one of them. */
    val origins: Set<String> by lazy { (parts.flatMap { it.asset.urls } + packs.flatMap { it.asset.urls }).map(::originOf).toSet() }

    /** Whether this phone is among those that have the release yet; [bucket] is 0 to 99 and only ever on the phone. */
    fun offered(rollout: Int, withdrawn: Boolean, bucket: Int) = !withdrawn && bucket < rollout

    /**
     * The parts of the given [types] as a download list that the Components screen reads, with what each file must
     * be so that it is checked after the download. Withdrawn ones, and ones for a newer Orion, are left out.
     */
    fun offers(types: Set<String>, app: Int, bucket: Int): JSONArray {
        val list = JSONArray()
        for (part in parts) {
            if (part.type !in types || !offered(part.rollout, part.withdrawn, bucket) || part.needsApp > app) continue
            list.put(JSONObject().apply {
                put("type", part.type)
                put("verName", part.name)
                put("verCode", part.code)
                put("remoteUrl", part.asset.urls.first())
                put("alternates", JSONArray(part.asset.urls.drop(1)))
                put("size", part.asset.size)
                put("sha256", part.asset.sha256)
                if (part.standard) put("recommended", true)
                if (part.changes.isNotBlank()) put("desc", part.changes)
                part.prefix?.let {
                    put("prefixUrl", it.urls.first())
                    put("prefixAlternates", JSONArray(it.urls.drop(1)))
                    put("prefixSize", it.size)
                    put("prefixSha256", it.sha256)
                }
            })
        }
        return list
    }
}

/**
 * Whose server an address is: its host, and for the shared hosts of code the account and project too, so that one
 * project's releases are not taken for another's.
 */
fun originOf(address: String): String {
    val uri = runCatching { java.net.URI(address) }.getOrNull() ?: return ""
    val host = uri.host?.lowercase() ?: return ""
    val where = if (uri.port > 0) "$host:${uri.port}" else host
    val shared = host == "github.com" || host == "raw.githubusercontent.com" || host == "gitlab.com"
    if (!shared) return where
    return where + uri.path.split('/').filter { it.isNotEmpty() }.take(2).joinToString("/", prefix = "/").lowercase()
}

/** A manifest that cannot be trusted, and why, in words that can be shown. */
class ManifestException(message: String) : IOException(message)

/**
 * Opens a manifest only when it is signed by a key that the app knows. The file is an envelope that holds the
 * manifest and its signature together, so that they cannot come from two different moments:
 * `{"key": "k1", "signature": "<base64>", "payload": "<base64 of the manifest>"}`.
 * The signature is ECDSA with P-256 and SHA-256, which every Android version has, over the payload as it is.
 */
object Manifests {
    private const val LEVEL = 1

    /** Public keys as base64 of their X.509 form, by name. More than one, so that a key can be replaced. */
    fun keys(table: Map<String, String>): Map<String, PublicKey> = table.mapValues { (_, text) ->
        KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(text)))
    }

    /**
     * Checks [envelope] and reads it. [last] is the serial of the newest manifest seen so far, [now] is in
     * milliseconds. Throws a [ManifestException] if anything is wrong.
     */
    fun open(envelope: ByteArray, keys: Map<String, PublicKey>, last: Long, now: Long): Manifest {
        val payload: ByteArray
        try {
            val outer = JSONObject(String(envelope, Charsets.UTF_8))
            payload = Base64.getDecoder().decode(outer.getString("payload"))
            // a build with no key in it takes the list as it comes: HTTPS to the server is then the only protection
            if (keys.isNotEmpty()) {
                val key = keys[outer.getString("key")] ?: throw ManifestException("The list of downloads is signed with a key this Orion does not know")
                val signature = Base64.getDecoder().decode(outer.getString("signature"))
                val check = Signature.getInstance("SHA256withECDSA")
                check.initVerify(key)
                check.update(payload)
                if (!check.verify(signature)) throw ManifestException("The list of downloads is not signed properly, so it was not used")
            }
        } catch (e: ManifestException) {
            throw e
        } catch (e: Exception) {
            // anything that does not read is not trusted
            throw ManifestException("The list of downloads could not be read")
        }
        val manifest = try {
            read(JSONObject(String(payload, Charsets.UTF_8)))
        } catch (e: JSONException) {
            throw ManifestException("The list of downloads is not in a form this Orion understands")
        } catch (e: IllegalArgumentException) {
            throw ManifestException("The list of downloads is not in a form this Orion understands")
        }
        if (manifest.serial < last) throw ManifestException("The list of downloads is older than one already seen, so it was not used")
        if (manifest.expires in 1 until now) throw ManifestException("The list of downloads is out of date")
        return manifest
    }

    private fun read(json: JSONObject): Manifest {
        if (json.getInt("level") > LEVEL) throw IllegalArgumentException("newer level")
        val base = json.optJSONObject("base")
        return Manifest(
            serial = json.getLong("serial"),
            channel = json.getString("channel"),
            issued = json.optLong("issued"),
            expires = json.optLong("expires"),
            release = json.optJSONObject("app")?.let(::release),
            baseLevel = base?.optInt("level") ?: 0,
            packs = base?.optJSONArray("packs").objects().map(::pack),
            parts = json.optJSONArray("parts").objects().map(::part),
        )
    }

    private fun asset(json: JSONObject): Asset {
        val urls = json.getJSONArray("urls").let { list -> (0 until list.length()).map { list.getString(it) } }
        // an address that is not https is never used, and a file without a size and a hash is never trusted
        require(urls.isNotEmpty() && urls.all { Downloader.acceptable(it) }) { "addresses" }
        val sha = json.getString("sha256")
        require(Regex("[0-9a-fA-F]{64}").matches(sha)) { "hash" }
        val size = json.getLong("size")
        require(size > 0) { "size" }
        return Asset(urls, size, sha.lowercase(), json.optLong("unpacked"))
    }

    private fun release(json: JSONObject) = Release(
        code = json.getInt("code"),
        name = json.getString("name"),
        minSdk = json.optInt("minSdk", 28),
        asset = asset(json),
        changes = json.optString("changes"),
        needsBase = json.optInt("needsBase"),
        rollout = json.optInt("rollout", 100),
        withdrawn = json.optBoolean("withdrawn"),
    )

    private fun pack(json: JSONObject) = Pack(
        id = json.getString("id"),
        version = json.getInt("version"),
        asset = asset(json),
        optional = json.optBoolean("optional"),
        needs = json.optInt("needsApp"),
        name = json.optString("name"),
        changes = json.optString("changes"),
    )

    private fun part(json: JSONObject) = Part(
        type = json.getString("type"),
        name = json.getString("name"),
        code = json.getInt("code"),
        asset = asset(json),
        prefix = json.optJSONObject("prefix")?.let(::asset),
        changes = json.optString("changes"),
        needsApp = json.optInt("needsApp"),
        needsBase = json.optInt("needsBase"),
        standard = json.optBoolean("standard"),
        rollout = json.optInt("rollout", 100),
        withdrawn = json.optBoolean("withdrawn"),
    )

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
}
