package app.wm.core

import java.security.SecureRandom

/** Gets a free WARP device from Cloudflare, over whichever road is open. */
class Registrar(private val env: Env, private val cancel: Cancel, private val v6First: Boolean = false) {
    private val addresses = WarpApi.NEW_ADDRESSES.sortedBy { (':' in it) != v6First }

    /** Cloudflare itself answered with an error. */
    class Refused(val code: Int, step: String) : Exception("$step: HTTP $code")

    class Road(val name: String, val host: String, val dialer: Dialer)

    /**
     * The roads in order: the new name by its published addresses, the old one
     * with its address from encrypted DNS, both with a cut ClientHello, and at
     * last through Opera.
     */
    fun register(): Account = overRoads(::registerVia)

    /** The same for the AmneziaWG device. */
    fun registerAwg(): AwgAccount = overRoads(::registerAwgVia)

    /** Puts a WARP+ key on a device; Cloudflare's "no" is final. Returns the kind of the account, "free" for one without WARP+. */
    fun setLicense(deviceId: String, token: String, key: String): String =
        overRoads({ setLicenseVia(it, deviceId, token, key) }, answerIsFinal = true)

    fun setLicenseVia(road: Road, deviceId: String, token: String, key: String): String {
        val path = "${WarpApi.PATH}/$deviceId/account"
        call(road, "PUT", path, "WARP+ key", token, MiniJson.write(mapOf("license" to key)))
        val a = MiniJson.parseObject(call(road, "GET", path, "account", token, null))
        return a?.get("account_type") as? String ?: "unknown"
    }

    private fun <T : Any> overRoads(make: (Road) -> T, answerIsFinal: Boolean = false): T {
        var refusals = 0
        fun attempt(r: Road): T? {
            cancel.check()
            return try {
                val a = make(r)
                env.log("Account: done, ${r.name}")
                a
            } catch (e: Cancelled) {
                throw e
            } catch (e: Exception) {
                env.log("Account, ${r.name}: ${e.message ?: e.javaClass.simpleName}")
                if (e is Refused) {
                    if (answerIsFinal) throw e
                    refusals++
                }
                null
            }
        }
        // Cloudflare answering with an error means the road is open: more roads
        // from the same address would only get the same answer
        for (r in plainNew()) { attempt(r)?.let { return it }; if (refusals >= 2) break }
        if (refusals < 2) {
            val old = Doh.resolve(WarpApi.HOST_OLD, v6First).take(2)
            for (ip in old) {
                attempt(Road("${WarpApi.HOST_OLD} at $ip", WarpApi.HOST_OLD, Dialers.direct(ip)))?.let { return it }
                if (refusals >= 2) break
            }
            if (refusals < 2) for (r in masked(old)) { attempt(r)?.let { return it }; if (refusals >= 2) break }
        }
        env.log("Account: trying through Opera")
        return viaOpera(make)
    }

    fun plainNew() = addresses.map { Road("${WarpApi.HOST_NEW} at $it", WarpApi.HOST_NEW, Dialers.direct(it)) }

    fun masked(oldAddresses: List<String>): List<Road> = HelloSplit.Mode.entries.flatMap { m ->
        listOfNotNull(
            Road("${WarpApi.HOST_NEW}, cut hello ($m)", WarpApi.HOST_NEW, Dialers.split(addresses[0], m)),
            oldAddresses.firstOrNull()?.let { Road("${WarpApi.HOST_OLD}, cut hello ($m)", WarpApi.HOST_OLD, Dialers.split(it, m)) }
        )
    }

    fun viaOpera(): Account = viaOpera(::registerVia)

    private fun <T : Any> viaOpera(make: (Road) -> T): T = Opera.use(env, cancel) { d ->
        try {
            make(Road("Opera, ${WarpApi.HOST_NEW}", WarpApi.HOST_NEW, d))
        } catch (e: Cancelled) {
            throw e
        } catch (e: Exception) {
            if (e is Refused) throw e
            env.log("Account, Opera, ${WarpApi.HOST_NEW}: ${e.message}")
            make(Road("Opera, ${WarpApi.HOST_OLD}", WarpApi.HOST_OLD, d))
        }.also { env.log("Account: done through Opera") }
    }

    /** One registration: a new device, then its MASQUE key. New keys every time: Cloudflare refuses a known one. */
    fun registerVia(road: Road): Account {
        val root = newDevice(road, Net.base64(ByteArray(32).also { SecureRandom().nextBytes(it) }))
        val id = root["id"] as? String ?: throw IllegalStateException("no device id in the answer")
        val token = root["token"] as? String ?: throw IllegalStateException("no token in the answer")
        val key = Account.newDeviceKey()
        val enrolled = call(road, "PATCH", "${WarpApi.PATH}/$id", "MASQUE key", token, Account.enrollBody(key.publicKeyBase64))
        val license = (root["account"] as? Map<*, *>)?.get("license") as? String
        return Account.fromEnrollAnswer(enrolled, key, token, license.orEmpty())
    }

    /** A device that stays with WireGuard. */
    fun registerAwgVia(road: Road): AwgAccount {
        val (private, public) = Awg.newKeys(env)
        return AwgAccount.fromRegistration(newDevice(road, public), private)
    }

    private fun newDevice(road: Road, publicKey: String): Map<String, Any?> {
        val tos = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", java.util.Locale.US).format(java.util.Date())
        val reg = call(road, "POST", WarpApi.PATH, "registration", null, MiniJson.write(linkedMapOf(
            "fcm_token" to "", "install_id" to "", "key" to publicKey, "locale" to "en_US",
            "model" to "Android", "tos" to tos, "serial_number" to "", "os_version" to "16",
            "key_type" to "curve25519", "tunnel_type" to "wireguard"
        )))
        return MiniJson.parseObject(reg) ?: throw IllegalStateException("unexpected answer")
    }

    private fun call(road: Road, method: String, path: String, step: String, token: String?, body: String?): String {
        cancel.check()
        val headers = if (token == null) WarpApi.HEADERS else WarpApi.HEADERS + ("Authorization" to "Bearer $token")
        val r = Http.request(method, road.host, path, road.dialer, headers, body, timeoutMs = 7_000)
        if (r.code != 200) throw Refused(r.code, step)
        return r.text
    }
}
