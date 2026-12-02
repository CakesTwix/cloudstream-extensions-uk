package com.lagradost.sync

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.ui.home.HomeViewModel.Companion.getResumeWatching
import com.lagradost.cloudstream3.utils.DataStore.getDefaultSharedPrefs
import com.lagradost.cloudstream3.utils.DataStore.getSharedPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Duration.Companion.milliseconds
import java.util.concurrent.atomic.AtomicInteger

@CloudstreamPlugin
class CloudSyncPlugin : Plugin() {
    var activity: AppCompatActivity? = null

    private var lifecycleCallbacks: android.app.Application.ActivityLifecycleCallbacks? = null
    private var registeredApp: android.app.Application? = null
    // Зберігаємо той самий context, на якому зареєстровано слухачі:
    // під час hot reload їх потрібно зняти з тих самих SharedPreferences.
    private var registeredContext: Context? = null

    private var pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val dirtyTracker = SyncDirtyTracker()
    private val pushJobLock = Any()
    private val retryGate = SyncAutomaticRetryGate()
    private val lifecycleCheckGate = SyncLifecycleCheckGate()
    private val workerGate = SyncWorkerGate()
    private val restoreWriteTracker = SyncRestoreWriteTracker()
    private val bookmarkRestoreEventDepth = AtomicInteger()
    private var pushWorkerGeneration = 0L
    @Volatile
    private var reloadPending = false

    // One mutex prevents polling, lifecycle and queued work from mutating local state together.
    private val syncMutex = Mutex()

    private var dataPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var defaultPrefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var bookmarkObserver: ((Boolean) -> Unit)? = null
    private var pushJob: Job? = null
    private var pollJob: Job? = null

    companion object {
        private const val TAG = "CloudSync"
        private const val PUSH_DEBOUNCE_MS = 2_000L
        private const val POLL_INTERVAL_MS = 30_000L
    }

    // --- Category dirty tracking ---

    private fun markDirty(category: SyncCategory) {
        dirtyTracker.mark(category)
        SyncLog.d { "markDirty(${category.key}), pending=${dirtyTracker.snapshot().map { it.key }}" }
        scheduleDebouncedPush()
    }

    private fun hasEligibleDirtyCategories(creds: SyncCredentialsSnapshot): Boolean =
        dirtyTracker.hasEligibleBackupWork(creds)

    // --- Debounced and bounded retry worker ---

    private fun scheduleDebouncedPush(initialDelayMs: Long = PUSH_DEBOUNCE_MS) {
        val context = CloudStreamApp.context ?: activity ?: return
        val credentials = SyncStorage.creds?.immutableSnapshot() ?: return
        if (!retryGate.shouldScheduleAutomatic(hasEligibleDirtyCategories(credentials)) ||
            !workerGate.request()
        ) return
        startPushWorker(context, initialDelayMs)
    }

    private fun startPushWorker(context: Context, initialDelayMs: Long) {
        synchronized(pushJobLock) {
            val generation = pushWorkerGeneration
            val job = pluginScope.launch(start = CoroutineStart.LAZY) {
                val initialWait = maxOf(
                    initialDelayMs,
                    retryGate.remainingMs(System.currentTimeMillis()),
                )
                delay(initialWait.milliseconds)
                while (isActive) {
                    val retryWait = retryGate.remainingMs(System.currentTimeMillis())
                    if (retryWait > 0L) delay(retryWait.milliseconds)
                    val current = SyncStorage.creds?.immutableSnapshot() ?: break
                    if (!hasEligibleDirtyCategories(current)) break
                    val result = mergeAndSyncAllCategories(context, SyncCycleOrigin.AUTOMATIC)
                    when {
                        result.aborted || result.skippedByRetryGate || result.permanentFailure -> break
                        result.retryableFailure -> {
                            val wait = retryGate.remainingMs(System.currentTimeMillis())
                            if (wait > 0L) delay(wait.milliseconds)
                        }
                        !hasEligibleDirtyCategories(current) -> break
                        else -> delay(PUSH_DEBOUNCE_MS.milliseconds)
                    }
                }
            }
            pushJob = job
            job.invokeOnCompletion {
                var restart = false
                synchronized(pushJobLock) {
                    if (generation == pushWorkerGeneration) {
                        if (pushJob === job) pushJob = null
                        val current = SyncStorage.creds?.immutableSnapshot()
                        val hasWork = current != null && hasEligibleDirtyCategories(current)
                        restart = workerGate.complete(
                            hasPendingWork = hasWork,
                            allowRestart = retryGate.shouldScheduleAutomatic(hasWork),
                        )
                    }
                }
                if (restart) {
                    val nextContext = CloudStreamApp.context ?: activity
                    if (nextContext != null) startPushWorker(nextContext, 0L)
                    else workerGate.reset()
                }
            }
            job.start()
        }
    }

    fun onSyncSettingsChanged(context: Context) {
        retryGate.reset()
        startPolling(context)
        scheduleDebouncedPush(0L)
    }


    // --- Polling (replaces SSE) ---

    private fun startPolling(context: Context) {
        pollJob?.cancel()
        if (!SyncPollPolicy.shouldStart(SyncStorage.creds)) return
        pollJob = pluginScope.launch {
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                try {
                    if (SyncPollPolicy.shouldStart(SyncStorage.creds)) {
                        mergeAndSyncAllCategories(context, SyncCycleOrigin.AUTOMATIC)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "poll cycle failed")
                }
            }
        }
    }

    // --- Reload UI ---

    private fun reload() {
        pluginScope.launch(Dispatchers.Main) {
            val act = activity
            if (shouldDeferUiReload(act != null, act?.isFinishing == true, act?.isDestroyed == true)) {
                // Синхронізація може завершитися з Application-контекстом раніше
                // за MainActivity. Не втрачаємо подію: повторимо її після resume.
                reloadPending = true
                return@launch
            }
            try {
                reloadPending = false
                MainActivity.bookmarksUpdatedEvent.invoke(true)
                MainActivity.reloadLibraryEvent.invoke(true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                Log.e(TAG, "reload events failed")
            }
        }
    }

    private suspend fun restoreAndReload(
        context: Context,
        category: SyncCategory,
        backupFile: BackupFile,
        expectedLocal: BackupFile,
        credentials: SyncCredentialsSnapshot,
        knownKeys: Set<String>,
    ): SyncRestoreOutcome? {
        val dataPrefs = context.getSharedPrefs()
        val settingsPrefs = context.getDefaultSharedPrefs()
        val restorePreferences = object : SyncRestorePreferences {
            override fun all(settings: Boolean): Map<String, *> =
                (if (settings) settingsPrefs else dataPrefs).all

            override fun apply(settings: Boolean, writes: List<SyncRestoreWrite>) {
                val editor = SyncBackup.editor(context, settings)
                for (write in writes) {
                    if (write.value == null) editor.editor.remove(write.key)
                    else editor.setKeyRaw(write.key, write.value)
                }
                editor.apply()
            }
        }
        val outcome = SyncBackup.restoreCategory(
            category = category,
            backupFile = backupFile,
            expectedLocal = expectedLocal,
            credentials = credentials,
            knownKeys = knownKeys,
            dispatcher = Dispatchers.Main.immediate,
            preferences = restorePreferences,
            isAllowed = {
                credentials.matches(SyncStorage.creds) && credentials.isRestoreEnabled(category)
            },
            onWrite = restoreWriteTracker::record,
        ) ?: return null
        when (category) {
            SyncCategory.EXTENSIONS -> {
                if (!credentials.matches(SyncStorage.creds)) return null
                withContext(Dispatchers.Main) {
                    try {
                        MainActivity.afterPluginsLoadedEvent.invoke(true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }
            SyncCategory.BOOKMARKS -> {
                if (!credentials.matches(SyncStorage.creds)) return null
                withContext(Dispatchers.Main) {
                    try {
                        bookmarkRestoreEventDepth.incrementAndGet()
                        try {
                            MainActivity.bookmarksUpdatedEvent(true)
                        } finally {
                            bookmarkRestoreEventDepth.decrementAndGet()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }
            SyncCategory.SETTINGS -> {
                if (!credentials.matches(SyncStorage.creds)) return null
                withContext(Dispatchers.Main) {
                    try {
                        showToast("Налаштування синхронізовано. Перезапустіть застосунок.")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }
            else -> Unit
        }
        return outcome
    }

    // --- Push all categories ---

    suspend fun pushAllCategories(context: Context) {
        mergeAndSyncAllCategories(context, SyncCycleOrigin.MANUAL)
    }

    private fun updateLocalState(
        credentials: SyncCredentialsSnapshot,
        pushed: Map<SyncCategory, Long>,
        categoryData: Map<SyncCategory, Pair<String, String>>,
        acknowledgedLocalBackups: Map<SyncCategory, BackupFile>,
        previousBaselines: Map<SyncCategory, SyncCategoryBaseline>,
        excludedKeysByCategory: Map<SyncCategory, Set<String>>,
    ): Boolean {
        for ((category, serverTs) in pushed) {
            if (!credentials.matches(SyncStorage.creds)) return false
            val (json, hash) = categoryData[category] ?: continue
            val local = acknowledgedLocalBackups[category] ?: continue
            val uploaded = SyncBackup.parseBackupFile(json).getOrNull() ?: continue
            if (serverTs <= 0L) continue
            SyncStorage.setCategoryBaseline(
                credentials,
                category,
                SyncBaselinePolicy.acknowledgedCommon(
                    previousBaselines[category] ?: SyncCategoryBaseline(), serverTs, hash, local, uploaded,
                    excludedKeys = excludedKeysByCategory[category].orEmpty(),
                ),
            )
            SyncLog.d("local state ${category.key}: ts=$serverTs, hash=${hash.take(8)}")
        }
        return credentials.matches(SyncStorage.creds)
    }

    // --- Merge + sync (push & pull together) ---

    internal suspend fun mergeAndSyncAllCategories(
        context: Context,
        origin: SyncCycleOrigin = SyncCycleOrigin.MANUAL,
    ): SyncCycleResult {
        val credentials = SyncStorage.creds?.immutableSnapshot() ?: return SyncCycleResult()
        if (SyncCategory.entries.none {
                credentials.isBackupEnabled(it) || credentials.isRestoreEnabled(it)
            }
        ) return SyncCycleResult()

        val result = syncMutex.withLock {
            retryGate.run(origin) {
                val hasPendingPush = hasEligibleDirtyCategories(credentials)
                if (origin == SyncCycleOrigin.LIFECYCLE &&
                    !lifecycleCheckGate.shouldRun(credentials, System.currentTimeMillis(), hasPendingPush)
                ) {
                    SyncCycleResult(skippedByLifecycleGate = true)
                } else if (!credentials.matches(SyncStorage.creds)) {
                    SyncCycleResult(aborted = true)
                } else {
                    val cycleResult = mergeAndSyncAllCategoriesLocked(context, credentials)
                    if (origin != SyncCycleOrigin.MANUAL &&
                        !cycleResult.aborted && !cycleResult.retryableFailure && !cycleResult.permanentFailure &&
                        !cycleResult.skippedByRetryGate
                    ) {
                        lifecycleCheckGate.markCompleted(credentials, System.currentTimeMillis())
                    }
                    cycleResult
                }
            } ?: SyncCycleResult(skippedByRetryGate = true)
        }
        if (result.retryableFailure) {
            scheduleDebouncedPush(retryGate.remainingMs(System.currentTimeMillis()))
        }
        return result
    }

    private suspend fun mergeAndSyncAllCategoriesLocked(
        context: Context,
        credentials: SyncCredentialsSnapshot,
    ): SyncCycleResult {
        val appContext = context.applicationContext
        val enabledCategories = SyncCategory.entries.filter {
            credentials.isBackupEnabled(it) || credentials.isRestoreEnabled(it)
        }
        if (enabledCategories.isEmpty()) return SyncCycleResult()

        val consumedDirty = dirtyTracker.consume()
        val completed = mutableSetOf<SyncCategory>()
        val noPushComplete = mutableSetOf<SyncCategory>()
        var retryableFailure = false
        var permanentFailure = false
        var restoredAny = false
        var cycleAborted = false
        try {
            val observation = when (val response = SyncNetwork.fetchManifest(credentials)) {
                is SyncCallResult.Success -> response.value
                is SyncCallResult.Failure -> {
                    enabledCategories.filter(credentials::isBackupEnabled).forEach(dirtyTracker::mark)
                    Log.e(TAG, "merge aborted: manifest unavailable")
                    return SyncCycleResult(
                        retryableFailure = response.retryable,
                        permanentFailure = !response.retryable,
                    )
                }
                SyncCallResult.Aborted -> {
                    cycleAborted = true
                    return SyncCycleResult(aborted = true)
                }
            }
            val manifest = observation.manifest
            if (!credentials.matches(SyncStorage.creds)) {
                cycleAborted = true
                return SyncCycleResult(aborted = true)
            }

            val resumeWatching = try {
                getResumeWatching()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

            val baselinesByCategory = enabledCategories.associateWith {
                SyncBaselinePolicy.withoutPluginOwnedKeys(SyncStorage.getCategoryBaseline(credentials, it))
            }
            val knownLocalKeysByCategory = baselinesByCategory.mapValues { (_, baseline) -> baseline.knownKeys }
            val initialLocalSnapshots = coroutineScope {
                enabledCategories.map { category ->
                    async(Dispatchers.IO) {
                        val snapshot = SyncSnapshotPolicy.capture {
                            SyncBackup.getBackupForCategory(
                                appContext,
                                category,
                                resumeWatching,
                                knownLocalKeysByCategory[category].orEmpty(),
                            )
                        }
                        if (snapshot.isFailure) Log.e(TAG, "snapshot unavailable for ${category.key}")
                        category to snapshot.getOrNull()
                    }
                }.awaitAll().toMap()
            }
            if (!credentials.matches(SyncStorage.creds)) {
                cycleAborted = true
                return SyncCycleResult(aborted = true)
            }

            data class CloudSnapshot(
                val backup: BackupFile? = null,
                val hash: String? = null,
                val failed: Boolean = false,
                val retryableFailure: Boolean = false,
                val aborted: Boolean = false,
            )

            val cloudSnapshots = coroutineScope {
                enabledCategories.map { category ->
                    async(Dispatchers.IO) {
                        val local = initialLocalSnapshots[category]
                        val meta = manifest.getMeta(category)
                        if (local == null) {
                            return@async category to CloudSnapshot(failed = true, retryableFailure = true)
                        }
                        if (meta == null) {
                            val empty = SyncBackup.emptyBackupFile()
                            return@async category to CloudSnapshot(
                                backup = empty,
                                hash = SyncBackup.computeHash(empty.toJsonSorted()),
                            )
                        }

                        val baseline = baselinesByCategory[category] ?: SyncCategoryBaseline()
                        val inSync = SyncCategoryPlanner.canSkipCategoryFetch(
                            meta.hash, baseline.hash, local.hash, category in consumedDirty,
                        )
                        if (inSync) return@async category to CloudSnapshot(backup = local.backup, hash = meta.hash)

                        try {
                            val payload = when (val response = SyncNetwork.fetchCategory(category, credentials)) {
                                is SyncCallResult.Success -> response.value
                                is SyncCallResult.Failure -> return@async category to CloudSnapshot(
                                    failed = true,
                                    retryableFailure = response.retryable,
                                )
                                SyncCallResult.Aborted -> return@async category to CloudSnapshot(aborted = true)
                            }
                            val parsed = SyncCloudIntegrity.parse(payload.data, payload.hash, meta.hash)
                            if (parsed.isFailure) {
                                Log.e(TAG, "cloud payload rejected for ${category.key}")
                                return@async category to CloudSnapshot(failed = true, retryableFailure = true)
                            }
                            val observedHash = SyncBackup.computeHash(payload.data)
                            val sanitized = SyncBackup.withoutPluginOwnedKeys(parsed.getOrThrow())
                            category to CloudSnapshot(sanitized, observedHash)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            Log.e(TAG, "cloud fetch failed for ${category.key}")
                            category to CloudSnapshot(failed = true, retryableFailure = true)
                        }
                    }
                }.awaitAll().toMap()
            }
            if (cloudSnapshots.values.any { it.aborted } || !credentials.matches(SyncStorage.creds)) {
                cycleAborted = true
                return SyncCycleResult(aborted = true)
            }

            // Re-read preferences after network waits; never restore or upload an old snapshot.
            val latestResumeWatching = try {
                getResumeWatching()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            val localSnapshots = coroutineScope {
                enabledCategories.map { category ->
                    async(Dispatchers.IO) {
                        val snapshot = SyncSnapshotPolicy.capture {
                            SyncBackup.getBackupForCategory(
                                appContext,
                                category,
                                latestResumeWatching,
                                knownLocalKeysByCategory[category].orEmpty(),
                            )
                        }
                        if (snapshot.isFailure) Log.e(TAG, "latest snapshot unavailable for ${category.key}")
                        category to snapshot.getOrNull()
                    }
                }.awaitAll().toMap()
            }
            if (!credentials.matches(SyncStorage.creds)) {
                cycleAborted = true
                return SyncCycleResult(aborted = true)
            }

            val categoriesToPush = mutableMapOf<SyncCategory, Pair<String, String>>()
            val acknowledgedLocalBackups = mutableMapOf<SyncCategory, BackupFile>()
            val pendingObservedBaselines = mutableMapOf<SyncCategory, SyncCategoryBaseline>()
            val restoreSkippedKeys = mutableMapOf<SyncCategory, Set<String>>()

            for (category in enabledCategories) {
                val local = localSnapshots[category]
                val cloud = cloudSnapshots[category]
                val meta = manifest.getMeta(category)
                if (local == null || cloud == null || cloud.failed) {
                    retryableFailure = retryableFailure || cloud?.retryableFailure != false
                    permanentFailure = permanentFailure || cloud?.let { it.failed && !it.retryableFailure } == true
                    if (credentials.isBackupEnabled(category)) dirtyTracker.mark(category)
                    continue
                }
                if (!credentials.matches(SyncStorage.creds)) {
                    cycleAborted = true
                    return SyncCycleResult(aborted = true)
                }

                try {
                    val baseline = baselinesByCategory[category] ?: SyncCategoryBaseline()
                    val knownLocalKeys = baseline.knownKeys
                    val localChanged = category in consumedDirty || local.hash != baseline.hash
                    val cloudHash = cloud.hash ?: meta?.hash.orEmpty()
                    val merged = SyncBackup.mergeBackupFiles(
                        category = category,
                        local = local.backup,
                        cloud = cloud.backup,
                        baseline = baseline,
                        cloudHash = cloudHash,
                    )
                    val isLocalSnapshot = merged == local.backup
                    val mergedJson = if (isLocalSnapshot) local.json else merged.toJsonSorted()
                    val mergedHash = if (isLocalSnapshot) local.hash else SyncBackup.computeHash(mergedJson)
                    val mergedKeys = SyncBackup.getBackupFileKeys(merged)
                    val plan = SyncCategoryPlanner.plan(
                        creds = credentials,
                        category = category,
                        localHash = local.hash,
                        mergedHash = mergedHash,
                        cloudHash = cloudHash,
                        cloudExists = meta != null,
                        mergedKeys = mergedKeys,
                        knownLocalKeys = knownLocalKeys,
                        localChanged = localChanged,
                    )

                    var didRestore = false
                    if (plan.restore) {
                        if (!credentials.matches(SyncStorage.creds)) {
                            cycleAborted = true
                            return SyncCycleResult(aborted = true)
                        }
                        var restoreRan = false
                        SyncCycleActions.restoreIfNeeded(plan, merged) { restoreBackup ->
                            if (!credentials.matches(SyncStorage.creds)) {
                                cycleAborted = true
                            } else {
                                val outcome = restoreAndReload(
                                    appContext, category, restoreBackup, local.backup,
                                    credentials, knownLocalKeys,
                                )
                                if (outcome == null || !credentials.matches(SyncStorage.creds)) {
                                    cycleAborted = true
                                } else {
                                    if (outcome.skippedKeys.isNotEmpty()) {
                                        restoreSkippedKeys[category] = outcome.skippedKeys
                                        dirtyTracker.mark(category)
                                    }
                                    restoreRan = true
                                    restoredAny = true
                                }
                            }
                        }
                        if (cycleAborted) return SyncCycleResult(aborted = true)
                        didRestore = restoreRan
                        if (!didRestore) {
                            cycleAborted = true
                            return SyncCycleResult(aborted = true)
                        }
                    }

                    val queued = SyncCycleActions.queuePushIfNeeded(
                        plan, category, mergedJson, mergedHash, categoriesToPush,
                    )
                    if (meta != null && cloudHash.isNotEmpty()) {
                        val baselineTarget = if (didRestore) merged else local.backup
                        pendingObservedBaselines[category] = SyncBaselinePolicy.acknowledgedCommon(
                            baseline,
                            meta.ts.toLong(),
                            cloudHash,
                            baselineTarget,
                            cloud.backup ?: SyncBackup.emptyBackupFile(),
                            excludedKeys = restoreSkippedKeys[category].orEmpty(),
                        )
                    }
                    if (queued) {
                        acknowledgedLocalBackups[category] = if (didRestore) merged else local.backup
                    } else {
                        noPushComplete.add(category)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    retryableFailure = true
                    if (credentials.isBackupEnabled(category)) dirtyTracker.mark(category)
                    Log.e(TAG, "merge failed for ${category.key}")
                }
            }

            for ((category, baseline) in pendingObservedBaselines) {
                if (!credentials.matches(SyncStorage.creds)) {
                    cycleAborted = true
                    return SyncCycleResult(aborted = true)
                }
                SyncStorage.setCategoryBaseline(credentials, category, baseline)
            }
            if (categoriesToPush.isNotEmpty()) {
                if (!credentials.matches(SyncStorage.creds)) {
                    cycleAborted = true
                    return SyncCycleResult(aborted = true)
                }
                val pushResult = try {
                    SyncNetwork.pushCategories(categoriesToPush, credentials, observation)
                } catch (e: CancellationException) {
                    categoriesToPush.keys.filter(credentials::isBackupEnabled).forEach(dirtyTracker::mark)
                    throw e
                }
                if (pushResult.aborted || !credentials.matches(SyncStorage.creds)) {
                    cycleAborted = true
                    return SyncCycleResult(aborted = true)
                }
                val pushed = pushResult.successful
                if (!updateLocalState(
                        credentials, pushed, categoriesToPush, acknowledgedLocalBackups, baselinesByCategory,
                        restoreSkippedKeys,
                    )
                ) {
                    cycleAborted = true
                    return SyncCycleResult(aborted = true)
                }
                completed.addAll(pushed.keys)
                val failed = categoriesToPush.keys - pushed.keys
                if (failed.isNotEmpty()) {
                    retryableFailure = retryableFailure || pushResult.retryableFailures.isNotEmpty()
                    permanentFailure = permanentFailure || pushResult.permanentFailures.isNotEmpty()
                    SyncCycleActions.retainFailedPushes(
                        categoriesToPush.keys, pushResult, credentials, dirtyTracker,
                    )
                    Log.e(TAG, "push failed for ${failed.map { it.key }}")
                }
            }

            completed.addAll(noPushComplete)
            if (restoredAny) reload()
            return SyncCycleResult(
                restoredAny = restoredAny,
                retryableFailure = retryableFailure,
                permanentFailure = permanentFailure,
            )
        } finally {
            dirtyTracker.restoreUncompleted(
                consumedDirty,
                if (cycleAborted) emptySet() else completed,
            )
        }
    }

    // --- Lifecycle ---

    private fun cleanup() {
        synchronized(pushJobLock) {
            pushWorkerGeneration++
            pushJob?.cancel()
            pushJob = null
            workerGate.reset()
        }
        pollJob?.cancel()
        retryGate.reset()
        lifecycleCheckGate.reset()
        restoreWriteTracker.clear()
        bookmarkRestoreEventDepth.set(0)
        pluginScope.cancel()
        try {
            dataPrefsListener?.let {
                registeredContext?.getSharedPrefs()?.unregisterOnSharedPreferenceChangeListener(it)
            }
            defaultPrefsListener?.let {
                registeredContext?.getDefaultSharedPrefs()
                    ?.unregisterOnSharedPreferenceChangeListener(it)
            }
            bookmarkObserver?.let { MainActivity.bookmarksUpdatedEvent -= it }
        } catch (_: Exception) {
        }
        dataPrefsListener = null
        defaultPrefsListener = null
        bookmarkObserver = null
        reloadPending = false
        lifecycleCallbacks?.let { registeredApp?.unregisterActivityLifecycleCallbacks(it) }
        lifecycleCallbacks = null
        registeredApp = null
        registeredContext = null
        activity = null
    }

    override fun beforeUnload() {
        // TODO: Додати інструментальний тест гарячого перезавантаження,
        // коли в CI буде Android SDK.
        cleanup()
    }

    override fun load(context: Context) {
        cleanup()
        pluginScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        activity = context as? AppCompatActivity
        registeredContext = context.applicationContext
        registerMainAPI(CloudSyncProvider(this))

        openSettings = { ctx ->
            val act = ctx as? AppCompatActivity
            if (act != null && !act.isFinishing && !act.isDestroyed) {
                SyncSettings(this).show(act)
            }
        }

        val creds = SyncStorage.creds?.immutableSnapshot()
        SyncLog.d(
            "plugin load: configured=${creds != null}, backup=${creds?.backupDevice}, " +
                "restore=${creds?.restoreDevice}, debugLogs=${SyncStorage.debugLogs}"
        )

        val listener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key != null) {
                if (key == "CLOUDSYNC_CREDS") {
                    retryGate.reset()
                    startPolling(context)
                    scheduleDebouncedPush(0L)
                    return@OnSharedPreferenceChangeListener
                }
                val category = SyncBackup.classifyKey(key) ?: return@OnSharedPreferenceChangeListener
                val isSettings = prefs === registeredContext?.getDefaultSharedPrefs()
                if (!restoreWriteTracker.consume(isSettings, key, prefs.all[key])) markDirty(category)
            }
        }
        dataPrefsListener = listener
        defaultPrefsListener = listener
        try {
            context.getSharedPrefs().registerOnSharedPreferenceChangeListener(listener)
            context.getDefaultSharedPrefs().registerOnSharedPreferenceChangeListener(listener)
        } catch (e: Exception) {
            Log.e(TAG, "prefs listener registration failed")
        }

        val observer: (Boolean) -> Unit = {
            if (bookmarkRestoreEventDepth.get() == 0) markDirty(SyncCategory.BOOKMARKS)
        }
        bookmarkObserver = observer
        try {
            MainActivity.bookmarksUpdatedEvent += observer
        } catch (_: Throwable) {
        }

        val appInstance = context.applicationContext as? android.app.Application
        val callback = object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: android.app.Activity) {
                if (a !is MainActivity) return
                this@CloudSyncPlugin.activity = a as? AppCompatActivity
                if (reloadPending) reload()
                pluginScope.launch {
                    try {
                        val current = SyncStorage.creds?.immutableSnapshot()
                        if (current != null && SyncCategory.entries.any {
                                current.isBackupEnabled(it) || current.isRestoreEnabled(it)
                            }
                        ) {
                            mergeAndSyncAllCategories(a, SyncCycleOrigin.LIFECYCLE)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        Log.e(TAG, "resume sync failed")
                    }
                }
            }

            override fun onActivityCreated(a: android.app.Activity, s: android.os.Bundle?) {}
            override fun onActivityStarted(a: android.app.Activity) {}
            override fun onActivityPaused(a: android.app.Activity) {}
            override fun onActivityStopped(a: android.app.Activity) {
                if (a.javaClass.name != "com.lagradost.cloudstream3.MainActivity") return
                pluginScope.launch {
                    try {
                        val current = SyncStorage.creds?.immutableSnapshot()
                        if (current != null && hasEligibleDirtyCategories(current)) {
                            mergeAndSyncAllCategories(a.applicationContext, SyncCycleOrigin.LIFECYCLE)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        Log.e(TAG, "exit sync failed")
                    }
                }
            }

            override fun onActivitySaveInstanceState(
                a: android.app.Activity,
                o: android.os.Bundle,
            ) {
                // Saved state belongs to CloudStream; do not mutate it during sync.
            }

            override fun onActivityDestroyed(a: android.app.Activity) {
                if (a === this@CloudSyncPlugin.activity) this@CloudSyncPlugin.activity = null
            }
        }
        lifecycleCallbacks = callback
        registeredApp = appInstance
        appInstance?.registerActivityLifecycleCallbacks(callback)

        startPolling(context)
        if (creds != null && SyncCategory.entries.any {
                creds.isBackupEnabled(it) || creds.isRestoreEnabled(it)
            }
        ) {
            pluginScope.launch {
                try {
                    val result = mergeAndSyncAllCategories(context, SyncCycleOrigin.LIFECYCLE)
                    if (result.restoredAny) {
                        withContext(Dispatchers.Main) { showToast("Синхронізовано з сервера") }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    Log.e(TAG, "startup sync failed")
                }
            }
        }
    }
}
