package com.lagradost.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SyncDevicesTest {
    @Test
    fun `existing id and legacy android id remain stable`() {
        val existing = SyncDeviceIdentityResolver.resolve(
            existingDeviceId = "legacy-saved-id",
            packageName = "org.example.sync",
            androidId = "synthetic-android-id",
            persistedInstallFallback = null,
            newInstallFallback = { error("Existing ID must be preserved") },
        )
        assertEquals("legacy-saved-id", existing.deviceId)
        assertNull(existing.installFallbackToPersist)

        val legacy = SyncDeviceIdentityResolver.resolve(
            existingDeviceId = null,
            packageName = "org.example.sync",
            androidId = "synthetic-android-id",
            persistedInstallFallback = null,
            newInstallFallback = { error("Android ID uses the legacy hash") },
        )
        assertEquals("d73ef90306ef01a56e19eede5e1871fa", legacy.deviceId)
    }

    @Test
    fun `install fallback is persisted and reused after credentials are cleared`() {
        var storedFallback: String? = null
        var generated = 0

        val initial = resolveDeviceIdentityWithStore(
            existingDeviceId = null,
            packageName = "org.example.sync",
            androidId = null,
            readPersistedFallback = { storedFallback },
            persistInstallFallback = { storedFallback = it },
            newInstallFallback = { generated++; "synthetic-install-uuid" },
        )
        val afterLogout = resolveDeviceIdentityWithStore(
            existingDeviceId = null,
            packageName = "org.example.sync",
            androidId = null,
            readPersistedFallback = { storedFallback },
            persistInstallFallback = { storedFallback = it },
            newInstallFallback = { generated++; "unexpected-new-install-id" },
        )

        assertEquals("synthetic-install-uuid", initial)
        assertEquals(initial, storedFallback)
        assertEquals(initial, afterLogout)
        assertEquals(1, generated)
    }

    @Test
    fun `three same model installs get distinct stable fallback ids`() {
        // The identical app/model inputs are intentionally irrelevant without Android ID.
        val firstInstall = SyncDeviceIdentityResolver.resolve(
            existingDeviceId = null,
            packageName = "org.example.sync",
            androidId = null,
            persistedInstallFallback = null,
            newInstallFallback = { "synthetic-install-uuid-a" },
        )
        val secondInstall = SyncDeviceIdentityResolver.resolve(
            existingDeviceId = null,
            packageName = "org.example.sync",
            androidId = "   ",
            persistedInstallFallback = null,
            newInstallFallback = { "synthetic-install-uuid-b" },
        )
        val thirdInstall = SyncDeviceIdentityResolver.resolve(
            existingDeviceId = null,
            packageName = "org.example.sync",
            androidId = null,
            persistedInstallFallback = null,
            newInstallFallback = { "synthetic-install-uuid-c" },
        )

        assertEquals(
            3,
            setOf(firstInstall.deviceId, secondInstall.deviceId, thirdInstall.deviceId).size,
        )
        assertEquals(firstInstall.deviceId, firstInstall.installFallbackToPersist)
        assertEquals(secondInstall.deviceId, secondInstall.installFallbackToPersist)
        assertEquals(thirdInstall.deviceId, thirdInstall.installFallbackToPersist)

        val reloaded = SyncDeviceIdentityResolver.resolve(
            existingDeviceId = null,
            packageName = "org.example.sync",
            androidId = null,
            persistedInstallFallback = firstInstall.installFallbackToPersist,
            newInstallFallback = { error("Persisted fallback must be reused") },
        )
        assertEquals(firstInstall.deviceId, reloaded.deviceId)
        assertNull(reloaded.installFallbackToPersist)
    }

    @Test
    fun `device request URL and headers use one captured credential snapshot`() {
        val captured = SyncCreds(
            serverUrl = "https://sync.example.test",
            token = "synthetic-token-old",
            deviceId = "synthetic-device-old",
        )
        val currentStorageValue = SyncCreds(
            serverUrl = "https://other.example.test",
            token = "synthetic-token-new",
            deviceId = "synthetic-device-new",
        )

        val request = buildSyncDeviceHttpRequest(captured, captured.deviceId.orEmpty())

        assertNotNull(request)
        assertEquals(
            "https://sync.example.test/v1/sync/devices/synthetic-device-old",
            request.url,
        )
        assertEquals("Bearer synthetic-token-old", request.headers["Authorization"])
        assertEquals("synthetic-device-old", request.headers["X-Device-Id"])
        assertNull(buildSyncDeviceHttpRequest(captured.copy(deviceId = " "), ""))
        assertFalse(isSameSyncDeviceAccount(currentStorageValue, captured))
    }

    @Test
    fun `device list parser retains every record and uses map keys as identity`() {
        val devices = parseSyncDeviceList(
            """{"first":{"name":"Shared TV","lastActive":1700000000.0},"second":{"name":"Shared TV","deviceId":"wrong-body-id","lastActive":1700000001.0},"third":{"name":"Shared TV","lastActive":1700000002.0}}""",
        )

        assertNotNull(devices)
        assertEquals(3, devices.size)
        assertEquals(listOf("first", "second", "third"), devices.map { it.deviceId })
        assertTrue(devices.all { it.name == "Shared TV" })
        assertNull(parseSyncDeviceList("not-json"))
    }

    @Test
    fun `device list status distinguishes fetch and registration failures`() {
        assertEquals(
            "Не вдалося завантажити список пристроїв",
            deviceListStatusMessage(DeviceListRepairFailure.FETCH),
        )
        assertEquals(
            "Не вдалося зареєструвати цей пристрій",
            deviceListStatusMessage(null, explicitRegistrationFailed = true),
        )
        assertEquals(
            "Не вдалося зареєструвати цей пристрій. Не вдалося завантажити список пристроїв",
            deviceListStatusMessage(DeviceListRepairFailure.REFRESH, explicitRegistrationFailed = true),
        )
    }

    @Test
    fun `activity formatting normalizes seconds and legacy milliseconds`() {
        val nowMillis = 1_700_000_000_000L
        val activitySeconds = (nowMillis - 2 * 60 * 60 * 1_000L) / 1_000.0
        val activityMillis = activitySeconds * 1_000.0

        val secondsText = formatDeviceActivity(activitySeconds, nowMillis)
        assertEquals("Був у мережі: 2 год тому", secondsText)
        assertEquals(secondsText, formatDeviceActivity(activityMillis, nowMillis))
    }

    @Test
    fun `activity formatting preserves fractional elapsed and future boundaries`() {
        val nowMillis = 1_700_000_000_000L
        val fractionalSeconds = 1_699_999_940.5

        assertEquals("Був у мережі: щойно", formatDeviceActivity(fractionalSeconds, nowMillis))
        assertEquals(
            formatDeviceActivity(fractionalSeconds, nowMillis),
            formatDeviceActivity(fractionalSeconds * 1_000.0, nowMillis),
        )
        assertEquals(
            "Був у мережі: 59 хв тому",
            formatDeviceActivity(1_699_996_400.5, nowMillis),
        )
        assertEquals(
            "Був у мережі: час пристрою не збігається",
            formatDeviceActivity(nowMillis / 1_000.0 + 60.5, nowMillis),
        )
        assertEquals(
            "Був у мережі: щойно",
            formatDeviceActivity(nowMillis / 1_000.0 + 59.5, nowMillis),
        )
    }

    @Test
    fun `activity formatting handles unknown future and out of range timestamps`() {
        val nowMillis = 1_700_000_000_000L
        val unknown = "Був у мережі: Невідомо"
        assertEquals(unknown, formatDeviceActivity(0.0, nowMillis))
        assertEquals(unknown, formatDeviceActivity(-1.0, nowMillis))
        assertEquals(unknown, formatDeviceActivity(Double.NaN, nowMillis))
        assertEquals(unknown, formatDeviceActivity(Double.POSITIVE_INFINITY, nowMillis))
        assertEquals(unknown, formatDeviceActivity(Double.MAX_VALUE, nowMillis))

        assertEquals(
            "Був у мережі: щойно",
            formatDeviceActivity(nowMillis / 1_000.0 + 30.0, nowMillis),
        )
        assertEquals(
            "Був у мережі: час пристрою не збігається",
            formatDeviceActivity(nowMillis / 1_000.0 + 120.0, nowMillis),
        )
    }

    @Test
    fun `device list already containing this device only fetches once`() = runBlocking {
        val existing = listOf(device("current"), device("other-a"), device("other-b"))
        var fetches = 0
        var registrations = 0

        val result = loadSyncDevicesWithRepair(
            currentDeviceId = "current",
            repairAllowed = true,
            fetchDevices = { fetches++; existing },
            registerCurrent = { registrations++; true },
        )

        assertTrue(result.isSuccess)
        assertEquals(existing, result.devices)
        assertEquals(1, fetches)
        assertEquals(0, registrations)
    }

    @Test
    fun `missing current is registered with any number of valid other devices`() = runBlocking {
        for (otherCount in listOf(0, 1, 2, 4)) {
            val initial = List(otherCount) { index -> device("other-$index", "Shared TV") }
            val repaired = initial + device("current", "Shared TV")
            var fetches = 0
            var registrations = 0

            val result = loadSyncDevicesWithRepair(
                currentDeviceId = "current",
                repairAllowed = true,
                fetchDevices = {
                    fetches++
                    if (fetches == 1) initial else repaired
                },
                registerCurrent = { registrations++; true },
            )

            assertTrue(result.isSuccess)
            assertEquals(repaired, result.devices)
            assertEquals(initial, result.devices.take(initial.size))
            assertEquals(otherCount + 1, result.devices.size)
            assertEquals(2, fetches)
            assertEquals(1, registrations)
            assertTrue(result.repairAttempted)
        }
    }

    @Test
    fun `disabled repair and failed registration do not hide the initial list`() = runBlocking {
        val initial = List(4) { index -> device("other-$index") }
        var registrations = 0
        var disabledFetches = 0

        val disabled = loadSyncDevicesWithRepair(
            currentDeviceId = "current",
            repairAllowed = false,
            fetchDevices = { disabledFetches++; initial },
            registerCurrent = { registrations++; true },
        )
        assertEquals(DeviceListRepairFailure.CURRENT_DEVICE_MISSING, disabled.failure)
        assertEquals(initial, disabled.devices)
        assertEquals(1, disabledFetches)
        assertEquals(0, registrations)

        val rejected = loadSyncDevicesWithRepair(
            currentDeviceId = "current",
            repairAllowed = true,
            fetchDevices = { initial },
            registerCurrent = { registrations++; false },
        )
        assertEquals(DeviceListRepairFailure.REGISTRATION, rejected.failure)
        assertEquals(initial, rejected.devices)
        assertEquals(1, registrations)
        assertTrue(rejected.repairAttempted)
    }

    @Test
    fun `invalid initial device ids are not repaired`() = runBlocking {
        val invalidLists = listOf(
            listOf(device("")),
            listOf(device("duplicate"), device("duplicate")),
        )

        for (initial in invalidLists) {
            var fetches = 0
            var registrations = 0
            val result = loadSyncDevicesWithRepair(
                currentDeviceId = "current",
                repairAllowed = true,
                fetchDevices = { fetches++; initial },
                registerCurrent = { registrations++; true },
            )

            assertEquals(DeviceListRepairFailure.CURRENT_DEVICE_MISSING, result.failure)
            assertEquals(initial, result.devices)
            assertEquals(1, fetches)
            assertEquals(0, registrations)
            assertFalse(result.repairAttempted)
        }
    }

    @Test
    fun `blank current id is not repaired and preserves the initial list`() = runBlocking {
        val initialLists: List<List<CloudSyncDevice>> = listOf(
            emptyList(),
            listOf(device("other-a"), device("other-b")),
        )

        for (initial in initialLists) {
            var fetches = 0
            var registrations = 0
            val result = loadSyncDevicesWithRepair(
                currentDeviceId = "  ",
                repairAllowed = true,
                fetchDevices = { fetches++; initial },
                registerCurrent = { registrations++; true },
            )

            assertEquals(DeviceListRepairFailure.CURRENT_DEVICE_MISSING, result.failure)
            assertEquals(initial, result.devices)
            assertEquals(1, fetches)
            assertEquals(0, registrations)
            assertFalse(result.repairAttempted)
        }
    }

    @Test
    fun `fetch and confirmation failures are typed and bounded`() = runBlocking {
        var registrations = 0
        val fetchFailure = loadSyncDevicesWithRepair(
            currentDeviceId = "current",
            repairAllowed = true,
            fetchDevices = { null },
            registerCurrent = { registrations++; true },
        )
        assertEquals(DeviceListRepairFailure.FETCH, fetchFailure.failure)
        assertEquals(0, registrations)

        val initial = listOf(device("other-a"), device("other-b"))
        var fetches = 0
        val refreshFailure = loadSyncDevicesWithRepair(
            currentDeviceId = "current",
            repairAllowed = true,
            fetchDevices = { if (++fetches == 1) initial else null },
            registerCurrent = { registrations++; true },
        )
        assertEquals(DeviceListRepairFailure.REFRESH, refreshFailure.failure)
        assertEquals(initial, refreshFailure.devices)
        assertEquals(2, fetches)
        assertEquals(1, registrations)

        var missingFetches = 0
        var missingRegistrations = 0
        val stillMissing = loadSyncDevicesWithRepair(
            currentDeviceId = "current",
            repairAllowed = true,
            fetchDevices = { missingFetches++; initial },
            registerCurrent = { missingRegistrations++; true },
        )
        assertEquals(DeviceListRepairFailure.CURRENT_DEVICE_MISSING, stillMissing.failure)
        assertNotNull(stillMissing.failure)
        assertFalse(stillMissing.isSuccess)
        assertEquals(2, missingFetches)
        assertEquals(1, missingRegistrations)
    }

    @Test
    fun `cancellation during confirmation fetch propagates without retry`() = runBlocking {
        val initial = listOf(device("other-a"), device("other-b"))
        val cancellation = CancellationException("synthetic cancellation")
        var fetches = 0
        var registrations = 0

        val thrown = assertFailsWith<CancellationException> {
            loadSyncDevicesWithRepair(
                currentDeviceId = "current",
                repairAllowed = true,
                fetchDevices = {
                    fetches++
                    if (fetches == 1) initial else throw cancellation
                },
                registerCurrent = { registrations++; true },
            )
        }

        assertEquals(cancellation, thrown)
        assertEquals(2, fetches)
        assertEquals(1, registrations)
    }

    @Test
    fun `only latest device refresh replaces the list in either completion order`() = runBlocking {
        suspend fun verifyCompletionOrder(olderCompletesFirst: Boolean) {
            val gate = SyncDeviceListRefreshGate()
            val olderResult = CompletableDeferred<List<String>>()
            val newerResult = CompletableDeferred<List<String>>()
            val displayed = mutableListOf<List<String>>()

            val olderRefresh = async(start = CoroutineStart.UNDISPATCHED) {
                refreshSyncDeviceListIfLatest(
                    gate = gate,
                    isIntentCurrent = { true },
                    load = { SyncDeviceListLoadOutcome.Current(olderResult.await()) },
                    isAccountCurrent = { true },
                    replace = { displayed.clear(); displayed.add(it) },
                )
            }
            val newerRefresh = async(start = CoroutineStart.UNDISPATCHED) {
                refreshSyncDeviceListIfLatest(
                    gate = gate,
                    isIntentCurrent = { true },
                    load = { SyncDeviceListLoadOutcome.Current(newerResult.await()) },
                    isAccountCurrent = { true },
                    replace = { displayed.clear(); displayed.add(it) },
                )
            }

            if (olderCompletesFirst) {
                olderResult.complete(listOf("stale"))
                assertFalse(olderRefresh.await())
                assertTrue(displayed.isEmpty())
                newerResult.complete(listOf("latest"))
                assertTrue(newerRefresh.await())
            } else {
                newerResult.complete(listOf("latest"))
                assertTrue(newerRefresh.await())
                olderResult.complete(listOf("stale"))
                assertFalse(olderRefresh.await())
            }
            assertEquals(listOf(listOf("latest")), displayed)
        }

        verifyCompletionOrder(olderCompletesFirst = true)
        verifyCompletionOrder(olderCompletesFirst = false)
    }

    @Test
    fun `refresh started after deletion prevents an older response restoring the removed device`() = runBlocking {
        val gate = SyncDeviceListRefreshGate()
        val staleResult = CompletableDeferred<List<String>>()
        val postDeletionResult = CompletableDeferred<List<String>>()
        var displayed = listOf("current", "removed")

        val staleRefresh = async(start = CoroutineStart.UNDISPATCHED) {
            refreshSyncDeviceListIfLatest(
                gate = gate,
                isIntentCurrent = { true },
                load = { SyncDeviceListLoadOutcome.Current(staleResult.await()) },
                isAccountCurrent = { true },
                replace = { displayed = it },
            )
        }
        val deletionRefresh = async(start = CoroutineStart.UNDISPATCHED) {
            refreshSyncDeviceListIfLatest(
                gate = gate,
                isIntentCurrent = { true },
                load = { SyncDeviceListLoadOutcome.Current(postDeletionResult.await()) },
                isAccountCurrent = { true },
                replace = { displayed = it },
            )
        }

        postDeletionResult.complete(listOf("current"))
        assertTrue(deletionRefresh.await())
        assertEquals(listOf("current"), displayed)
        staleResult.complete(listOf("current", "removed"))
        assertFalse(staleRefresh.await())
        assertEquals(listOf("current"), displayed)
    }

    @Test
    fun `save intent superseding an in-flight refresh is ignored before the saved refresh applies`() = runBlocking {
        withTimeout(2_000) {
            val coordinator = SyncDeviceAdminCoordinator()
            val original = SyncCreds(
                serverUrl = "https://sync.example.test",
                token = "synthetic-token",
                deviceId = "current",
            )
            val saved = original.copy(deviceName = "Saved device")
            var current: SyncCreds? = original.copy()
            val oldIntent = coordinator.currentIntent()
            val gate = SyncDeviceListRefreshGate()
            val fetchStarted = CompletableDeferred<Unit>()
            val finishFetch = CompletableDeferred<List<CloudSyncDevice>>()
            val rendered = mutableListOf<List<String>>()
            var registrations = 0

            val staleRefresh = async(start = CoroutineStart.UNDISPATCHED) {
                refreshSyncDeviceListIfLatest(
                    gate = gate,
                    isIntentCurrent = { coordinator.isLatest(oldIntent) },
                    load = {
                        loadSyncDeviceListUnderAdminLock(
                            coordinator = coordinator,
                            currentCredentials = { current },
                            snapshot = original,
                            queuedIntent = oldIntent,
                        ) {
                            loadSyncDevicesWithRepair(
                                currentDeviceId = original.deviceId.orEmpty(),
                                repairAllowed = true,
                                fetchDevices = {
                                    fetchStarted.complete(Unit)
                                    finishFetch.await()
                                },
                                registerCurrent = { registrations++; true },
                            )
                        }
                    },
                    isAccountCurrent = {
                        coordinator.isLatest(oldIntent) &&
                            isSameSyncDeviceAccount(current, original)
                    },
                    replace = { result -> rendered.add(result.devices.map { it.name }) },
                )
            }
            fetchStarted.await()

            val saveIntent = coordinator.beginIntent()
            assertTrue(isSameSyncDeviceAccount(current, original))
            val save = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.withLockForIntent(saveIntent) {
                    current = saved.copy()
                    true
                }
            }
            finishFetch.complete(listOf(device("current", "stale response")))

            assertFalse(staleRefresh.await())
            assertTrue(save.await().isLatest)
            assertEquals(saved, current)
            assertTrue(rendered.isEmpty())

            val savedRefresh = refreshSyncDeviceListIfLatest(
                gate = gate,
                isIntentCurrent = { coordinator.isLatest(saveIntent) },
                load = {
                    loadSyncDeviceListUnderAdminLock(
                        coordinator = coordinator,
                        currentCredentials = { current },
                        snapshot = saved,
                        queuedIntent = saveIntent,
                    ) {
                        loadSyncDevicesWithRepair(
                            currentDeviceId = saved.deviceId.orEmpty(),
                            repairAllowed = false,
                            fetchDevices = { listOf(device("current", "saved response")) },
                            registerCurrent = { registrations++; true },
                        )
                    }
                },
                isAccountCurrent = {
                    coordinator.isLatest(saveIntent) &&
                        isSameSyncDeviceAccount(current, saved)
                },
                replace = { result -> rendered.add(result.devices.map { it.name }) },
            )

            assertTrue(savedRefresh)
            assertEquals(listOf(listOf("saved response")), rendered)
            assertEquals(0, registrations)
        }
    }

    @Test
    fun `delayed pre-logout refresh neither loads nor invalidates a pending fresh list`() = runBlocking {
        withTimeout(2_000) {
            val coordinator = SyncDeviceAdminCoordinator()
            val original = SyncCreds(
                serverUrl = "https://sync.example.test",
                token = "synthetic-token",
                deviceId = "current",
            )
            var current: SyncCreds? = original.copy()
            val oldIntent = coordinator.currentIntent()
            val disconnectIntent = assertNotNull(
                beginSyncDeviceLocalFirstDisconnect(
                    coordinator = coordinator,
                    currentCredentials = { current },
                    snapshot = original,
                    clearLocalCredentials = { current = null },
                ),
            )
            assertNull(current)
            assertEquals(
                SyncDeviceDisconnectOutcome.COMPLETED,
                finishSyncDeviceLocalFirstDisconnect(
                    coordinator = coordinator,
                    currentCredentials = { current },
                    intent = disconnectIntent,
                    removeServerRecord = { true },
                    onCurrentAccount = {},
                ),
            )

            val saved = original.copy(deviceName = "Saved device")
            val saveIntent = coordinator.beginIntent()
            val save = coordinator.withLockForIntent(saveIntent) {
                current = saved.copy()
                true
            }
            assertTrue(save.isLatest)

            val gate = SyncDeviceListRefreshGate()
            val fetchStarted = CompletableDeferred<Unit>()
            val finishFetch = CompletableDeferred<List<CloudSyncDevice>>()
            val rendered = mutableListOf<List<String>>()
            var freshFetches = 0
            var staleLoads = 0
            var staleFetches = 0
            var staleRegistrations = 0
            var staleRenders = 0

            val freshRefresh = async(start = CoroutineStart.UNDISPATCHED) {
                refreshSyncDeviceListIfLatest(
                    gate = gate,
                    isIntentCurrent = { coordinator.isLatest(saveIntent) },
                    load = {
                        loadSyncDeviceListUnderAdminLock(
                            coordinator = coordinator,
                            currentCredentials = { current },
                            snapshot = saved,
                            queuedIntent = saveIntent,
                        ) {
                            loadSyncDevicesWithRepair(
                                currentDeviceId = saved.deviceId.orEmpty(),
                                repairAllowed = true,
                                fetchDevices = {
                                    freshFetches++
                                    fetchStarted.complete(Unit)
                                    finishFetch.await()
                                },
                                registerCurrent = { true },
                            )
                        }
                    },
                    isAccountCurrent = {
                        coordinator.isLatest(saveIntent) &&
                            isSameSyncDeviceAccount(current, saved)
                    },
                    replace = { result -> rendered.add(result.devices.map { it.name }) },
                )
            }
            fetchStarted.await()
            assertTrue(gate.isLatest(1L))

            val staleRefresh = refreshSyncDeviceListIfLatest(
                gate = gate,
                isIntentCurrent = { coordinator.isLatest(oldIntent) },
                load = {
                    staleLoads++
                    loadSyncDeviceListUnderAdminLock(
                        coordinator = coordinator,
                        currentCredentials = { current },
                        snapshot = original,
                        queuedIntent = oldIntent,
                    ) {
                        loadSyncDevicesWithRepair(
                            currentDeviceId = original.deviceId.orEmpty(),
                            repairAllowed = true,
                            fetchDevices = { staleFetches++; emptyList() },
                            registerCurrent = { staleRegistrations++; true },
                        )
                    }
                },
                isAccountCurrent = {
                    coordinator.isLatest(oldIntent) &&
                        isSameSyncDeviceAccount(current, original)
                },
                replace = { staleRenders++ },
            )

            assertFalse(staleRefresh)
            assertEquals(0, staleLoads)
            assertEquals(0, staleFetches)
            assertEquals(0, staleRegistrations)
            assertEquals(0, staleRenders)
            assertTrue(gate.isLatest(1L))

            finishFetch.complete(listOf(device("current", "fresh response")))
            assertTrue(freshRefresh.await())
            assertEquals(1, freshFetches)
            assertEquals(listOf(listOf("fresh response")), rendered)
        }
    }

    @Test
    fun `current logged-out and fetch-failure results remain renderable`() = runBlocking {
        withTimeout(2_000) {
            val gate = SyncDeviceListRefreshGate()
            val rendered = mutableListOf<String>()

            val loggedOutApplied = refreshSyncDeviceListIfLatest(
                gate = gate,
                isIntentCurrent = { true },
                load = { SyncDeviceListLoadOutcome.Current<DeviceListRepairResult?>(null) },
                isAccountCurrent = { true },
                replace = { result ->
                    assertNull(result)
                    rendered.add("logged-out-empty-hint")
                },
            )
            val fetchFailureApplied = refreshSyncDeviceListIfLatest(
                gate = gate,
                isIntentCurrent = { true },
                load = {
                    SyncDeviceListLoadOutcome.Current(
                        DeviceListRepairResult(
                            emptyList(),
                            DeviceListRepairFailure.FETCH,
                        ),
                    )
                },
                isAccountCurrent = { true },
                replace = { result ->
                    rendered.add(deviceListStatusMessage(result.failure).orEmpty())
                },
            )

            assertTrue(loggedOutApplied)
            assertTrue(fetchFailureApplied)
            assertEquals(
                listOf("logged-out-empty-hint", "Не вдалося завантажити список пристроїв"),
                rendered,
            )
        }
    }

    @Test
    fun `cancel after server processed DELETE keeps local logout across fresh coordinator`() = runBlocking {
        val coordinator = SyncDeviceAdminCoordinator()
        val credentials = SyncCreds(
            serverUrl = "https://sync.example.test",
            token = "synthetic-token",
            deviceId = "current",
        )
        var current: SyncCreds? = credentials.copy()
        val serverDevices = mutableListOf(device("current"), device("other"))
        val events = mutableListOf<String>()
        val deleteProcessed = CompletableDeferred<Unit>()
        val waitForResponse = CompletableDeferred<Pair<Boolean, String?>>()

        val disconnect = async(start = CoroutineStart.UNDISPATCHED) {
            runSyncDeviceLocalFirstDisconnect(
                coordinator = coordinator,
                currentCredentials = { current },
                snapshot = credentials,
                clearLocalCredentials = {
                    current = null
                    events.add("local-clear")
                },
                removeServerRecord = {
                    events.add("delete-request")
                    serverDevices.removeAll { it.deviceId == credentials.deviceId }
                    deleteProcessed.complete(Unit)
                    waitForResponse.await()
                },
                onCurrentAccount = { events.add("response-received") },
            )
        }
        deleteProcessed.await()
        assertNull(current)
        assertEquals(listOf("local-clear", "delete-request"), events)

        disconnect.cancel()
        assertFailsWith<CancellationException> { disconnect.await() }
        assertNull(current)

        // A reopened settings screen owns a fresh coordinator and must not repair the logged-out account.
        var fetches = 0
        var registrations = 0
        val reopenedRefresh = loadSyncDeviceListUnderAdminLock(
            coordinator = SyncDeviceAdminCoordinator(),
            currentCredentials = { current },
            snapshot = credentials,
        ) {
            loadSyncDevicesWithRepair(
                currentDeviceId = credentials.deviceId.orEmpty(),
                repairAllowed = true,
                fetchDevices = { fetches++; serverDevices.toList() },
                registerCurrent = { registrations++; true },
            )
        }

        assertEquals(SyncDeviceListLoadOutcome.Superseded, reopenedRefresh)
        assertEquals(0, fetches)
        assertEquals(0, registrations)
        assertEquals(listOf("other"), serverDevices.map { it.deviceId })
        assertNull(current)
        assertFalse("response-received" in events)
    }

    @Test
    fun `confirmed disconnect clears before mutex wait and survives cancellation on reopen`() = runBlocking {
        withTimeout(2_000) {
            val coordinator = SyncDeviceAdminCoordinator()
            val credentials = SyncCreds(
                serverUrl = "https://sync.example.test",
                token = "synthetic-token",
                deviceId = "current",
            )
            var current: SyncCreds? = credentials.copy()
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val lockHolder = async(start = CoroutineStart.UNDISPATCHED) {
                runSyncDeviceAccountAction(
                    coordinator = coordinator,
                    currentCredentials = { current },
                    snapshot = credentials,
                    action = {
                        lockHeld.complete(Unit)
                        releaseLock.await()
                        true
                    },
                    onCurrentAccount = {},
                )
            }
            lockHeld.await()

            val disconnectIntent = assertNotNull(
                beginSyncDeviceLocalFirstDisconnect(
                    coordinator = coordinator,
                    currentCredentials = { current },
                    snapshot = credentials,
                    clearLocalCredentials = { current = null },
                ),
            )
            assertNull(current)

            var deletes = 0
            val disconnect = async(start = CoroutineStart.UNDISPATCHED) {
                finishSyncDeviceLocalFirstDisconnect(
                    coordinator = coordinator,
                    currentCredentials = { current },
                    intent = disconnectIntent,
                    removeServerRecord = { deletes++; true },
                    onCurrentAccount = {},
                )
            }
            disconnect.cancel()
            assertFailsWith<CancellationException> { disconnect.await() }

            releaseLock.complete(Unit)
            assertFalse(lockHolder.await())

            var fetches = 0
            var registrations = 0
            val reopened = loadSyncDeviceListUnderAdminLock(
                coordinator = SyncDeviceAdminCoordinator(),
                currentCredentials = { current },
                snapshot = credentials,
            ) {
                loadSyncDevicesWithRepair(
                    currentDeviceId = credentials.deviceId.orEmpty(),
                    repairAllowed = true,
                    fetchDevices = { fetches++; emptyList() },
                    registerCurrent = { registrations++; true },
                )
            }

            assertEquals(SyncDeviceListLoadOutcome.Superseded, reopened)
            assertNull(current)
            assertEquals(0, deletes)
            assertEquals(0, fetches)
            assertEquals(0, registrations)
        }
    }

    @Test
    fun `queued save is invalidated by logout but a later explicit save is allowed`() = runBlocking {
        withTimeout(2_000) {
            val coordinator = SyncDeviceAdminCoordinator()
            val credentials = SyncCreds(
                serverUrl = "https://sync.example.test",
                token = "synthetic-token",
                deviceId = "current",
            )
            val newCredentials = credentials.copy(token = "synthetic-token-new")
            var current: SyncCreds? = credentials.copy()
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val lockHolder = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.withLock {
                    lockHeld.complete(Unit)
                    releaseLock.await()
                }
            }
            lockHeld.await()

            val staleSaveIntent = coordinator.beginIntent()
            var staleSaveWrites = 0
            val queuedSave = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.withLockForIntent(staleSaveIntent) {
                    staleSaveWrites++
                    current = newCredentials
                }
            }
            var deletes = 0
            val disconnectIntent = assertNotNull(
                beginSyncDeviceLocalFirstDisconnect(
                    coordinator = coordinator,
                    currentCredentials = { current },
                    snapshot = credentials,
                    clearLocalCredentials = { current = null },
                ),
            )
            val disconnect = async(start = CoroutineStart.UNDISPATCHED) {
                finishSyncDeviceLocalFirstDisconnect(
                    coordinator = coordinator,
                    currentCredentials = { current },
                    intent = disconnectIntent,
                    removeServerRecord = { deletes++; true },
                    onCurrentAccount = {},
                )
            }

            releaseLock.complete(Unit)
            lockHolder.await()
            assertFalse(queuedSave.await().isLatest)
            assertEquals(SyncDeviceDisconnectOutcome.COMPLETED, disconnect.await())
            assertEquals(0, staleSaveWrites)
            assertEquals(1, deletes)
            assertNull(current)

            val newSaveIntent = coordinator.beginIntent()
            val newSave = coordinator.withLockForIntent(newSaveIntent) {
                current = newCredentials
                true
            }
            assertTrue(newSave.isLatest)
            assertEquals(true, newSave.value)
            assertEquals(newCredentials, current)
        }
    }

    @Test
    fun `account change while disconnect waits for mutex does not delete or clear new account`() = runBlocking {
        withTimeout(2_000) {
            val coordinator = SyncDeviceAdminCoordinator()
            val oldAccount = SyncCreds(
                serverUrl = "https://sync.example.test",
                token = "synthetic-token-old",
                deviceId = "device-old",
            )
            val newAccount = oldAccount.copy(token = "synthetic-token-new", deviceId = "device-new")
            var current: SyncCreds? = oldAccount.copy()
            val lockHeld = CompletableDeferred<Unit>()
            val releaseLock = CompletableDeferred<Unit>()
            val lockHolder = async(start = CoroutineStart.UNDISPATCHED) {
                coordinator.withLock {
                    lockHeld.complete(Unit)
                    releaseLock.await()
                }
            }
            lockHeld.await()

            val disconnectIntent = assertNotNull(
                beginSyncDeviceLocalFirstDisconnect(
                    coordinator = coordinator,
                    currentCredentials = { current },
                    snapshot = oldAccount,
                    clearLocalCredentials = { current = null },
                ),
            )
            var deletes = 0
            val disconnect = async(start = CoroutineStart.UNDISPATCHED) {
                finishSyncDeviceLocalFirstDisconnect(
                    coordinator = coordinator,
                    currentCredentials = { current },
                    intent = disconnectIntent,
                    removeServerRecord = { deletes++; true },
                    onCurrentAccount = {},
                )
            }

            current = newAccount
            releaseLock.complete(Unit)
            lockHolder.await()
            assertEquals(SyncDeviceDisconnectOutcome.ACCOUNT_CHANGED, disconnect.await())
            assertEquals(0, deletes)
            assertEquals(newAccount, current)
        }
    }

    @Test
    fun `failed server removal reports best effort failure after local logout`() = runBlocking {
        val credentials = SyncCreds(
            serverUrl = "https://sync.example.test",
            token = "synthetic-token",
            deviceId = "current",
        )
        var current: SyncCreds? = credentials.copy()
        var shownMessage: String? = null
        var requests = 0

        val outcome = runSyncDeviceLocalFirstDisconnect(
            coordinator = SyncDeviceAdminCoordinator(),
            currentCredentials = { current },
            snapshot = credentials,
            clearLocalCredentials = { current = null },
            removeServerRecord = {
                requests++
                false to "synthetic DELETE failure"
            },
            onCurrentAccount = { shownMessage = deviceDisconnectStatusMessage(it.first) },
        )

        assertEquals(SyncDeviceDisconnectOutcome.COMPLETED, outcome)
        assertNull(current)
        assertEquals(1, requests)
        assertEquals(
            "Відключено локально; не вдалося видалити запис пристрою із сервера",
            shownMessage,
        )
        assertFalse(shownMessage!!.contains("видалено із сервера"))
        assertEquals(
            "Відключено локально; запис пристрою видалено із сервера",
            deviceDisconnectStatusMessage(serverRecordRemoved = true),
        )
    }

    @Test
    fun `registration already in flight completes before local first DELETE`() = runBlocking {
        val coordinator = SyncDeviceAdminCoordinator()
        val credentials = SyncCreds(
            serverUrl = "https://sync.example.test",
            token = "synthetic-token",
            deviceId = "current",
        )
        var current: SyncCreds? = credentials.copy()
        val serverDevices = mutableListOf(device("other"))
        val events = mutableListOf<String>()
        val registrationStarted = CompletableDeferred<Unit>()
        val finishRegistration = CompletableDeferred<Unit>()

        val registration = async(start = CoroutineStart.UNDISPATCHED) {
            runSyncDeviceAccountAction(
                coordinator = coordinator,
                currentCredentials = { current },
                snapshot = credentials,
                action = {
                    events.add("register-request")
                    serverDevices.add(device("current"))
                    registrationStarted.complete(Unit)
                    finishRegistration.await()
                    events.add("register-response")
                    true
                },
                onCurrentAccount = {},
            )
        }
        registrationStarted.await()

        val disconnect = async(start = CoroutineStart.UNDISPATCHED) {
            runSyncDeviceLocalFirstDisconnect(
                coordinator = coordinator,
                currentCredentials = { current },
                snapshot = credentials,
                clearLocalCredentials = {
                    current = null
                    events.add("local-clear")
                },
                removeServerRecord = {
                    events.add("delete-request")
                    serverDevices.removeAll { it.deviceId == credentials.deviceId }
                    true to "removed"
                },
                onCurrentAccount = { events.add("delete-response") },
            )
        }

        finishRegistration.complete(Unit)
        assertFalse(registration.await())
        assertEquals(SyncDeviceDisconnectOutcome.COMPLETED, disconnect.await())
        assertEquals(
            listOf("register-request", "local-clear", "register-response", "delete-request", "delete-response"),
            events,
        )
        assertEquals(listOf("other"), serverDevices.map { it.deviceId })
        assertNull(current)
    }

    @Test
    fun `account switch during DELETE suppresses stale completion UI`() = runBlocking {
        val oldAccount = SyncCreds(
            serverUrl = "https://sync.example.test",
            token = "synthetic-token-old",
            deviceId = "device-old",
        )
        val newAccount = oldAccount.copy(token = "synthetic-token-new", deviceId = "device-new")
        var current: SyncCreds? = oldAccount.copy()
        val requestStarted = CompletableDeferred<Unit>()
        val finishRequest = CompletableDeferred<Pair<Boolean, String?>>()
        var updatedUi = false

        val disconnect = async(start = CoroutineStart.UNDISPATCHED) {
            runSyncDeviceLocalFirstDisconnect(
                coordinator = SyncDeviceAdminCoordinator(),
                currentCredentials = { current },
                snapshot = oldAccount,
                clearLocalCredentials = { current = null },
                removeServerRecord = {
                    requestStarted.complete(Unit)
                    finishRequest.await()
                },
                onCurrentAccount = { updatedUi = true },
            )
        }

        requestStarted.await()
        current = newAccount
        finishRequest.complete(true to "removed")
        assertEquals(SyncDeviceDisconnectOutcome.ACCOUNT_CHANGED, disconnect.await())
        assertEquals(newAccount, current)
        assertFalse(updatedUi)
    }

    @Test
    fun `stale local first disconnect is rejected before clear or DELETE`() = runBlocking {
        val oldAccount = SyncCreds(
            serverUrl = "https://sync.example.test",
            token = "synthetic-token-old",
            deviceId = "device-old",
        )
        val newAccount = oldAccount.copy(token = "synthetic-token-new")
        var current: SyncCreds? = newAccount
        var clears = 0
        var requests = 0

        val outcome = runSyncDeviceLocalFirstDisconnect(
            coordinator = SyncDeviceAdminCoordinator(),
            currentCredentials = { current },
            snapshot = oldAccount,
            clearLocalCredentials = { clears++ },
            removeServerRecord = { requests++; true to "removed" },
            onCurrentAccount = { error("Stale disconnect must not update UI") },
        )

        assertEquals(SyncDeviceDisconnectOutcome.STALE_ACCOUNT, outcome)
        assertEquals(0, clears)
        assertEquals(0, requests)
        assertEquals(newAccount, current)
    }

    @Test
    fun `cancelled admin action releases the coordinator for queued refresh`() = runBlocking {
        val coordinator = SyncDeviceAdminCoordinator()
        val credentials = SyncCreds(
            serverUrl = "https://sync.example.test",
            token = "synthetic-token",
            deviceId = "current",
        )
        var current: SyncCreds? = credentials
        val actionStarted = CompletableDeferred<Unit>()
        val neverFinish = CompletableDeferred<Unit>()

        val pendingAction = async(start = CoroutineStart.UNDISPATCHED) {
            runSyncDeviceAccountAction(
                coordinator = coordinator,
                currentCredentials = { current },
                snapshot = credentials,
                action = {
                    actionStarted.complete(Unit)
                    neverFinish.await()
                },
                onCurrentAccount = {},
            )
        }
        actionStarted.await()

        var refreshRan = false
        val queuedRefresh = async(start = CoroutineStart.UNDISPATCHED) {
            loadSyncDeviceListUnderAdminLock(
                coordinator = coordinator,
                currentCredentials = { current },
                snapshot = credentials,
            ) {
                refreshRan = true
                "loaded"
            }
        }
        pendingAction.cancel()
        assertFailsWith<CancellationException> { pendingAction.await() }
        assertEquals(SyncDeviceListLoadOutcome.Current("loaded"), queuedRefresh.await())
        assertTrue(refreshRan)
    }

    @Test
    fun `stale row removal is rejected before the delete request`() = runBlocking {
        val coordinator = SyncDeviceAdminCoordinator()
        val oldAccount = SyncCreds(
            serverUrl = "https://sync.example.test",
            token = "synthetic-token-old",
            deviceId = "device-old",
        )
        val newAccount = oldAccount.copy(token = "synthetic-token-new")
        var current: SyncCreds? = newAccount
        var deleteRequests = 0

        val applied = runSyncDeviceAccountAction(
            coordinator = coordinator,
            currentCredentials = { current },
            snapshot = oldAccount,
            action = {
                deleteRequests++
                true
            },
            onCurrentAccount = { error("A stale row must not update current-account UI") },
        )

        assertFalse(applied)
        assertEquals(0, deleteRequests)
        assertEquals(newAccount, current)
    }

    @Test
    fun `account action uses its snapshot and ignores completion after an account switch`() = runBlocking {
        val original = SyncCreds(
            serverUrl = "https://sync.example.test",
            token = "synthetic-token",
            deviceId = "synthetic-device-old",
        )
        val switched = original.copy(deviceId = "synthetic-device-new")
        val coordinator = SyncDeviceAdminCoordinator()
        var current: SyncCreds? = original.copy()
        val requestCredentials = CompletableDeferred<SyncCreds>()
        val finishRequest = CompletableDeferred<String>()
        var updatedUi = false

        val pendingAction = async(start = CoroutineStart.UNDISPATCHED) {
            runSyncDeviceAccountAction(
                coordinator = coordinator,
                currentCredentials = { current },
                snapshot = original.copy(),
                action = { request ->
                    requestCredentials.complete(request.copy())
                    finishRequest.await()
                },
                onCurrentAccount = { updatedUi = true },
            )
        }

        assertEquals(original, requestCredentials.await())
        current = switched
        finishRequest.complete("synthetic response")
        assertFalse(pendingAction.await())
        assertEquals(switched, current)
        assertFalse(updatedUi)

        var staleRequestSent = false
        val staleActionApplied = runSyncDeviceAccountAction(
            coordinator = coordinator,
            currentCredentials = { current },
            snapshot = original,
            action = { staleRequestSent = true },
            onCurrentAccount = { updatedUi = true },
        )
        assertFalse(staleActionApplied)
        assertFalse(staleRequestSent)
        assertFalse(updatedUi)
    }

    private fun device(id: String, name: String = id) =
        CloudSyncDevice(name = name, deviceId = id, lastActive = 1_700_000_000.0)
}
