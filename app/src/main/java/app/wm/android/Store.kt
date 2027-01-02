package app.wm.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import app.wm.core.Account
import app.wm.core.AwgAccount
import app.wm.core.Endpoint
import app.wm.core.Exit
import app.wm.core.MiniJson
import app.wm.core.Net
import app.wm.core.Net6
import app.wm.core.Plan
import app.wm.core.Protocol
import app.wm.core.Update
import app.wm.core.Way
import app.wm.core.Wrap
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

enum class AppsMode { ALL, EXCEPT, ONLY }

/** Settings, the WARP account and the ways that worked. */
class Store(context: Context) {
    private val p = context.getSharedPreferences("wm", Context.MODE_PRIVATE)

    var account: Account?
        get() = p.getString("account", null)?.let { Vault.open(it) }?.let { Account.parseOrNull(it) }
        set(v) = p.edit(commit = true) {
            if (v == null) remove("account") else putString("account", Vault.seal(v.toText()))
            putLong("account_at", System.currentTimeMillis())
        }
    /** The second account: made through the tunnel, used when Cloudflare turns the first one down. */
    var spare: Account?
        get() = p.getString("spare", null)?.let { Vault.open(it) }?.let { Account.parseOrNull(it) }
        set(v) = p.edit(commit = true) { if (v == null) remove("spare") else putString("spare", Vault.seal(v.toText())) }

    /** An account from a file becomes the main one, the one there was the spare; false = it is the main one already. */
    fun adopt(a: Account): Boolean {
        val old = account
        if (old?.toText() == a.toText()) return false
        if (old != null) spare = old
        account = a
        return true
    }

    /** The AmneziaWG device; its WARP account has nothing to do with the other two. */
    var awg: AwgAccount?
        get() = p.getString("awg", null)?.let { Vault.open(it) }?.let { AwgAccount.parseOrNull(it) }
        set(v) = p.edit(commit = true) { if (v == null) remove("awg") else putString("awg", Vault.seal(v.toText())) }

    /** The device of the second tunnel, for WARP inside WARP. */
    var inner: AwgAccount?
        get() = p.getString("inner", null)?.let { Vault.open(it) }?.let { AwgAccount.parseOrNull(it) }
        set(v) = p.edit(commit = true) { if (v == null) remove("inner") else putString("inner", Vault.seal(v.toText())) }
    var exit: Exit
        get() = p.getString("exit", null).let { s -> Exit.entries.firstOrNull { it.name == s } ?: Exit.CLOUDFLARE }
        set(v) = p.edit { putString("exit", v.name) }
    /** The button "Psiphon" on the main screen: a spare way, hidden unless asked for. */
    var psiphon: Boolean
        get() = p.getBoolean("psiphon", false)
        set(v) = p.edit { putBoolean("psiphon", v) }
    /** The button "Tor" on the main screen: the last-resort way over Snowflake, off unless asked for. */
    var tor: Boolean
        get() = p.getBoolean("tor", false)
        set(v) = p.edit { putBoolean("tor", v) }
    /** The country Tor's traffic should leave from; null = any, which is quicker. */
    var torCountry: String?
        get() = p.getString("tor_country", null)
        set(v) = p.edit { if (v == null) remove("tor_country") else putString("tor_country", v) }
    /** The way to Tor that worked last, by its name in Mode. */
    var torMode: String?
        get() = p.getString("tor_mode", null)
        set(v) = p.edit { putString("tor_mode", v) }
    /** What the last connection or check of Tor found, for the settings. */
    var torLast: String?
        get() = p.getString("tor_last", null)
        set(v) = p.edit { putString("tor_last", v) }

    /** Psiphon's wrappings that the check found working on [network], the quickest first. */
    fun wraps(network: String): List<Wrap> = p.getString("wraps:$network", null).orEmpty().split(",").mapNotNull { n -> Wrap.entries.firstOrNull { it.name == n } }
    fun setWraps(network: String, l: List<Wrap>) = p.edit { putString("wraps:$network", l.joinToString(",") { it.name }) }
    /** The country the user chose for WARP² (its gateway is preferred); null = WM picks the fastest. */
    var warpCountry: String?
        get() = p.getString("warp_country", null)
        set(v) = p.edit { if (v == null) remove("warp_country") else putString("warp_country", v) }

    /** Wrapping and country of the last connection through Psiphon, for the settings. */
    var psiphonLast: String?
        get() = p.getString("psiphon_last", null)
        set(v) = p.edit { putString("psiphon_last", v) }

    /** The MASQUE device for the quick exit. */
    var quick: Account?
        get() = p.getString("quick", null)?.let { Vault.open(it) }?.let { Account.parseOrNull(it) }
        set(v) = p.edit(commit = true) { if (v == null) remove("quick") else putString("quick", Vault.seal(v.toText())) }
    /** The country of the gateway that worked last for WARP inside WARP. */
    var gateway: String?
        get() = p.getString("gateway", null)
        set(v) = p.edit { putString("gateway", v) }

    var autostart: Boolean
        get() = p.getBoolean("autostart", false)
        set(v) = p.edit { putBoolean("autostart", v) }
    /** The user has WM on; after an update of the app it comes back by itself. */
    var wanted: Boolean
        get() = p.getBoolean("wanted", false)
        set(v) = p.edit { putBoolean("wanted", v) }

    /** The WARP+ key and the devices Cloudflare has taken or refused it on. */
    var license: String?
        get() = p.getString("license", null)?.let { Vault.open(it) }
        set(v) = p.edit(commit = true) {
            if (v == null) remove("license") else putString("license", Vault.seal(v))
            remove("license_devices")
        }
    var licensed: Set<String>
        get() = p.getStringSet("license_devices", null)?.toSet() ?: emptySet()
        set(v) = p.edit(commit = true) { putStringSet("license_devices", v) }

    fun dropAccounts() {
        account = null
        spare = null
        awg = null
        inner = null
        quick = null
        spareTriedAt = 0
    }

    var checkUpdates: Boolean
        get() = p.getBoolean("updates", true)
        set(v) = p.edit { putBoolean("updates", v) }
    var updatesCheckedAt: Long
        get() = p.getLong("updates_at", 0)
        set(v) = p.edit { putLong("updates_at", v) }
    /** What GitHub last had to offer to this very build. */
    var update: Update?
        get() = p.getString("offer", null)?.takeIf { it.startsWith(BUILD) }?.let { Update.parseOrNull(it.removePrefix(BUILD)) }
        set(v) = p.edit { if (v == null) remove("offer") else putString("offer", BUILD + v.toText()) }
    /** The version the user does not want to hear about any more. */
    var skipped: String?
        get() = p.getString("skipped", null)
        set(v) = p.edit { putString("skipped", v) }
    /** When the user agreed to an update and was sent for the permission to install; giving it may restart WM. 0 = not waiting. */
    var agreedAt: Long
        get() = p.getLong("agreed_at", 0)
        set(v) = p.edit(commit = true) { putLong("agreed_at", v) }
    /** The file is with Android: the next start of WM is the new version. */
    var installing: Boolean
        get() = p.getBoolean("installing", false)
        set(v) = p.edit(commit = true) { putBoolean("installing", v) }

    var protocol: Protocol
        get() = Protocol.entries.getOrElse(p.getInt("protocol", 0)) { Protocol.AUTO }
        set(v) = p.edit { putInt("protocol", v.ordinal) }
    var fixed: Endpoint?
        get() = p.getString("fixed", null)?.let { Endpoint.parse(it) }
        set(v) = p.edit { if (v == null) remove("fixed") else putString("fixed", v.toString()) }
    fun plan(net6: Net6 = Net6.NONE) = Plan(sni, protocol, fixed, net6)

    /** The apps get IPv6 through the tunnel; otherwise it is closed for them, not let around. */
    var ipv6: Boolean
        get() = p.getBoolean("ipv6", true)
        set(v) = p.edit { putBoolean("ipv6", v) }

    fun backToAuto() {
        protocol = Protocol.AUTO
        fixed = null
    }

    /** The spare account becomes the main one; false when there is none. */
    fun useSpare(): Boolean {
        val s = spare ?: return false
        account = s
        spare = null
        spareTriedAt = 0
        return true
    }

    /** When making the spare account was last tried: once a day is enough if Cloudflare refuses. */
    var spareTriedAt: Long
        get() = p.getLong("spare_tried", 0)
        set(v) = p.edit { putLong("spare_tried", v) }

    val accountAgeMs: Long get() = System.currentTimeMillis() - p.getLong("account_at", 0)

    /** The user's own site name; "" = Cloudflare's; null = WM decides. */
    var sni: String?
        get() = p.getString("sni", null)?.takeIf { it.isEmpty() || Net.isDomain(it) }
        set(v) = p.edit { if (v == null) remove("sni") else putString("sni", v) }

    var postQuantum: Boolean
        get() = p.getBoolean("pq", false)
        set(v) = p.edit { putBoolean("pq", v) }

    /** The link is gone: true = the apps wait, false = after 10 s they go around the tunnel. */
    var pause: Boolean
        get() = p.getBoolean("pause", true)
        set(v) = p.edit { putBoolean("pause", v) }

    var appsMode: AppsMode
        get() = AppsMode.entries.getOrElse(p.getInt("apps_mode", 0)) { AppsMode.ALL }
        set(v) = p.edit { putInt("apps_mode", v.ordinal) }
    var apps: Set<String>
        get() = p.getStringSet("apps", null)?.toSet() ?: emptySet()
        set(v) = p.edit { putStringSet("apps", v) }
    /** Torrent clients go around the tunnel, except those in [torrentsKept]. */
    var torrentsDirect: Boolean
        get() = p.getBoolean("torrents_direct", true)
        set(v) = p.edit { putBoolean("torrents_direct", v) }
    var torrentsKept: Set<String>
        get() = p.getStringSet("torrents_kept", null)?.toSet() ?: emptySet()
        set(v) = p.edit { putStringSet("torrents_kept", v) }

    /** A question to the user that is asked only once; true the first time. */
    fun firstTime(what: String): Boolean = !p.getBoolean("asked_$what", false).also { if (!it) p.edit { putBoolean("asked_$what", true) } }

    /** The way used last, for the settings screen. */
    val lastWay: Way? get() = p.getString("last", null)?.let { Way.listFromText(it) }?.firstOrNull()

    /** Ways that worked on [network], best first. HTTP/3 is kept for 30 days, the others for one: HTTP/3 may be back. */
    fun ways(network: String): List<Way> {
        val m = p.getString("ways:$network", null)?.let { MiniJson.parseObject(it) } ?: return emptyList()
        val age = System.currentTimeMillis() - ((m["at"] as? Number)?.toLong() ?: 0)
        val ways = Way.listFromText(MiniJson.write(m["ways"]))
        val keep = if (ways.firstOrNull()?.let { it.http2 || it.awg } == true) DAY else 30 * DAY
        return if (age in 0..keep) ways else emptyList()
    }

    fun remember(network: String, ways: List<Way>) = p.edit {
        putString("ways:$network", MiniJson.write(linkedMapOf("at" to System.currentTimeMillis(), "ways" to ways.take(3).map { it.toMap() })))
        ways.firstOrNull()?.let {
            putString("last", Way.listToText(listOf(it)))
            if (!it.http2 && !it.awg) putString("h3:$network", MiniJson.write(linkedMapOf("at" to System.currentTimeMillis(), "way" to it.toMap())))
        }
    }

    /** The HTTP/3 way that worked on [network] last, within 30 days: it may be back although a slower one was needed since. */
    @Suppress("UNCHECKED_CAST")
    fun lastH3(network: String): Way? {
        val m = p.getString("h3:$network", null)?.let { MiniJson.parseObject(it) } ?: return null
        val age = System.currentTimeMillis() - ((m["at"] as? Number)?.toLong() ?: 0)
        return if (age in 0..30 * DAY) (m["way"] as? Map<String, Any?>)?.let { Way.fromMap(it) } else null
    }

    /** Android's number of the mobile connection WM worked on last; it is another one after mobile data was off. */
    var mobile: Long
        get() = p.getLong("mobile", 0)
        set(v) = p.edit { putLong("mobile", v) }

    fun forgetWays() = p.edit { p.all.keys.filter { it.startsWith("ways:") || it.startsWith("h3:") || it == "last" }.forEach { remove(it) } }

    companion object {
        const val DAY = 24 * 3600_000L
        private const val BUILD = BuildConfig.VERSION_NAME + "/" + BuildConfig.TEST_BUILD + "\n"
    }
}

/** AES-256-GCM with a key that never leaves the Android Keystore. */
private object Vault {
    private const val ALIAS = "wm_account"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build()
            )
            generateKey()
        }
    }

    fun seal(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        return Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray()), Base64.NO_WRAP)
    }

    /** null when the Keystore lost the key: a new account is made then. */
    fun open(sealed: String): String? = try {
        val raw = Base64.decode(sealed, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw, 0, 12)) }
        String(c.doFinal(raw, 12, raw.size - 12))
    } catch (_: Exception) {
        null
    }
}
