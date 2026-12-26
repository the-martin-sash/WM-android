package app.wm.core

/** A newer build on GitHub. */
data class Update(val name: String, val url: String)

object Updates {
    const val HOST = "api.github.com"
    const val PATH = "/repos/the-martin-sash/WM-android/releases?per_page=30"
    /** The same list as a feed. GitHub's API allows 60 questions an hour from one address, and WARP's addresses are shared by many. */
    const val FEED_HOST = "github.com"
    const val FEED_PATH = "/the-martin-sash/WM-android/releases.atom"
    private const val PAGE = "https://github.com/the-martin-sash/WM-android/releases/tag/"

    /** WARP+ keys: three groups of eight. */
    fun isLicense(s: String) = Regex("^[0-9A-Za-z]{8}-[0-9A-Za-z]{8}-[0-9A-Za-z]{8}$").matches(s)

    /**
     * The build to offer from GitHub's list of releases. A stable version is
     * offered to everyone; the next test build only to a test build
     * ([testBuild] = its number, 0 for a stable one). null = nothing newer.
     */
    @Suppress("UNCHECKED_CAST")
    fun pick(json: String, version: String, testBuild: Int): Update? {
        val list = (MiniJson.parse(json) as? List<Map<String, Any?>>).orEmpty().filter { it["draft"] != true }
        val tags = list.mapNotNull { r -> (r["tag_name"] as? String)?.let { it to (r["prerelease"] == true) } }
        return choose(tags, version, testBuild)
    }

    /** From the feed: it does not tell test builds from releases, but their tags do. */
    fun pickFromFeed(xml: String, version: String, testBuild: Int): Update? =
        choose(Regex("/WM-android/releases/tag/([A-Za-z0-9._-]+)").findAll(xml).map { it.groupValues[1] to false }.distinct().toList(), version, testBuild)

    /** Asks GitHub, the feed if the API refuses. */
    fun ask(dialer: Dialer, version: String, testBuild: Int): Update? {
        val r = Http.request("GET", HOST, PATH, dialer, mapOf("Accept" to "application/vnd.github+json"), timeoutMs = 10_000)
        if (r.code == 200) return pick(r.text, version, testBuild)
        val feed = Http.request("GET", FEED_HOST, FEED_PATH, dialer, timeoutMs = 10_000)
        if (feed.code != 200 || "<feed" !in feed.text) throw java.io.IOException("GitHub: HTTP ${r.code}, feed: HTTP ${feed.code}")
        return pickFromFeed(feed.text, version, testBuild)
    }

    private fun choose(tags: List<Pair<String, Boolean>>, version: String, testBuild: Int): Update? {
        val stable = tags.filter { !it.second && it.first.startsWith("v") }.mapNotNull { (t, _) -> parts(t.drop(1))?.let { t to it } }
            .maxWithOrNull { a, b -> compare(a.second, b.second) }
        val mine = parts(version) ?: return null
        if (stable != null) {
            val c = compare(stable.second, mine)
            // the finished 0.5.0 replaces the test builds of 0.5.0
            if (c > 0 || c == 0 && testBuild > 0) return Update(stable.first.drop(1), PAGE + stable.first)
        }
        if (testBuild == 0) return null
        val next = tags.mapNotNull { (t, _) -> if (t.startsWith("test-")) t.drop(5).toIntOrNull() else null }.maxOrNull() ?: return null
        return if (next > testBuild) Update("test-$next", PAGE + "test-$next") else null
    }

    private fun parts(v: String): List<Int>? = v.split('.').map { it.toIntOrNull() ?: return null }
    private fun compare(a: List<Int>, b: List<Int>): Int {
        for (i in 0 until maxOf(a.size, b.size)) (a.getOrElse(i) { 0 } - b.getOrElse(i) { 0 }).let { if (it != 0) return it }
        return 0
    }
}
