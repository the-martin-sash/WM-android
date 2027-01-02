package app.wm.core

import java.io.File

/** How Snowflake's broker is asked for a volunteer's proxy: behind a CDN, or through Google's AMP cache. */
enum class Mode(val title: String, val arg: String) {
    FRONTED("Snowflake", "fronted"),
    AMP("Snowflake AMP", "amp"),
}

/**
 * Tor as the last resort when WARP is blocked, reached only over Snowflake:
 * libtor.so is tools/tor/wmtor on Arti and runs libsnowflake.so ([pt]) itself.
 * TCP and names only. [dir] holds Arti's files and is used by one core at a time.
 */
class Tor(private val env: Env, private val dir: File, private val pt: File) {
    /** A working tunnel, how it came about and the time it took. */
    class Link(val tunnel: Tunnel, val mode: Mode, val ms: Long)

    /** What came of one way; [ms] < 0: it did not connect, and [why]. */
    class Result(val mode: Mode, val ms: Long, val why: String = "") {
        val works get() = ms >= 0
        override fun toString() = mode.title + ": " + if (works) "connected in ${ms / 1000} s" else why
    }

    private class NoExit(message: String) : Exception(message)

    /**
     * Connects with the first of [modes] that gets through. [country]: where the
     * sites should see us; when no relay there answers, any other will do.
     */
    fun open(modes: List<Mode>, country: String?, cancel: Cancel, socks: LocalSocks = Net.newSocks(), timeoutMs: Long = 6 * 60_000): Link {
        var last: Exception = IllegalStateException("no attempt")
        for (mode in modes) {
            var want = country
            while (true) try {
                return open(mode, want, cancel, socks, timeoutMs)
            } catch (e: Exception) {
                cancel.check()
                env.log("Tor, ${mode.title}: ${e.message}")
                last = e
                if (e !is NoExit || want == null) break
                env.log("Tor: no exit in $want, taking any country")
                want = null
            }
        }
        throw last
    }

    private fun open(mode: Mode, country: String?, cancel: Cancel, socks: LocalSocks, timeoutMs: Long): Link {
        dir.mkdirs()
        val from = System.nanoTime()
        // The first start loads megabytes over a slow line: it may go on as long as something moves
        val own = Cancel()
        val done = java.util.concurrent.atomic.AtomicBoolean()
        val moved = java.util.concurrent.atomic.AtomicLong(from)
        var shown = ""
        // With the lists of relays still fresh the core is ready before it has reached anybody
        var online = false
        val warnings = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        Thread({
            try {
                while (!done.get()) {
                    own.sleep(1_000)
                    if (System.nanoTime() - moved.get() > STALL_MS * 1_000_000) own.cancel()
                }
            } catch (_: Exception) {}
        }, "tor-stall").apply { isDaemon = true }.start()
        try {
            return cancel.guard({ own.cancel() }) {
                val core = Core.start(
                    env, Core.TOR,
                    listOf("${socks.host}:${socks.port}", mode.arg, File(dir, "cache").absolutePath, File(dir, "state-${mode.arg}").absolutePath, pt.absolutePath),
                    mapOf("WM_PROXY_AUTH" to "${socks.username}:${socks.password}", "WM_COUNTRY" to country.orEmpty()),
                    "WMTOR READY", timeoutMs, own
                ) { line ->
                    if (PROGRESS in line) {
                        moved.set(System.nanoTime())
                        val step = line.substringAfter(PROGRESS)
                        if ("connecting successfully" in step) online = true
                        if (step != shown) { shown = step; env.log("Tor: ${step.take(160)}") }
                    } else if ("WARN" in line && warnings.size < 12 && warnings.add(line.replace(Regex("\\d+"), "#").take(80))) env.log("Tor:${line.take(260)}")
                }
                done.set(true)
                val t = Tunnel(NOWHERE, socks, core, "")
                try {
                    // a request takes its time, a cancelled one need not
                    cancel.guard({ Thread { t.stop() }.start() }) {
                        for (i in 0..4) {
                            if (t.check(WAIT_MS) != null) return@guard true
                            cancel.sleep(1_000)
                        }
                        false
                    }.also { cancel.check(); if (it) return@guard Link(t, mode, (System.nanoTime() - from) / 1_000_000) }
                    if (!online) throw CoreFailed("no way to Tor (${core.lastLine()})", false)
                    throw NoExit("connected, but no answer (${t.lastError}; ${core.lastLine()})")
                } catch (e: Exception) {
                    t.stop()
                    throw e
                }
            }
        } catch (e: Cancelled) {
            cancel.check()
            throw CoreFailed("nothing moves for ${STALL_MS / 1000} s, stopped at ${shown.ifEmpty { "the start" }}", false)
        } finally {
            done.set(true)
        }
    }

    /** One way by itself: does it get through here. */
    fun check(mode: Mode, cancel: Cancel): Result = try {
        val l = open(listOf(mode), null, cancel)
        l.tunnel.stop()
        Result(mode, l.ms)
    } catch (e: Exception) {
        cancel.check()
        Result(mode, -1, why = e.message ?: e.toString())
    }

    companion object {
        /** An answer through three relays and a volunteer's home line takes longer than through WARP. */
        const val WAIT_MS = 20_000
        private const val STALL_MS = 90_000L
        private const val PROGRESS = "WMTOR PROGRESS "
        private const val EXIT = "WMTOR EXIT "
        private val NOWHERE = Way(true, "0.0.0.0", 443, "")

        /** Countries with many of Tor's exits, for the choice on the main screen. */
        val COUNTRIES = listOf("DE", "NL", "US", "SE", "FR", "AT", "CH", "PL", "RO", "GB", "FI", "CA")

        /** Where the traffic leaves now; Cloudflare itself only says "Tor" to that. */
        fun country(t: Tunnel): String? = t.core.said(EXIT)?.trim()?.takeIf { Regex("[A-Z]{2}").matches(it) }

        /** The one that worked last goes first. */
        fun order(last: String?): List<Mode> = Mode.entries.sortedBy { if (it.name == last) 0 else 1 }
    }
}
