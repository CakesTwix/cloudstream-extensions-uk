package com.lagradost.sync

import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncPolicyTest {
    @Test
    fun `legacy timestamp in milliseconds is normalized to server seconds`() {
        assertEquals(1_785_428_192L, SyncTime.toEpochSeconds(1_785_428_192_061L))
        assertEquals(1_785_428_192L, SyncTime.toEpochSeconds(1_785_428_192L))
    }

    @Test
    fun `newer server timestamp is fetched despite legacy local milliseconds`() {
        assertTrue(
            SyncTime.shouldFetch(
                cloudTimestamp = 1_785_428_193.0,
                localTimestamp = 1_785_428_192_061L,
            )
        )
    }

    @Test
    fun `older server timestamp is not fetched`() {
        assertFalse(
            SyncTime.shouldFetch(
                cloudTimestamp = 1_785_428_191.0,
                localTimestamp = 1_785_428_192L,
            )
        )
    }

    @Test
    fun `account-prefixed bookmark key keeps id and metadata path`() {
        val key = "0/result_watch_state/-1348785472"

        assertEquals(-1_348_785_472, SyncKeyPath.itemId(key))
        assertEquals(
            listOf("0/result_watch_state_data/-1348785472"),
            SyncKeyPath.relatedTimestampKeys(key, SyncCategory.BOOKMARKS),
        )
    }

    @Test
    fun `bookmark status uses timestamp from matching metadata`() {
        val key = "0/result_watch_state/1282108252"
        val metadata = mapOf(
            "0/result_watch_state_data/1282108252" to
                """{"latestUpdatedTime":1785428192061,"name":"Test"}"""
        )

        assertEquals(
            1_785_428_192L,
            SyncKeyPath.itemTimestamp(key, SyncCategory.BOOKMARKS, metadata),
        )
    }

    @Test
    fun `current resume-watching key with account prefix exposes its id`() {
        assertEquals(
            1_879_154_550,
            SyncKeyPath.itemId("0/result_resume_watching_2/1879154550"),
        )
    }

    @Test
    fun `shared timestamp parser reads restore metadata`() {
        assertEquals(
            1_785_428_192_061L,
            SyncKeyPath.extractTimestamp("""{"updateTime":1785428192061}"""),
        )
        assertEquals(0L, SyncKeyPath.extractTimestamp(null))
    }

    @Test
    fun `newer cloud value in seconds wins over local milliseconds`() {
        assertTrue(
            SyncTime.shouldRestore(
                cloudTimestamp = 1_785_428_193L,
                localTimestamp = 1_785_428_192_061L,
            )
        )
    }

    @Test
    fun `polling merges when a category has local changes`() {
        assertTrue(SyncPollPolicy.shouldMerge(hasDirtyCategories = true))
        assertFalse(SyncPollPolicy.shouldMerge(hasDirtyCategories = false))
    }

    @Test
    fun `polling merges when live local data differs from last synced state`() {
        // Зміни, чий dirty-стан було втрачено (смерть процесу до debounce,
        // мережевий збій, старий білд), мають виявлятися за живим хешем.
        assertTrue(
            SyncPollPolicy.shouldMerge(
                hasDirtyCategories = false,
                hasUnpushedChanges = true,
            )
        )
        assertFalse(
            SyncPollPolicy.shouldMerge(
                hasDirtyCategories = false,
                hasUnpushedChanges = false,
            )
        )
    }

    @Test
    fun `cloud payload requires both complete typed maps and rejects malformed values`() {
        val completeVars = """{"_Bool":{},"_Int":{},"_String":{},"_Float":{},"_Long":{},"_StringSet":{}}"""
        val validEmpty = """{"datastore":$completeVars,"settings":$completeVars}"""
        assertTrue(SyncBackup.parseBackupFile(validEmpty).isSuccess)
        assertTrue(SyncBackup.parseBackupFile(SyncBackup.emptyBackupFile().toJsonSorted()).isSuccess)

        val invalidPayloads = listOf(
            "not-json",
            """{"datastore":$completeVars}""",
            """{"settings":$completeVars}""",
            """{"datastore":{},"settings":{}}""",
            """{"datastore":{"_Bool":{}},"settings":$completeVars}""",
            """{"datastore":{"_Bool":null},"settings":$completeVars}""",
            """{"datastore":{"_Bool":{"key":1},"_Int":{},"_String":{},"_Float":{},"_Long":{},"_StringSet":{}},"settings":$completeVars}""",
            """{"datastore":{"_Bool":{},"_Int":{},"_String":{},"_Float":{},"_Long":{},"_StringSet":{"key":[1]}},"settings":$completeVars}""",
        )
        invalidPayloads.forEach { assertTrue(SyncBackup.parseBackupFile(it).isFailure, it) }
    }

    @Test
    fun `invalid cloud payload is not an empty deletion candidate`() {
        val key = "search_history/previously-synced"
        val local = backup(mapOf(key to "local-value"))
        val invalid = """{"datastore":{},"settings":{}}"""
        val invalidHash = SyncBackup.computeHash(invalid)
        val parsed = SyncCloudIntegrity.parse(invalid, invalidHash, invalidHash)
        assertTrue(parsed.isFailure)
        assertNull(parsed.getOrNull())
        // Production only enters category merge/restore after SyncCloudIntegrity.parse succeeds.
        assertEquals(setOf(key), SyncBackup.getBackupFileKeys(local))
    }

    @Test
    fun `reload waits for a visible activity when sync starts in the background`() {
        assertTrue(shouldDeferUiReload(activityAvailable = false, isFinishing = false, isDestroyed = false))
        assertTrue(shouldDeferUiReload(activityAvailable = true, isFinishing = true, isDestroyed = false))
        assertTrue(shouldDeferUiReload(activityAvailable = true, isFinishing = false, isDestroyed = true))
        assertFalse(shouldDeferUiReload(activityAvailable = true, isFinishing = false, isDestroyed = false))
    }

    @Test
    fun `effective category directions require both global and category switches`() {
        val globalsOff = credentials(backup = false, restore = false)
        assertFalse(globalsOff.isBackupEnabled(SyncCategory.BOOKMARKS))
        assertFalse(globalsOff.isRestoreEnabled(SyncCategory.BOOKMARKS))
        assertTrue(globalsOff.isCategoryBackupEnabled(SyncCategory.BOOKMARKS))
        assertTrue(globalsOff.isCategoryRestoreEnabled(SyncCategory.BOOKMARKS))

        val categoryOff = credentials(backup = true, restore = true).apply {
            backupBookmarks = false
            restoreBookmarks = false
        }
        assertFalse(categoryOff.isBackupEnabled(SyncCategory.BOOKMARKS))
        assertFalse(categoryOff.isRestoreEnabled(SyncCategory.BOOKMARKS))
    }

    @Test
    fun `production cycle actions gate puts and restores for all directions`() = runBlocking {
        val local = backup(mapOf("local" to "value"))
        val cloud = backup(mapOf("cloud" to "value"))
        val merged = SyncBackup.mergeBackupFiles(
            SyncCategory.BOOKMARKS, local, cloud, SyncCategoryBaseline(),
            SyncBackup.computeHash(cloud.toJsonSorted()),
        )
        assertEquals(setOf("local", "cloud"), SyncBackup.getBackupFileKeys(merged))
        val localHash = SyncBackup.computeHash(local.toJsonSorted())
        val mergedHash = SyncBackup.computeHash(merged.toJsonSorted())
        val cloudHash = SyncBackup.computeHash(cloud.toJsonSorted())
        var restoreCalls = 0
        val putQueue = mutableMapOf<SyncCategory, Pair<String, String>>()

        val bothOff = SyncCategoryPlanner.plan(
            snapshot(false, false), SyncCategory.BOOKMARKS, localHash, mergedHash,
            cloudHash, true, SyncBackup.getBackupFileKeys(merged), emptySet(), true,
        )
        assertFalse(SyncCycleActions.restoreIfNeeded(bothOff, merged) { restoreCalls++ })
        assertFalse(SyncCycleActions.queuePushIfNeeded(bothOff, SyncCategory.BOOKMARKS, "", "", putQueue))
        assertEquals(0, restoreCalls)
        assertTrue(putQueue.isEmpty())

        val backupOnly = SyncCategoryPlanner.plan(
            snapshot(true, false), SyncCategory.BOOKMARKS, localHash, mergedHash,
            cloudHash, true, SyncBackup.getBackupFileKeys(merged), emptySet(), true,
        )
        assertFalse(SyncCycleActions.restoreIfNeeded(backupOnly, merged) { restoreCalls++ })
        assertTrue(SyncCycleActions.queuePushIfNeeded(
            backupOnly, SyncCategory.BOOKMARKS, merged.toJsonSorted(), mergedHash, putQueue,
        ))
        assertEquals(0, restoreCalls)
        assertEquals(setOf(SyncCategory.BOOKMARKS), putQueue.keys)

        putQueue.clear()
        val restoreOnly = SyncCategoryPlanner.plan(
            snapshot(false, true), SyncCategory.BOOKMARKS, localHash, mergedHash,
            cloudHash, true, SyncBackup.getBackupFileKeys(merged), emptySet(), true,
        )
        assertTrue(SyncCycleActions.restoreIfNeeded(restoreOnly, merged) { restoreCalls++ })
        assertFalse(SyncCycleActions.queuePushIfNeeded(restoreOnly, SyncCategory.BOOKMARKS, "", "", putQueue))
        assertEquals(1, restoreCalls)
        assertTrue(putQueue.isEmpty())
        assertFalse(SyncPollPolicy.shouldStart(credentials(true, false)))
        assertTrue(SyncPollPolicy.shouldStart(credentials(false, true)))
    }

    @Test
    fun `empty snapshot is available but a thrown preference read is unavailable`() {
        val empty = SyncSnapshotPolicy.capture { SyncBackup.emptyBackupFile() }
        assertTrue(empty.isSuccess)
        assertTrue(empty.getOrThrow().keys.isEmpty())
        assertEquals(
            SyncBackup.computeHash(empty.getOrThrow().json),
            empty.getOrThrow().hash,
        )

        val unavailable = SyncSnapshotPolicy.capture { error("synthetic preference failure") }
        assertTrue(unavailable.isFailure)
        assertTrue(SyncSnapshotPolicy.includePreviouslySynced(false, "old-resume-key", setOf("old-resume-key")))
        assertFalse(SyncSnapshotPolicy.includePreviouslySynced(false, "unseen-resume-key", emptySet()))
    }

    @Test
    fun `per-key deletion applies beside an unrelated addition at an equal-second cloud version`() {
        val deleted = "search_history/deleted"
        val edited = "search_history/edited"
        val addedLocally = "search_history/local-add"
        val previous = backup(mapOf(deleted to "old-deleted", edited to "old-edited"))
        val baseline = baseline(previous).copy(timestamp = 100L)
        val local = backup(mapOf(
            deleted to "old-deleted",
            edited to "local-edit",
            addedLocally to "local-new",
        ))
        val cloud = SyncBackup.emptyBackupFile()
        val cloudHash = SyncBackup.computeHash(cloud.toJsonSorted())
        val cloudTimestamp = 100L
        assertEquals(baseline.timestamp, cloudTimestamp)
        assertNotEquals(baseline.hash, cloudHash)

        val merged = SyncBackup.mergeBackupFiles(
            SyncCategory.SEARCH_HISTORY, local, cloud, baseline, cloudHash,
        )
        assertEquals(setOf(edited, addedLocally), SyncBackup.getBackupFileKeys(merged))
        assertEquals("local-edit", merged.datastore.string?.get(edited))

        val unchangedLocal = backup(mapOf(deleted to "old-deleted", addedLocally to "local-new"))
        val deletedMerge = SyncBackup.mergeBackupFiles(
            SyncCategory.SEARCH_HISTORY, unchangedLocal, cloud, baseline, cloudHash,
        )
        assertEquals(setOf(addedLocally), SyncBackup.getBackupFileKeys(deletedMerge))
    }

    @Test
    fun `full and partial local deletion preserve newly added cloud keys`() {
        val old = "search_history/old"
        val newerCloud = "search_history/new-cloud"
        val localEmpty = SyncBackup.emptyBackupFile()
        val cloudWithConcurrentAdd = backup(mapOf(old to "old", newerCloud to "new"))
        val mergedFull = SyncBackup.mergeBackupFiles(
            SyncCategory.SEARCH_HISTORY,
            localEmpty,
            cloudWithConcurrentAdd,
            baseline(backup(mapOf(old to "old"))),
            SyncBackup.computeHash(cloudWithConcurrentAdd.toJsonSorted()),
        )
        assertEquals(setOf(newerCloud), SyncBackup.getBackupFileKeys(mergedFull))
        val fullDeletionJson = mergedFull.toJsonSorted()
        assertTrue(SyncBackup.parseBackupFile(fullDeletionJson).isSuccess)
        val deletionPlan = SyncCategoryPlanner.plan(
            snapshot(true, false), SyncCategory.SEARCH_HISTORY,
            SyncBackup.computeHash(localEmpty.toJsonSorted()),
            SyncBackup.computeHash(fullDeletionJson),
            SyncBackup.computeHash(cloudWithConcurrentAdd.toJsonSorted()), true,
            SyncBackup.getBackupFileKeys(mergedFull), setOf(old), true,
        )
        assertTrue(deletionPlan.push)
        assertFalse(deletionPlan.emptyDeletion)

        val keep = "search_history/keep"
        val deleted = "search_history/deleted"
        val partialLocal = backup(mapOf(keep to "local"))
        val partialCloud = backup(mapOf(keep to "cloud", deleted to "old", newerCloud to "new"))
        val mergedPartial = SyncBackup.mergeBackupFiles(
            SyncCategory.SEARCH_HISTORY, partialLocal, partialCloud,
            baseline(backup(mapOf(keep to "old-keep", deleted to "old"))),
            SyncBackup.computeHash(partialCloud.toJsonSorted()),
        )
        assertEquals(setOf(keep, newerCloud), SyncBackup.getBackupFileKeys(mergedPartial))
    }

    @Test
    fun `empty tombstone is emitted for a previously synced full deletion`() {
        val old = "search_history/old"
        val localEmpty = SyncBackup.emptyBackupFile()
        val cloud = backup(mapOf(old to "old"))
        val merged = SyncBackup.mergeBackupFiles(
            SyncCategory.SEARCH_HISTORY, localEmpty, cloud, baseline(backup(mapOf(old to "old"))),
            SyncBackup.computeHash(cloud.toJsonSorted()),
        )
        assertTrue(SyncBackup.getBackupFileKeys(merged).isEmpty())
        val json = merged.toJsonSorted()
        assertTrue(SyncBackup.parseBackupFile(json).isSuccess)
        assertTrue(
            SyncCategoryPlanner.plan(
                snapshot(true, false), SyncCategory.SEARCH_HISTORY,
                SyncBackup.computeHash(localEmpty.toJsonSorted()), SyncBackup.computeHash(json),
                SyncBackup.computeHash(cloud.toJsonSorted()), true, emptySet(), setOf(old), true,
            ).push
        )
    }

    @Test
    fun `first empty device preserves cloud and backup only does not claim cloud keys`() {
        val cloud = backup(mapOf("search_history/cloud-only" to "cloud"))
        val empty = SyncBackup.emptyBackupFile()
        val merged = SyncBackup.mergeBackupFiles(
            SyncCategory.SEARCH_HISTORY, empty, cloud, SyncCategoryBaseline(),
            SyncBackup.computeHash(cloud.toJsonSorted()),
        )
        val cloudHash = SyncBackup.computeHash(cloud.toJsonSorted())
        val plan = SyncCategoryPlanner.plan(
            snapshot(true, false), SyncCategory.SEARCH_HISTORY,
            SyncBackup.computeHash(empty.toJsonSorted()), SyncBackup.computeHash(merged.toJsonSorted()),
            cloudHash, true, SyncBackup.getBackupFileKeys(merged), emptySet(), true,
        )
        assertEquals(SyncBackup.getBackupFileKeys(cloud), SyncBackup.getBackupFileKeys(merged))
        assertFalse(plan.push)

        val localOnly = backup(mapOf("search_history/local" to "synthetic-value"))
        val mergedBackup = backup(mapOf(
            "search_history/local" to "synthetic-value",
            "search_history/cloud-only" to "synthetic-cloud-value",
        ))
        val state = SyncBaselinePolicy.acknowledged(12L, "synthetic-hash", localOnly)
        assertEquals(12L, state.timestamp)
        assertEquals(setOf("search_history/local"), state.knownKeys)
        assertEquals(2, state.valueHashes.size)
        assertTrue(state.valueHashes.values.all { it.length == 64 })
        val restoreState = SyncBaselinePolicy.acknowledged(12L, "synthetic-merged-hash", mergedBackup)
        assertEquals(SyncBackup.getBackupFileKeys(localOnly), state.knownKeys)
        assertEquals(SyncBackup.getBackupFileKeys(mergedBackup), restoreState.knownKeys)
    }

    @Test
    fun `restore-only common baseline does not claim a local-only key across two cycles`() = runBlocking {
        val changed = "search_history/changed"
        val localOnly = "search_history/local-only"
        val before = dataBackup(mapOf(changed to """{"searchedAt":1}"""))
        val local = FakeRestorePreferences(
            mutableMapOf(changed to """{"searchedAt":1}""", localOnly to "local value"),
            mutableMapOf(),
        ) { true }
        val transport = FakeCycleTransport(
            SyncCategory.SEARCH_HISTORY,
            dataBackup(mapOf(changed to """{"searchedAt":2}""")),
        )
        var state = baseline(before)

        val first = runFakeCategoryCycle(
            snapshot(backup = false, restore = true), local, state, transport,
        )
        state = first.baseline
        assertTrue(first.plan.restore)
        assertFalse(first.plan.push)
        assertEquals("""{"searchedAt":2}""", local.data[changed])
        assertEquals("local value", local.data[localOnly])
        assertEquals(setOf(changed), state.knownKeys)

        val second = runFakeCategoryCycle(
            snapshot(backup = false, restore = true), local, state, transport,
        )
        state = second.baseline
        assertFalse(second.plan.restore)
        assertFalse(second.plan.push)
        assertEquals("local value", local.data[localOnly])
        assertEquals(setOf(changed), state.knownKeys)
        assertEquals(2, transport.manifestRequests)
        assertEquals(2, transport.categoryRequests)
        assertEquals(0, transport.putRequests)
    }

    @Test
    fun `restore applies equal timestamp cloud winners without skipping identical timestamp values`() = runBlocking {
        val changed = "search_history/changed"
        val unchanged = "search_history/unchanged"
        val localChanged = "search_history/local-changed"
        val baselineFile = dataBackup(mapOf(
            changed to """{"searchedAt":100,"value":"baseline"}""",
            unchanged to """{"searchedAt":700,"value":"stable"}""",
            localChanged to """{"searchedAt":800,"value":"baseline"}""",
        ))
        val cloudChanged = """{"searchedAt":100,"value":"cloud"}"""
        val local = FakeRestorePreferences(
            mutableMapOf(
                changed to baselineFile.datastore.string!![changed]!!,
                unchanged to baselineFile.datastore.string!![unchanged]!!,
                localChanged to """{"searchedAt":801,"value":"local"}""",
            ),
            mutableMapOf(),
        ) { true }
        val transport = FakeCycleTransport(
            SyncCategory.SEARCH_HISTORY,
            dataBackup(mapOf(
                changed to cloudChanged,
                unchanged to baselineFile.datastore.string!![unchanged]!!,
                localChanged to baselineFile.datastore.string!![localChanged]!!,
            )),
        )

        val result = runFakeCategoryCycle(
            snapshot(backup = true, restore = true), local, baseline(baselineFile), transport,
        )

        assertTrue(result.plan.restore && result.plan.push)
        assertTrue(result.pushResult!!.successful.containsKey(SyncCategory.SEARCH_HISTORY))
        assertTrue(result.skippedKeys.isEmpty())
        assertEquals(cloudChanged, local.data[changed])
        assertEquals(baselineFile.datastore.string!![unchanged], local.data[unchanged])
        assertEquals(
            SyncBaselinePolicy.valueHash("_String", cloudChanged),
            result.baseline.valueHashes[SyncBaselinePolicy.valueIdentity("datastore", "_String", changed)],
        )
    }

    @Test
    fun `partial restore acknowledges applied ancestry before failed PUT and remote deletion`() = runBlocking {
        val older = "search_history/older-cloud"
        val unchanged = "search_history/unchanged"
        val localChange = "search_history/local-change"
        val olderBaseline = """{"searchedAt":900,"value":"baseline"}"""
        val olderCloud = """{"searchedAt":100,"value":"cloud"}"""
        val unchangedValue = """{"searchedAt":700,"value":"stable"}"""
        val localBaseline = """{"searchedAt":800,"value":"baseline"}"""
        val localChangedValue = """{"searchedAt":801,"value":"local"}"""
        val baselineFile = dataBackup(mapOf(
            older to olderBaseline,
            unchanged to unchangedValue,
            localChange to localBaseline,
        ))
        val local = FakeRestorePreferences(
            mutableMapOf(
                older to olderBaseline,
                unchanged to unchangedValue,
                localChange to localChangedValue,
            ),
            mutableMapOf(),
        ) { true }
        val transport = FakeCycleTransport(
            SyncCategory.SEARCH_HISTORY,
            dataBackup(mapOf(
                older to olderCloud,
                unchanged to unchangedValue,
                localChange to localBaseline,
            )),
        ).apply { putStatus = 503 }
        val credentials = snapshot(backup = true, restore = true)
        var state = baseline(baselineFile)

        val first = runFakeCategoryCycle(credentials, local, state, transport) {
            local.data[unchanged] = """{"searchedAt":701,"value":"user edit"}"""
        }
        state = first.baseline

        assertTrue(first.plan.restore && first.plan.push)
        assertEquals(setOf(unchanged), first.skippedKeys)
        assertEquals(olderCloud, local.data[older])
        assertEquals("""{"searchedAt":701,"value":"user edit"}""", local.data[unchanged])
        assertTrue(first.pushResult!!.retryableFailures.contains(SyncCategory.SEARCH_HISTORY))
        assertEquals(
            SyncBaselinePolicy.valueHash("_String", olderCloud),
            state.valueHashes[SyncBaselinePolicy.valueIdentity("datastore", "_String", older)],
        )
        assertEquals(
            SyncBaselinePolicy.valueHash("_String", unchangedValue),
            state.valueHashes[SyncBaselinePolicy.valueIdentity("datastore", "_String", unchanged)],
        )
        assertEquals(
            SyncBaselinePolicy.valueHash("_String", localBaseline),
            state.valueHashes[SyncBaselinePolicy.valueIdentity("datastore", "_String", localChange)],
        )

        transport.replaceCloud(dataBackup(mapOf(unchanged to unchangedValue, localChange to localBaseline)))
        transport.putStatus = 200
        val second = runFakeCategoryCycle(credentials, local, state, transport)
        state = second.baseline

        assertTrue(second.plan.restore && second.plan.push)
        assertFalse(older in local.data)
        assertEquals("""{"searchedAt":701,"value":"user edit"}""", local.data[unchanged])
        assertTrue(second.pushResult!!.successful.containsKey(SyncCategory.SEARCH_HISTORY))
        assertFalse(older in state.knownKeys)
        assertTrue(unchanged in state.knownKeys)

        val third = runFakeCategoryCycle(credentials, local, state, transport)
        assertFalse(third.plan.restore)
        assertFalse(third.plan.push)
        assertFalse(older in local.data)
        assertEquals("""{"searchedAt":701,"value":"user edit"}""", local.data[unchanged])
    }

    @Test
    fun `successful partial restore PUT preserves skipped ancestry and dirty revision`() = runBlocking {
        val changed = "search_history/changed"
        val skipped = "search_history/skipped"
        val localChange = "search_history/local-change"
        val changedBaseline = """{"searchedAt":900,"value":"baseline"}"""
        val changedCloud = """{"searchedAt":100,"value":"cloud"}"""
        val skippedValue = """{"searchedAt":700,"value":"stable"}"""
        val localBaseline = """{"searchedAt":800,"value":"baseline"}"""
        val localChangedValue = """{"searchedAt":801,"value":"local"}"""
        val baselineFile = dataBackup(mapOf(
            changed to changedBaseline,
            skipped to skippedValue,
            localChange to localBaseline,
        ))
        val local = FakeRestorePreferences(
            mutableMapOf(changed to changedBaseline, skipped to skippedValue, localChange to localChangedValue),
            mutableMapOf(),
        ) { true }
        val transport = FakeCycleTransport(
            SyncCategory.SEARCH_HISTORY,
            dataBackup(mapOf(changed to changedCloud, skipped to skippedValue, localChange to localBaseline)),
        )
        val category = SyncCategory.SEARCH_HISTORY

        val first = runFakeCategoryCycle(
            snapshot(backup = true, restore = true), local, baseline(baselineFile), transport,
        ) {
            local.data[skipped] = """{"searchedAt":701,"value":"user edit"}"""
        }

        assertTrue(first.plan.restore && first.plan.push)
        assertEquals(setOf(skipped), first.skippedKeys)
        assertTrue(first.pushResult!!.successful.containsKey(category))
        assertEquals(changedCloud, local.data[changed])
        assertEquals("""{"searchedAt":701,"value":"user edit"}""", local.data[skipped])
        assertEquals(
            SyncBaselinePolicy.valueHash("_String", changedCloud),
            first.baseline.valueHashes[SyncBaselinePolicy.valueIdentity("datastore", "_String", changed)],
        )
        assertEquals(
            SyncBaselinePolicy.valueHash("_String", skippedValue),
            first.baseline.valueHashes[SyncBaselinePolicy.valueIdentity("datastore", "_String", skipped)],
        )
        val uploaded = SyncBackup.parseBackupFile(transport.currentRaw).getOrThrow()
        assertEquals(skippedValue, uploaded.datastore.string!![skipped])

        val dirty = SyncDirtyTracker()
        val consumed = dirty.consume()
        if (first.skippedKeys.isNotEmpty()) dirty.mark(category)
        dirty.restoreUncompleted(consumed, setOf(category))
        assertEquals(setOf(category), dirty.snapshot())

        val second = runFakeCategoryCycle(
            snapshot(backup = true, restore = true), local, first.baseline, transport,
        )
        assertEquals("""{"searchedAt":701,"value":"user edit"}""", local.data[skipped])
        assertEquals(
            """{"searchedAt":701,"value":"user edit"}""",
            SyncBackup.parseBackupFile(transport.currentRaw).getOrThrow().datastore.string!![skipped],
        )
        assertTrue(second.pushResult!!.successful.containsKey(category))
    }

    @Test
    fun `failed PUT acknowledges only observed common values before a remote deletion retry`() = runBlocking {
        val changed = "search_history/changed"
        val localOnly = "search_history/local-only"
        val before = dataBackup(mapOf(changed to """{"searchedAt":1}"""))
        val local = FakeRestorePreferences(
            mutableMapOf(changed to """{"searchedAt":1}""", localOnly to "local value"),
            mutableMapOf(),
        ) { true }
        val transport = FakeCycleTransport(
            SyncCategory.SEARCH_HISTORY,
            dataBackup(mapOf(changed to """{"searchedAt":2}""")),
        ).apply { putStatus = 503 }
        var state = baseline(before)
        val credentials = snapshot(backup = true, restore = true)

        val first = runFakeCategoryCycle(credentials, local, state, transport)
        state = first.baseline
        assertTrue(first.plan.restore && first.plan.push)
        assertTrue(first.pushResult!!.retryableFailures.contains(SyncCategory.SEARCH_HISTORY))
        assertEquals(setOf(changed), state.knownKeys)
        assertEquals(
            SyncBaselinePolicy.valueHash("_String", """{"searchedAt":2}"""),
            state.valueHashes[SyncBaselinePolicy.valueIdentity("datastore", "_String", changed)],
        )
        assertFalse(localOnly in state.knownKeys)

        transport.replaceCloud(dataBackup(emptyMap()))
        transport.putStatus = 200
        val second = runFakeCategoryCycle(credentials, local, state, transport)
        state = second.baseline
        assertTrue(second.plan.restore && second.plan.push)
        assertTrue(second.pushResult!!.successful.containsKey(SyncCategory.SEARCH_HISTORY))
        assertFalse(changed in local.data)
        assertEquals("local value", local.data[localOnly])
        val finalCloud = SyncBackup.parseBackupFile(transport.currentRaw).getOrThrow()
        assertEquals(setOf(localOnly), SyncBackup.getBackupFileKeys(finalCloud))
        assertEquals(setOf(localOnly), state.knownKeys)
        assertEquals(2, transport.manifestRequests)
        assertEquals(2, transport.categoryRequests)
        assertEquals(2, transport.putRequests)
    }

    @Test
    fun `failed local deletion retains its ancestor until the empty PUT succeeds`() = runBlocking {
        val key = "search_history/deleted"
        val original = dataBackup(mapOf(key to """{"searchedAt":5}"""))
        val local = FakeRestorePreferences(mutableMapOf(), mutableMapOf()) { true }
        val transport = FakeCycleTransport(SyncCategory.SEARCH_HISTORY, original).apply { putStatus = 503 }
        val credentials = snapshot(backup = true, restore = false)
        var state = baseline(original)

        val failed = runFakeCategoryCycle(credentials, local, state, transport)
        state = failed.baseline
        assertTrue(failed.plan.push)
        assertTrue(failed.pushResult!!.retryableFailures.contains(SyncCategory.SEARCH_HISTORY))
        assertEquals(setOf(key), state.knownKeys)

        transport.putStatus = 200
        val succeeded = runFakeCategoryCycle(credentials, local, state, transport)
        state = succeeded.baseline
        assertTrue(succeeded.plan.push)
        assertTrue(succeeded.pushResult!!.successful.containsKey(SyncCategory.SEARCH_HISTORY))
        assertTrue(state.knownKeys.isEmpty())
        assertTrue(SyncBackup.getBackupFileKeys(SyncBackup.parseBackupFile(transport.currentRaw).getOrThrow()).isEmpty())
    }

    @Test
    fun `successful backup does not claim a cloud-only key as locally known`() = runBlocking {
        val localKey = "search_history/local"
        val cloudKey = "search_history/cloud"
        val local = FakeRestorePreferences(
            mutableMapOf(localKey to """{"searchedAt":1}"""), mutableMapOf(),
        ) { true }
        val transport = FakeCycleTransport(
            SyncCategory.SEARCH_HISTORY,
            dataBackup(mapOf(cloudKey to """{"searchedAt":2}""")),
        )
        val result = runFakeCategoryCycle(
            snapshot(backup = true, restore = false), local,
            baseline(SyncBackup.emptyBackupFile()), transport,
        )

        assertTrue(result.plan.push)
        assertTrue(result.pushResult!!.successful.containsKey(SyncCategory.SEARCH_HISTORY))
        assertEquals(setOf(localKey, cloudKey), SyncBackup.getBackupFileKeys(
            SyncBackup.parseBackupFile(transport.currentRaw).getOrThrow(),
        ))
        assertEquals(setOf(localKey), result.baseline.knownKeys)
    }

    @Test
    fun `remote empty cloud retains local keys that were never in the baseline`() {
        val newLocalKey = "search_history/new-local"
        val local = backup(mapOf(newLocalKey to "local"))
        val merged = SyncBackup.mergeBackupFiles(
            SyncCategory.SEARCH_HISTORY, local, SyncBackup.emptyBackupFile(),
            baseline(backup(mapOf("search_history/old-synced" to "old"))),
            SyncBackup.computeHash(SyncBackup.emptyBackupFile().toJsonSorted()),
        )
        assertEquals(setOf(newLocalKey), SyncBackup.getBackupFileKeys(merged))
    }

    @Test
    fun `newer timestamp on an existing cloud key wins over local deletion`() {
        val key = "search_history/known"
        val local = SyncBackup.emptyBackupFile()
        val cloud = backup(mapOf(key to """{"searchedAt":200}"""))
        val merged = SyncBackup.mergeBackupFiles(
            SyncCategory.SEARCH_HISTORY, local, cloud,
            baseline(backup(mapOf(key to """{"searchedAt":100}"""))),
            SyncBackup.computeHash(cloud.toJsonSorted()),
        )
        assertEquals(setOf(key), SyncBackup.getBackupFileKeys(merged))
    }

    @Test
    fun `cloud payload integrity checks raw bytes and permits legacy missing hashes`() {
        val raw = backup(mapOf("key" to "value")).toJsonSorted()
        val hash = SyncBackup.computeHash(raw)
        assertTrue(SyncCloudIntegrity.parse(raw, hash, hash).isSuccess)
        assertTrue(SyncCloudIntegrity.parse(raw, "", "").isSuccess)
        assertTrue(SyncCloudIntegrity.parse(raw, "wrong", hash).isFailure)
        assertTrue(SyncCloudIntegrity.parse(raw, hash, "wrong").isFailure)
        assertTrue(SyncCloudIntegrity.parse("not-json", "", "").isFailure)
    }

    @Test
    fun `CLOUDSYNC prefix is excluded without hiding similarly named genuine keys`() {
        val reservedKeys = listOf(
            "CLOUDSYNC_BASELINE_V2_account_settings",
            "cloudsync_baseline_accounts_v2",
            "CLOUDSYNC_NEW_PLUGIN_STATE",
            "CLOUDSYNC_CREDS",
        )
        reservedKeys.forEach { key ->
            assertTrue(SyncBackup.isPluginOwnedKey(key))
            assertNull(SyncBackup.classifyKey(key))
        }

        val genuineKeys = listOf("user_cloudsync_baseline", "X_CLOUDSYNC_PRIVATE", "cloudsync")
        genuineKeys.forEach { key ->
            assertFalse(SyncBackup.isPluginOwnedKey(key))
            assertEquals(SyncCategory.SETTINGS, SyncBackup.classifyKey(key))
        }

        val vars = BackupVars(
            bool = mapOf("CLOUDSYNC_bool" to true, "user_cloudsync_bool" to false),
            int = mapOf("cloudsync_int" to 1, "user_cloudsync_int" to 2),
            string = mapOf("CLOUDSYNC_string" to "private", "user_cloudsync_baseline" to "genuine"),
            float = mapOf("CLOUDSYNC_float" to 1f, "user_cloudsync_float" to 2f),
            long = mapOf("CLOUDSYNC_long" to 1L, "user_cloudsync_long" to 2L),
            stringSet = mapOf("CLOUDSYNC_set" to setOf("private"), "user_cloudsync_set" to setOf("genuine")),
        )
        val source = BackupFile(vars, vars)
        val sanitized = SyncBackup.withoutPluginOwnedKeys(source)
        for (section in listOf(sanitized.datastore, sanitized.settings)) {
            assertEquals(setOf("user_cloudsync_bool"), section.bool!!.keys)
            assertEquals(setOf("user_cloudsync_int"), section.int!!.keys)
            assertEquals(setOf("user_cloudsync_baseline"), section.string!!.keys)
            assertEquals(setOf("user_cloudsync_float"), section.float!!.keys)
            assertEquals(setOf("user_cloudsync_long"), section.long!!.keys)
            assertEquals(setOf("user_cloudsync_set"), section.stringSet!!.keys)
        }
        assertTrue("CLOUDSYNC_string" in source.datastore.string.orEmpty())
        assertTrue(SyncBackup.withoutPluginOwnedKeys(sanitized) === sanitized)
        assertTrue(SyncBackup.withoutPluginOwnedKeys(SyncBackup.emptyBackupFile()).datastore.string!!.isEmpty())

        val dirty = SyncDirtyTracker()
        reservedKeys.forEach { SyncBackup.classifyKey(it)?.let(dirty::mark) }
        assertTrue(dirty.snapshot().isEmpty())
    }

    @Test
    fun `raw cloud hash is checked before reserved keys are removed`() {
        val contaminated = dataBackup(mapOf(
            "CLOUDSYNC_BASELINE_V2_legacy" to "private",
            "search_history/real" to "genuine",
        ))
        val raw = contaminated.toJsonSorted()
        val cleanHash = SyncBackup.computeHash(
            SyncBackup.withoutPluginOwnedKeys(SyncCloudIntegrity.parse(raw, SyncBackup.computeHash(raw), "")
                .getOrThrow()).toJsonSorted(),
        )
        assertNotEquals(SyncBackup.computeHash(raw), cleanHash)
        assertTrue(SyncCloudIntegrity.parse(raw, SyncBackup.computeHash(raw), SyncBackup.computeHash(raw)).isSuccess)
        assertTrue(SyncCloudIntegrity.parse(raw, cleanHash, cleanHash).isFailure)
    }

    @Test
    fun `legacy reserved baseline keys cannot authorize an empty dynamic deletion`() {
        val legacy = baseline(dataBackup(mapOf("CLOUDSYNC_BASELINE_V2_legacy" to "private")))
        val filtered = SyncBaselinePolicy.withoutPluginOwnedKeys(legacy)
        assertTrue(filtered.knownKeys.isEmpty())
        assertTrue(filtered.valueHashes.isEmpty())

        val empty = SyncBackup.emptyBackupFile()
        val hash = SyncBackup.computeHash(empty.toJsonSorted())
        val plan = SyncCategoryPlanner.plan(
            snapshot(backup = true, restore = false), SyncCategory.SEARCH_HISTORY,
            hash, hash, "", cloudExists = false, mergedKeys = emptySet(),
            knownLocalKeys = filtered.knownKeys, localChanged = true,
        )
        assertFalse(plan.emptyDeletion)
        assertFalse(plan.push)
    }

    @Test
    fun `reserved cloud state is cleaned once then idle cycles use only manifest GET`() = runBlocking {
        val category = SyncCategory.SEARCH_HISTORY
        val original = typedBackup(
            datastore = mapOf(
                "CLOUDSYNC_BASELINE_V2_cloud" to "private datastore state",
                "search_history/cloud-data" to "cloud data value",
            ),
            settings = mapOf(
                "cloudsync_baseline_accounts_v2" to "private accounts state",
                "search_history/cloud-settings" to "cloud settings value",
            ),
        )
        val rawCloud = original.toJsonSorted()
        val local = FakeRestorePreferences(
            mutableMapOf(
                "CLOUDSYNC_LOCAL_DATA" to "local private state",
                "search_history/local-data" to "local data value",
            ),
            mutableMapOf(
                "CLOUDSYNC_LOCAL_SETTINGS" to "local private settings",
                "search_history/local-settings" to "local settings value",
            ),
        ) { true }
        val transport = FakeCycleTransport(category, original)
        val credentials = snapshot(backup = true, restore = true)

        val first = runFakeCategoryCycle(credentials, local, baseline(SyncBackup.emptyBackupFile()), transport)
        assertTrue(first.plan.restore)
        assertTrue(first.plan.push)
        assertTrue(first.pushResult!!.successful.containsKey(category))
        assertEquals(SyncBackup.computeHash(rawCloud), transport.lastPutHeaders[SyncConditionalWritePolicy.BASE_HASH_HEADER])
        assertEquals("local private state", local.data["CLOUDSYNC_LOCAL_DATA"])
        assertEquals("local private settings", local.settings["CLOUDSYNC_LOCAL_SETTINGS"])
        assertEquals(
            setOf(
                "search_history/local-data", "search_history/cloud-data",
                "search_history/local-settings", "search_history/cloud-settings",
            ),
            SyncBackup.getBackupFileKeys(SyncBackup.parseBackupFile(transport.currentRaw).getOrThrow()),
        )
        assertTrue(SyncBackup.getBackupFileKeys(SyncBackup.parseBackupFile(transport.currentRaw).getOrThrow())
            .none(SyncBackup::isPluginOwnedKey))

        val second = runFakeCategoryCycle(credentials, local, first.baseline, transport)
        assertFalse(second.plan.restore)
        assertFalse(second.plan.push)
        assertEquals(2, transport.manifestRequests)
        assertEquals(1, transport.categoryRequests)
        assertEquals(1, transport.putRequests)

        val third = runFakeCategoryCycle(credentials, local, second.baseline, transport)
        assertFalse(third.plan.restore)
        assertFalse(third.plan.push)
        assertEquals(3, transport.manifestRequests)
        assertEquals(1, transport.categoryRequests)
        assertEquals(1, transport.putRequests)

        val settingsOriginal = typedBackup(
            datastore = mapOf(
                "CLOUDSYNC_SETTINGS_DATA" to "private datastore state",
                "user_cloudsync_datastore" to "genuine datastore setting",
            ),
            settings = mapOf(
                "cloudsync_settings_account" to "private settings state",
                "app_setting_cloud" to "genuine app setting",
            ),
        )
        val settingsRaw = settingsOriginal.toJsonSorted()
        val settingsLocal = FakeRestorePreferences(
            mutableMapOf(
                "CLOUDSYNC_LOCAL_SETTINGS_DATA" to "preserve local service data",
                "user_cloudsync_local" to "local datastore setting",
            ),
            mutableMapOf(
                "CLOUDSYNC_LOCAL_SETTINGS" to "preserve local service settings",
                "app_setting_local" to "local app setting",
            ),
        ) { true }
        val settingsTransport = FakeCycleTransport(SyncCategory.SETTINGS, settingsOriginal)
        val settingsFirst = runFakeCategoryCycle(
            credentials, settingsLocal, baseline(SyncBackup.emptyBackupFile()), settingsTransport,
        )
        assertTrue(settingsFirst.plan.push)
        assertTrue(settingsFirst.plan.restore)
        assertEquals(
            SyncBackup.computeHash(settingsRaw),
            settingsTransport.lastPutHeaders[SyncConditionalWritePolicy.BASE_HASH_HEADER],
        )
        val cleanedSettings = SyncBackup.parseBackupFile(settingsTransport.currentRaw).getOrThrow()
        assertEquals(
            setOf("user_cloudsync_datastore", "app_setting_cloud", "user_cloudsync_local", "app_setting_local"),
            SyncBackup.getBackupFileKeys(cleanedSettings),
        )
        assertTrue(SyncBackup.getBackupFileKeys(cleanedSettings).none(SyncBackup::isPluginOwnedKey))

        val settingsSecond = runFakeCategoryCycle(
            credentials, settingsLocal, settingsFirst.baseline, settingsTransport,
        )
        assertFalse(settingsSecond.plan.push)
        assertFalse(settingsSecond.plan.restore)
        assertEquals(2, settingsTransport.manifestRequests)
        assertEquals(1, settingsTransport.categoryRequests)
        assertEquals(1, settingsTransport.putRequests)
    }

    @Test
    fun `restore-only ignores reserved cloud keys and preserves local reserved state`() = runBlocking {
        val category = SyncCategory.SEARCH_HISTORY
        val localState = typedBackup(
            datastore = mapOf(
                "CLOUDSYNC_LOCAL_DATA" to "keep local state",
                "search_history/local" to "local genuine value",
            ),
            settings = mapOf("CLOUDSYNC_LOCAL_SETTINGS" to "keep local settings"),
        )
        val cloud = typedBackup(
            datastore = mapOf(
                "CLOUDSYNC_REMOTE_DATA" to "ignore cloud state",
                "search_history/remote-data" to "remote genuine value",
            ),
            settings = mapOf(
                "cloudsync_remote_settings" to "ignore remote state",
                "search_history/remote-settings" to "remote settings value",
            ),
        )
        val local = FakeRestorePreferences(
            localState.datastore.string.orEmpty().mapValuesTo(mutableMapOf()) { it.value as Any },
            localState.settings.string.orEmpty().mapValuesTo(mutableMapOf()) { it.value as Any },
        ) { true }
        val transport = FakeCycleTransport(category, cloud)
        val result = runFakeCategoryCycle(
            snapshot(backup = false, restore = true), local, baseline(localState), transport,
        )

        assertTrue(result.plan.restore)
        assertFalse(result.plan.push)
        assertEquals("keep local state", local.data["CLOUDSYNC_LOCAL_DATA"])
        assertEquals("keep local settings", local.settings["CLOUDSYNC_LOCAL_SETTINGS"])
        assertEquals("remote genuine value", local.data["search_history/remote-data"])
        assertEquals("remote settings value", local.settings["search_history/remote-settings"])
        assertFalse("CLOUDSYNC_REMOTE_DATA" in local.data)
        assertFalse("cloudsync_remote_settings" in local.settings)
        assertTrue(result.baseline.knownKeys.none(SyncBackup::isPluginOwnedKey))
        assertEquals(1, transport.manifestRequests)
        assertEquals(1, transport.categoryRequests)
        assertEquals(0, transport.putRequests)
    }

    @Test
    fun `minimal and legacy put responses both expose the root timestamp`() {
        assertEquals(123L, SyncResponsePolicy.categoryPutTimestamp("""{"ts":123}"""))
        assertEquals(
            124L,
            SyncResponsePolicy.categoryPutTimestamp("""{"ts":124,"data":"large old body"}"""),
        )
        assertNull(SyncResponsePolicy.categoryPutTimestamp("""{"category":{"ts":123}}"""))
        assertEquals(
            mapOf("Authorization" to "Bearer synthetic", "Prefer" to "return=minimal"),
            SyncRequestPolicy.categoryPutHeaders(mapOf("Authorization" to "Bearer synthetic")),
        )
    }

    @Test
    fun `retry schedule backs off no faster than polling and stops at five minutes`() {
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 240_000L, 300_000L, 300_000L),
            (0..5).map(SyncRetryPolicy::delayForAttempt))
        assertEquals(300_030L, SyncRetryPolicy.retryAt(30L, 4))
        assertEquals(30_000L, SyncRetryPolicy.remainingMs(30L, 30_030L))
        assertEquals(0L, SyncRetryPolicy.remainingMs(30_031L, 30_030L))
        assertTrue(SyncRequestPolicy.shouldRetryHttpStatus(503))
        assertTrue(SyncRequestPolicy.shouldRetryHttpStatus(429))
        assertFalse(SyncRequestPolicy.shouldRetryHttpStatus(401))
        assertFalse(SyncRequestPolicy.shouldRetryHttpStatus(400))
    }

    @Test
    fun `dirty changes arriving in flight survive success and cancellation restores consumed marks`() {
        val tracker = SyncDirtyTracker()
        tracker.mark(SyncCategory.BOOKMARKS)
        val consumed = tracker.consume()
        tracker.mark(SyncCategory.BOOKMARKS)
        tracker.restoreUncompleted(consumed, setOf(SyncCategory.BOOKMARKS))
        assertEquals(setOf(SyncCategory.BOOKMARKS), tracker.snapshot())

        val cancelledCycle = tracker.consume()
        tracker.restoreUncompleted(cancelledCycle, emptySet())
        assertEquals(setOf(SyncCategory.BOOKMARKS), tracker.snapshot())
    }

    @Test
    fun `request paused across an account switch aborts before state can be acknowledged`() = runBlocking {
        val expected = snapshot(backup = true, restore = false).copy(deviceId = "captured-device")
        var current: SyncCredentialsSnapshot? = expected
        val requestStarted = CompletableDeferred<Unit>()
        val resumeRequest = CompletableDeferred<Unit>()
        var requestedUrl = ""
        var authorization = ""
        var deviceHeader: String? = null
        val transport = object : SyncHttpTransport {
            override suspend fun get(url: String, headers: Map<String, String>): SyncHttpResponse {
                requestedUrl = url
                authorization = headers.getValue("Authorization")
                deviceHeader = headers["X-Device-Id"]
                requestStarted.complete(Unit)
                resumeRequest.await()
                return SyncHttpResponse(200, "{}")
            }

            override suspend fun put(
                url: String,
                json: Map<String, String>,
                headers: Map<String, String>,
            ) = error("unexpected PUT")
        }

        var localBaseline = "unchanged"
        val request = async {
            SyncNetwork.fetchManifest(expected, transport) { current }.also {
                if (it is SyncCallResult.Success) localBaseline = "acknowledged"
            }
        }
        requestStarted.await()
        current = credentials(true, false).apply {
            serverUrl = "https://other.invalid"
            token = "other-token"
            deviceId = "changed-device"
        }.immutableSnapshot()
        resumeRequest.complete(Unit)

        assertEquals(SyncCallResult.Aborted, request.await())
        assertEquals("synthetic/v1/sync/manifest", requestedUrl)
        assertEquals("Bearer synthetic-token", authorization)
        assertEquals("captured-device", deviceHeader)
        assertEquals("unchanged", localBaseline)

        val originalPermissions = snapshot(backup = true, restore = true)
        val changedPermissions = credentials(true, true).apply {
            restoreBookmarks = false
        }.immutableSnapshot()
        var started = false
        assertNull(executeIfCredentialsCurrent(originalPermissions, { changedPermissions }) {
            started = true
            Unit
        })
        assertFalse(started)
    }

    @Test
    fun `acknowledged baselines remain isolated across account switches and reset`() {
        val values = mutableMapOf<String, String>()
        val store = ScopedSyncBaselineStore(
            read = values::get,
            write = { key, value -> if (value == null) values.remove(key) else values[key] = value },
        )
        val accountA = accountSnapshot("synthetic-server-a", "synthetic-token-a")
        val accountB = accountSnapshot("synthetic-server-a", "synthetic-token-b")
        val accountC = accountSnapshot("synthetic-server-c", "synthetic-token-a")
        val key = "search_history/account-record"
        val identity = SyncBaselinePolicy.valueIdentity("datastore", "_String", key)
        val baselineA = SyncCategoryBaseline(
            timestamp = 123L,
            hash = "synthetic-cloud-hash-a",
            knownKeys = setOf(key),
            valueHashes = mapOf(identity to "synthetic-value-hash-a"),
        )
        val baselineB = SyncCategoryBaseline(
            timestamp = 456L,
            hash = "synthetic-cloud-hash-b",
            knownKeys = emptySet(),
            valueHashes = emptyMap(),
        )

        store.set(accountA, SyncCategory.SEARCH_HISTORY, baselineA)
        assertEquals(SyncCategoryBaseline(), store.get(accountB, SyncCategory.SEARCH_HISTORY))
        assertEquals(SyncCategoryBaseline(), store.get(accountC, SyncCategory.SEARCH_HISTORY))
        assertNotEquals(
            store.stateKey(accountA, SyncCategory.SEARCH_HISTORY),
            store.stateKey(accountC, SyncCategory.SEARCH_HISTORY),
        )
        assertFalse(store.stateKey(accountA, SyncCategory.SEARCH_HISTORY).contains("synthetic-token-a"))
        assertFalse(store.stateKey(accountA, SyncCategory.SEARCH_HISTORY).contains("synthetic-server-a"))

        store.set(accountB, SyncCategory.SEARCH_HISTORY, baselineB)
        assertEquals(baselineA, store.get(accountA, SyncCategory.SEARCH_HISTORY))
        assertEquals(baselineB, store.get(accountB, SyncCategory.SEARCH_HISTORY))

        val localOnB = backup(mapOf(key to "synthetic-local-record"))
        val cloudEmpty = SyncBackup.emptyBackupFile()
        val mergeOnB = SyncBackup.mergeBackupFiles(
            SyncCategory.SEARCH_HISTORY, localOnB, cloudEmpty,
            store.get(accountB, SyncCategory.SEARCH_HISTORY),
            SyncBackup.computeHash(cloudEmpty.toJsonSorted()),
        )
        assertEquals(setOf(key), SyncBackup.getBackupFileKeys(mergeOnB))

        store.clearAll(SyncCategory.entries)
        assertEquals(SyncCategoryBaseline(), store.get(accountA, SyncCategory.SEARCH_HISTORY))
        assertEquals(SyncCategoryBaseline(), store.get(accountB, SyncCategory.SEARCH_HISTORY))
        assertEquals(SyncCategoryBaseline(), store.get(accountC, SyncCategory.SEARCH_HISTORY))
        assertTrue(values.keys.none { it.startsWith("CLOUDSYNC_BASELINE_V2_") })
    }

    @Test
    fun `baseline store bounds retained account history`() {
        val values = mutableMapOf<String, String>()
        val store = ScopedSyncBaselineStore(
            read = values::get,
            write = { key, value -> if (value == null) values.remove(key) else values[key] = value },
        )
        val accounts = (0..8).map { accountSnapshot("synthetic-server-$it", "synthetic-token-$it") }
        accounts.forEachIndexed { index, account ->
            store.set(
                account,
                SyncCategory.SEARCH_HISTORY,
                SyncCategoryBaseline(hash = "synthetic-hash-$index"),
            )
        }

        assertEquals(SyncCategoryBaseline(), store.get(accounts.first(), SyncCategory.SEARCH_HISTORY))
        assertEquals("synthetic-hash-8", store.get(accounts.last(), SyncCategory.SEARCH_HISTORY).hash)
        assertEquals(8, values.keys.count { it.startsWith("CLOUDSYNC_BASELINE_V2_") })
    }

    @Test
    fun `manifest capability and put conditions use exact observed hash or absence`() = runBlocking {
        val category = SyncCategory.SEARCH_HISTORY
        val initial = backup(mapOf("search_history/base" to "base"))
        val server = FakeCasServer(category, initial)
        val credentials = snapshot(backup = true, restore = false)
        val response = SyncNetwork.fetchManifest(credentials, server) { credentials }
        val observation = (response as SyncCallResult.Success).value
        assertTrue(observation.supportsConditionalWrites)
        assertEquals(
            SyncBackup.computeHash(initial.toJsonSorted()),
            observation.manifest.getMeta(category)?.hash,
        )

        val absentHeaders = SyncConditionalWritePolicy.categoryPutHeaders(
            mapOf("Authorization" to "Bearer synthetic"),
            SyncManifestObservation(SyncManifest(), supportsConditionalWrites = true),
            category,
        )
        assertEquals("true", absentHeaders[SyncConditionalWritePolicy.IF_ABSENT_HEADER])
        assertFalse(SyncConditionalWritePolicy.BASE_HASH_HEADER in absentHeaders)

        val emptyHash = SyncBackup.computeHash(SyncBackup.emptyBackupFile().toJsonSorted())
        val emptyObservation = SyncManifestObservation(
            SyncManifest(searchHistory = SyncCategoryMeta(hash = emptyHash)),
            supportsConditionalWrites = true,
        )
        val emptyHeaders = SyncConditionalWritePolicy.categoryPutHeaders(emptyMap(), emptyObservation, category)
        assertEquals(emptyHash, emptyHeaders[SyncConditionalWritePolicy.BASE_HASH_HEADER])
        assertFalse(SyncConditionalWritePolicy.IF_ABSENT_HEADER in emptyHeaders)

        val legacyHeaders = SyncConditionalWritePolicy.categoryPutHeaders(
            emptyMap(), observation.copy(supportsConditionalWrites = false), category,
        )
        assertFalse(SyncConditionalWritePolicy.BASE_HASH_HEADER in legacyHeaders)
        assertFalse(SyncConditionalWritePolicy.IF_ABSENT_HEADER in legacyHeaders)
    }

    @Test
    fun `two writers add after GET and conditional retry merges both additions`() = runBlocking {
        val category = SyncCategory.SEARCH_HISTORY
        val baseKey = "search_history/base"
        val keyA = "search_history/from-a"
        val keyB = "search_history/from-b"
        val base = backup(mapOf(baseKey to "base"))
        val localA = backup(mapOf(baseKey to "base", keyA to "a"))
        val localB = backup(mapOf(baseKey to "base", keyB to "b"))
        val server = FakeCasServer(category, base)
        val credsA = credentials(true, false).apply { deviceId = "device-a" }.immutableSnapshot()!!
        val credsB = credentials(true, false).apply { deviceId = "device-b" }.immutableSnapshot()!!
        val observedA = (SyncNetwork.fetchManifest(credsA, server) { credsA } as SyncCallResult.Success).value
        val observedB = (SyncNetwork.fetchManifest(credsB, server) { credsB } as SyncCallResult.Success).value
        val rawA = localA.toJsonSorted()
        val rawB = localB.toJsonSorted()

        val firstPut = SyncNetwork.pushCategories(
            mapOf(category to (rawA to SyncBackup.computeHash(rawA))), credsA, observedA, server,
        ) { credsA }
        assertEquals(setOf(category), firstPut.successful.keys)

        val stalePut = SyncNetwork.pushCategories(
            mapOf(category to (rawB to SyncBackup.computeHash(rawB))), credsB, observedB, server,
        ) { credsB }
        assertEquals(setOf(category), stalePut.retryableFailures)
        assertTrue(SyncRequestPolicy.shouldRetryHttpStatus(412))
        assertEquals(
            observedB.manifest.getMeta(category)?.hash,
            server.lastPutHeaders[SyncConditionalWritePolicy.BASE_HASH_HEADER],
        )
        assertFalse(SyncConditionalWritePolicy.IF_ABSENT_HEADER in server.lastPutHeaders)

        val dirty = SyncDirtyTracker()
        SyncCycleActions.retainFailedPushes(setOf(category), stalePut, credsB, dirty)
        assertEquals(setOf(category), dirty.snapshot())

        val latestObservation =
            (SyncNetwork.fetchManifest(credsB, server) { credsB } as SyncCallResult.Success).value
        val payload =
            (SyncNetwork.fetchCategory(category, credsB, server) { credsB } as SyncCallResult.Success).value
        val latestCloud = SyncCloudIntegrity.parse(
            payload.data, payload.hash, latestObservation.manifest.getMeta(category)!!.hash,
        ).getOrThrow()
        val merged = SyncBackup.mergeBackupFiles(
            category, localB, latestCloud, baseline(base),
            SyncBackup.computeHash(payload.data),
        )
        assertEquals(setOf(baseKey, keyA, keyB), SyncBackup.getBackupFileKeys(merged))
        val mergedJson = merged.toJsonSorted()
        val plan = SyncCategoryPlanner.plan(
            credsB, category, SyncBackup.computeHash(rawB), SyncBackup.computeHash(mergedJson),
            latestObservation.manifest.getMeta(category)!!.hash, true,
            SyncBackup.getBackupFileKeys(merged), setOf(baseKey), true,
        )
        assertTrue(plan.push)

        val retriedPut = SyncNetwork.pushCategories(
            mapOf(category to (mergedJson to SyncBackup.computeHash(mergedJson))),
            credsB,
            latestObservation,
            server,
        ) { credsB }
        assertEquals(setOf(category), retriedPut.successful.keys)
        assertEquals(
            setOf(baseKey, keyA, keyB),
            SyncBackup.getBackupFileKeys(SyncBackup.parseBackupFile(server.currentRaw!!).getOrThrow()),
        )
        assertEquals(3, server.putCount)
    }

    @Test
    fun `reserved key cleanup refetch after conditional conflict retains concurrent genuine edit`() = runBlocking {
        val category = SyncCategory.SEARCH_HISTORY
        val baseKey = "search_history/base"
        val localKey = "search_history/local"
        val concurrentKey = "search_history/concurrent"
        val reservedKey = "CLOUDSYNC_BASELINE_V2_legacy"
        val contaminated = backup(mapOf(baseKey to "base", reservedKey to "private"))
        val originalRawHash = SyncBackup.computeHash(contaminated.toJsonSorted())
        val server = FakeCasServer(category, contaminated)
        val credentials = snapshot(backup = true, restore = false)
        val originalObservation = (SyncNetwork.fetchManifest(credentials, server) { credentials }
            as SyncCallResult.Success).value
        val originalPayload = (SyncNetwork.fetchCategory(category, credentials, server) { credentials }
            as SyncCallResult.Success).value
        val originalCloud = SyncBackup.withoutPluginOwnedKeys(
            SyncCloudIntegrity.parse(
                originalPayload.data, originalPayload.hash,
                originalObservation.manifest.getMeta(category)!!.hash,
            ).getOrThrow(),
        )
        val prior = SyncBaselinePolicy.withoutPluginOwnedKeys(baseline(contaminated))
        val local = backup(mapOf(baseKey to "base", localKey to "local"))
        val cleanup = SyncBackup.mergeBackupFiles(
            category, local, originalCloud, prior, originalRawHash,
        )
        val cleanupJson = cleanup.toJsonSorted()
        val cleanupHash = SyncBackup.computeHash(cleanupJson)

        val concurrent = backup(mapOf(baseKey to "base", reservedKey to "private", concurrentKey to "remote"))
        val concurrentJson = concurrent.toJsonSorted()
        val concurrentPut = SyncNetwork.pushCategories(
            mapOf(category to (concurrentJson to SyncBackup.computeHash(concurrentJson))),
            credentials, originalObservation, server,
        ) { credentials }
        assertEquals(setOf(category), concurrentPut.successful.keys)

        val staleCleanup = SyncNetwork.pushCategories(
            mapOf(category to (cleanupJson to cleanupHash)), credentials, originalObservation, server,
        ) { credentials }
        assertEquals(setOf(category), staleCleanup.retryableFailures)
        assertEquals(originalRawHash, server.lastPutHeaders[SyncConditionalWritePolicy.BASE_HASH_HEADER])

        val latestObservation = (SyncNetwork.fetchManifest(credentials, server) { credentials }
            as SyncCallResult.Success).value
        val latestPayload = (SyncNetwork.fetchCategory(category, credentials, server) { credentials }
            as SyncCallResult.Success).value
        val latestRawHash = SyncBackup.computeHash(latestPayload.data)
        val latestCloud = SyncBackup.withoutPluginOwnedKeys(
            SyncCloudIntegrity.parse(
                latestPayload.data, latestPayload.hash,
                latestObservation.manifest.getMeta(category)!!.hash,
            ).getOrThrow(),
        )
        val merged = SyncBackup.mergeBackupFiles(category, local, latestCloud, prior, latestRawHash)
        val mergedKeys = SyncBackup.getBackupFileKeys(merged)
        assertEquals(setOf(baseKey, localKey, concurrentKey), mergedKeys)
        val mergedJson = merged.toJsonSorted()
        val retry = SyncNetwork.pushCategories(
            mapOf(category to (mergedJson to SyncBackup.computeHash(mergedJson))),
            credentials, latestObservation, server,
        ) { credentials }
        assertEquals(setOf(category), retry.successful.keys)
        assertEquals(latestRawHash, server.lastPutHeaders[SyncConditionalWritePolicy.BASE_HASH_HEADER])
        val final = SyncBackup.parseBackupFile(server.currentRaw!!).getOrThrow()
        assertEquals(setOf(baseKey, localKey, concurrentKey), SyncBackup.getBackupFileKeys(final))
        assertTrue(SyncBackup.getBackupFileKeys(final).none(SyncBackup::isPluginOwnedKey))
    }

    @Test
    fun `automatic requests obey shared retry gate for 503 and permanent 401`() = runBlocking {
        val credentials = snapshot(backup = true, restore = false)
        class CountingTransport(private val status: Int) : SyncHttpTransport {
            var requests = 0
            override suspend fun get(url: String, headers: Map<String, String>): SyncHttpResponse {
                requests++
                return SyncHttpResponse(status, "")
            }

            override suspend fun put(
                url: String,
                json: Map<String, String>,
                headers: Map<String, String>,
            ) = error("unexpected PUT")
        }

        suspend fun cycle(
            gate: SyncAutomaticRetryGate,
            transport: CountingTransport,
            now: Long,
            origin: SyncCycleOrigin = SyncCycleOrigin.AUTOMATIC,
        ): SyncCycleResult? = gate.run(origin, { now }) {
            when (val response = SyncNetwork.fetchManifest(credentials, transport) { credentials }) {
                is SyncCallResult.Failure -> SyncCycleResult(
                    retryableFailure = response.retryable,
                    permanentFailure = !response.retryable,
                )
                is SyncCallResult.Aborted -> SyncCycleResult(aborted = true)
                is SyncCallResult.Success -> SyncCycleResult()
            }
        }

        val transientGate = SyncAutomaticRetryGate()
        val serviceUnavailable = CountingTransport(503)
        assertTrue(cycle(transientGate, serviceUnavailable, 0L)!!.retryableFailure)
        assertNull(cycle(transientGate, serviceUnavailable, 29_999L))
        assertEquals(1, serviceUnavailable.requests)
        assertTrue(cycle(transientGate, serviceUnavailable, 30_000L)!!.retryableFailure)
        assertNull(cycle(transientGate, serviceUnavailable, 89_999L))
        assertEquals(2, serviceUnavailable.requests)
        assertTrue(cycle(transientGate, serviceUnavailable, 90_000L)!!.retryableFailure)
        assertEquals(3, serviceUnavailable.requests)

        val unauthorizedGate = SyncAutomaticRetryGate()
        val unauthorized = CountingTransport(401)
        assertTrue(cycle(unauthorizedGate, unauthorized, 0L)!!.permanentFailure)
        assertNull(cycle(unauthorizedGate, unauthorized, 30_000L))
        assertNull(cycle(unauthorizedGate, unauthorized, 600_000L))
        assertEquals(1, unauthorized.requests)
        assertTrue(
            cycle(unauthorizedGate, unauthorized, 600_000L, SyncCycleOrigin.MANUAL)!!.permanentFailure,
        )
        assertEquals(2, unauthorized.requests)
        assertFalse(unauthorizedGate.shouldScheduleAutomatic(hasPendingWork = true))
        val blockedWorker = SyncWorkerGate()
        assertTrue(blockedWorker.request())
        assertFalse(blockedWorker.request())
        assertFalse(
            blockedWorker.complete(
                hasPendingWork = true,
                allowRestart = unauthorizedGate.shouldScheduleAutomatic(hasPendingWork = true),
            ),
        )
        assertTrue(blockedWorker.request())
        unauthorizedGate.reset()
        assertTrue(unauthorizedGate.shouldScheduleAutomatic(hasPendingWork = true))
    }

    @Test
    fun `mixed category GET and PUT failures block automatic retries through network seam`() = runBlocking {
        val credentials = snapshot(backup = true, restore = false)
        val categories = listOf(SyncCategory.BOOKMARKS, SyncCategory.SEARCH_HISTORY)

        val getTransport = object : SyncHttpTransport {
            var requests = 0
            override suspend fun get(url: String, headers: Map<String, String>): SyncHttpResponse {
                requests++
                val code = if (url.endsWith(SyncCategory.BOOKMARKS.key)) 401 else 503
                return SyncHttpResponse(code, "")
            }

            override suspend fun put(
                url: String,
                json: Map<String, String>,
                headers: Map<String, String>,
            ) = error("unexpected PUT")
        }
        val getGate = SyncAutomaticRetryGate()
        suspend fun getCycle(now: Long, origin: SyncCycleOrigin = SyncCycleOrigin.AUTOMATIC) =
            getGate.run(origin, { now }) {
                val failures = categories.map { category ->
                    SyncNetwork.fetchCategory(category, credentials, getTransport) { credentials }
                }.mapNotNull { (it as? SyncCallResult.Failure)?.retryable }
                SyncCycleResult(
                    retryableFailure = failures.any { it },
                    permanentFailure = failures.any { !it },
                )
            }

        val mixedGet = getCycle(0L)!!
        assertTrue(mixedGet.retryableFailure && mixedGet.permanentFailure)
        assertEquals(2, getTransport.requests)
        assertNull(getCycle(600_000L))
        assertEquals(2, getTransport.requests)

        val putTransport = object : SyncHttpTransport {
            var requests = 0
            override suspend fun get(url: String, headers: Map<String, String>) = error("unexpected GET")
            override suspend fun put(
                url: String,
                json: Map<String, String>,
                headers: Map<String, String>,
            ): SyncHttpResponse {
                requests++
                val code = if (url.endsWith(SyncCategory.BOOKMARKS.key)) 401 else 503
                return SyncHttpResponse(code, "")
            }
        }
        val putGate = SyncAutomaticRetryGate()
        val observation = SyncManifestObservation(SyncManifest(), supportsConditionalWrites = false)
        val categoryData = categories.associateWith { "{}" to "synthetic-hash" }
        suspend fun putCycle(now: Long, origin: SyncCycleOrigin = SyncCycleOrigin.AUTOMATIC) =
            putGate.run(origin, { now }) {
                val pushed = SyncNetwork.pushCategories(
                    categoryData, credentials, observation, putTransport,
                ) { credentials }
                SyncCycleResult(
                    retryableFailure = pushed.retryableFailures.isNotEmpty(),
                    permanentFailure = pushed.permanentFailures.isNotEmpty(),
                )
            }

        val mixedPut = putCycle(0L)!!
        assertTrue(mixedPut.retryableFailure && mixedPut.permanentFailure)
        assertEquals(2, putTransport.requests)
        assertFalse(putGate.shouldScheduleAutomatic(hasPendingWork = true))
        assertNull(putCycle(600_000L))
        assertEquals(2, putTransport.requests)
        assertTrue(putCycle(600_000L, SyncCycleOrigin.MANUAL)!!.permanentFailure)
        assertEquals(4, putTransport.requests)
        assertNull(putCycle(1_200_000L))
        assertEquals(4, putTransport.requests)
    }

    @Test
    fun `lifecycle checks coalesce per account while pending pushes and failures follow retry policy`() = runBlocking {
        val accountA = snapshot(backup = true, restore = true)
        val accountB = accountSnapshot("other-server", "other-token")
        val lifecycleGate = SyncLifecycleCheckGate()
        val retryGate = SyncAutomaticRetryGate()
        val transport = CountingManifestTransport()

        suspend fun cycle(
            account: SyncCredentialsSnapshot,
            nowMs: Long,
            origin: SyncCycleOrigin = SyncCycleOrigin.LIFECYCLE,
            hasPendingPush: Boolean = false,
        ): SyncCycleResult? = retryGate.run(origin, { nowMs }) {
            if (origin == SyncCycleOrigin.LIFECYCLE &&
                !lifecycleGate.shouldRun(account, nowMs, hasPendingPush)
            ) {
                SyncCycleResult(skippedByLifecycleGate = true)
            } else {
                val result = when (val response = SyncNetwork.fetchManifest(account, transport) { account }) {
                    is SyncCallResult.Success -> SyncCycleResult()
                    is SyncCallResult.Failure -> SyncCycleResult(
                        retryableFailure = response.retryable,
                        permanentFailure = !response.retryable,
                    )
                    SyncCallResult.Aborted -> SyncCycleResult(aborted = true)
                }
                if (origin != SyncCycleOrigin.MANUAL && !result.aborted &&
                    !result.retryableFailure && !result.permanentFailure
                ) lifecycleGate.markCompleted(account, nowMs)
                result
            }
        }

        assertNotNull(cycle(accountA, 0L))
        assertTrue(cycle(accountA, 1L)!!.skippedByLifecycleGate)
        assertNotNull(cycle(accountB, 2L))
        assertTrue(cycle(accountA, 3L)!!.skippedByLifecycleGate)
        assertEquals(2, transport.requests)
        assertNotNull(cycle(accountA, 4L, SyncCycleOrigin.AUTOMATIC))
        assertTrue(cycle(accountA, 5L)!!.skippedByLifecycleGate)
        assertNotNull(cycle(accountA, 6L, hasPendingPush = true))
        assertNotNull(cycle(accountA, 7L, SyncCycleOrigin.MANUAL))
        assertEquals(5, transport.requests)

        transport.status = 503
        assertTrue(cycle(accountA, 30_006L)!!.retryableFailure)
        assertNull(cycle(accountA, 30_007L))
        assertEquals(6, transport.requests)
        transport.status = 200
        assertNotNull(cycle(accountA, 60_006L))
        assertTrue(cycle(accountA, 60_007L)!!.skippedByLifecycleGate)
        assertEquals(7, transport.requests)
    }

    @Test
    fun `stopped sync is eligible only when a dirty category allows backup`() {
        val credentials = credentials(backup = true, restore = true).apply {
            backupBookmarks = false
            backupSearchHistory = true
        }.immutableSnapshot()!!
        val dirty = SyncDirtyTracker()

        dirty.mark(SyncCategory.BOOKMARKS)
        assertFalse(dirty.hasEligibleBackupWork(credentials))
        dirty.mark(SyncCategory.SEARCH_HISTORY)
        assertTrue(dirty.hasEligibleBackupWork(credentials))
    }

    @Test
    fun `preference edits and deletions during a request are remerged or deferred`() = runBlocking {
        val credentials = snapshot(backup = true, restore = false)
        val key = "search_history/existing"
        val addedLocally = "search_history/local-add"
        val addedCloud = "search_history/cloud-add"
        val requestSnapshot = SyncSnapshotPolicy.capture(backup(mapOf(key to "before-request")))
        val cloud = backup(mapOf(key to "before-request", addedCloud to "remote"))

        suspend fun mergeAfterRequest(latest: BackupFile): BackupFile = coroutineScope {
            var currentLocal = requestSnapshot.backup
            val requestStarted = CompletableDeferred<Unit>()
            val resumeRequest = CompletableDeferred<Unit>()
            val request = async {
                assertNotNull(executeIfCredentialsCurrent(credentials, { credentials }) {
                    requestStarted.complete(Unit)
                    resumeRequest.await()
                })
                val latestSnapshot = SyncSnapshotPolicy.capture { currentLocal }.getOrThrow()
                SyncBackup.mergeBackupFiles(
                    SyncCategory.SEARCH_HISTORY, latestSnapshot.backup, cloud,
                    baseline(requestSnapshot.backup), SyncBackup.computeHash(cloud.toJsonSorted()),
                )
            }
            requestStarted.await()
            currentLocal = latest
            resumeRequest.complete(Unit)
            request.await()
        }

        val editedLocal = backup(mapOf(key to "user-edit", addedLocally to "local"))
        val remerged = mergeAfterRequest(editedLocal)
        assertEquals("user-edit", remerged.datastore.string?.get(key))
        assertEquals(setOf(key, addedLocally, addedCloud), SyncBackup.getBackupFileKeys(remerged))
        assertFalse(
            SyncRestorePolicy.unchangedSinceSnapshot(
                key, mapOf(key to "user-edit"), mapOf(key to "before-request"),
            ),
        )

        val deletionMerge = mergeAfterRequest(SyncBackup.emptyBackupFile())
        assertFalse(key in SyncBackup.getBackupFileKeys(deletionMerge))
        assertFalse(
            SyncRestorePolicy.unchangedSinceSnapshot(
                key, emptyMap<String, Any>(), mapOf(key to "before-request"),
            ),
        )

        val ownWrite = SyncRestoreWriteTracker()
        ownWrite.record(settings = false, key = key, value = "cloud")
        assertTrue(ownWrite.consume(settings = false, key = key, currentValue = "cloud"))
        ownWrite.record(settings = false, key = key, value = "cloud")
        assertFalse(ownWrite.consume(settings = false, key = key, currentValue = "user-after-restore"))
        val dirty = SyncDirtyTracker()
        dirty.mark(SyncCategory.SEARCH_HISTORY)
        assertEquals(setOf(SyncCategory.SEARCH_HISTORY), dirty.snapshot())
    }

    @Test
    fun `cancellation followed by an edit is not hidden by restore suppression`() = runBlocking {
        val key = "search_history/after-cancel"
        val writes = SyncRestoreWriteTracker()
        val dirty = SyncDirtyTracker()
        writes.record(settings = false, key = key, value = "restored-value")
        val restore = launch { awaitCancellation() }
        restore.cancelAndJoin()

        if (!writes.consume(settings = false, key = key, currentValue = "user-value")) {
            dirty.mark(SyncCategory.SEARCH_HISTORY)
        }
        assertEquals(setOf(SyncCategory.SEARCH_HISTORY), dirty.snapshot())
    }

    @Test
    fun `worker gate reschedules work requested at the exit boundary`() {
        val gate = SyncWorkerGate()
        assertTrue(gate.request())
        // The worker already decided to exit; a mark still sees it active.
        assertFalse(gate.request())
        assertTrue(gate.complete(hasPendingWork = true))
        assertFalse(gate.complete(hasPendingWork = false))
        assertTrue(gate.request())
    }

    @Test
    fun `restore transaction reads fresh preferences and applies only untouched keys in one main turn`() = runBlocking {
        val editedKey = "search_history/intervening-edit"
        val deletedKey = "search_history/intervening-delete"
        val restoredKey = "search_history/restore"
        val expected = dataBackup(mapOf(
            editedKey to "snapshot-value",
            deletedKey to "snapshot-value",
            restoredKey to "before-value",
        ))
        val cloud = dataBackup(mapOf(editedKey to "cloud-value", restoredKey to "after-value"))
        val dispatcher = QueuedRestoreDispatcher()
        val preferences = FakeRestorePreferences(
            expected.datastore.string!!.toMutableMap(),
            mutableMapOf(),
            dispatcher::isRunning,
        )

        val restore = async(start = CoroutineStart.UNDISPATCHED) {
            SyncBackup.restoreCategory(
                category = SyncCategory.SEARCH_HISTORY,
                backupFile = cloud,
                expectedLocal = expected,
                credentials = snapshot(backup = true, restore = true),
                knownKeys = setOf(editedKey, deletedKey, restoredKey),
                dispatcher = dispatcher,
                preferences = preferences,
                isAllowed = { true },
            )
        }
        assertEquals(1, dispatcher.pendingCount)

        // These UI writes happen after restore is queued but before its Main turn reads prefs.
        preferences.data[editedKey] = "user-edited"
        preferences.data.remove(deletedKey)
        dispatcher.runAll()

        val outcome = restore.await()!!
        assertEquals(setOf(editedKey, deletedKey), outcome.skippedKeys)
        assertFalse(outcome.canAcknowledgeMergedBaseline)
        assertEquals("user-edited", preferences.data[editedKey])
        assertFalse(deletedKey in preferences.data)
        assertEquals("after-value", preferences.data[restoredKey])
        assertEquals(1, preferences.applyCalls)
        assertEquals(1, dispatcher.turns)
        assertTrue(preferences.allCallsOnDispatcher && preferences.applyCallsOnDispatcher)
        assertEquals(listOf("read:data", "read:settings", "apply:data"), preferences.operations)
    }

    @Test
    fun `restore cancellation while queued does not read or write preferences`() = runBlocking {
        val key = "search_history/pending"
        val local = dataBackup(mapOf(key to "old"))
        val dispatcher = QueuedRestoreDispatcher()
        val preferences = FakeRestorePreferences(
            mutableMapOf(key to "old"), mutableMapOf(), dispatcher::isRunning,
        )
        val restore = launch(start = CoroutineStart.UNDISPATCHED) {
            SyncBackup.restoreCategory(
                SyncCategory.SEARCH_HISTORY, dataBackup(mapOf(key to "cloud")), local,
                snapshot(backup = true, restore = true), setOf(key), dispatcher, preferences,
                isAllowed = { true },
            )
        }

        restore.cancel()
        withTimeout(1_000L) {
            dispatcher.runAll()
            restore.join()
        }

        assertEquals(0, preferences.allCalls)
        assertEquals(0, preferences.applyCalls)
        assertEquals("old", preferences.data[key])
    }

    @Test
    fun `restore account or permission change before apply aborts local writes`() = runBlocking {
        val key = "search_history/protected"
        val local = dataBackup(mapOf(key to "old"))
        for (changedState in listOf("account", "permission")) {
            var accountMatches = true
            var restorePermission = true
            val dispatcher = QueuedRestoreDispatcher()
            val preferences = FakeRestorePreferences(
                mutableMapOf(key to "old"), mutableMapOf(), dispatcher::isRunning,
            )
            preferences.onRead = {
                if (changedState == "account") accountMatches = false
                else restorePermission = false
            }
            val restore = async(start = CoroutineStart.UNDISPATCHED) {
                SyncBackup.restoreCategory(
                    SyncCategory.SEARCH_HISTORY, dataBackup(mapOf(key to "cloud")), local,
                    snapshot(backup = true, restore = true), setOf(key), dispatcher, preferences,
                    isAllowed = { accountMatches && restorePermission },
                )
            }

            dispatcher.runAll()

            assertNull(restore.await(), "$changedState change should abort")
            assertEquals(0, preferences.applyCalls)
            assertEquals("old", preferences.data[key])
        }
    }

    @Test
    fun `locally constructed null typed maps are not valid cloud deletion payloads`() {
        val key = "search_history/previously-synced"
        val localVars = BackupVars(
            bool = emptyMap(), int = emptyMap(), string = mapOf(key to "synthetic-value"),
            float = emptyMap(), long = emptyMap(), stringSet = emptyMap(),
        )
        val cloudVars = BackupVars(
            bool = emptyMap(), int = emptyMap(), string = null,
            float = emptyMap(), long = emptyMap(), stringSet = emptyMap(),
        )
        val invalidNetworkCloud = BackupFile(cloudVars, SyncBackup.emptyBackupFile().settings)
        val raw = invalidNetworkCloud.toJsonSorted()
        assertTrue(SyncBackup.parseBackupFile(raw).isFailure)
        assertTrue(SyncCloudIntegrity.parse(raw, SyncBackup.computeHash(raw), "").isFailure)
        assertEquals(setOf(key), SyncBackup.getBackupFileKeys(BackupFile(localVars, SyncBackup.emptyBackupFile().settings)))
    }

    private fun credentials(backup: Boolean, restore: Boolean) = SyncCreds(
        serverUrl = "synthetic",
        token = "synthetic-token",
        backupDevice = backup,
        restoreDevice = restore,
    )

    private fun snapshot(backup: Boolean, restore: Boolean): SyncCredentialsSnapshot =
        credentials(backup, restore).immutableSnapshot()!!

    private fun accountSnapshot(server: String, token: String): SyncCredentialsSnapshot =
        credentials(backup = true, restore = true).apply {
            serverUrl = server
            this.token = token
        }.immutableSnapshot()!!

    private fun baseline(backup: BackupFile): SyncCategoryBaseline =
        SyncBaselinePolicy.acknowledged(100L, SyncBackup.computeHash(backup.toJsonSorted()), backup)

    private fun typedBackup(datastore: Map<String, Any>, settings: Map<String, Any>): BackupFile =
        BackupFile(typedVars(datastore), typedVars(settings))

    private fun backupForPreferences(
        category: SyncCategory,
        preferences: FakeRestorePreferences,
    ): BackupFile {
        fun section(values: Map<String, Any>): BackupVars = typedVars(
            values.filterKeys { SyncBackup.classifyKey(it) == category },
        )
        return BackupFile(section(preferences.data), section(preferences.settings))
    }

    private fun typedVars(values: Map<String, Any>): BackupVars = BackupVars(
        bool = values.filterValues { it is Boolean }.mapValues { it.value as Boolean },
        int = values.filterValues { it is Int }.mapValues { it.value as Int },
        string = values.filterValues { it is String }.mapValues { it.value as String },
        float = values.filterValues { it is Float }.mapValues { it.value as Float },
        long = values.filterValues { it is Long }.mapValues { it.value as Long },
        stringSet = values.filterValues { value ->
            value is Set<*> && value.all { it is String }
        }.mapValues { it.value as Set<String> },
    )

    private fun backup(strings: Map<String, String>): BackupFile {
        val vars = BackupVars(
            bool = emptyMap(),
            int = emptyMap(),
            string = strings,
            float = emptyMap(),
            long = emptyMap(),
            stringSet = emptyMap(),
        )
        return BackupFile(vars, vars)
    }

    private fun dataBackup(strings: Map<String, String>): BackupFile = BackupFile(
        datastore = backupVars(strings),
        settings = SyncBackup.emptyBackupFile().settings,
    )

    private fun backupVars(strings: Map<String, String>) = BackupVars(
        bool = emptyMap(), int = emptyMap(), string = strings, float = emptyMap(),
        long = emptyMap(), stringSet = emptyMap(),
    )

    private class QueuedRestoreDispatcher : CoroutineDispatcher() {
        private val queue = mutableListOf<Runnable>()
        var turns = 0
            private set
        val pendingCount: Int get() = queue.size
        var isRunning = false
            private set

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }

        fun runAll() {
            while (queue.isNotEmpty()) {
                val task = queue.removeAt(0)
                turns++
                isRunning = true
                try {
                    task.run()
                } finally {
                    isRunning = false
                }
            }
        }
    }

    private class FakeRestorePreferences(
        val data: MutableMap<String, Any>,
        val settings: MutableMap<String, Any>,
        private val onDispatcher: () -> Boolean,
    ) : SyncRestorePreferences {
        var allCalls = 0
        var applyCalls = 0
        var allCallsOnDispatcher = true
        var applyCallsOnDispatcher = true
        var onRead: () -> Unit = {}
        val operations = mutableListOf<String>()

        override fun all(settings: Boolean): Map<String, *> {
            allCalls++
            allCallsOnDispatcher = allCallsOnDispatcher && onDispatcher()
            operations.add("read:${if (settings) "settings" else "data"}")
            onRead()
            return (if (settings) this.settings else data).toMap()
        }

        override fun apply(settings: Boolean, writes: List<SyncRestoreWrite>) {
            applyCalls++
            applyCallsOnDispatcher = applyCallsOnDispatcher && onDispatcher()
            operations.add("apply:${if (settings) "settings" else "data"}")
            val target = if (settings) this.settings else data
            for (write in writes) {
                if (write.value == null) target.remove(write.key)
                else target[write.key] = write.value
            }
        }
    }

    private data class FakeCycleOutcome(
        val baseline: SyncCategoryBaseline,
        val plan: SyncCategoryPlan,
        val pushResult: SyncPushResult?,
        val skippedKeys: Set<String>,
    )

    private suspend fun runFakeCategoryCycle(
        credentials: SyncCredentialsSnapshot,
        preferences: FakeRestorePreferences,
        previous: SyncCategoryBaseline,
        transport: FakeCycleTransport,
        beforeRestoreApply: () -> Unit = {},
    ): FakeCycleOutcome {
        val category = transport.category
        val previousBaseline = SyncBaselinePolicy.withoutPluginOwnedKeys(previous)
        val observation = (SyncNetwork.fetchManifest(credentials, transport) { credentials }
            as SyncCallResult.Success).value
        val meta = observation.manifest.getMeta(category)!!
        val localBefore = backupForPreferences(category, preferences)
        val localJson = localBefore.toJsonSorted()
        val localHash = SyncBackup.computeHash(localJson)
        val canSkipFetch = SyncCategoryPlanner.canSkipCategoryFetch(
            meta.hash, previousBaseline.hash, localHash, hasDirtyChanges = false,
        )
        val (cloud, cloudHash) = if (canSkipFetch) {
            localBefore to meta.hash
        } else {
            val payload = (SyncNetwork.fetchCategory(category, credentials, transport) { credentials }
                as SyncCallResult.Success).value
            val parsed = SyncCloudIntegrity.parse(payload.data, payload.hash, meta.hash).getOrThrow()
            SyncBackup.withoutPluginOwnedKeys(parsed) to SyncBackup.computeHash(payload.data)
        }
        val merged = SyncBackup.mergeBackupFiles(category, localBefore, cloud, previousBaseline, cloudHash)
        val mergedJson = if (merged == localBefore) localJson else merged.toJsonSorted()
        val mergedHash = SyncBackup.computeHash(mergedJson)
        val plan = SyncCategoryPlanner.plan(
            credentials, category, localHash, mergedHash, cloudHash, true,
            SyncBackup.getBackupFileKeys(merged), previousBaseline.knownKeys, localHash != previousBaseline.hash,
        )

        val skippedKeys = mutableSetOf<String>()
        if (plan.restore) {
            val dispatcher = QueuedRestoreDispatcher()
            val outcome = coroutineScope {
                val restore = async(start = CoroutineStart.UNDISPATCHED) {
                    SyncBackup.restoreCategory(
                        category, merged, localBefore, credentials, previousBaseline.knownKeys,
                        dispatcher, preferences, isAllowed = { true },
                    )
                }
                beforeRestoreApply()
                dispatcher.runAll()
                restore.await()
            }
            skippedKeys.addAll(assertNotNull(outcome).skippedKeys)
        }

        val localAfter = backupForPreferences(category, preferences)
        var nextBaseline = SyncBaselinePolicy.acknowledgedCommon(
            previousBaseline, meta.ts.toLong(), cloudHash, localAfter, cloud, excludedKeys = skippedKeys,
        )
        var pushResult: SyncPushResult? = null
        if (plan.push) {
            val data = mapOf(category to (mergedJson to mergedHash))
            pushResult = SyncNetwork.pushCategories(data, credentials, observation, transport) { credentials }
            val serverTs = pushResult.successful[category]
            if (serverTs != null) {
                nextBaseline = SyncBaselinePolicy.acknowledgedCommon(
                    previousBaseline, serverTs, mergedHash, localAfter, merged, excludedKeys = skippedKeys,
                )
            }
        }
        return FakeCycleOutcome(nextBaseline, plan, pushResult, skippedKeys)
    }

    private class FakeCycleTransport(
        val category: SyncCategory,
        initial: BackupFile,
    ) : SyncHttpTransport {
        var currentRaw: String = initial.toJsonSorted()
            private set
        var putStatus: Int = 200
        var manifestRequests = 0
            private set
        var categoryRequests = 0
            private set
        var putRequests = 0
            private set
        var lastPutHeaders: Map<String, String> = emptyMap()
            private set
        private var timestamp = 100L

        fun replaceCloud(backup: BackupFile) {
            currentRaw = backup.toJsonSorted()
            timestamp++
        }

        override suspend fun get(url: String, headers: Map<String, String>): SyncHttpResponse {
            if (url.endsWith("/v1/sync/manifest")) {
                manifestRequests++
                val hash = SyncBackup.computeHash(currentRaw)
                val meta = SyncCategoryMeta(timestamp.toDouble(), hash, "fake")
                val manifest = when (category) {
                    SyncCategory.EXTENSIONS -> SyncManifest(extensions = meta)
                    SyncCategory.SETTINGS -> SyncManifest(settings = meta)
                    SyncCategory.BOOKMARKS -> SyncManifest(bookmarks = meta)
                    SyncCategory.RESUME_WATCHING -> SyncManifest(resumeWatching = meta)
                    SyncCategory.SEARCH_HISTORY -> SyncManifest(searchHistory = meta)
                }
                return SyncHttpResponse(
                    200,
                    Gson().toJson(manifest),
                    mapOf(SyncConditionalWritePolicy.CAPABILITY_HEADER to
                        SyncConditionalWritePolicy.CAPABILITY_HASH_V1),
                )
            }
            if (!url.endsWith("/v1/sync/categories/${category.key}")) return SyncHttpResponse(404, "")
            categoryRequests++
            val hash = SyncBackup.computeHash(currentRaw)
            return SyncHttpResponse(
                200,
                Gson().toJson(
                    SyncCategoryPayload(
                        SyncNetwork.compressData(currentRaw), timestamp.toDouble(), "fake", hash,
                    ),
                ),
            )
        }

        override suspend fun put(
            url: String,
            json: Map<String, String>,
            headers: Map<String, String>,
        ): SyncHttpResponse {
            putRequests++
            lastPutHeaders = headers
            if (putStatus !in 200..299) return SyncHttpResponse(putStatus, "")
            if (!url.endsWith("/v1/sync/categories/${category.key}")) return SyncHttpResponse(404, "")
            val raw = json["data"]?.let(SyncNetwork::decompressData) ?: return SyncHttpResponse(400, "")
            if (json["hash"] != SyncBackup.computeHash(raw)) return SyncHttpResponse(400, "")
            currentRaw = raw
            timestamp++
            return SyncHttpResponse(200, """{"ts":$timestamp}""")
        }
    }

    private class CountingManifestTransport : SyncHttpTransport {
        var requests = 0
            private set
        var status: Int = 200

        override suspend fun get(url: String, headers: Map<String, String>): SyncHttpResponse {
            requests++
            return SyncHttpResponse(status, if (status == 200) "{}" else "")
        }

        override suspend fun put(
            url: String,
            json: Map<String, String>,
            headers: Map<String, String>,
        ) = error("unexpected PUT")
    }

    private inner class FakeCasServer(
        private val category: SyncCategory,
        initial: BackupFile?,
    ) : SyncHttpTransport {
        private val lock = Any()
        var currentRaw: String? = initial?.toJsonSorted()
            private set
        private var timestamp = 100L
        private var manifest = manifestWithMeta(
            SyncManifest(),
            currentRaw?.let { SyncCategoryMeta(timestamp.toDouble(), SyncBackup.computeHash(it), "server") },
        )
        var putCount = 0
            private set
        var lastPutHeaders: Map<String, String> = emptyMap()
            private set

        override suspend fun get(url: String, headers: Map<String, String>): SyncHttpResponse {
            if (url.endsWith("/v1/sync/manifest")) {
                val responseHeaders = mapOf(
                    SyncConditionalWritePolicy.CAPABILITY_HEADER to SyncConditionalWritePolicy.CAPABILITY_HASH_V1,
                )
                return SyncHttpResponse(200, Gson().toJson(manifest), responseHeaders)
            }
            if (!url.endsWith("/v1/sync/categories/${category.key}")) return SyncHttpResponse(404, "")
            val raw = currentRaw ?: return SyncHttpResponse(404, "")
            val meta = manifest.getMeta(category) ?: return SyncHttpResponse(404, "")
            return SyncHttpResponse(
                200,
                Gson().toJson(
                    SyncCategoryPayload(
                        data = SyncNetwork.compressData(raw),
                        ts = timestamp.toDouble(),
                        device = "server",
                        hash = meta.hash,
                    ),
                ),
            )
        }

        override suspend fun put(
            url: String,
            json: Map<String, String>,
            headers: Map<String, String>,
        ): SyncHttpResponse = synchronized(lock) {
            if (!url.endsWith("/v1/sync/categories/${category.key}")) {
                return@synchronized SyncHttpResponse(404, "")
            }
            lastPutHeaders = headers
            putCount++
            val baseHash = headers.entries.firstOrNull {
                it.key.equals(SyncConditionalWritePolicy.BASE_HASH_HEADER, ignoreCase = true)
            }?.value
            val ifAbsent = headers.entries.firstOrNull {
                it.key.equals(SyncConditionalWritePolicy.IF_ABSENT_HEADER, ignoreCase = true)
            }?.value
            if (baseHash != null && ifAbsent != null) return@synchronized SyncHttpResponse(400, "")

            val observed = manifest.getMeta(category)
            val conditionMatches = when {
                observed != null -> baseHash == observed.hash && ifAbsent == null
                else -> baseHash == null && ifAbsent == "true"
            }
            if (!conditionMatches) return@synchronized SyncHttpResponse(412, "")

            val raw = json["data"]?.let(SyncNetwork::decompressData)
                ?: return@synchronized SyncHttpResponse(400, "")
            val hash = json["hash"] ?: return@synchronized SyncHttpResponse(400, "")
            if (hash != SyncBackup.computeHash(raw)) return@synchronized SyncHttpResponse(400, "")

            currentRaw = raw
            timestamp++
            manifest = manifestWithMeta(
                manifest,
                SyncCategoryMeta(timestamp.toDouble(), hash, json["device"].orEmpty()),
            )
            SyncHttpResponse(200, """{"ts":$timestamp}""")
        }

        private fun manifestWithMeta(manifest: SyncManifest, meta: SyncCategoryMeta?): SyncManifest =
            when (category) {
                SyncCategory.EXTENSIONS -> manifest.copy(extensions = meta)
                SyncCategory.SETTINGS -> manifest.copy(settings = meta)
                SyncCategory.BOOKMARKS -> manifest.copy(bookmarks = meta)
                SyncCategory.RESUME_WATCHING -> manifest.copy(resumeWatching = meta)
                SyncCategory.SEARCH_HISTORY -> manifest.copy(searchHistory = meta)
            }
    }
}
