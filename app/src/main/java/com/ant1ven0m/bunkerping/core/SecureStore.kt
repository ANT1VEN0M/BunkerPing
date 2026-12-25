package com.ant1ven0m.bunkerping.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Локальное шифрованное хранилище профилей и конфигов.
 * Ключ AES-256 создаётся в Android Keystore и не покидает устройство.
 */
class SecureStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("bunkerping_secure_store", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(1 + iv.size + ct.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String? = try {
        val data = Base64.decode(blob, Base64.NO_WRAP)
        val ivLen = data[0].toInt() and 0xFF
        val iv = data.copyOfRange(1, 1 + ivLen)
        val ct = data.copyOfRange(1 + ivLen, data.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        String(cipher.doFinal(ct), Charsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    fun loadConfigs(): List<StoredConfig> {
        val text = prefs.getString(KEY_CONFIGS, null)?.let { decrypt(it) } ?: return emptyList()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                StoredConfig(
                    id = o.optString("id"),
                    name = o.optString("name"),
                    raw = o.optString("raw"),
                    source = o.optString("source"),
                    createdAt = o.optLong("createdAt"),
                    endpoint = o.optString("endpoint").takeIf { it.isNotBlank() && it != "null" },
                    kind = o.optString("kind", "WireGuard"),
                )
            }.filter { it.id.isNotBlank() && it.raw.isNotBlank() }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveConfigs(configs: List<StoredConfig>) {
        val arr = JSONArray()
        configs.forEach { c ->
            arr.put(JSONObject().apply {
                put("id", c.id)
                put("name", c.name)
                put("raw", c.raw)
                put("source", c.source)
                put("createdAt", c.createdAt)
                put("endpoint", c.endpoint ?: "")
                put("kind", c.kind)
            })
        }
        prefs.edit().putString(KEY_CONFIGS, encrypt(arr.toString())).apply()
    }

    fun loadProfiles(defaults: List<GameProfile>): List<GameProfile> {
        val text = prefs.getString(KEY_PROFILES, null)?.let { decrypt(it) }
            ?: return defaults
        return try {
            val arr = JSONArray(text)
            val list = (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val targets = mutableListOf<String>()
                val ta = o.optJSONArray("targets") ?: JSONArray()
                for (j in 0 until ta.length()) targets.add(ta.getString(j))
                GameProfile(o.optString("id"), o.optString("name"), targets)
            }.filter { it.id.isNotBlank() && it.targets.isNotEmpty() }
            if (list.isEmpty()) defaults else list
        } catch (_: Exception) {
            defaults
        }
    }

    fun saveProfiles(profiles: List<GameProfile>) {
        val arr = JSONArray()
        profiles.forEach { p ->
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("targets", JSONArray(p.targets))
            })
        }
        prefs.edit().putString(KEY_PROFILES, encrypt(arr.toString())).apply()
    }

    fun loadMasqueAccount(): MasqueAccount? {
        val text = prefs.getString(KEY_MASQUE, null)?.let { decrypt(it) } ?: return null
        return runCatching { MasqueAccount.fromJson(text) }.getOrNull()
    }

    fun saveMasqueAccount(account: MasqueAccount?) {
        if (account == null) {
            prefs.edit().remove(KEY_MASQUE).apply()
        } else {
            prefs.edit().putString(KEY_MASQUE, encrypt(account.toJson())).apply()
        }
    }

    fun loadMasquePlan(): MasquePlan? {
        val text = prefs.getString(KEY_MASQUE_PLAN, null)?.let { decrypt(it) } ?: return null
        return runCatching { MasquePlan.fromJson(text) }.getOrNull()
    }

    fun saveMasquePlan(plan: MasquePlan?) {
        if (plan == null) {
            prefs.edit().remove(KEY_MASQUE_PLAN).apply()
        } else {
            prefs.edit().putString(KEY_MASQUE_PLAN, encrypt(plan.toJson())).apply()
        }
    }

    fun loadRouteBook(): RouteBook {
        val text = prefs.getString(KEY_ROUTE_BOOK, null)?.let { decrypt(it) } ?: return RouteBook()
        return RouteBook.decode(text)
    }

    fun saveRouteBook(book: RouteBook) {
        prefs.edit().putString(KEY_ROUTE_BOOK, encrypt(book.encode())).apply()
    }

    fun loadSplitMode(): SplitMode {
        val raw = prefs.getString(KEY_SPLIT_MODE, null)?.let { decrypt(it) }
        return SplitMode.fromKey(raw)
    }

    fun saveSplitMode(mode: SplitMode) {
        prefs.edit().putString(KEY_SPLIT_MODE, encrypt(mode.key)).apply()
    }

    fun loadSplitPackages(): Set<String> {
        val text = prefs.getString(KEY_SPLIT_PACKAGES, null)?.let { decrypt(it) } ?: return emptySet()
        return try {
            val arr = JSONArray(text)
            (0 until arr.length()).map { arr.getString(it) }.filter { it.isNotBlank() }.toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    fun saveSplitPackages(packages: Set<String>) {
        val arr = JSONArray()
        packages.sorted().forEach { arr.put(it) }
        prefs.edit().putString(KEY_SPLIT_PACKAGES, encrypt(arr.toString())).apply()
    }

    fun loadSplitGameDeps(): Boolean {
        val raw = prefs.getString(KEY_SPLIT_GAME_DEPS, null)?.let { decrypt(it) }
        return raw?.toBooleanStrictOrNull() ?: true
    }

    fun saveSplitGameDeps(enabled: Boolean) {
        prefs.edit().putString(KEY_SPLIT_GAME_DEPS, encrypt(enabled.toString())).apply()
    }

    fun loadSelectedConfigId(): String? = prefs.getString(KEY_SELECTED, null)
    fun saveSelectedConfigId(id: String?) {
        prefs.edit().apply {
            if (id == null) remove(KEY_SELECTED) else putString(KEY_SELECTED, id)
        }.apply()
    }

    fun loadSelectedProfileId(): String? = prefs.getString(KEY_PROFILE, null)
    fun saveSelectedProfileId(id: String?) {
        prefs.edit().apply {
            if (id == null) remove(KEY_PROFILE) else putString(KEY_PROFILE, id)
        }.apply()
    }

    companion object {
        private const val KEY_ALIAS = "bunkerping_store_key_v1"
        private const val KEY_CONFIGS = "configs_v1"
        private const val KEY_PROFILES = "profiles_v1"
        private const val KEY_SELECTED = "selected_config_v1"
        private const val KEY_PROFILE = "selected_profile_v1"
        private const val KEY_MASQUE = "masque_account_v1"
        private const val KEY_MASQUE_PLAN = "masque_plan_v1"
        private const val KEY_ROUTE_BOOK = "route_book_v1"
        private const val KEY_SPLIT_MODE = "split_mode_v1"
        private const val KEY_SPLIT_PACKAGES = "split_packages_v1"
        private const val KEY_SPLIT_GAME_DEPS = "split_game_deps_v1"
    }
}
