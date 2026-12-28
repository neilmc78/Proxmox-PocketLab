package dev.pocketlab.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Checks GitHub for a newer Pocketlab release. The only request the app makes to anything but your
 * own servers, it sends nothing about you, and it can be turned off in Settings.
 */
object Updates {
    const val REPO = "neilmc78/Proxmox-PocketLab"
    /** Always the newest release on GitHub, no API call needed. */
    const val LATEST_URL = "https://github.com/$REPO/releases/latest"
    private const val API = "https://api.github.com/repos/$REPO/releases/latest"
    private const val DAY_MS = 24 * 60 * 60_000L

    data class Release(val version: String, val url: String, val apkUrl: String?, val apkName: String?)

    sealed interface State {
        data object Unknown : State
        data object Checking : State
        data class UpToDate(val latest: Release) : State
        data class Available(val latest: Release) : State
        data class Failed(val reason: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Unknown)
    val state: StateFlow<State> = _state.asStateFlow()
    @Volatile private var checkedAt = 0L

    /** Tests show a state without the network. */
    internal fun setForTest(s: State) { _state.value = s }

    private val http by lazy {
        OkHttpClient.Builder().callTimeout(15, TimeUnit.SECONDS).build()
    }

    /** Checks unless one succeeded in the last day ([force]: always). */
    suspend fun check(currentVersion: String, abis: List<String>, force: Boolean = false) {
        if (!force && System.currentTimeMillis() - checkedAt < DAY_MS && _state.value !is State.Failed) return
        if (_state.value is State.Checking) return
        val before = _state.value
        _state.value = State.Checking
        _state.value = try {
            val body = withContext(Dispatchers.IO) {
                http.newCall(Request.Builder().url(API)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "Pocketlab").build()).execute().use { r ->
                    if (!r.isSuccessful) throw java.io.IOException("GitHub answered ${r.code}")
                    r.body.string()
                }
            }
            val rel = parse(body, abis)
            checkedAt = System.currentTimeMillis()
            if (isNewer(rel.version, currentVersion)) State.Available(rel) else State.UpToDate(rel)
        } catch (e: Exception) {
            if (before is State.Available || before is State.UpToDate) before
            else State.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    /** The release, with the APK for the first of [abis] (the phone's preferred order) it has. */
    internal fun parse(json: String, abis: List<String>): Release {
        val o = Json.parseToJsonElement(json).jsonObject
        val tag = o["tag_name"]!!.jsonPrimitive.content
        // Only ever link to this repository's own pages, whatever the answer says.
        val url = o["html_url"]?.jsonPrimitive?.content?.takeIf { it.startsWith("https://github.com/$REPO/") } ?: LATEST_URL
        val apks = o["assets"]?.jsonArray.orEmpty().map { it.jsonObject }
            .mapNotNull { a ->
                val name = a["name"]?.jsonPrimitive?.content ?: return@mapNotNull null
                val dl = a["browser_download_url"]?.jsonPrimitive?.content ?: return@mapNotNull null
                if (name.endsWith(".apk") && dl.startsWith("https://github.com/$REPO/releases/download/")) name to dl else null
            }
        val apk = abis.firstNotNullOfOrNull { abi -> apks.firstOrNull { it.first.contains(abi) } } ?: apks.singleOrNull()
        return Release(tag.removePrefix("v"), url, apk?.second, apk?.first)
    }

    /** "1.0.13" newer than "1.0.12" (or "1.0.12-dev.4": a dev build counts as its base version). */
    internal fun isNewer(latest: String, current: String): Boolean {
        fun parts(v: String) = v.removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(latest); val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }
}
