package app.wm.core

/** The names Cloudflare's WARP API answers under; the requests are the same. */
object WarpApi {
    /** The older name; Russian networks block it. */
    const val HOST_OLD = "api.cloudflareclient.com"
    /** The name Cloudflare's own client uses since 2026.6.0. */
    const val HOST_NEW = "api.devices.cloudflare.com"
    /** Its addresses as Cloudflare publishes them for firewalls: DNS is not needed. */
    val NEW_ADDRESSES = listOf(
        "162.159.137.105", "162.159.138.105",
        "2606:4700:7::a29f:8969", "2606:4700:7::a29f:8a69"
    )
    const val PATH = "/v0a5641/reg"
    // As the 1.1.1.1 app sends them (after ViRb3/wgcf, MIT)
    val HEADERS = mapOf(
        "User-Agent" to "1.1.1.1/6.38.9-5641 (Android 16.0.0)",
        "CF-Client-Version" to "a-6.38.9-5641",
        "Content-Type" to "application/json; charset=UTF-8"
    )
}
