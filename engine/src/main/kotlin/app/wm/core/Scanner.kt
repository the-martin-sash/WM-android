package app.wm.core

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class ScanProgress(val done: Int, val total: Int, val working: Int)

/**
 * Finds working ways with real tunnels. Three at a time at most: Cloudflare
 * drops quick repeated connections of one device key.
 */
class Scanner(
    private val env: Env, private val account: Account, private val postQuantum: Boolean,
    private val cancel: Cancel, private val onFound: (Found) -> Unit = {}, private val progress: (ScanProgress) -> Unit = {}
) {
    /** Set by "take the best one found": the scan ends with what it has. */
    @Volatile var enough = false
        private set
    private val running = java.util.concurrent.CopyOnWriteArrayList<Cancel>()

    fun takeBest() {
        enough = true
        running.forEach { it.cancel() }
    }

    class Found(val way: Way, val latencyMs: Long)

    /** Working ways, best first, three at most; empty when nothing works. */
    fun scan(stages: List<List<Way>>): List<Way> {
        for (stage in stages) {
            val found = check(stage)
            cancel.check()
            if (found.isNotEmpty()) return best(found)
            if (enough) enough = false // nothing to take yet: go on looking
        }
        return emptyList()
    }

    /** Checks all of [ways]; returns what works in the order it was found. */
    fun check(ways: List<Way>): List<Found> {
        val found = java.util.Collections.synchronizedList(ArrayList<Found>())
        val done = java.util.concurrent.atomic.AtomicInteger()
        fun report() = progress(ScanProgress(done.get(), ways.size, found.size))
        report()
        val pool = Executors.newFixedThreadPool(JOBS) { Thread(it, "scan").apply { isDaemon = true } }
        for (w in ways) pool.execute {
            if (enough || cancel.cancelled) return@execute
            val own = Cancel()
            running += own
            try {
                cancel.guard({ own.cancel() }) {
                    if (enough) return@guard
                    val (t, ms) = Tunnel.open(env, account, w, postQuantum, TIMEOUT_MS, own)
                    t.stop()
                    val f = Found(w, ms)
                    found += f
                    onFound(f)
                    env.log("Scan: ${w.label}: $ms ms")
                }
            } catch (_: Cancelled) {
            } catch (e: Exception) {
                env.log("Scan: ${w.label}: ${e.message}")
            } finally {
                running -= own
                done.incrementAndGet()
                if (!enough && !cancel.cancelled) report()
            }
        }
        pool.shutdown()
        pool.awaitTermination(30, TimeUnit.MINUTES)
        return found.toList()
    }

    /** The three quickest to answer, ordered by a short download. */
    private fun best(found: List<Found>): List<Way> {
        val near = shortlist(found)
        if (near.size < 2 || enough) return near
        val speeds = near.associateWith { w ->
            if (enough) return@associateWith 0L
            val own = Cancel()
            running += own
            try {
                cancel.guard({ own.cancel() }) {
                    val (t, _) = Tunnel.open(env, account, w, postQuantum, TIMEOUT_MS, own)
                    try {
                        Http.speed(SPEED_HOST, SPEED_PATH, Dialers.socks(t.socks), 5_000)
                    } finally {
                        t.stop()
                    }
                }
            } catch (_: Exception) {
                0L
            } finally {
                running -= own
            }.also { env.log("Scan: ${w.label}: ${it * 8 / 1_000_000} Mbit/s") }
        }
        cancel.check()
        // a stable sort: without speeds the order by latency stays
        return near.sortedByDescending { speeds[it] ?: 0L }
    }

    companion object {
        const val JOBS = 3
        const val TIMEOUT_MS = 7_000L
        const val SPEED_HOST = "speed.cloudflare.com"
        const val SPEED_PATH = "/__down?bytes=1000000"

        /** Three ways by latency, from different addresses where possible, so one dead address doesn't take all. */
        internal fun shortlist(found: List<Found>): List<Way> {
            val sorted = found.sortedBy { it.latencyMs }
            val first = sorted.distinctBy { it.way.host }.take(3)
            return (first + sorted.filter { it !in first }).take(3).sortedBy { it.latencyMs }.map { it.way }
        }
    }
}

/** The order of attempts when the good ways are already known. */
object Ladder {
    class Step(val way: Way, val timeoutMs: Long)

    fun steps(remembered: List<Way>, sni: String?, net6: Net6 = Net6.NONE): List<Step> {
        val name = sni ?: remembered.firstOrNull()?.sni ?: ScanPlan.DEFAULT_SNI[0]
        val known = remembered.map { if (sni != null) it.copy(sni = sni) else it }
        val host = known.firstOrNull()?.host ?: if (net6 == Net6.ONLY) ScanPlan.HOSTS_V6[0] else ScanPlan.HOSTS[0]
        val h2 = when (host) {
            in ScanPlan.HOSTS_V6 -> ScanPlan.HOSTS_H2_V6[0]
            in ScanPlan.HOSTS -> if (host in ScanPlan.HOSTS_H2) host else ScanPlan.HOSTS_H2[0]
            else -> host
        }
        val v6 = if (net6 == Net6.NONE) emptyList() else listOf(
            Step(Way(false, ScanPlan.HOSTS_V6[0], 443, name), 7_000), Step(Way(true, ScanPlan.HOSTS_H2_V6[0], 443, name), 7_000)
        )
        val out = known.map { Step(it, 12_000) } + listOf(
            Step(Way(false, host, 443, name), 12_000),
            Step(Way(false, host, 8443, name), 12_000),
            Step(Way(true, h2, 443, name), 12_000)
        ) + ScanPlan.HOSTS_H2.filter { h2 in ScanPlan.HOSTS_H2 && it != h2 }.map { Step(Way(true, it, 443, name), 7_000) } + ScanPlan.HOSTS.filter { it != host }.map { Step(Way(false, it, 443, name), 7_000) } + v6
        return out.distinctBy { it.way }
    }

    /** Pause before attempt round [n] (0 = the first repeat), [elapsedMs] since the link was lost. */
    fun delayMs(n: Int, elapsedMs: Long): Long = when {
        elapsedMs > 10 * 60_000 -> 5 * 60_000L
        else -> listOf(0L, 3_000, 5_000, 10_000, 20_000, 30_000).getOrElse(n) { 60_000L }
    }
}
