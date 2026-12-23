package app.wm.core

/** A newer build on GitHub. */
data class Update(val name: String, val url: String)

object Updates {
    const val HOST = "api.github.com"
    const val PATH = "/repos/the-martin-sash/WM-android/releases?per_page=30"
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
