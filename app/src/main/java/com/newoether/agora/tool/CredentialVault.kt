package com.newoether.agora.tool

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Credential vault for the agent browser.
 *
 * Entries are encrypted with an AES-256-GCM key that lives in the Android Keystore
 * (hardware-backed where available) and never leaves it. The model can ask for a
 * login to be filled (browser_fill_login) but the values are only ever written into
 * the page by [BrowserController.fillLogin] — they are never returned in a tool
 * result, shown in the UI after saving, or logged.
 */
object CredentialVault {

    data class EntryMeta(val site: String, val username: String)

    internal data class Entry(val site: String, val username: String, val password: String)

    private const val PREFS = "agora_browser_vault"
    private const val KEY_BLOB = "blob_v1"
    private const val KEY_ALIAS = "agora_browser_vault_key"

    /** "https://www.GitHub.com/login" -> "github.com". Blank stays blank. */
    fun normalizeSite(raw: String): String {
        var s = raw.trim().lowercase()
        if (s.isBlank()) return ""
        if (!s.contains("://")) s = "https://$s"
        val host = runCatching { URI(s).host }.getOrNull().orEmpty()
        return host.removePrefix("www.")
    }

    fun list(context: Context): List<EntryMeta> =
        readAll(context).map { EntryMeta(it.site, it.username) }.sortedBy { it.site }

    fun add(context: Context, siteRaw: String, username: String, password: String): Boolean {
        val site = normalizeSite(siteRaw)
        if (site.isBlank() || username.isBlank() || password.isEmpty()) return false
        val entries = readAll(context).filterNot {
            it.site == site && it.username == username
        } + Entry(site, username, password)
        return writeAll(context, entries)
    }

    fun delete(context: Context, site: String, username: String) {
        writeAll(context, readAll(context).filterNot { it.site == site && it.username == username })
    }

    /**
     * Find the entry for [siteRaw] (or the current page host when blank). The fill is
     * only allowed when the page actually being shown is on the credential's own site
     * (or a subdomain of it), so a model cannot trick the vault into typing a password
     * into some other site. Returns null when there is no safe match.
     */
    internal fun findForPage(context: Context, siteRaw: String?, pageUrl: String): Entry? {
        val pageHost = normalizeSite(pageUrl)
        if (pageHost.isBlank()) return null
        val wanted = siteRaw?.let { normalizeSite(it) }.orEmpty()
        return readAll(context).firstOrNull { entry ->
            (wanted.isBlank() || entry.site == wanted) &&
                (pageHost == entry.site || pageHost.endsWith(".${entry.site}"))
        }
    }

    private fun readAll(context: Context): List<Entry> {
        val blob = prefs(context).getString(KEY_BLOB, null) ?: return emptyList()
        return runCatching {
            val parts = blob.split(":", limit = 2)
            val iv = Base64.decode(parts[0], Base64.NO_WRAP)
            val cipherText = Base64.decode(parts[1], Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            val json = String(cipher.doFinal(cipherText), Charsets.UTF_8)
            val array = JSONArray(json)
            List(array.length()) { i ->
                val o = array.getJSONObject(i)
                Entry(o.optString("site"), o.optString("username"), o.optString("password"))
            }.filter { it.site.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    private fun writeAll(context: Context, entries: List<Entry>): Boolean = runCatching {
        val array = JSONArray()
        entries.forEach { e ->
            array.put(
                JSONObject()
                    .put("site", e.site)
                    .put("username", e.username)
                    .put("password", e.password),
            )
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val blob = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(
                cipher.doFinal(array.toString().toByteArray(Charsets.UTF_8)),
                Base64.NO_WRAP,
            )
        prefs(context).edit().putString(KEY_BLOB, blob).apply()
        true
    }.getOrDefault(false)

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }
}
