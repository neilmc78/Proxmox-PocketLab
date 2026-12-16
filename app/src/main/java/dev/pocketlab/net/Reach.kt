package dev.pocketlab.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Settings → Tailscale routing. */
enum class TailscaleMode { HOME, AUTO, TAILSCALE }

/**
 * Home and away addresses: a cluster or SSH host can have a second, "away" address (its Tailscale IP
 * or MagicDNS name, or for an LXC a Tailscale IP in its Proxmox tags) that's tried when the home one
 * doesn't answer. Remembers which one answered last, so after the first fallback the away address is
 * tried first until the phone's network changes.
 */
object Reach {
    /** Read on every connection, so a change in Settings applies to the next one. Set by the app from its config. */
    @Volatile var mode: () -> TailscaleMode = { TailscaleMode.AUTO }

    /** Guest name (lowercase) → Tailscale IP from its Proxmox tags, from the latest refresh. Set by the app. */
    @Volatile var tagged: () -> Map<String, String> = { emptyMap() }

    /** Home host → away host, from each cluster's address and Tailscale address. Set by the app. */
    @Volatile var clusterAway: () -> Map<String, String> = { emptyMap() }

    /**
     * The node a cluster is reached at, by its home host, mapped to the host of the cluster's Tailscale
     * address: an SSH host at the same address (the node's own, and its LXCs reached through it) uses
     * that Tailscale host too, so it isn't typed twice.
     */
    fun awayHosts(clusters: List<Pair<String, String?>>): Map<String, String> =
        clusters.mapNotNull { (base, away) ->
            val h = urlHost(base) ?: return@mapNotNull null
            val a = away?.let(::urlHost) ?: return@mapNotNull null
            h to a
        }.toMap()

    private fun urlHost(url: String): String? =
        runCatching { java.net.URI(url.trim()).host?.trim('[', ']')?.lowercase()?.takeIf { it.isNotEmpty() } }.getOrNull()

    /** A tag that is a Tailscale address: an IPv4 address in 100.64.0.0/10. */
    fun tailscaleIp(tag: String): String? {
        val p = tag.trim().split('.').takeIf { it.size == 4 }?.map { it.toIntOrNull() ?: return null } ?: return null
        if (p.any { it !in 0..255 }) return null
        return if (p[0] == 100 && p[1] in 64..127) p.joinToString(".") else null
    }

    /** name → IP for guests tagged with exactly one Tailscale address; names that repeat with different IPs are left out. */
    fun taggedFrom(guests: List<Pair<String, List<String>>>): Map<String, String> =
        guests.mapNotNull { (name, tags) -> tags.mapNotNull(::tailscaleIp).distinct().singleOrNull()?.let { name.lowercase() to it } }
            .groupBy({ it.first }, { it.second }).mapNotNull { (n, ips) -> ips.distinct().singleOrNull()?.let { n to it } }.toMap()

    /** First attempt's connect timeout when there's another address to try: a LAN answers well within it. */
    const val FAST_CONNECT_MS = 4_000

    private val _away = MutableStateFlow<Set<String>>(emptySet())
    /** Ids of clusters/hosts whose away address answered last. */
    val away: StateFlow<Set<String>> = _away.asStateFlow()

    /**
     * Addresses to try, in order, each paired with whether it's the away one. Home: only the home
     * address. Tailscale: the away one first (no wait for the home one), home as a fallback.
     * Auto: whichever answered last first.
     */
    fun <T> order(id: String, home: T, away: T?): List<Pair<T, Boolean>> = when {
        away == null || mode() == TailscaleMode.HOME -> listOf(home to false)
        mode() == TailscaleMode.TAILSCALE || id in _away.value -> listOf(away to true, home to false)
        else -> listOf(home to false, away to true)
    }

    fun answered(id: String, viaAway: Boolean) = _away.update { if (viaAway) it + id else it - id }

    /** New network (Wi-Fi joined or left, VPN on or off): start from the home address again. */
    fun reset() { _away.value = emptySet() }

    /** The connection never got as far as the server: the other address is worth trying. */
    fun unreachable(e: Throwable): Boolean {
        var t: Throwable? = e
        while (t != null) {
            when (t) {
                is ConnectException, is NoRouteToHostException, is UnknownHostException -> return true
                is SocketTimeoutException -> if (t.message?.contains("connect", ignoreCase = true) == true) return true
                is InterruptedIOException -> if (t.message?.contains("connect", ignoreCase = true) == true) return true
            }
            t = t.cause
        }
        return false
    }
}
