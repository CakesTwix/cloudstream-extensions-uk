package com.lagradost.sync

import com.google.gson.Gson
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlin.math.absoluteValue

/**
 * Сервер Sync API повертає Unix time у секундах, тоді як старі версії плагіна
 * зберігали System.currentTimeMillis(). Усі внутрішні часові мітки категорій
 * нормалізуємо до секунд.
 */
object SyncTime {
    private const val MILLIS_THRESHOLD = 100_000_000_000L

    fun toEpochSeconds(timestamp: Long): Long =
        if (timestamp.absoluteValue >= MILLIS_THRESHOLD) timestamp / 1_000L else timestamp

    fun nowEpochSeconds(nowMillis: Long = System.currentTimeMillis()): Long =
        toEpochSeconds(nowMillis)

    fun toEpochMillis(timestamp: Long): Long =
        if (timestamp.absoluteValue >= MILLIS_THRESHOLD) timestamp else timestamp * 1_000L

    fun shouldFetch(
        cloudTimestamp: Double,
        localTimestamp: Long,
        force: Boolean = false,
    ): Boolean =
        force || toEpochSeconds(cloudTimestamp.toLong()) > toEpochSeconds(localTimestamp)

    /** Порівнює timestamp значень SharedPreferences у спільних одиницях. */
    fun shouldRestore(cloudTimestamp: Long, localTimestamp: Long): Boolean =
        (cloudTimestamp == 0L && localTimestamp == 0L) ||
            toEpochSeconds(cloudTimestamp) > toEpochSeconds(localTimestamp)
}

/** Вибирає безпечнішу дію polling, якщо локальні зміни ще не відправлені. */
object SyncPollPolicy {
    fun shouldMerge(
        hasDirtyCategories: Boolean,
        hasUnpushedChanges: Boolean = false,
    ): Boolean = hasDirtyCategories || hasUnpushedChanges

    fun shouldStart(creds: SyncCreds?): Boolean =
        creds != null && creds.isLoggedIn() && SyncCategory.entries.any(creds::isRestoreEnabled)
}

internal object SyncRetryPolicy {
    const val INITIAL_DELAY_MS = 30_000L
    const val MAX_DELAY_MS = 300_000L

    fun delayForAttempt(attempt: Int): Long {
        require(attempt >= 0)
        var delay = INITIAL_DELAY_MS
        repeat(attempt.coerceAtMost(4)) { delay = (delay * 2).coerceAtMost(MAX_DELAY_MS) }
        return delay.coerceAtMost(MAX_DELAY_MS)
    }

    fun retryAt(nowMs: Long, attempt: Int): Long = nowMs + delayForAttempt(attempt)
    fun remainingMs(nowMs: Long, retryAtMs: Long): Long = (retryAtMs - nowMs).coerceAtLeast(0L)
}

internal enum class SyncCycleOrigin { AUTOMATIC, LIFECYCLE, MANUAL }

/** Coalesces clean lifecycle checks without adding another timer or delaying local pushes. */
internal class SyncLifecycleCheckGate(private val cooldownMs: Long = 30_000L) {
    private val lock = Any()
    private val completedChecks = linkedMapOf<String, Long>()

    fun shouldRun(
        credentials: SyncCredentialsSnapshot,
        nowMs: Long,
        hasEligiblePendingPush: Boolean,
    ): Boolean = synchronized(lock) {
        if (hasEligiblePendingPush) return@synchronized true
        val previous = completedChecks[accountId(credentials)] ?: return@synchronized true
        nowMs - previous >= cooldownMs
    }

    fun markCompleted(credentials: SyncCredentialsSnapshot, nowMs: Long) = synchronized(lock) {
        val id = accountId(credentials)
        completedChecks.remove(id)
        completedChecks[id] = nowMs
        while (completedChecks.size > 8) {
            completedChecks.remove(completedChecks.keys.first())
        }
    }

    fun reset() = synchronized(lock) { completedChecks.clear() }

    private fun accountId(credentials: SyncCredentialsSnapshot): String {
        val identity = credentials.baseUrl + 0.toChar() + credentials.token
        return java.security.MessageDigest.getInstance("SHA-256")
            .digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}

/** One gate is shared by polling, lifecycle work, and the queued push worker. */
internal class SyncAutomaticRetryGate {
    private val lock = Any()
    private var attempt = 0
    private var retryAtMs = 0L
    private var permanentlyBlocked = false

    fun remainingMs(nowMs: Long): Long = synchronized(lock) {
        SyncRetryPolicy.remainingMs(nowMs, retryAtMs)
    }

    fun reset() = synchronized(lock) {
        attempt = 0
        retryAtMs = 0L
        permanentlyBlocked = false
    }

    fun shouldScheduleAutomatic(hasPendingWork: Boolean): Boolean = synchronized(lock) {
        hasPendingWork && !permanentlyBlocked
    }

    suspend fun run(
        origin: SyncCycleOrigin,
        nowMs: () -> Long = System::currentTimeMillis,
        action: suspend () -> SyncCycleResult,
    ): SyncCycleResult? {
        synchronized(lock) {
            if (origin != SyncCycleOrigin.MANUAL &&
                (permanentlyBlocked || nowMs() < retryAtMs)
            ) return null
        }
        val result = action()
        synchronized(lock) {
            when {
                result.aborted || result.skippedByRetryGate || result.skippedByLifecycleGate -> Unit
                // Any permanent category failure blocks the whole automatic cycle,
                // even when another category failed transiently.
                result.permanentFailure -> {
                    retryAtMs = 0L
                    permanentlyBlocked = true
                }
                result.retryableFailure -> {
                    retryAtMs = SyncRetryPolicy.retryAt(nowMs(), attempt++)
                    permanentlyBlocked = false
                }
                else -> {
                    attempt = 0
                    retryAtMs = 0L
                    permanentlyBlocked = false
                }
            }
        }
        return result
    }
}

/** Requests made while a worker is exiting are handed to the next worker. */
internal class SyncWorkerGate {
    private val lock = Any()
    private var active = false
    private var requested = false

    fun request(): Boolean = synchronized(lock) {
        requested = true
        if (active) false else {
            active = true
            requested = false
            true
        }
    }

    fun complete(hasPendingWork: Boolean, allowRestart: Boolean = true): Boolean = synchronized(lock) {
        active = false
        val restart = allowRestart && (requested || hasPendingWork)
        requested = false
        if (restart) {
            active = true
            true
        } else {
            false
        }
    }

    fun reset() = synchronized(lock) {
        active = false
        requested = false
    }
}

internal suspend fun <T : Any> executeIfCredentialsCurrent(
    expected: SyncCredentialsSnapshot,
    current: () -> SyncCredentialsSnapshot?,
    action: suspend () -> T,
): T? {
    if (current() != expected) return null
    val result = action()
    return result.takeIf { current() == expected }
}

internal data class SyncRestoreWrite(val key: String, val value: Any?)

internal data class SyncRestorePlan(
    val skippedKeys: Set<String>,
    val writes: Map<Boolean, List<SyncRestoreWrite>>,
)

internal data class SyncRestoreOutcome(val skippedKeys: Set<String>) {
    val canAcknowledgeMergedBaseline: Boolean get() = skippedKeys.isEmpty()
}

internal interface SyncRestorePreferences {
    fun all(settings: Boolean): Map<String, *>
    fun apply(settings: Boolean, writes: List<SyncRestoreWrite>)
}

/** Reads, compares, validates, and applies without yielding once dispatched. */
internal object SyncRestoreTransaction {
    suspend fun execute(
        dispatcher: CoroutineDispatcher,
        preferences: SyncRestorePreferences,
        isAllowed: () -> Boolean,
        onWrite: (settings: Boolean, key: String, value: Any?) -> Unit,
        prepare: (data: Map<String, *>, settings: Map<String, *>) -> SyncRestorePlan,
    ): SyncRestoreOutcome? = withContext(dispatcher) {
        if (!isAllowed()) return@withContext null

        val data = preferences.all(settings = false)
        val settings = preferences.all(settings = true)
        val plan = prepare(data, settings)
        if (!isAllowed()) return@withContext null

        for (isSettings in listOf(false, true)) {
            val writes = plan.writes[isSettings].orEmpty()
            if (writes.isNotEmpty()) {
                writes.forEach { onWrite(isSettings, it.key, it.value) }
                preferences.apply(isSettings, writes)
            }
        }
        SyncRestoreOutcome(plan.skippedKeys)
    }
}

internal class SyncRestoreWriteTracker {
    private data class WriteKey(val settings: Boolean, val key: String)
    private val lock = Any()
    private val expectedWrites = mutableMapOf<WriteKey, MutableList<Any?>>()

    fun record(settings: Boolean, key: String, value: Any?) {
        synchronized(lock) {
            expectedWrites.getOrPut(WriteKey(settings, key), ::mutableListOf).add(value)
        }
    }

    /** Suppress only the exact value written by restore; a raced user value stays dirty. */
    fun consume(settings: Boolean, key: String, currentValue: Any?): Boolean = synchronized(lock) {
        val writeKey = WriteKey(settings, key)
        val writes = expectedWrites[writeKey] ?: return@synchronized false
        val expected = writes.removeAt(0)
        if (writes.isEmpty()) expectedWrites.remove(writeKey)
        expected == currentValue
    }

    fun clear() = synchronized(lock) { expectedWrites.clear() }
}

internal object SyncRestorePolicy {
    fun unchangedSinceSnapshot(
        key: String,
        current: Map<String, *>,
        expected: Map<String, *>,
    ): Boolean = (key in current) == (key in expected) && current[key] == expected[key]
}

internal object SyncConditionalWritePolicy {
    const val CAPABILITY_HEADER = "X-Sync-Conditional-Writes"
    const val CAPABILITY_HASH_V1 = "hash-v1"
    const val BASE_HASH_HEADER = "X-Sync-Base-Hash"
    const val IF_ABSENT_HEADER = "X-Sync-If-Absent"

    fun categoryPutHeaders(
        headers: Map<String, String>,
        observation: SyncManifestObservation,
        category: SyncCategory,
    ): Map<String, String> {
        val result = headers + ("Prefer" to "return=minimal")
        if (!observation.supportsConditionalWrites) return result
        val observedMeta = observation.manifest.getMeta(category)
        return if (observedMeta == null) {
            result + (IF_ABSENT_HEADER to "true")
        } else {
            result + (BASE_HASH_HEADER to observedMeta.hash)
        }
    }
}

/**
 * Consumed changes are acknowledged only after their category finishes; new marks
 * made during a cycle remain in the live set.
 */
internal class SyncDirtyTracker {
    private val lock = Any()
    private val dirty = mutableMapOf<SyncCategory, Long>()
    private var revision = 0L

    fun mark(category: SyncCategory) = synchronized(lock) {
        dirty[category] = ++revision
    }

    fun consume(): Map<SyncCategory, Long> = synchronized(lock) {
        dirty.toMap().also { dirty.clear() }
    }

    fun snapshot(): Set<SyncCategory> = synchronized(lock) { dirty.keys.toSet() }

    fun hasEligibleBackupWork(credentials: SyncCredentialsSnapshot): Boolean =
        snapshot().any(credentials::isBackupEnabled)

    fun restoreUncompleted(consumed: Map<SyncCategory, Long>, completed: Set<SyncCategory>) {
        synchronized(lock) {
            for ((category, consumedRevision) in consumed) {
                if (category !in completed && category !in dirty) dirty[category] = consumedRevision
            }
        }
    }
}

/** Відкладає подію оновлення, якщо синхронізація завершилась до появи MainActivity. */
internal fun shouldDeferUiReload(
    activityAvailable: Boolean,
    isFinishing: Boolean,
    isDestroyed: Boolean,
): Boolean = !activityAvailable || isFinishing || isDestroyed

internal object SyncRequestPolicy {
    fun categoryPutHeaders(headers: Map<String, String>): Map<String, String> =
        headers + ("Prefer" to "return=minimal")

    fun shouldRetryHttpStatus(code: Int): Boolean =
        code == 408 || code == 412 || code == 429 || code in 500..599
}

internal object SyncResponsePolicy {
    private val gson = Gson()

    fun categoryPutTimestamp(response: String): Long? = try {
        val root = gson.fromJson(response, JsonObject::class.java)
        root?.get("ts")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asLong?.takeIf { it > 0L }
    } catch (_: Exception) {
        null
    }
}

internal data class SyncLocalSnapshot(
    val backup: BackupFile,
    val json: String,
    val hash: String,
    val keys: Set<String>,
)

internal object SyncSnapshotPolicy {
    fun includePreviouslySynced(isRelevant: Boolean, key: String, knownKeys: Set<String>): Boolean =
        isRelevant || knownKeys.contains(key)

    fun capture(backup: BackupFile): SyncLocalSnapshot {
        val json = backup.toJsonSorted()
        return SyncLocalSnapshot(backup, json, SyncBackup.computeHash(json), SyncBackup.getBackupFileKeys(backup))
    }

    fun capture(load: () -> BackupFile): Result<SyncLocalSnapshot> = try {
        Result.success(capture(load()))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }
}

internal object SyncCloudIntegrity {
    fun parse(raw: String, payloadHash: String, manifestHash: String): Result<BackupFile> {
        val parsed = SyncBackup.parseBackupFile(raw)
        if (parsed.isFailure) return parsed
        val actualHash = SyncBackup.computeHash(raw)
        if (manifestHash.isNotEmpty() && actualHash != manifestHash) {
            return Result.failure(IllegalArgumentException("Cloud payload differs from manifest"))
        }
        if (payloadHash.isNotEmpty() && actualHash != payloadHash) {
            return Result.failure(IllegalArgumentException("Cloud payload hash mismatch"))
        }
        return parsed
    }
}

internal data class SyncCategoryPlan(
    val restore: Boolean,
    val push: Boolean,
    val emptyDeletion: Boolean,
)

internal data class SyncCycleResult(
    val restoredAny: Boolean = false,
    val retryableFailure: Boolean = false,
    val permanentFailure: Boolean = false,
    val aborted: Boolean = false,
    val skippedByRetryGate: Boolean = false,
    val skippedByLifecycleGate: Boolean = false,
)

internal object SyncBaselinePolicy {
    fun withoutPluginOwnedKeys(baseline: SyncCategoryBaseline): SyncCategoryBaseline {
        val hasReservedKeys = baseline.knownKeys.any(SyncBackup::isPluginOwnedKey) ||
            baseline.valueHashes.keys.any { identity ->
                SyncBackup.isPluginOwnedKey(identity.substringAfterLast('\u0000'))
            }
        if (!hasReservedKeys) return baseline

        val knownKeys = baseline.knownKeys.filterNotTo(mutableSetOf(), SyncBackup::isPluginOwnedKey)
        val valueHashes = baseline.valueHashes.filterKeys { identity ->
            !SyncBackup.isPluginOwnedKey(identity.substringAfterLast('\u0000'))
        }
        return baseline.copy(knownKeys = knownKeys, valueHashes = valueHashes)
    }

    fun valueHashes(backup: BackupFile): Map<String, String> = buildMap {
        addValueHashes("datastore", "_Bool", backup.datastore.bool)
        addValueHashes("datastore", "_Int", backup.datastore.int)
        addValueHashes("datastore", "_String", backup.datastore.string)
        addValueHashes("datastore", "_Float", backup.datastore.float)
        addValueHashes("datastore", "_Long", backup.datastore.long)
        addValueHashes("datastore", "_StringSet", backup.datastore.stringSet)
        addValueHashes("settings", "_Bool", backup.settings.bool)
        addValueHashes("settings", "_Int", backup.settings.int)
        addValueHashes("settings", "_String", backup.settings.string)
        addValueHashes("settings", "_Float", backup.settings.float)
        addValueHashes("settings", "_Long", backup.settings.long)
        addValueHashes("settings", "_StringSet", backup.settings.stringSet)
    }

    fun valueIdentity(section: String, type: String, key: String): String =
        "$section\u0000$type\u0000$key"

    fun valueHash(type: String, value: Any): String {
        val canonical = if (value is Set<*>) {
            Gson().toJson(value.filterIsInstance<String>().sorted())
        } else {
            Gson().toJson(value)
        }
        val bytes = java.security.MessageDigest.getInstance("SHA-256")
            .digest("$type\u0000$canonical".toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun acknowledged(
        serverTimestamp: Long,
        hash: String,
        backup: BackupFile,
    ): SyncCategoryBaseline = SyncCategoryBaseline(
        timestamp = SyncTime.toEpochSeconds(serverTimestamp),
        hash = hash,
        knownKeys = SyncBackup.getBackupFileKeys(backup),
        valueHashes = valueHashes(backup),
    )

    fun acknowledgedCommon(
        previous: SyncCategoryBaseline,
        serverTimestamp: Long,
        hash: String,
        local: BackupFile,
        cloud: BackupFile,
        excludedKeys: Set<String> = emptySet(),
    ): SyncCategoryBaseline {
        val localHashes = valueHashes(local)
        val cloudHashes = valueHashes(cloud)
        val excludedPreviousIdentities = previous.valueHashes.keys.filter { identity ->
            identity.substringAfterLast('\u0000') in excludedKeys
        }
        val commonHashes = buildMap {
            for (identity in localHashes.keys + cloudHashes.keys + excludedPreviousIdentities) {
                if (identity.substringAfterLast('\u0000') in excludedKeys) {
                    previous.valueHashes[identity]?.let { put(identity, it) }
                    continue
                }
                val localHash = localHashes[identity]
                val cloudHash = cloudHashes[identity]
                when {
                    localHash != null && localHash == cloudHash -> put(identity, localHash)
                    localHash == null && cloudHash == null -> Unit
                    else -> previous.valueHashes[identity]?.let { put(identity, it) }
                }
            }
        }
        val knownKeys = commonHashes.keys.mapTo(mutableSetOf()) { it.substringAfterLast(0.toChar()) }
        return SyncCategoryBaseline(
            timestamp = SyncTime.toEpochSeconds(serverTimestamp),
            hash = hash,
            knownKeys = knownKeys,
            valueHashes = commonHashes,
        )
    }

    private fun MutableMap<String, String>.addValueHashes(
        section: String,
        type: String,
        values: Map<String, *>?,
    ) {
        values.orEmpty().forEach { (key, value) ->
            if (value != null) put(valueIdentity(section, type, key), valueHash(type, value))
        }
    }
}

internal object SyncCycleActions {
    suspend fun restoreIfNeeded(
        plan: SyncCategoryPlan,
        backup: BackupFile,
        restore: suspend (BackupFile) -> Unit,
    ): Boolean {
        if (!plan.restore) return false
        restore(backup)
        return true
    }

    fun queuePushIfNeeded(
        plan: SyncCategoryPlan,
        category: SyncCategory,
        json: String,
        hash: String,
        queue: MutableMap<SyncCategory, Pair<String, String>>,
    ): Boolean {
        if (!plan.push) return false
        queue[category] = json to hash
        return true
    }

    fun retainFailedPushes(
        categories: Set<SyncCategory>,
        result: SyncPushResult,
        credentials: SyncCredentialsSnapshot,
        dirtyTracker: SyncDirtyTracker,
    ) {
        (categories - result.successful.keys).filter(credentials::isBackupEnabled).forEach(dirtyTracker::mark)
    }
}

internal object SyncCategoryPlanner {
    fun canSkipCategoryFetch(
        metaHash: String,
        baselineHash: String,
        localHash: String,
        hasDirtyChanges: Boolean,
    ): Boolean = metaHash.isNotEmpty() && metaHash == baselineHash && metaHash == localHash && !hasDirtyChanges

    fun plan(
        creds: SyncCredentialsSnapshot,
        category: SyncCategory,
        localHash: String,
        mergedHash: String,
        cloudHash: String,
        cloudExists: Boolean,
        mergedKeys: Set<String>,
        knownLocalKeys: Set<String>,
        localChanged: Boolean,
    ): SyncCategoryPlan {
        val restoreEnabled = creds.isRestoreEnabled(category)
        val backupEnabled = creds.isBackupEnabled(category)
        val emptyDeletion = backupEnabled && SyncBackup.isDynamicCategory(category) &&
            localChanged && knownLocalKeys.isNotEmpty() && mergedKeys.isEmpty()
        val needsPush = backupEnabled && if (cloudExists) {
            mergedHash != cloudHash
        } else {
            mergedKeys.isNotEmpty() || emptyDeletion
        }
        return SyncCategoryPlan(
            restore = restoreEnabled && mergedHash != localHash,
            push = needsPush,
            emptyDeletion = emptyDeletion,
        )
    }
}

/**
 * CloudStream додає перед шляхом ключа номер акаунта:
 * `0/result_watch_state/123`. Старий парсер очікував шлях без `0/`.
 */
object SyncKeyPath {
    fun itemId(key: String): Int? = key.substringAfterLast('/').toIntOrNull()

    fun relatedTimestampKeys(key: String, category: SyncCategory): List<String> {
        val parts = key.split('/')
        if (parts.size < 2) return emptyList()
        val id = parts.last().toIntOrNull() ?: return emptyList()
        val type = parts[parts.lastIndex - 1].lowercase()
        val prefix = parts.dropLast(2)

        fun sibling(name: String): String =
            (prefix + name + id.toString()).joinToString("/")

        return when (category) {
            SyncCategory.BOOKMARKS -> when (type) {
                "result_watch_state", "result_watch_state_data" ->
                    listOf(sibling("result_watch_state_data"))
                else -> emptyList()
            }
            SyncCategory.RESUME_WATCHING -> when (type) {
                "result_resume_watching", "result_resume_watching_2",
                "result_season", "result_dub", "result_episode" ->
                    listOf(sibling("result_resume_watching_2"))
                else -> emptyList()
            }
            else -> emptyList()
        }
    }

    fun itemTimestamp(
        key: String,
        category: SyncCategory,
        stringMap: Map<String, String>?,
    ): Long {
        if (stringMap == null) return 0L
        extractTimestamp(stringMap[key]).takeIf { it > 0L }?.let {
            return SyncTime.toEpochSeconds(it)
        }
        for (relatedKey in relatedTimestampKeys(key, category)) {
            extractTimestamp(stringMap[relatedKey]).takeIf { it > 0L }?.let {
                return SyncTime.toEpochSeconds(it)
            }
        }
        return 0L
    }

    private val updateTimeRegex = "\"updateTime\":\\s*(\\d+)".toRegex()
    private val latestUpdatedTimeRegex = "\"latestUpdatedTime\":\\s*(\\d+)".toRegex()
    private val searchedAtRegex = "\"searchedAt\":\\s*(\\d+)".toRegex()

    /** Читає timestamp із JSON-значення, яке зберігається у SharedPreferences. */
    fun extractTimestamp(json: String?): Long {
        if (json == null) return 0L
        return try {
            updateTimeRegex.find(json)?.groupValues?.get(1)?.toLong()
                ?: latestUpdatedTimeRegex.find(json)?.groupValues?.get(1)?.toLong()
                ?: searchedAtRegex.find(json)?.groupValues?.get(1)?.toLong()
                ?: 0L
        } catch (_: Exception) {
            0L
        }
    }
}
