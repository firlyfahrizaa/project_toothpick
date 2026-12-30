package com.toothpick.downloader.auth

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.webkit.CookieManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class LoginPlatform(
    val key: String,
    val label: String,
    val shortPrefix: String,
    val loginUrl: String,
    val matchDomains: List<String>,
    val authCookieGroups: List<Set<String>>,
)

data class StoredAccount(
    val id: String,
    val platformKey: String,
    val label: String,
    val createdAtMs: Long,
)

object SupportedLoginPlatforms {
    val all = listOf(
        LoginPlatform(
            key = "instagram",
            label = "Instagram",
            shortPrefix = "IG",
            loginUrl = "https://www.instagram.com/accounts/login/",
            matchDomains = listOf("instagram.com"),
            authCookieGroups = listOf(setOf("sessionid")),
        ),
        LoginPlatform(
            key = "facebook",
            label = "Facebook",
            shortPrefix = "FB",
            loginUrl = "https://m.facebook.com/login/",
            matchDomains = listOf("facebook.com", "fb.watch"),
            authCookieGroups = listOf(setOf("c_user", "xs")),
        ),
        LoginPlatform(
            key = "twitter",
            label = "X / Twitter",
            shortPrefix = "X",
            loginUrl = "https://x.com/i/flow/login",
            matchDomains = listOf("x.com", "twitter.com"),
            authCookieGroups = listOf(setOf("auth_token")),
        ),
        LoginPlatform(
            key = "threads",
            label = "Threads",
            shortPrefix = "Threads",
            loginUrl = "https://www.threads.net/login",
            matchDomains = listOf("threads.net", "threads.com"),
            authCookieGroups = listOf(setOf("sessionid")),
        ),
        LoginPlatform(
            key = "youtube",
            label = "YouTube",
            shortPrefix = "YT",
            loginUrl = "https://accounts.google.com/ServiceLogin?service=youtube",
            matchDomains = listOf("youtube.com", "youtu.be"),
            authCookieGroups = listOf(setOf("SAPISID"), setOf("__Secure-3PSID"), setOf("SID")),
        ),
        LoginPlatform(
            key = "tiktok",
            label = "TikTok",
            shortPrefix = "TikTok",
            loginUrl = "https://www.tiktok.com/login",
            matchDomains = listOf("tiktok.com"),
            authCookieGroups = listOf(setOf("sessionid"), setOf("sid_tt"), setOf("sessionid_ss")),
        ),
        LoginPlatform(
            key = "reddit",
            label = "Reddit",
            shortPrefix = "Reddit",
            loginUrl = "https://www.reddit.com/login/",
            matchDomains = listOf("reddit.com", "redd.it"),
            authCookieGroups = listOf(setOf("reddit_session"), setOf("token_v2")),
        ),
    )

    fun prefixFor(platformKey: String): String =
        all.firstOrNull { it.key == platformKey }?.shortPrefix
            ?: platformKey.replaceFirstChar { it.uppercase() }
}

/**
 * Stores multi-account Netscape cookies encrypted at rest with Android Keystore AES-256-GCM.
 */
class CookieJarManager(private val appContext: Context) {

    private val cookieDir = File(appContext.filesDir, "cookies_enc").apply { mkdirs() }
    private val metaFile = File(cookieDir, "accounts_meta.json")
    private val keyAlias = "toothpick_cookie_jar_aes_v1"

    private val _accounts = MutableStateFlow<List<StoredAccount>>(emptyList())
    val accounts: StateFlow<List<StoredAccount>> = _accounts.asStateFlow()

    private val _selectedAccountByPlatform = MutableStateFlow<Map<String, String?>>(emptyMap())
    val selectedAccountByPlatform: StateFlow<Map<String, String?>> = _selectedAccountByPlatform.asStateFlow()

    private val _savedPlatforms = MutableStateFlow<Set<String>>(emptySet())
    val savedPlatforms: StateFlow<Set<String>> = _savedPlatforms.asStateFlow()

    init {
        // A killed process cannot run the finally block below.
        removeTempCookies()
        loadAndMigrate()
    }

    private fun accountFile(accountId: String): File = File(cookieDir, "acc_$accountId.enc")

    private fun loadAndMigrate() {
        val loadedAccounts = mutableListOf<StoredAccount>()
        val loadedSelected = mutableMapOf<String, String?>()

        if (metaFile.exists()) {
            runCatching {
                val root = JSONObject(metaFile.readText(Charsets.UTF_8))
                val arr = root.optJSONArray("accounts") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val platformKey = obj.optString("platformKey").takeIf { it.isNotBlank() } ?: continue
                    val label = obj.optString("label").takeIf { it.isNotBlank() } ?: "Account 1"
                    val createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis())
                    if (accountFile(id).exists()) {
                        loadedAccounts.add(StoredAccount(id, platformKey, label, createdAtMs))
                    }
                }
                val selObj = root.optJSONObject("selected")
                if (selObj != null) {
                    val keys = selObj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = selObj.optString(k).takeIf { it.isNotBlank() }
                        if (v != null && loadedAccounts.any { it.id == v && it.platformKey == k }) {
                            loadedSelected[k] = v
                        }
                    }
                }
            }
        }

        var migrated = false
        for (i in loadedAccounts.indices) {
            val acc = loadedAccounts[i]
            if (!acc.label.contains(" : ")) {
                val prefix = SupportedLoginPlatforms.prefixFor(acc.platformKey)
                loadedAccounts[i] = acc.copy(label = "$prefix : ${acc.label}")
                migrated = true
            }
        }
        cookieDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".enc") && !it.name.startsWith("acc_") }
            ?.forEach { legacyFile ->
                val platformKey = legacyFile.name.removeSuffix(".enc")
                val id = "${platformKey}_${UUID.randomUUID().toString().take(8)}"
                val target = accountFile(id)
                if (legacyFile.renameTo(target)) {
                    val label = nextLabelIn(loadedAccounts, platformKey)
                    val ts = legacyFile.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
                    loadedAccounts.add(StoredAccount(id, platformKey, label, ts))
                    migrated = true
                }
            }

        publish(loadedAccounts, loadedSelected, persist = migrated || !metaFile.exists())
    }

    private fun publish(
        accounts: List<StoredAccount>,
        selected: Map<String, String?>,
        persist: Boolean = true,
    ) {
        val cleanSelected = selected.filter { (plat, accId) ->
            accId != null && accounts.any { it.id == accId && it.platformKey == plat }
        }
        _accounts.value = accounts
        _selectedAccountByPlatform.value = cleanSelected
        _savedPlatforms.value = accounts.map { it.platformKey }.toSet()
        if (persist) persistMeta(accounts, cleanSelected)
    }

    private fun persistMeta(accounts: List<StoredAccount>, selected: Map<String, String?>) {
        val root = JSONObject()
        val arr = JSONArray()
        for (acc in accounts) {
            arr.put(
                JSONObject()
                    .put("id", acc.id)
                    .put("platformKey", acc.platformKey)
                    .put("label", acc.label)
                    .put("createdAtMs", acc.createdAtMs),
            )
        }
        root.put("accounts", arr)
        val selObj = JSONObject()
        for ((k, v) in selected) {
            if (!v.isNullOrBlank()) selObj.put(k, v)
        }
        root.put("selected", selObj)
        runCatching { metaFile.writeText(root.toString(), Charsets.UTF_8) }
    }

    private fun nextLabelIn(list: List<StoredAccount>, platformKey: String): String {
        val prefix = SupportedLoginPlatforms.prefixFor(platformKey)
        val existing = list.filter { it.platformKey == platformKey }.map { it.label }.toSet()
        var n = 1
        while ("$prefix : Account $n" in existing) n++
        return "$prefix : Account $n"
    }

    fun formatAccountLabel(platform: LoginPlatform, usernameOrFallback: String?): String {
        val cleaned = sanitizeUsername(usernameOrFallback)
        val base = if (cleaned != null) {
            "${platform.shortPrefix} : $cleaned"
        } else {
            nextLabelIn(_accounts.value, platform.key)
        }
        val existing = _accounts.value.filter { it.platformKey == platform.key }.map { it.label }.toSet()
        if (base !in existing) return base
        var n = 2
        while ("$base ($n)" in existing) n++
        return "$base ($n)"
    }

    private fun sanitizeUsername(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw
            .trim()
            .trim('"', '\'', ' ')
            .removePrefix("@")
            .removePrefix("u/")
            .replace(Regex("""[\r\n\t]+"""), " ")
            .trim()
            .take(32)
        if (cleaned.isBlank() || cleaned.equals("null", ignoreCase = true) || cleaned.equals("undefined", ignoreCase = true)) {
            return null
        }
        return cleaned
    }

    private fun inferUsernameFromCookies(
        platform: LoginPlatform,
        pairs: List<Triple<String, String, String>>,
    ): String? {
        val map = pairs.associate { it.second to it.third }
        return when (platform.key) {
            "instagram", "threads" -> {
                sanitizeUsername(map["ds_user"])
                    ?: map["ds_user_id"]?.takeIf { it.all(Char::isDigit) }?.let { "id_$it" }
            }
            "facebook" -> map["c_user"]?.takeIf { it.all(Char::isDigit) }?.let { "id_$it" }
            "twitter" -> {
                val twid = map["twid"]?.let { Uri.decode(it) }
                twid?.substringAfter("u=", "")?.takeIf { it.isNotBlank() }?.let { "id_$it" }
            }
            "tiktok" -> map["uid_tt"]?.take(10)?.takeIf { it.isNotBlank() }?.let { "id_$it" }
            else -> null
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getEntry(keyAlias, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plain)
        return byteArrayOf(iv.size.toByte()) + iv + ciphertext
    }

    private fun decrypt(blob: ByteArray): ByteArray {
        if (blob.size < 2) return ByteArray(0)
        val ivLen = blob[0].toInt() and 0xFF
        if (blob.size <= 1 + ivLen) return ByteArray(0)
        val iv = blob.copyOfRange(1, 1 + ivLen)
        val ciphertext = blob.copyOfRange(1 + ivLen, blob.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }

    private fun collectWebViewCookiePairs(platform: LoginPlatform): List<Triple<String, String, String>> {
        val cm = CookieManager.getInstance()
        val result = mutableListOf<Triple<String, String, String>>()
        val seen = mutableSetOf<String>()

        for (domain in platform.matchDomains) {
            val urls = listOf("https://www.$domain", "https://m.$domain", "https://$domain")
            for (u in urls) {
                val raw = cm.getCookie(u) ?: continue
                for (pair in raw.split(";")) {
                    val trimmed = pair.trim()
                    val idx = trimmed.indexOf('=')
                    if (idx <= 0) continue
                    val name = trimmed.substring(0, idx).trim()
                    val value = trimmed.substring(idx + 1).trim()
                    if (name.isEmpty() || value.isEmpty() || value.equals("deleted", ignoreCase = true)) continue
                    if (seen.add("$domain:$name")) {
                        result.add(Triple(domain, name, value))
                    }
                }
            }
        }
        return result
    }

    fun hasAuthCookiesInWebView(platform: LoginPlatform): Boolean {
        if (platform.authCookieGroups.isEmpty()) return false
        val names = collectWebViewCookiePairs(platform).mapTo(mutableSetOf()) { it.second }
        return platform.authCookieGroups.any { group -> group.all { it in names } }
    }

    fun saveFromWebView(platform: LoginPlatform, detectedUsername: String? = null): StoredAccount? {
        CookieManager.getInstance().flush()
        val pairs = collectWebViewCookiePairs(platform)
        if (pairs.isEmpty()) return null
        val expiry = (System.currentTimeMillis() / 1000L) + 86400L * 90L
        val lines = mutableListOf("# Netscape HTTP Cookie File", "# Generated by Toothpick")
        for ((domain, name, value) in pairs) {
            lines.add(".$domain\tTRUE\t/\tTRUE\t$expiry\t$name\t$value")
        }
        val username = sanitizeUsername(detectedUsername) ?: inferUsernameFromCookies(platform, pairs)
        val formattedLabel = formatAccountLabel(platform, username)
        return saveAccountNetscape(platform.key, lines.joinToString("\n"), formattedLabel)
    }

    fun importNetscapeContent(platformKey: String, content: String, label: String? = null): StoredAccount? {
        val clean = content.trim()
        if (clean.isEmpty()) return null
        val normalized = if (clean.startsWith("# Netscape")) {
            clean
        } else {
            "# Netscape HTTP Cookie File\n$clean"
        }
        return saveAccountNetscape(platformKey, normalized, label)
    }

    private fun saveAccountNetscape(platformKey: String, netscape: String, label: String?): StoredAccount {
        val curAccounts = _accounts.value
        val id = "${platformKey}_${UUID.randomUUID().toString().take(8)}"
        val resolvedLabel = label?.trim()?.takeIf { it.isNotEmpty() } ?: nextLabelIn(curAccounts, platformKey)
        val account = StoredAccount(
            id = id,
            platformKey = platformKey,
            label = resolvedLabel,
            createdAtMs = System.currentTimeMillis(),
        )
        val encrypted = encrypt(netscape.toByteArray(Charsets.UTF_8))
        accountFile(id).writeBytes(encrypted)
        publish(curAccounts + account, _selectedAccountByPlatform.value)
        return account
    }

    fun readNetscapeForAccount(accountId: String): String? {
        val file = accountFile(accountId)
        if (!file.exists()) return null
        return runCatching {
            String(decrypt(file.readBytes()), Charsets.UTF_8)
        }.getOrNull()
    }

    fun selectAccount(platformKey: String, accountId: String?) {
        val next = _selectedAccountByPlatform.value.toMutableMap()
        if (accountId == null) {
            next.remove(platformKey)
        } else if (_accounts.value.any { it.id == accountId && it.platformKey == platformKey }) {
            next[platformKey] = accountId
        }
        publish(_accounts.value, next)
    }

    fun deleteAccount(accountId: String) {
        accountFile(accountId).delete()
        removeTempCookies(accountId)
        val nextAccounts = _accounts.value.filterNot { it.id == accountId }
        val nextSelected = _selectedAccountByPlatform.value.filterValues { it != accountId }
        publish(nextAccounts, nextSelected)
    }

    fun platformKeyForUrl(url: String): String? {
        val host = runCatching { Uri.parse(url).host?.lowercase() }.getOrNull() ?: return null
        for (p in SupportedLoginPlatforms.all) {
            if (p.matchDomains.any { host == it || host.endsWith(".$it") }) {
                return p.key
            }
        }
        return if (_accounts.value.any { it.platformKey == "custom" }) "custom" else null
    }

    fun isAutoModeForPlatform(platformKey: String): Boolean =
        _selectedAccountByPlatform.value[platformKey] == null

    fun candidateAccountsForUrl(url: String): List<StoredAccount> {
        val key = platformKeyForUrl(url) ?: return emptyList()
        val platAccounts = _accounts.value.filter { it.platformKey == key }
        if (platAccounts.isEmpty()) return emptyList()
        val selectedId = _selectedAccountByPlatform.value[key]
        return if (selectedId != null) {
            platAccounts.filter { it.id == selectedId }.ifEmpty { platAccounts }
        } else {
            platAccounts
        }
    }

    fun getCookieHeaderForAccount(accountId: String, url: String): String? =
        readNetscapeForAccount(accountId)?.let { scopedCookieHeader(it, url) }

    fun getCookieHeaderForUrl(url: String): String? {
        val acc = candidateAccountsForUrl(url).firstOrNull() ?: return null
        return getCookieHeaderForAccount(acc.id, url)
    }

    suspend fun <T> withTemporaryCookies(accountId: String?, block: suspend (File?) -> Result<T>): Result<T> {
        if (accountId == null) return block(null)
        val netscape = readNetscapeForAccount(accountId)
            ?: return Result.failure(IllegalStateException("Account unavailable. Check the link again."))
        var tmp: File? = null
        return try {
            tmp = File.createTempFile("toothpick_cookies_${accountId}_", ".txt", appContext.cacheDir)
            tmp.writeText(netscape, Charsets.UTF_8)
            block(tmp)
        } catch (e: java.io.IOException) {
            Result.failure(e)
        } finally {
            tmp?.delete()
        }
    }

    private fun removeTempCookies(accountId: String? = null) {
        appContext.cacheDir.listFiles()?.filter {
            it.name.startsWith("toothpick_cookies_") && it.name.endsWith(".txt") &&
                (accountId == null || it.name == "toothpick_cookies_$accountId.txt" ||
                    it.name.startsWith("toothpick_cookies_${accountId}_"))
        }?.forEach { it.delete() }
    }

    fun clearPlatform(platformKey: String) {
        val toDelete = _accounts.value.filter { it.platformKey == platformKey }
        for (acc in toDelete) {
            accountFile(acc.id).delete()
            removeTempCookies(acc.id)
        }
        val nextAccounts = _accounts.value.filterNot { it.platformKey == platformKey }
        val nextSelected = _selectedAccountByPlatform.value - platformKey
        publish(nextAccounts, nextSelected)
    }

    fun clearAll() {
        cookieDir.listFiles()?.forEach { it.delete() }
        removeTempCookies()
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
        publish(emptyList(), emptyMap(), persist = false)
    }
}
