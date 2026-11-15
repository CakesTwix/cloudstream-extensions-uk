package com.lagradost.sync

import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey

object SyncStorage {

    // TODO: Перед публічним використанням зберігати bearer-токен через
    // Android Keystore/зашифроване сховище, а не загальний DataStore хоста.
    var creds: SyncCreds?
        get() = getKey("CLOUDSYNC_CREDS")
        set(value) {
            setKey("CLOUDSYNC_CREDS", value)
        }

    internal val deviceIdentityLock = Any()

    var installDeviceIdFallback: String?
        get() = getKey("CLOUDSYNC_INSTALL_DEVICE_ID")
        set(value) {
            setKey("CLOUDSYNC_INSTALL_DEVICE_ID", value)
        }

    var syncV2Migrated: Boolean
        get() = getKey("CLOUDSYNC_V2_MIGRATED") ?: false
        set(value) {
            setKey("CLOUDSYNC_V2_MIGRATED", value)
        }

    /** Детальний лог синхронізації (перемикач у налаштуваннях плагіна). */
    var debugLogs: Boolean
        get() = getKey("CLOUDSYNC_DEBUG_LOGS") ?: false
        set(value) {
            setKey("CLOUDSYNC_DEBUG_LOGS", value)
        }

    private val baselineStore = ScopedSyncBaselineStore(
        read = { key -> getKey<String>(key) },
        write = { key, value -> setKey(key, value) },
    )

    internal fun getCategoryBaseline(
        credentials: SyncCredentialsSnapshot,
        category: SyncCategory,
    ): SyncCategoryBaseline = baselineStore.get(credentials, category)

    internal fun setCategoryBaseline(
        credentials: SyncCredentialsSnapshot,
        category: SyncCategory,
        baseline: SyncCategoryBaseline,
    ) = baselineStore.set(credentials, category, baseline)

    // Kept for the existing settings display; sync cycles always pass an immutable account snapshot.
    fun getCategoryTimestamp(category: SyncCategory): Long =
        creds?.immutableSnapshot()?.let { getCategoryBaseline(it, category).timestamp } ?: 0L

    internal fun getCategoryTimestamp(
        credentials: SyncCredentialsSnapshot,
        category: SyncCategory,
    ): Long = getCategoryBaseline(credentials, category).timestamp

    fun deleteAllData() {
        setKey("CLOUDSYNC_CREDS", null)
        setKey("CLOUDSYNC_V2_MIGRATED", null)
        setKey("CLOUDSYNC_DEBUG_LOGS", null)
        baselineStore.clearAll(SyncCategory.entries)
        // Discard old unscoped state; it is never used as deletion authority.
        SyncCategory.entries.forEach { cat ->
            setKey("CLOUDSYNC_TS_${cat.key}", null)
            setKey("CLOUDSYNC_HASH_${cat.key}", null)
            setKey("CLOUDSYNC_SYNCED_KEYS_${cat.key}", null)
        }
    }
}

internal class ScopedSyncBaselineStore(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Unit,
) {
    private val gson = com.google.gson.Gson()

    fun get(credentials: SyncCredentialsSnapshot, category: SyncCategory): SyncCategoryBaseline =
        read(stateKey(credentials, category))?.let { raw ->
            runCatching { gson.fromJson(raw, SyncCategoryBaseline::class.java) }.getOrNull()
        }?.let { stored ->
            stored.copy(
                timestamp = SyncTime.toEpochSeconds(stored.timestamp),
                hash = stored.hash.orEmpty(),
                knownKeys = stored.knownKeys.orEmpty(),
                valueHashes = stored.valueHashes.orEmpty(),
            )
        } ?: SyncCategoryBaseline()

    fun set(
        credentials: SyncCredentialsSnapshot,
        category: SyncCategory,
        baseline: SyncCategoryBaseline,
    ) {
        val accountId = accountId(credentials)
        write(stateKey(accountId, category), gson.toJson(baseline))
        val accountIds = readAccounts()
        val retained = (accountIds.filterNot { it == accountId } + accountId).takeLast(MAX_TRACKED_ACCOUNTS)
        val evicted = accountIds + accountId - retained.toSet()
        for (oldAccount in evicted) {
            for (category in SyncCategory.entries) write(stateKey(oldAccount, category), null)
        }
        write(ACCOUNTS_KEY, gson.toJson(retained))
    }

    fun clearAll(categories: Iterable<SyncCategory>) {
        for (accountId in readAccounts()) {
            for (category in categories) write(stateKey(accountId, category), null)
        }
        write(ACCOUNTS_KEY, null)
    }

    private fun readAccounts(): List<String> = read(ACCOUNTS_KEY)?.let { raw ->
        runCatching {
            gson.fromJson(raw, Array<String>::class.java)?.filter { it.matches(ACCOUNT_ID_REGEX) }
        }.getOrNull()
    }.orEmpty()

    internal fun stateKey(credentials: SyncCredentialsSnapshot, category: SyncCategory): String =
        stateKey(accountId(credentials), category)

    private fun stateKey(accountId: String, category: SyncCategory): String =
        "CLOUDSYNC_BASELINE_V2_${accountId}_${category.key}"

    private fun accountId(credentials: SyncCredentialsSnapshot): String {
        val identity = "${credentials.baseUrl}\u0000${credentials.token}"
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val ACCOUNTS_KEY = "CLOUDSYNC_BASELINE_ACCOUNTS_V2"
        const val MAX_TRACKED_ACCOUNTS = 8
        val ACCOUNT_ID_REGEX = Regex("[0-9a-f]{64}")
    }
}
