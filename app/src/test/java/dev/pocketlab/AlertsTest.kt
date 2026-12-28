package dev.pocketlab

import dev.pocketlab.data.AppConfig
import dev.pocketlab.data.ProxmoxCluster
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Robolectric: the problems' routes are built with android.net.Uri. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class AlertsTest {
    @Test fun backgroundAlertsNotifyEachProblemOnce() {
        val cl = ProxmoxCluster(id = "c1", name = "home", baseUrl = "https://a", tokenId = "x@pve!t", tokenSecret = "s")
        val cfg = AppConfig(clusters = listOf(cl))
        fun snap(vararg nodes: dev.pocketlab.proxmox.PveNode) = dev.pocketlab.data.LabSnapshot(
            clusters = mapOf("c1" to dev.pocketlab.data.ClusterState(nodes = nodes.toList(), loaded = true)))
        val offline = dev.pocketlab.proxmox.PveNode("c1", "pve3", false, 0.0, 8, 0, 16_000_000_000, 0)
        val busy = { used: Long -> dev.pocketlab.proxmox.PveNode("c1", "pve1", true, 0.1, 8, used, 16_000_000_000, 100) }

        val a = dev.pocketlab.ui.screens.attentionItems(cfg, snap(offline, busy(15_000_000_000)), 0)
        assertEquals(listOf("offline:c1/pve3", "mem:c1/pve1"), a.map { it.key })
        val (first, seen) = dev.pocketlab.alerts.Alerts.diff(a, emptySet())
        assertEquals(2, first.size)                                                         // both new: notified

        // Same problems, memory a bit higher: nothing new.
        val b = dev.pocketlab.ui.screens.attentionItems(cfg, snap(offline, busy(15_500_000_000)), 0)
        val (second, seen2) = dev.pocketlab.alerts.Alerts.diff(b, seen)
        assertTrue(second.isEmpty())

        // pve3 back online, then offline again: notified again.
        val (_, seen3) = dev.pocketlab.alerts.Alerts.diff(dev.pocketlab.ui.screens.attentionItems(cfg, snap(busy(15_500_000_000)), 0), seen2)
        val (again, _) = dev.pocketlab.alerts.Alerts.diff(dev.pocketlab.ui.screens.attentionItems(cfg, snap(offline, busy(15_500_000_000)), 0), seen3)
        assertEquals(listOf("offline:c1/pve3"), again.map { it.key })
        assertFalse(seen.any { it.contains("pve") })                                        // stored hashed, no names
    }

    @Test fun widgetSummary() {
        val w = dev.pocketlab.widget.StatusWidget
        val cl = ProxmoxCluster(id = "c1", name = "home", baseUrl = "https://a", tokenId = "x@pve!t", tokenSecret = "s")
        val cfg = AppConfig(clusters = listOf(cl))
        val up = dev.pocketlab.proxmox.PveNode("c1", "pve1", true, 0.1, 8, 4_000_000_000, 16_000_000_000, 100)
        val down = dev.pocketlab.proxmox.PveNode("c1", "pve3", false, 0.0, 8, 0, 16_000_000_000, 0)
        fun snap(vararg n: dev.pocketlab.proxmox.PveNode) = dev.pocketlab.data.LabSnapshot(
            clusters = mapOf("c1" to dev.pocketlab.data.ClusterState(nodes = n.toList(), loaded = true)), updatedAt = 1_000)

        assertEquals("Open Pocketlab to add your lab", w.summarize(AppConfig(), dev.pocketlab.data.LabSnapshot(), 0).counts)

        val good = w.summarize(cfg, snap(up), 0)
        assertEquals("All good", good.headline)
        assertEquals("1 of 1 hosts up · 0 running", good.counts)
        assertEquals(dev.pocketlab.ui.components.Health.OK, good.health)

        val bad = w.summarize(cfg, snap(up, down), 0)
        assertEquals("1 problem", bad.headline)
        assertEquals("pve3: Node offline", bad.detail)
        assertEquals(dev.pocketlab.ui.components.Health.BAD, bad.health)

        // App lock on: the home screen doesn't name anything.
        val locked = w.summarize(cfg.copy(appLock = true), snap(up, down), 0)
        assertEquals("1 problem", locked.headline)
        assertFalse(locked.detail.contains("pve3"))
    }
}
