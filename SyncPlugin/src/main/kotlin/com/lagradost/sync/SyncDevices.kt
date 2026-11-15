package com.lagradost.sync

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Identity value to use, plus a new per-install fallback the caller must persist.
 * Keep that fallback in non-transferable install storage, including across cloud logout.
 */
data class DeviceIdentityResolution(
    val deviceId: String,
    val installFallbackToPersist: String? = null,
)

/** Resolves stable IDs without deriving identity from hardware model/name. */
object SyncDeviceIdentityResolver {
    fun resolve(
        existingDeviceId: String?,
        packageName: String,
        androidId: String?,
        persistedInstallFallback: String?,
        newInstallFallback: () -> String,
    ): DeviceIdentityResolution {
        existingDeviceId?.takeIf(String::isNotBlank)?.let {
            return DeviceIdentityResolution(it)
        }

        androidId?.takeIf(String::isNotBlank)?.let { id ->
            require(packageName.isNotBlank())
            val digest = MessageDigest.getInstance("MD5")
                .digest((packageName + id).toByteArray(Charsets.UTF_8))
            val legacyId = digest.joinToString("") {
                (it.toInt() and 0xff).toString(16).padStart(2, '0')
            }
            return DeviceIdentityResolution(legacyId)
        }

        persistedInstallFallback?.takeIf(String::isNotBlank)?.let {
            return DeviceIdentityResolution(it)
        }

        val newFallback = newInstallFallback()
        require(newFallback.isNotBlank()) { "Install fallback must not be blank" }
        return DeviceIdentityResolution(newFallback, installFallbackToPersist = newFallback)
    }
}

internal fun resolveDeviceIdentityWithStore(
    existingDeviceId: String?,
    packageName: String,
    androidId: String?,
    readPersistedFallback: () -> String?,
    persistInstallFallback: (String) -> Unit,
    newInstallFallback: () -> String,
): String {
    val resolution = SyncDeviceIdentityResolver.resolve(
        existingDeviceId = existingDeviceId,
        packageName = packageName,
        androidId = androidId,
        persistedInstallFallback = readPersistedFallback(),
        newInstallFallback = newInstallFallback,
    )
    resolution.installFallbackToPersist?.let(persistInstallFallback)
    return resolution.deviceId
}

internal data class SyncDeviceHttpRequest(
    val url: String,
    val headers: Map<String, String>,
)

/** Builds device requests from one credential snapshot; no global storage reads occur here. */
internal fun buildSyncDeviceHttpRequest(
    creds: SyncCreds,
    endpoint: String,
): SyncDeviceHttpRequest? {
    val token = creds.token?.takeIf(String::isNotBlank) ?: return null
    val baseUrl = creds.baseUrl.takeIf(String::isNotBlank) ?: return null
    val deviceId = creds.deviceId?.takeIf(String::isNotBlank) ?: return null
    return SyncDeviceHttpRequest(
        url = "${baseUrl}v1/sync/devices" + endpoint.takeIf { it.isNotBlank() }
            ?.let { "/$it" }.orEmpty(),
        headers = mapOf(
            "Authorization" to "Bearer $token",
            "X-Device-Id" to deviceId,
        ),
    )
}

internal fun isSameSyncDeviceAccount(current: SyncCreds?, snapshot: SyncCreds): Boolean =
    current != null && current.baseUrl == snapshot.baseUrl && current.token == snapshot.token &&
        current.deviceId == snapshot.deviceId

internal class SyncDeviceListRefreshGate {
    private var generation = 0L

    @Synchronized
    fun nextGeneration(): Long = ++generation

    @Synchronized
    fun isLatest(generation: Long): Boolean = this.generation == generation
}

internal data class SyncDeviceAdminIntentResult<T>(
    val isLatest: Boolean,
    val value: T? = null,
)

internal sealed interface SyncDeviceListLoadOutcome<out T> {
    data class Current<T>(val value: T) : SyncDeviceListLoadOutcome<T>
    data object Superseded : SyncDeviceListLoadOutcome<Nothing>
}

/** Serializes device registration, repair, and removal for one settings instance. */
internal class SyncDeviceAdminCoordinator {
    private val mutex = Mutex()
    private val intentGeneration = java.util.concurrent.atomic.AtomicLong()

    fun beginIntent(): Long = intentGeneration.incrementAndGet()

    fun currentIntent(): Long = intentGeneration.get()

    fun isLatest(intent: Long): Boolean = intentGeneration.get() == intent

    suspend fun <T> withLock(action: suspend () -> T): T = mutex.withLock { action() }

    suspend fun <T> withLockForIntent(
        intent: Long,
        action: suspend () -> T,
    ): SyncDeviceAdminIntentResult<T> = mutex.withLock {
        if (!isLatest(intent)) {
            return@withLock SyncDeviceAdminIntentResult(isLatest = false)
        }
        val value = action()
        if (isLatest(intent)) {
            SyncDeviceAdminIntentResult(isLatest = true, value = value)
        } else {
            SyncDeviceAdminIntentResult(isLatest = false)
        }
    }
}

internal suspend fun <T> loadSyncDeviceListUnderAdminLock(
    coordinator: SyncDeviceAdminCoordinator,
    currentCredentials: () -> SyncCreds?,
    snapshot: SyncCreds,
    queuedIntent: Long = coordinator.currentIntent(),
    load: suspend () -> T,
): SyncDeviceListLoadOutcome<T> {
    if (!coordinator.isLatest(queuedIntent)) return SyncDeviceListLoadOutcome.Superseded

    val result = coordinator.withLockForIntent(queuedIntent) {
        if (!isSameSyncDeviceAccount(currentCredentials(), snapshot)) {
            SyncDeviceListLoadOutcome.Superseded
        } else {
            SyncDeviceListLoadOutcome.Current(load())
        }
    }
    return if (result.isLatest) {
        result.value ?: SyncDeviceListLoadOutcome.Superseded
    } else {
        SyncDeviceListLoadOutcome.Superseded
    }
}

internal suspend fun <T> refreshSyncDeviceListIfLatest(
    gate: SyncDeviceListRefreshGate,
    isIntentCurrent: () -> Boolean,
    load: suspend () -> SyncDeviceListLoadOutcome<T>,
    isAccountCurrent: () -> Boolean,
    replace: (T) -> Unit,
): Boolean {
    if (!isIntentCurrent()) return false
    val generation = gate.nextGeneration()
    if (!isIntentCurrent()) return false

    return when (val result = load()) {
        SyncDeviceListLoadOutcome.Superseded -> false
        is SyncDeviceListLoadOutcome.Current -> {
            if (!gate.isLatest(generation) || !isIntentCurrent() || !isAccountCurrent()) {
                false
            } else {
                replace(result.value)
                true
            }
        }
    }
}

internal suspend fun <T> runSyncDeviceAccountAction(
    coordinator: SyncDeviceAdminCoordinator,
    currentCredentials: () -> SyncCreds?,
    snapshot: SyncCreds,
    action: suspend (SyncCreds) -> T,
    onCurrentAccount: suspend (T) -> Unit,
    queuedIntent: Long = coordinator.currentIntent(),
): Boolean {
    val result = coordinator.withLockForIntent(queuedIntent) {
        if (!isSameSyncDeviceAccount(currentCredentials(), snapshot)) {
            return@withLockForIntent false
        }
        val actionResult = action(snapshot.copy())
        if (!coordinator.isLatest(queuedIntent) ||
            !isSameSyncDeviceAccount(currentCredentials(), snapshot)
        ) {
            return@withLockForIntent false
        }
        onCurrentAccount(actionResult)
        true
    }
    return result.isLatest && result.value == true
}

internal enum class SyncDeviceDisconnectOutcome {
    STALE_ACCOUNT,
    STALE_INTENT,
    COMPLETED,
    ACCOUNT_CHANGED,
}

internal data class SyncDeviceDisconnectIntent(
    val generation: Long,
    val snapshot: SyncCreds,
)

internal fun beginSyncDeviceLocalFirstDisconnect(
    coordinator: SyncDeviceAdminCoordinator,
    currentCredentials: () -> SyncCreds?,
    snapshot: SyncCreds,
    clearLocalCredentials: () -> Unit,
): SyncDeviceDisconnectIntent? {
    if (!isSameSyncDeviceAccount(currentCredentials(), snapshot)) return null

    val generation = coordinator.beginIntent()
    clearLocalCredentials()
    return SyncDeviceDisconnectIntent(generation, snapshot.copy())
}

internal suspend fun <T> finishSyncDeviceLocalFirstDisconnect(
    coordinator: SyncDeviceAdminCoordinator,
    currentCredentials: () -> SyncCreds?,
    intent: SyncDeviceDisconnectIntent,
    removeServerRecord: suspend (SyncCreds) -> T,
    onCurrentAccount: (T) -> Unit,
): SyncDeviceDisconnectOutcome {
    val result = coordinator.withLockForIntent(intent.generation) {
        if (currentCredentials() != null) {
            return@withLockForIntent SyncDeviceDisconnectOutcome.ACCOUNT_CHANGED
        }
        val removal = removeServerRecord(intent.snapshot.copy())
        if (!coordinator.isLatest(intent.generation)) {
            return@withLockForIntent SyncDeviceDisconnectOutcome.STALE_INTENT
        }
        if (currentCredentials() != null) {
            return@withLockForIntent SyncDeviceDisconnectOutcome.ACCOUNT_CHANGED
        }
        onCurrentAccount(removal)
        SyncDeviceDisconnectOutcome.COMPLETED
    }
    return if (result.isLatest) {
        result.value ?: SyncDeviceDisconnectOutcome.STALE_INTENT
    } else {
        SyncDeviceDisconnectOutcome.STALE_INTENT
    }
}

/** Starts local logout synchronously, then performs serialized best-effort server removal. */
internal suspend fun <T> runSyncDeviceLocalFirstDisconnect(
    coordinator: SyncDeviceAdminCoordinator,
    currentCredentials: () -> SyncCreds?,
    snapshot: SyncCreds,
    clearLocalCredentials: () -> Unit,
    removeServerRecord: suspend (SyncCreds) -> T,
    onCurrentAccount: (T) -> Unit,
): SyncDeviceDisconnectOutcome {
    val intent = beginSyncDeviceLocalFirstDisconnect(
        coordinator = coordinator,
        currentCredentials = currentCredentials,
        snapshot = snapshot,
        clearLocalCredentials = clearLocalCredentials,
    ) ?: return SyncDeviceDisconnectOutcome.STALE_ACCOUNT
    return finishSyncDeviceLocalFirstDisconnect(
        coordinator = coordinator,
        currentCredentials = currentCredentials,
        intent = intent,
        removeServerRecord = removeServerRecord,
        onCurrentAccount = onCurrentAccount,
    )
}

internal fun parseSyncDeviceList(response: String): List<CloudSyncDevice>? {
    return try {
        val devicesById = Gson().fromJson<Map<String, CloudSyncDevice?>>(
            response,
            object : TypeToken<Map<String, CloudSyncDevice?>>() {}.type,
        ) ?: return null
        devicesById.map { (deviceId, device) ->
            require(deviceId.isNotBlank())
            requireNotNull(device).copy(deviceId = deviceId)
        }
    } catch (_: Exception) {
        null
    }
}

internal fun deviceListStatusMessage(
    failure: DeviceListRepairFailure?,
    explicitRegistrationFailed: Boolean = false,
): String? {
    val registrationMessage = if (explicitRegistrationFailed) {
        "Не вдалося зареєструвати цей пристрій"
    } else {
        null
    }
    val listMessage = when (failure) {
        DeviceListRepairFailure.FETCH, DeviceListRepairFailure.REFRESH ->
            "Не вдалося завантажити список пристроїв"
        DeviceListRepairFailure.REGISTRATION -> "Не вдалося зареєструвати цей пристрій"
        DeviceListRepairFailure.CURRENT_DEVICE_MISSING ->
            "Поточний пристрій не підтверджено у списку"
        null -> null
    }
    return listOfNotNull(registrationMessage, listMessage)
        .distinct()
        .takeIf { it.isNotEmpty() }
        ?.joinToString(". ")
}

internal fun deviceDisconnectStatusMessage(serverRecordRemoved: Boolean): String =
    if (serverRecordRemoved) {
        "Відключено локально; запис пристрою видалено із сервера"
    } else {
        "Відключено локально; не вдалося видалити запис пристрою із сервера"
    }

private const val DEVICE_ACTIVITY_MILLISECONDS_THRESHOLD = 100_000_000_000.0

/** Formats server activity timestamps (normally epoch seconds) for the device list. */
fun formatDeviceActivity(lastActive: Double, nowMillis: Long): String {
    val prefix = "Був у мережі: "
    if (!lastActive.isFinite() || lastActive <= 0.0 || nowMillis <= 0L) {
        return prefix + "Невідомо"
    }

    val timestampMillis = if (lastActive >= DEVICE_ACTIVITY_MILLISECONDS_THRESHOLD) {
        lastActive
    } else {
        lastActive * 1_000.0
    }
    if (!timestampMillis.isFinite() || timestampMillis <= 0.0 ||
        timestampMillis >= Long.MAX_VALUE.toDouble()
    ) {
        return prefix + "Невідомо"
    }

    val difference = nowMillis.toDouble() - timestampMillis
    if (!difference.isFinite()) return prefix + "Невідомо"
    if (difference < 0.0) {
        return if (difference >= -60_000.0) prefix + "щойно"
        else prefix + "час пристрою не збігається"
    }

    val minutes = (difference / 60_000.0).toLong()
    val age = when {
        minutes < 1L -> "щойно"
        minutes < 60L -> "$minutes хв тому"
        minutes < 1_440L -> "${minutes / 60L} год тому"
        else -> "${minutes / 1_440L} дн тому"
    }
    return prefix + age
}

enum class DeviceListRepairFailure {
    FETCH,
    REGISTRATION,
    REFRESH,
    CURRENT_DEVICE_MISSING,
}

data class DeviceListRepairResult(
    val devices: List<CloudSyncDevice>,
    val failure: DeviceListRepairFailure? = null,
    val repairAttempted: Boolean = false,
) {
    val isSuccess: Boolean get() = failure == null
}

/**
 * Fetches devices and performs at most one registration plus one confirming fetch.
 * Call only for an explicit settings refresh/credential save, never from polling.
 */
suspend fun loadSyncDevicesWithRepair(
    currentDeviceId: String,
    repairAllowed: Boolean,
    fetchDevices: suspend () -> List<CloudSyncDevice>?,
    registerCurrent: suspend () -> Boolean,
): DeviceListRepairResult {
    val initial = fetchDevices()
        ?: return DeviceListRepairResult(emptyList(), DeviceListRepairFailure.FETCH)

    if (currentDeviceId.isNotBlank() && initial.any { it.deviceId == currentDeviceId }) {
        return DeviceListRepairResult(initial)
    }

    val validDistinctDeviceIds = initial.all { it.deviceId.isNotBlank() } &&
        initial.map { it.deviceId }.distinct().size == initial.size
    if (!repairAllowed || currentDeviceId.isBlank() || !validDistinctDeviceIds) {
        return DeviceListRepairResult(initial, DeviceListRepairFailure.CURRENT_DEVICE_MISSING)
    }

    if (!registerCurrent()) {
        return DeviceListRepairResult(
            initial,
            DeviceListRepairFailure.REGISTRATION,
            repairAttempted = true,
        )
    }

    val refreshed = fetchDevices()
        ?: return DeviceListRepairResult(
            initial,
            DeviceListRepairFailure.REFRESH,
            repairAttempted = true,
        )
    return if (refreshed.any { it.deviceId == currentDeviceId }) {
        DeviceListRepairResult(refreshed, repairAttempted = true)
    } else {
        DeviceListRepairResult(
            refreshed,
            DeviceListRepairFailure.CURRENT_DEVICE_MISSING,
            repairAttempted = true,
        )
    }
}
