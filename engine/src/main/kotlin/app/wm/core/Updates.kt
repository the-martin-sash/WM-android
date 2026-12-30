package app.wm.core

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/** A newer build on GitHub: its page, what is new in it, and the file for this phone. */
data class Update(
    val name: String, val url: String, val notes: List<String> = emptyList(),
    val file: String = "", val sha256: String = "", val size: Long = 0
) {
    fun toText(): String = MiniJson.write(linkedMapOf("name" to name, "url" to url, "notes" to notes, "file" to file, "sha256" to sha256, "size" to size))

    companion object {
        fun parseOrNull(text: String): Update? {
            val m = MiniJson.parseObject(text) ?: return null
            return Update(
                m["name"] as? String ?: return null, m["url"] as? String ?: return null,
                (m["notes"] as? List<*>).orEmpty().filterIsInstance<String>(),
                m["file"] as? String ?: return null, m["sha256"] as? String ?: return null, (m["size"] as? Number)?.toLong() ?: 0
            )
        }
    }
}

object Updates {
    const val HOST = "api.github.com"
    const val PATH = "/repos/the-martin-sash/WM-android/releases?per_page=30"
    /** The same list as a feed. GitHub's API allows 60 questions an hour from one address, and WARP's addresses are shared by many. */
    const val FEED_HOST = "github.com"
    const val FEED_PATH = "/the-martin-sash/WM-android/releases.atom"
    private const val PAGE = "https://github.com/the-martin-sash/WM-android/releases/tag/"
    private const val FILES = "https://github.com/the-martin-sash/WM-android/releases/download/"
    private const val SUMS = "SHA256SUMS.txt"
    /** WM is a fifth of that. */
    private const val MAX_SIZE = 100L shl 20

    /** [files]: names and sizes, null = not known. */
    private class Release(val tag: String, val pre: Boolean, val notes: List<String>, val files: Map<String, Long>?)

    /** WARP+ keys: three groups of eight. */
    fun isLicense(s: String) = Regex("^[0-9A-Za-z]{8}-[0-9A-Za-z]{8}-[0-9A-Za-z]{8}$").matches(s)

    /**
     * The build to offer from GitHub's list of releases. A stable version is
     * offered to everyone; the next test build only to a test build
     * ([testBuild] = its number, 0 for a stable one). null = nothing newer.
     */
    fun pick(json: String, version: String, testBuild: Int): Update? = choose(fromApi(json), version, testBuild)?.first

    /** From the feed: it does not tell test builds from releases, but their tags do. */
    fun pickFromFeed(xml: String, version: String, testBuild: Int): Update? = choose(fromFeed(xml), version, testBuild)?.first

    /**
     * Asks GitHub, the feed if the API refuses, and finds the file for this
     * phone ([abis], best first). A release whose files are still being
     * uploaded is not offered yet.
     */
    fun ask(dialer: Dialer, version: String, testBuild: Int, abis: List<String>): Update? {
        val r = Http.request("GET", HOST, PATH, dialer, mapOf("Accept" to "application/vnd.github+json"), timeoutMs = 10_000)
        val list = if (r.code == 200) fromApi(r.text) else {
            val feed = Http.request("GET", FEED_HOST, FEED_PATH, dialer, timeoutMs = 10_000)
            if (feed.code != 200 || "<feed" !in feed.text) throw IOException("GitHub: HTTP ${r.code}, feed: HTTP ${feed.code}")
            fromFeed(feed.text)
        }
        var left = list
        while (true) {
            val (update, release) = choose(left, version, testBuild) ?: return null
            ready(update, release, dialer, abis)?.let { return it }
            // its files are still on the way: the release before it, if that is news too
            left = left.filter { it !== release }
        }
    }

    private fun ready(update: Update, release: Release, dialer: Dialer, abis: List<String>): Update? {
        val base = FILES + release.tag + "/"
        val sums = Http.fetch(base + SUMS, dialer) { a -> if (a.code == 200) String(a.stream.readBytes(), Charsets.UTF_8) else if (a.code == 404) null else throw IOException("$SUMS: HTTP ${a.code}") }
            ?: return null
        val (file, sha) = fileFor(sums, abis) ?: return null
        val size = release.files?.get(file) ?: Http.fetch(base + file, dialer) { a -> if (a.code == 200) a.total else 0 }
        return if (size in 1..MAX_SIZE) update.copy(file = file, sha256 = sha, size = size) else null
    }

    /** Name and SHA-256 of the APK for the first of [abis] that has one, else of the universal one. */
    internal fun fileFor(sums: String, abis: List<String>): Pair<String, String>? {
        val all = Regex("(?m)^([0-9a-f]{64})[ *]+([A-Za-z0-9._-]+\\.apk)\\s*$").findAll(sums).associate { it.groupValues[2] to it.groupValues[1] }
        return (abis + "universal").firstNotNullOfOrNull { abi -> all.entries.firstOrNull { it.key.endsWith("-$abi.apk") } }?.toPair()
    }

    /**
     * Downloads [u] into [to], going on where a broken connection stopped.
     * [dialer] is asked for anew before each attempt: the tunnel may have been
     * renewed meanwhile. The file is there only if its SHA-256 is right.
     */
    fun download(u: Update, to: File, cancel: Cancel, dialer: () -> Dialer, progress: (Long) -> Unit) {
        val part = File(to.path + ".part")
        part.delete()
        to.delete()
        val url = FILES + u.url.removePrefix(PAGE) + "/" + u.file
        var fails = 0
        while (part.length() < u.size) {
            cancel.check()
            val from = part.length()
            try {
                Http.fetch(url, dialer(), from) { a ->
                    // anything but the rest of the same file: from the beginning
                    if (a.code != 200 && a.code != 206) throw IOException("HTTP ${a.code}")
                    if (a.total > 0 && a.total != u.size) throw BadFile("${a.total} bytes instead of ${u.size}")
                    FileOutputStream(part, a.code == 206).use { out ->
                        var got = if (a.code == 206) from else 0L
                        val buf = ByteArray(32 * 1024)
                        while (true) {
                            cancel.check()
                            val n = a.stream.read(buf)
                            if (n < 0) break
                            got += n
                            if (got > u.size) throw BadFile("more than ${u.size} bytes")
                            out.write(buf, 0, n)
                            progress(got)
                        }
                    }
                }
                if (part.length() < u.size) throw IOException("the file ended early")
            } catch (e: Cancelled) {
                part.delete()
                throw e
            } catch (e: BadFile) {
                part.delete()
                throw e
            } catch (e: Exception) {
                // as long as there is progress a bad network is no reason to give up
                if (part.length() > from) fails = 0
                if (++fails >= 4) { part.delete(); throw IOException(e.message ?: e.toString()) }
                cancel.sleep(2_000L * fails)
            }
        }
        if (sha256(part) != u.sha256) { part.delete(); throw BadFile("wrong SHA-256") }
        if (!part.renameTo(to)) throw IOException("cannot store the file")
    }

    class BadFile(why: String) : IOException(why)

    private fun sha256(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        FileInputStream(f).use { s -> val b = ByteArray(64 * 1024); while (true) { val n = s.read(b); if (n < 0) break; d.update(b, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun fromApi(json: String): List<Release> = (MiniJson.parse(json) as? List<Map<String, Any?>>).orEmpty().filter { it["draft"] != true }.mapNotNull { r ->
        val tag = (r["tag_name"] as? String)?.takeIf { TAG.matches(it) } ?: return@mapNotNull null
        val files = (r["assets"] as? List<Map<String, Any?>>)?.filter { it["state"] == null || it["state"] == "uploaded" }
            ?.associate { (it["name"] as? String).orEmpty() to ((it["size"] as? Number)?.toLong() ?: 0) }
        Release(tag, r["prerelease"] == true, notes(r["body"] as? String ?: ""), files)
    }.filter { it.files == null || SUMS in it.files }

    private fun fromFeed(xml: String): List<Release> = xml.split("<entry>").drop(1).mapNotNull { e ->
        val tag = Regex("/WM-android/releases/tag/([A-Za-z0-9._-]+)").find(e)?.groupValues?.get(1) ?: return@mapNotNull null
        val html = unescape(Regex("<content[^>]*>(.*?)</content>", RegexOption.DOT_MATCHES_ALL).find(e)?.groupValues?.get(1).orEmpty())
        val text = html.replace(Regex("<li[^>]*>\\s*"), "\n- ").replace(Regex("</?(p|h[1-6]|br|ul|ol|div)[^>]*>"), "\n").replace(Regex("<[^>]+>"), "")
        Release(tag, false, notes(unescape(text)), null)
    }

    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")

    /** What a release says about itself: its list items, or its lines if it has no list; without Markdown. */
    internal fun notes(body: String): List<String> {
        val lines = body.lines().map { it.trim() }.filter { it.isNotEmpty() && "Full Changelog" !in it && !it.startsWith("#") && !it.startsWith("<!--") }
        val items = lines.filter { it.startsWith("- ") || it.startsWith("* ") }.map { it.drop(2) }
        return items.ifEmpty { lines }.map { l -> l.replace(Regex("\\[([^\\]]*)]\\([^)]*\\)"), "$1").replace("**", "").replace("`", "").trim().take(300) }.filter { it.isNotEmpty() }.take(12)
    }

    private fun choose(list: List<Release>, version: String, testBuild: Int): Pair<Update, Release>? {
        fun offer(name: String, r: Release) = Update(name, PAGE + r.tag, r.notes) to r
        val stable = list.filter { !it.pre && it.tag.startsWith("v") }.mapNotNull { r -> parts(r.tag.drop(1))?.let { r to it } }
            .maxWithOrNull { a, b -> compare(a.second, b.second) }
        val mine = parts(version) ?: return null
        if (stable != null) {
            val c = compare(stable.second, mine)
            // the finished 0.5.0 replaces the test builds of 0.5.0
            if (c > 0 || c == 0 && testBuild > 0) return offer(stable.first.tag.drop(1), stable.first)
        }
        if (testBuild == 0) return null
        val next = list.mapNotNull { r -> if (r.tag.startsWith("test-")) r.tag.drop(5).toIntOrNull()?.let { r to it } else null }.maxByOrNull { it.second } ?: return null
        return if (next.second > testBuild) offer("test-${next.second}", next.first) else null
    }

    private val TAG = Regex("^[A-Za-z0-9._-]+$")
    private fun parts(v: String): List<Int>? = v.split('.').map { it.toIntOrNull() ?: return null }
    private fun compare(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) (a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }).let { if (it != 0) return it }
        return 0
    }
}
