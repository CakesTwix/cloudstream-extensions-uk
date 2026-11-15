package com.lagradost.sync

import com.google.gson.annotations.SerializedName

data class SyncCreds(
    @SerializedName("serverUrl") var serverUrl: String? = null,
    @SerializedName("token") var token: String? = null,
    @SerializedName("deviceName") var deviceName: String? = null,
    @SerializedName("deviceId") var deviceId: String? = null,
    @SerializedName("backupDevice") var backupDevice: Boolean = false,
    @SerializedName("restoreDevice") var restoreDevice: Boolean = false,
    @SerializedName("backupExtensions") var backupExtensions: Boolean = true,
    @SerializedName("backupBookmarks") var backupBookmarks: Boolean = true,
    @SerializedName("backupResumeWatching") var backupResumeWatching: Boolean = true,
    @SerializedName("backupSearchHistory") var backupSearchHistory: Boolean = true,
    @SerializedName("backupSettings") var backupSettings: Boolean = true,
    @SerializedName("restoreExtensions") var restoreExtensions: Boolean = true,
    @SerializedName("restoreBookmarks") var restoreBookmarks: Boolean = true,
    @SerializedName("restoreResumeWatching") var restoreResumeWatching: Boolean = true,
    @SerializedName("restoreSearchHistory") var restoreSearchHistory: Boolean = true,
    @SerializedName("restoreSettings") var restoreSettings: Boolean = true,
) {
    val baseUrl: String
        get() {
            val u = serverUrl ?: return ""
            return if (u.endsWith("/")) u else "$u/"
        }

    fun isLoggedIn(): Boolean = !token.isNullOrEmpty() && !serverUrl.isNullOrEmpty()

    fun isCategoryBackupEnabled(category: SyncCategory): Boolean = when (category) {
        SyncCategory.EXTENSIONS -> backupExtensions
        SyncCategory.BOOKMARKS -> backupBookmarks
        SyncCategory.RESUME_WATCHING -> backupResumeWatching
        SyncCategory.SEARCH_HISTORY -> backupSearchHistory
        SyncCategory.SETTINGS -> backupSettings
    }

    fun isCategoryRestoreEnabled(category: SyncCategory): Boolean = when (category) {
        SyncCategory.EXTENSIONS -> restoreExtensions
        SyncCategory.BOOKMARKS -> restoreBookmarks
        SyncCategory.RESUME_WATCHING -> restoreResumeWatching
        SyncCategory.SEARCH_HISTORY -> restoreSearchHistory
        SyncCategory.SETTINGS -> restoreSettings
    }

    fun isBackupEnabled(category: SyncCategory): Boolean =
        backupDevice && isCategoryBackupEnabled(category)

    fun isRestoreEnabled(category: SyncCategory): Boolean =
        restoreDevice && isCategoryRestoreEnabled(category)
}

internal data class SyncCredentialsSnapshot(
    val serverUrl: String,
    val token: String,
    val deviceName: String?,
    val deviceId: String?,
    val backupDevice: Boolean,
    val restoreDevice: Boolean,
    val categoryBackup: Map<SyncCategory, Boolean>,
    val categoryRestore: Map<SyncCategory, Boolean>,
) {
    val baseUrl: String = if (serverUrl.endsWith('/')) serverUrl else "$serverUrl/"

    fun isBackupEnabled(category: SyncCategory): Boolean =
        backupDevice && categoryBackup[category] == true

    fun isRestoreEnabled(category: SyncCategory): Boolean =
        restoreDevice && categoryRestore[category] == true

    override fun toString(): String =
        "SyncCredentialsSnapshot(serverUrl=$serverUrl, deviceId=$deviceId, token=<redacted>)"
}

internal fun SyncCreds.immutableSnapshot(): SyncCredentialsSnapshot? {
    if (!isLoggedIn()) return null
    return SyncCredentialsSnapshot(
        serverUrl = baseUrl,
        token = token.orEmpty(),
        deviceName = deviceName,
        deviceId = deviceId,
        backupDevice = backupDevice,
        restoreDevice = restoreDevice,
        categoryBackup = SyncCategory.entries.associateWith(::isCategoryBackupEnabled),
        categoryRestore = SyncCategory.entries.associateWith(::isCategoryRestoreEnabled),
    )
}

internal fun SyncCredentialsSnapshot.matches(creds: SyncCreds?): Boolean =
    creds?.immutableSnapshot() == this

enum class SyncCategory(val key: String) {
    EXTENSIONS("extensions"),
    SETTINGS("settings"),
    BOOKMARKS("bookmarks"),
    RESUME_WATCHING("resume_watching"),
    SEARCH_HISTORY("search_history");
}

data class SyncCategoryMeta(
    @SerializedName("ts") val ts: Double = 0.0,
    @SerializedName("hash") val hash: String = "",
    @SerializedName("device") val device: String = "",
)

data class SyncManifest(
    @SerializedName("extensions") val extensions: SyncCategoryMeta? = null,
    @SerializedName("settings") val settings: SyncCategoryMeta? = null,
    @SerializedName("bookmarks") val bookmarks: SyncCategoryMeta? = null,
    @SerializedName("resume_watching") val resumeWatching: SyncCategoryMeta? = null,
    @SerializedName("search_history") val searchHistory: SyncCategoryMeta? = null,
    @SerializedName("version") val version: Int = 2,
) {
    fun getMeta(category: SyncCategory): SyncCategoryMeta? = when (category) {
        SyncCategory.EXTENSIONS -> extensions
        SyncCategory.SETTINGS -> settings
        SyncCategory.BOOKMARKS -> bookmarks
        SyncCategory.RESUME_WATCHING -> resumeWatching
        SyncCategory.SEARCH_HISTORY -> searchHistory
    }
}

data class SyncCategoryPayload(
    @SerializedName("data") val data: String = "",
    @SerializedName("ts") val ts: Double = 0.0,
    @SerializedName("device") val device: String = "",
    @SerializedName("hash") val hash: String = "",
)

internal data class SyncManifestObservation(
    val manifest: SyncManifest,
    val supportsConditionalWrites: Boolean,
)

internal sealed interface SyncCallResult<out T> {
    data class Success<T>(val value: T) : SyncCallResult<T>
    data class Failure(val retryable: Boolean) : SyncCallResult<Nothing>
    data object Aborted : SyncCallResult<Nothing>
}

internal data class SyncPushResult(
    val successful: Map<SyncCategory, Long>,
    val retryableFailures: Set<SyncCategory>,
    val permanentFailures: Set<SyncCategory>,
    val aborted: Boolean = false,
)

data class CloudSyncDevice(
    @SerializedName("name") val name: String = "",
    @SerializedName("deviceId") val deviceId: String = "",
    @SerializedName("lastActive") val lastActive: Double = 0.0,
)

data class BackupVars(
    @SerializedName("_Bool") val bool: Map<String, Boolean>?,
    @SerializedName("_Int") val int: Map<String, Int>?,
    @SerializedName("_String") val string: Map<String, String>?,
    @SerializedName("_Float") val float: Map<String, Float>?,
    @SerializedName("_Long") val long: Map<String, Long>?,
    @SerializedName("_StringSet") val stringSet: Map<String, Set<String>?>?,
)

data class BackupFile(
    @SerializedName("datastore") val datastore: BackupVars,
    @SerializedName("settings") val settings: BackupVars,
)

internal data class SyncCategoryBaseline(
    val timestamp: Long = 0L,
    val hash: String = "",
    val knownKeys: Set<String> = emptySet(),
    val valueHashes: Map<String, String> = emptyMap(),
)
