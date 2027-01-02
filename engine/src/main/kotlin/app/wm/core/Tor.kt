package app.wm.core

import java.io.File

/**
 * Tor as the last-resort exit, reached only through a Snowflake bridge (libtor.so
 * is wmtor, an Arti front; libsnowflake.so is the pluggable transport it runs).
 * Two ways to meet Snowflake's broker, matching what a phone in Russia could
 * reach: [FRONTED] hidden behind Fastly, [AMP] behind Google's AMP cache. It is
 * slow and carries TCP and names only (no UDP), for when neither WARP nor WARP²
 * get through.
 */
enum class Mode(val title: String, val arg: String) {
    FRONTED("Snowflake", "fronted"),
    AMP("Snowflake AMP", "amp"),
}

/**
 * Runs wmtor (Tor over Snowflake) as one more core. [dir] holds Arti's cache and
 * state and is used by one core at a time; [pt]: the snowflake-client binary.
 */
class Tor(private val env: Env, private val dir: File, private val pt: File) {
    /** A working tunnel, which rendezvous reached it and the time it took. */
    class Link(val tunnel: Tunnel, val mode: Mode, val ms: Long)

    /** What came of one rendezvous; [ms] < 0: it did not connect, and [why]. */
    class Result(val mode: Mode, val ms: Long, val why: String = "") {
        val works get() = ms >= 0
        override fun toString() = mode.title + ": " + if (works) "connected in ${ms / 1000} s" else why
    }

    /**
     * Connects with the first of [modes] that comes up within [timeoutMs] each.
     * Tor takes its time: bootstrapping a circuit over Snowflake is tens of seconds.
     */
    fun open(modes: List<Mode>, timeoutMs: Long, cancel: Cancel, socks: LocalSocks = Net.newSocks()): Link {
        dir.mkdirs()
        if (!pt.exists()) throw IllegalStateException("snowflake is missing")
        var last: Exception = IllegalStateException("no attempt")
        for (mode in modes) {
            cancel.check()
            val from = System.nanoTime()
            try {
                val core = Core.start(
                    env, Core.TOR,
                    listOf("127.0.0.1:${socks.port}", mode.arg, File(dir, "cache").absolutePath, File(dir, "state").absolutePath, pt.absolutePath),
                    mapOf("WM_PROXY_AUTH" to "${socks.username}:${socks.password}"),
                    "WMTOR READY", timeoutMs, cancel
                )
                val t = Tunnel(NOWHERE, socks, core, "")
                try {
                    for (i in 0..3) {
                        if (t.check(12_000) != null) {
                            cancel.check()
                            return Link(t, mode, (System.nanoTime() - from) / 1_000_000)
                        }
                        cancel.sleep(1_000)
                    }
                    throw CoreFailed("connected, but no answer (${t.lastError})", false)
                } catch (e: Exception) {
                    t.stop()
                    throw e
                }
            } catch (e: Cancelled) {
                throw e
            } catch (e: Exception) {
                cancel.check()
                env.log("Tor, ${mode.title}: ${e.message}")
                last = e
            }
        }
        throw last
    }

    /** One rendezvous by itself: does it bring up a circuit here. */
    fun check(mode: Mode, cancel: Cancel, timeoutMs: Long = 150_000): Result = try {
        val l = open(listOf(mode), timeoutMs, cancel)
        try {
            Result(mode, l.ms)
        } finally {
            l.tunnel.stop()
        }
    } catch (e: Cancelled) {
        throw e
    } catch (e: Exception) {
        cancel.check()
        Result(mode, -1, why = e.message ?: e.toString())
    }

    companion object {
        private val NOWHERE = Way(true, "0.0.0.0", 443, "")
    }
}
