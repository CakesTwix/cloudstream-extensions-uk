package com.lagradost.sync

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.lagradost.api.Log
import com.lagradost.cloudstream3.utils.DataStore.getDefaultSharedPrefs
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.CoroutineDispatcher
import java.security.MessageDigest

private val syncGson: Gson = GsonBuilder().serializeNulls().create()

private fun sortJsonElement(elem: JsonElement): JsonElement {
    if (elem.isJsonObject) {
        val obj = elem.asJsonObject
        val sorted = JsonObject()
        obj.keySet().sorted().forEach { key ->
            sorted.add(key, sortJsonElement(obj.get(key)))
        }
        return sorted
    }
    return elem
}

fun BackupFile.toJsonSorted(): String = syncGson.toJson(sortJsonElement(syncGson.toJsonTree(this)))

object SyncBackup {
    private const val TAG = "CloudSync"

    val nonTransferableKeys = listOf(
        "anilist_unixtime", "anilist_token", "anilist_user", "anilist_cached_list",
        "anilist_accounts", "anilist_active",
        "mal_user", "mal_cached_list", "mal_unixtime", "mal_refresh_token", "mal_token",
        "mal_accounts", "mal_active",
        "simkl_token", "simkl_user", "simkl_cached_list", "simkl_cached_time",
        "simkl_accounts", "simkl_active", "SIMKL_API_CACHE", "ANIWAVE_SIMKL_SYNC",
        "open_subtitles_user", "opensubtitles_accounts", "opensubtitles_active",
        "subdl_user", "subdl_accounts", "subdl_active",
        "biometric_key", "nginx_user",
        "download_path_key", "download_path_key_visual", "backup_path_key", "backup_dir_path_key",
        "cs3-votes", "last_sync_api", "last_click_action", "last_opened_id", "library_folder",
        "result_resume_watching_migrated", "jsdelivr_proxy_key",
        "device_id", "sync_token", "sync_project_num", "sync_project_id", "sync_item_id",
        "sync_device_id", "restore_device", "backup_device",
        "download_info", "download_resume", "download_q_resume", "download_episode_cache",
        "prerelease_update",
        "data_store_helper/account_key_index", "VERSION_NAME", "FILES_TO_DELETE_KEY",
        "HAS_DONE_SETUP", "PLUGINS_KEY",
        // This plugin's own state — must never be synced.
        "cloudsync_creds", "cloudsync_v2_migrated", "cloudsync_ts_", "cloudsync_hash_",
        "cloudsync_synced_keys_", "cloudsync_debug_logs",
        "used_fstream_providers_v3", "fstream_version",
        "home_api_used", "home_api", "user_selected_homepage_api",
        "last_sync_api_key", "home_pref_homepage", "library_sorting_mode",
        "results_sorting_mode", "library_folder", "viewpager_item_key",
    )

    internal fun isPluginOwnedKey(key: String): Boolean =
        key.startsWith("CLOUDSYNC_", ignoreCase = true)

    private fun String.isTransferable(): Boolean {
        val lower = this.lowercase()
        // TODO: Замінити пошук підрядка на явні точні ключі та префікси,
        // щоб схоже ім'я не виключило стороннє налаштування випадково.
        return !isPluginOwnedKey(this) && !nonTransferableKeys.any { lower.contains(it.lowercase()) }
    }

    fun classifyKey(key: String): SyncCategory? {
        val lowerKey = key.lowercase()
        if (!key.isTransferable()) return null

        if (lowerKey.contains("result_favorites_state_data") || lowerKey.contains("result_watch_state")) {
            return SyncCategory.BOOKMARKS
        }
        if (lowerKey.contains("result_resume_watching") || lowerKey.contains("video_pos_dur") ||
            lowerKey.contains("download_header_cache") || lowerKey.contains("result_season") ||
            lowerKey.contains("result_dub") || lowerKey.contains("result_episode")
        ) {
            return SyncCategory.RESUME_WATCHING
        }
        if (lowerKey.contains("search_history")) {
            return SyncCategory.SEARCH_HISTORY
        }
        if (lowerKey.contains("plugins_key")) return null
        if (lowerKey.contains("plugins_repositories") ||
            lowerKey.contains("repositories")
        ) {
            return SyncCategory.EXTENSIONS
        }
        return SyncCategory.SETTINGS
    }

    fun isKeyBackupEnabled(category: SyncCategory, creds: SyncCreds): Boolean =
        creds.isBackupEnabled(category)

    fun isKeyRestoreEnabled(category: SyncCategory, creds: SyncCreds): Boolean =
        creds.isRestoreEnabled(category)

    internal fun isKeyRestoreEnabled(category: SyncCategory, creds: SyncCredentialsSnapshot): Boolean =
        creds.isRestoreEnabled(category)

    fun computeHash(data: String): String =
        MessageDigest.getInstance("MD5").digest(data.toByteArray())
            .joinToString("") { "%02x".format(it) }

    /** Validates typed sections before a missing map can be interpreted as deletion. */
    fun parseBackupFile(raw: String): Result<BackupFile> = runCatching {
        require(raw.isNotBlank()) { "Cloud backup is empty" }
        val root = syncGson.fromJson(raw, JsonObject::class.java)
        require(
            root != null &&
                root.get("datastore")?.isJsonObject == true &&
                root.get("settings")?.isJsonObject == true
        ) { "Cloud backup has invalid sections" }
        require(isCompleteVarsSection(root.getAsJsonObject("datastore"))) {
            "Cloud backup datastore has incomplete typed sections"
        }
        require(isCompleteVarsSection(root.getAsJsonObject("settings"))) {
            "Cloud backup settings has incomplete typed sections"
        }
        val backup: BackupFile? = syncGson.fromJson(root, BackupFile::class.java)
        requireNotNull(backup) { "Cloud backup is null" }
        backup
    }

    internal fun withoutPluginOwnedKeys(backupFile: BackupFile): BackupFile {
        val datastore = backupFile.datastore.withoutPluginOwnedKeys()
        val settings = backupFile.settings.withoutPluginOwnedKeys()
        return if (datastore === backupFile.datastore && settings === backupFile.settings) {
            backupFile
        } else {
            BackupFile(datastore, settings)
        }
    }

    private fun BackupVars.withoutPluginOwnedKeys(): BackupVars {
        fun <T> Map<String, T>?.filtered(): Map<String, T>? {
            if (this == null || keys.none { isPluginOwnedKey(it) }) return this
            return filterKeys { !isPluginOwnedKey(it) }
        }

        val filteredBool = bool.filtered()
        val filteredInt = int.filtered()
        val filteredString = string.filtered()
        val filteredFloat = float.filtered()
        val filteredLong = long.filtered()
        val filteredStringSet = stringSet.filtered()
        return if (
            filteredBool === bool && filteredInt === int && filteredString === string &&
            filteredFloat === float && filteredLong === long && filteredStringSet === stringSet
        ) {
            this
        } else {
            copy(
                bool = filteredBool,
                int = filteredInt,
                string = filteredString,
                float = filteredFloat,
                long = filteredLong,
                stringSet = filteredStringSet,
            )
        }
    }

    private fun isCompleteVarsSection(section: JsonObject): Boolean {
        val fields = listOf("_Bool", "_Int", "_String", "_Float", "_Long", "_StringSet")
        return fields.all { field ->
            val values = section.get(field)?.takeIf { it.isJsonObject }?.asJsonObject ?: return@all false
            values.entrySet().all { (key, value) ->
                if (key.isBlank()) return@all false
                when (field) {
                    "_Bool" -> value.isJsonPrimitive && value.asJsonPrimitive.isBoolean
                    "_String" -> value.isJsonPrimitive && value.asJsonPrimitive.isString
                    "_Int" -> value.isIntegralNumberWithinIntRange()
                    "_Long" -> value.isIntegralNumberWithinLongRange()
                    "_Float" -> value.isJsonPrimitive && value.asJsonPrimitive.isNumber &&
                        runCatching { value.asFloat.isFinite() }.getOrDefault(false)
                    "_StringSet" -> value.isJsonArray && value.asJsonArray.all {
                        it.isJsonPrimitive && it.asJsonPrimitive.isString
                    }
                    else -> false
                }
            }
        }
    }

    private fun JsonElement.isIntegralNumberWithinIntRange(): Boolean =
        isJsonPrimitive && asJsonPrimitive.isNumber && runCatching {
            java.math.BigDecimal(asString).intValueExact()
        }.isSuccess

    private fun JsonElement.isIntegralNumberWithinLongRange(): Boolean =
        isJsonPrimitive && asJsonPrimitive.isNumber && runCatching {
            java.math.BigDecimal(asString).longValueExact()
        }.isSuccess

    @Suppress("UNCHECKED_CAST")
    fun getBackupForCategory(
        context: Context,
        category: SyncCategory,
        resumeWatching: List<DataStoreHelper.ResumeWatchingResult>? = null,
        knownSyncedKeys: Set<String> = emptySet(),
    ): BackupFile {
        val allData = context.getSharedPrefs().all.filter { entry ->
            entry.key.isTransferable() && classifyKey(entry.key) == category &&
                SyncSnapshotPolicy.includePreviouslySynced(
                    isResumeWatchingRelevant(entry.key, resumeWatching), entry.key, knownSyncedKeys,
                )
        }
        val allSettings = context.getDefaultSharedPrefs().all.filter { entry ->
            entry.key.isTransferable() && classifyKey(entry.key) == category &&
                SyncSnapshotPolicy.includePreviouslySynced(
                    isResumeWatchingRelevant(entry.key, resumeWatching), entry.key, knownSyncedKeys,
                )
        }
        SyncLog.d("getBackupForCategory(${category.key}): datastore=${allData.size} settings=${allSettings.size}")
        return BackupFile(
            datastore = buildBackupVars(allData),
            settings = buildBackupVars(allSettings),
        )
    }

    fun emptyBackupFile(): BackupFile = BackupFile(
        datastore = BackupVars(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap()),
        settings = BackupVars(emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap()),
    )

    private fun isResumeWatchingRelevant(
        key: String,
        resumeWatching: List<DataStoreHelper.ResumeWatchingResult>?,
    ): Boolean {
        if (resumeWatching == null) return true
        val lowerKey = key.lowercase()
        if (lowerKey.contains("download_header_cache")) {
            val id = key.split("/").getOrNull(1)?.toIntOrNull()
            return id?.let { intId ->
                resumeWatching.any { if (it.parentId != null) it.parentId == intId else it.id == intId }
            } ?: false
        } else if (lowerKey.contains("video_pos_dur")) {
            val id = key.split("/").getOrNull(2)?.toIntOrNull()
            return id?.let { intId -> resumeWatching.any { it.id == intId } } ?: false
        } else if (lowerKey.contains("result_season") || lowerKey.contains("result_dub") ||
            lowerKey.contains("result_episode")
        ) {
            val id = key.split("/").getOrNull(2)?.toIntOrNull()
            return id?.let { intId -> resumeWatching.any { it.parentId == intId } } ?: false
        }
        return true
    }

    @Suppress("UNCHECKED_CAST")
    private fun buildBackupVars(data: Map<String, *>): BackupVars = BackupVars(
        bool = data.filter { it.value is Boolean } as? Map<String, Boolean>,
        int = data.filter { it.value is Int } as? Map<String, Int>,
        string = data.filter { it.value is String } as? Map<String, String>,
        float = data.filter { it.value is Float } as? Map<String, Float>,
        long = data.filter { it.value is Long } as? Map<String, Long>,
        stringSet = data.filter { it.value as? Set<String> != null } as? Map<String, Set<String>>,
    )

    // ------------------------------------------------------------------- //
    // Restore
    // ------------------------------------------------------------------- //

    internal suspend fun restoreCategory(
        category: SyncCategory,
        backupFile: BackupFile,
        expectedLocal: BackupFile,
        credentials: SyncCredentialsSnapshot,
        knownKeys: Set<String> = emptySet(),
        dispatcher: CoroutineDispatcher,
        preferences: SyncRestorePreferences,
        isAllowed: () -> Boolean,
        onWrite: (settings: Boolean, key: String, value: Any?) -> Unit = { _, _, _ -> },
    ): SyncRestoreOutcome? {
        data class FilePlan(
            val settings: Boolean,
            val incoming: Map<String, Any>,
            val expected: Map<String, Any>,
            val candidates: Set<String>,
        )

        fun filePlan(settings: Boolean, vars: BackupVars, expectedVars: BackupVars): FilePlan {
            val incoming = vars.valuesByKey()
            val expected = expectedVars.valuesByKey()
            val candidates = (incoming.keys + if (isDynamicCategory(category)) knownKeys else emptySet())
                .filter { it.isTransferable() && classifyKey(it) == category }
                .toSet()
            return FilePlan(settings, incoming, expected, candidates)
        }

        val files = listOf(
            filePlan(false, backupFile.datastore, expectedLocal.datastore),
            filePlan(true, backupFile.settings, expectedLocal.settings),
        )

        return SyncRestoreTransaction.execute(
            dispatcher = dispatcher,
            preferences = preferences,
            isAllowed = { isAllowed() && isKeyRestoreEnabled(category, credentials) },
            onWrite = onWrite,
        ) { currentData, currentSettings ->
            val currentByFile = mapOf(false to currentData, true to currentSettings)
            val skippedKeys = mutableSetOf<String>()
            val writes = mutableMapOf<Boolean, List<SyncRestoreWrite>>()

            for (file in files) {
                val current = currentByFile.getValue(file.settings)
                val fileWrites = mutableListOf<SyncRestoreWrite>()
                for (key in file.candidates) {
                    if (!isDynamicCategory(category) && key !in file.incoming) continue
                    if (isDynamicCategory(category) && key !in file.incoming && key !in current &&
                        key !in file.expected
                    ) continue
                    if (!SyncRestorePolicy.unchangedSinceSnapshot(key, current, file.expected)) {
                        skippedKeys.add(key)
                        continue
                    }

                    val value = file.incoming[key]
                    if (value == null) {
                        if (isDynamicCategory(category) && key in knownKeys && key in current) {
                            fileWrites.add(SyncRestoreWrite(key, null))
                        }
                        continue
                    }
                    if (current[key] != value) fileWrites.add(SyncRestoreWrite(key, value))
                }
                if (fileWrites.isNotEmpty()) writes[file.settings] = fileWrites
            }
            SyncRestorePlan(skippedKeys, writes)
        }
    }

    private fun BackupVars.valuesByKey(): Map<String, Any> = buildMap {
        bool?.let(::putAll)
        int?.let(::putAll)
        string?.let(::putAll)
        float?.let(::putAll)
        long?.let(::putAll)
        stringSet?.forEach { (key, value) -> if (value != null) put(key, value) }
    }

    // ------------------------------------------------------------------- //
    // Merge
    // ------------------------------------------------------------------- //

    internal fun mergeBackupFiles(
        category: SyncCategory,
        local: BackupFile,
        cloud: BackupFile?,
        baseline: SyncCategoryBaseline,
        cloudHash: String,
    ): BackupFile {
        if (cloud == null) return local
        return BackupFile(
            datastore = mergeBackupVars(category, "datastore", local.datastore, cloud.datastore, baseline, cloudHash),
            settings = mergeBackupVars(category, "settings", local.settings, cloud.settings, baseline, cloudHash),
        )
    }

    private fun mergeBackupVars(
        category: SyncCategory,
        section: String,
        local: BackupVars,
        cloud: BackupVars,
        baseline: SyncCategoryBaseline,
        cloudHash: String,
    ): BackupVars = BackupVars(
        bool = mergeCategoryMap(category, section, "_Bool", local.bool, cloud.bool, local.string, cloud.string, baseline, cloudHash),
        int = mergeCategoryMap(category, section, "_Int", local.int, cloud.int, local.string, cloud.string, baseline, cloudHash),
        float = mergeCategoryMap(category, section, "_Float", local.float, cloud.float, local.string, cloud.string, baseline, cloudHash),
        long = mergeCategoryMap(category, section, "_Long", local.long, cloud.long, local.string, cloud.string, baseline, cloudHash),
        string = mergeCategoryMap(category, section, "_String", local.string, cloud.string, local.string, cloud.string, baseline, cloudHash),
        stringSet = mergeCategoryMap(category, section, "_StringSet", local.stringSet, cloud.stringSet, local.string, cloud.string, baseline, cloudHash),
    )

    private fun <T> mergeCategoryMap(
        category: SyncCategory,
        section: String,
        type: String,
        local: Map<String, T>?,
        cloud: Map<String, T>?,
        localStrings: Map<String, String>?,
        cloudStrings: Map<String, String>?,
        baseline: SyncCategoryBaseline,
        cloudHash: String,
    ): Map<String, T>? {
        if (local == null && cloud == null) return null
        val localValues = local.orEmpty()
        val cloudValues = cloud.orEmpty()
        val dynamic = isDynamicCategory(category)
        val merged = HashMap<String, T>()

        for ((key, localValue) in localValues) {
            val identity = SyncBaselinePolicy.valueIdentity(section, type, key)
            val acknowledgedValueHash = baseline.valueHashes[identity]
            val localValueHash = SyncBaselinePolicy.valueHash(type, localValue as Any)
            val cloudValue = cloudValues[key]
            if (cloudValue != null) {
                val cloudValueHash = SyncBaselinePolicy.valueHash(type, cloudValue as Any)
                val localItemTs = getSpecificKeyTimestamp(key, category, localStrings)
                val cloudItemTs = getSpecificKeyTimestamp(key, category, cloudStrings)
                merged[key] = when {
                    acknowledgedValueHash != null && localValueHash == acknowledgedValueHash &&
                        cloudValueHash != acknowledgedValueHash -> cloudValue
                    acknowledgedValueHash != null && cloudValueHash == acknowledgedValueHash &&
                        localValueHash != acknowledgedValueHash -> localValue
                    localValueHash == cloudValueHash -> localValue
                    cloudItemTs > localItemTs -> cloudValue
                    else -> localValue
                }
            } else {
                // The fetched payload is hash-validated; key-level omission remains authoritative
                // even when this account has already acknowledged that category hash.
                val remotelyDeleted = dynamic && key in baseline.knownKeys && baseline.hash.isNotEmpty() &&
                    cloudHash.isNotEmpty() && acknowledgedValueHash != null &&
                    localValueHash == acknowledgedValueHash
                if (!remotelyDeleted) merged[key] = localValue
            }
        }

        for ((key, cloudValue) in cloudValues) {
            if (localValues.containsKey(key)) continue
            val identity = SyncBaselinePolicy.valueIdentity(section, type, key)
            val acknowledgedValueHash = baseline.valueHashes[identity]
            val cloudValueHash = SyncBaselinePolicy.valueHash(type, cloudValue as Any)
            val localDeletedUnchangedCloudValue = dynamic && key in baseline.knownKeys &&
                baseline.hash.isNotEmpty() && acknowledgedValueHash != null &&
                cloudValueHash == acknowledgedValueHash
            if (!localDeletedUnchangedCloudValue) merged[key] = cloudValue
        }
        return merged
    }

    // ------------------------------------------------------------------- //
    // Utilities
    // ------------------------------------------------------------------- //

    fun editor(context: Context, isEditingAppSettings: Boolean = false): SyncEditor {
        val e: SharedPreferences.Editor =
            if (isEditingAppSettings) context.getDefaultSharedPrefs().edit()
            else context.getSharedPrefs().edit()
        return SyncEditor(e)
    }

    class SyncEditor(val editor: SharedPreferences.Editor) {
        fun <T> setKeyRaw(path: String, value: T) {
            @Suppress("UNCHECKED_CAST")
            if (isStringSet(value)) {
                editor.putStringSet(path, value as Set<String>)
            } else {
                when (value) {
                    is Boolean -> editor.putBoolean(path, value)
                    is Int -> editor.putInt(path, value)
                    is String -> editor.putString(path, value)
                    is Float -> editor.putFloat(path, value)
                    is Long -> editor.putLong(path, value)
                }
            }
        }

        private fun isStringSet(value: Any?): Boolean =
            (value is Set<*>) && value.filterIsInstance<String>().size == value.size

        fun apply() = editor.apply()
    }

    fun getBackupFileKeys(backupFile: BackupFile): Set<String> {
        val keys = mutableSetOf<String>()
        backupFile.datastore.bool?.keys?.let { keys.addAll(it) }
        backupFile.datastore.int?.keys?.let { keys.addAll(it) }
        backupFile.datastore.float?.keys?.let { keys.addAll(it) }
        backupFile.datastore.long?.keys?.let { keys.addAll(it) }
        backupFile.datastore.stringSet?.keys?.let { keys.addAll(it) }
        backupFile.datastore.string?.keys?.let { keys.addAll(it) }
        backupFile.settings.bool?.keys?.let { keys.addAll(it) }
        backupFile.settings.int?.keys?.let { keys.addAll(it) }
        backupFile.settings.float?.keys?.let { keys.addAll(it) }
        backupFile.settings.long?.keys?.let { keys.addAll(it) }
        backupFile.settings.stringSet?.keys?.let { keys.addAll(it) }
        backupFile.settings.string?.keys?.let { keys.addAll(it) }
        return keys
    }

    fun isDynamicCategory(category: SyncCategory): Boolean =
        category == SyncCategory.BOOKMARKS ||
            category == SyncCategory.RESUME_WATCHING ||
            category == SyncCategory.SEARCH_HISTORY

    private fun getSpecificKeyTimestamp(
        key: String,
        category: SyncCategory,
        stringMap: Map<String, String>?,
    ): Long = SyncKeyPath.itemTimestamp(key, category, stringMap)

    fun BackupVars.isEmpty(): Boolean =
        bool.isNullOrEmpty() && int.isNullOrEmpty() && string.isNullOrEmpty() &&
            float.isNullOrEmpty() && long.isNullOrEmpty() && stringSet.isNullOrEmpty()
}
