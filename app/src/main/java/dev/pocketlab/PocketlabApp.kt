package dev.pocketlab

import android.app.Application
import dev.pocketlab.data.Lab
import dev.pocketlab.data.SecureStore
import dev.pocketlab.ssh.SlimCryptoProvider
import kotlinx.coroutines.launch

class PocketlabApp : Application() {
    lateinit var lab: Lab
        private set

    override fun onCreate() {
        super.onCreate()
        SlimCryptoProvider.install()
        lab = labOverride ?: Lab(SecureStore(this))
        instance = this
        dev.pocketlab.ssh.TerminalSessions.KeepAlive.sync = { n -> dev.pocketlab.ssh.KeepAliveService.sync(this, n) }
        dev.pocketlab.alerts.Alerts.sync(this, lab.store.config.value.backgroundAlerts)
        // The widget follows the app's own refreshes while it's open.
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default).launch {
            lab.snapshot.collect { snap -> if (!snap.refreshing) runCatching { dev.pocketlab.widget.StatusWidget.update(this@PocketlabApp, lab.config, snap) } }
        }
        dev.pocketlab.security.AppLock.start(lab.store.config.value.appLock)
        dev.pocketlab.net.Reach.mode = { lab.store.config.value.tailscale }
        dev.pocketlab.net.Reach.tagged = {
            dev.pocketlab.net.Reach.taggedFrom(lab.snapshot.value.clusters.values.flatMap { it.guests }.map { it.name to it.tags })
        }
        dev.pocketlab.net.Reach.clusterAway = {
            dev.pocketlab.net.Reach.awayHosts(lab.store.config.value.clusters.map { it.baseUrl to it.awayUrl })
        }
        // Joining or leaving Wi-Fi, or Tailscale switching on or off: try the home address first again.
        runCatching {
            getSystemService(android.net.ConnectivityManager::class.java).registerDefaultNetworkCallback(
                object : android.net.ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: android.net.Network) = dev.pocketlab.net.Reach.reset()
                })
        }
    }

    companion object {
        lateinit var instance: PocketlabApp
            private set
        /** Tests swap in a Lab with an in-memory key; the app never sets this. */
        @Volatile var labOverride: Lab? = null
        val lab get() = labOverride ?: instance.lab
    }
}
