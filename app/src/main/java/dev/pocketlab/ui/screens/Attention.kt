package dev.pocketlab.ui.screens

import dev.pocketlab.data.AppConfig
import dev.pocketlab.data.LabSnapshot
import dev.pocketlab.ui.Routes
import dev.pocketlab.ui.components.Health
import dev.pocketlab.ui.components.bytes
import dev.pocketlab.ui.components.pct

/**
 * One "Needs attention" item. [key] names the problem, not its numbers ("disk 91%" and "disk 92%"
 * are the same problem), so a background alert fires once per problem, not on every check.
 */
data class Attention(val key: String, val title: String, val detail: String, val health: Health, val route: String)

/** Everything that needs attention, worst-first as found. Overview shows it; background alerts notify it. */
fun attentionItems(cfg: AppConfig, snap: LabSnapshot, now: Long): List<Attention> =
buildList {
    cfg.clusters.forEach { cl ->
        val st = snap.clusters[cl.id]
        if (st?.error != null) add(Attention("cluster:${cl.id}", cl.name, st.error, Health.BAD, Routes.editCluster(cl.id)))
        st?.nodes?.filter { !it.online }?.forEach { add(Attention("offline:${cl.id}/${it.name}", it.name, "Node offline", Health.BAD, Routes.node(cl.id, it.name))) }
        st?.nodes?.filter { it.online && it.maxMem > 0 && it.mem.toDouble() / it.maxMem > 0.92 }
            ?.forEach { add(Attention("mem:${cl.id}/${it.name}", it.name, "Memory above 92%", Health.WARN, Routes.node(cl.id, it.name))) }
        // Storage counted once even when shared (an NFS share is listed under every node).
        st?.nodes?.filter { it.online }?.flatMap { n -> n.storages.map { n.name to it } }?.distinctBy { (n, s) -> if (s.shared) s.name else "$n/${s.name}" }
            ?.filter { (_, s) -> (s.fraction ?: 0.0) >= DISK_WARN }
            ?.forEach { (n, s) -> add(Attention("storage:${cl.id}/${if (s.shared) s.name else "$n/${s.name}"}", s.name, "Storage ${pct(s.fraction!!)} full · ${bytes(s.used)} of ${bytes(s.total)}", Health.WARN, Routes.node(cl.id, n))) }
        snap.backups[cl.id]?.let { b ->
            dev.pocketlab.data.BackupRules.problems(b, st?.guests.orEmpty(), now / 1000).forEach { p ->
                add(Attention("backup:${cl.id}/${p.guest?.vmid ?: p.node}/${if (p.failed) "failed" else "stale"}", p.guest?.name ?: p.node, p.text, if (p.failed) Health.BAD else Health.WARN,
                    p.guest?.let { Routes.guest(cl.id, it.node, it.type.api, it.vmid) } ?: Routes.node(cl.id, p.node)))
            }
        }
        st?.guests?.filter { (it.diskFraction ?: 0.0) >= DISK_WARN }?.forEach {
            add(Attention("disk:${cl.id}/${it.vmid}", it.name, "Disk ${pct(it.diskFraction!!)} full · ${bytes(it.disk)} of ${bytes(it.maxDisk)}", Health.WARN, Routes.guest(cl.id, it.node, it.type.api, it.vmid)))
        }
    }
    cfg.allHosts().forEach { h ->
        val st = snap.hosts[h.id]
        // LXC Docker hosts have no host page of their own: their problems open Workloads → Docker.
        val page = if (h.pctVmid != null) Routes.workloads("Docker") else Routes.host(h.id)
        if (st?.error != null) add(Attention("host:${h.id}", h.name, st.error, Health.BAD, page))
        else if (st?.dockerMissing == true) add(Attention("nodocker:${h.id}", h.name, "Docker isn't installed: open to turn it off", Health.WARN, page))
        else if (st?.dockerError != null) add(Attention("docker:${h.id}", h.name, "Docker: ${st.dockerError}", Health.WARN, page))
        st?.containers?.filter { it.healthState() == Health.BAD }?.forEach {
            add(Attention("container:${h.id}/${it.id}", it.name, it.status, Health.BAD, Routes.container(h.id, it.id)))
        }
    }
}
