package app.wm.android

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import app.wm.core.Account
import app.wm.core.MiniJson
import app.wm.core.Net
import app.wm.core.Way
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Settings, the WARP account and the ways that worked. */
class Store(context: Context) {
    private val p = context.getSharedPreferences("wm", Context.MODE_PRIVATE)

    var account: Account?
        get() = p.getString("account", null)?.let { Vault.open(it) }?.let { Account.parseOrNull(it) }
        set(v) = p.edit(commit = true) {
            if (v == null) remove("account") else putString("account", Vault.seal(v.toText()))
            putLong("account_at", System.currentTimeMillis())
        }
    val accountAgeMs: Long get() = System.currentTimeMillis() - p.getLong("account_at", 0)

    /** The user's own site name; "" = Cloudflare's; null = WM decides. */
    var sni: String?
        get() = p.getString("sni", null)?.takeIf { it.isEmpty() || Net.isDomain(it) }
        set(v) = p.edit { if (v == null) remove("sni") else putString("sni", v) }

    var postQuantum: Boolean
        get() = p.getBoolean("pq", false)
        set(v) = p.edit { putBoolean("pq", v) }

    /** The way used last, for the settings screen. */
    val lastWay: Way? get() = p.getString("last", null)?.let { Way.listFromText(it) }?.firstOrNull()

    /** Ways that worked on [network], best first. HTTP/3 is kept for 30 days, HTTP/2 for one: HTTP/3 may be back. */
    fun ways(network: String): List<Way> {
        val m = p.getString("ways:$network", null)?.let { MiniJson.parseObject(it) } ?: return emptyList()
        val age = System.currentTimeMillis() - ((m["at"] as? Number)?.toLong() ?: 0)
        val ways = Way.listFromText(MiniJson.write(m["ways"]))
        val keep = if (ways.firstOrNull()?.http2 == true) DAY else 30 * DAY
        return if (age in 0..keep) ways else emptyList()
    }

    fun remember(network: String, ways: List<Way>) = p.edit {
        putString("ways:$network", MiniJson.write(linkedMapOf("at" to System.currentTimeMillis(), "ways" to ways.take(3).map { it.toMap() })))
        ways.firstOrNull()?.let { putString("last", Way.listToText(listOf(it))) }
    }

    fun forgetWays() = p.edit { p.all.keys.filter { it.startsWith("ways:") || it == "last" }.forEach { remove(it) } }

    companion object {
        const val DAY = 24 * 3600_000L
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
