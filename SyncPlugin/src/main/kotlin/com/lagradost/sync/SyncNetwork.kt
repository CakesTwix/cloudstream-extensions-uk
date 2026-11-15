package com.lagradost.sync

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import java.util.Base64
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.lagradost.api.Log
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal data class SyncHttpResponse(
    val code: Int,
    val text: String,
    val headers: Map<String, String> = emptyMap(),
)

internal interface SyncHttpTransport {
    suspend fun get(url: String, headers: Map<String, String>): SyncHttpResponse
    suspend fun put(url: String, json: Map<String, String>, headers: Map<String, String>): SyncHttpResponse
}

object SyncNetwork {
    private const val TAG = "CloudSync"
    private const val COMPRESSED_PREFIX = "gz:"

    private val appTransport = object : SyncHttpTransport {
        override suspend fun get(url: String, headers: Map<String, String>): SyncHttpResponse {
            val response = app.get(url, headers = headers)
            return SyncHttpResponse(
                response.code, response.text,
                response.headers.toMultimap().mapValues { (_, values) -> values.joinToString(",") },
            )
        }

        override suspend fun put(
            url: String,
            json: Map<String, String>,
            headers: Map<String, String>,
        ): SyncHttpResponse {
            val response = app.put(url, json = json, headers = headers)
            return SyncHttpResponse(response.code, response.text)
        }
    }

    private fun headers(credentials: SyncCredentialsSnapshot): Map<String, String> = buildMap {
        put("Authorization", "Bearer ${credentials.token}")
        credentials.deviceId?.takeIf(String::isNotBlank)?.let { put("X-Device-Id", it) }
    }

    private fun SyncHttpResponse.header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

    fun compressData(data: String): String {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { gz -> gz.write(data.toByteArray(Charsets.UTF_8)) }
        return COMPRESSED_PREFIX + Base64.getEncoder().encodeToString(bos.toByteArray())
    }

    fun decompressData(data: String): String {
        if (!data.startsWith(COMPRESSED_PREFIX)) return data
        val compressed = Base64.getDecoder().decode(data.removePrefix(COMPRESSED_PREFIX))
        return GZIPInputStream(ByteArrayInputStream(compressed))
            .bufferedReader(Charsets.UTF_8).readText()
    }

    @SuppressLint("HardwareIds")
    fun getDeviceId(packageName: String, context: Context): String =
        synchronized(SyncStorage.deviceIdentityLock) {
            val androidId = try {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            } catch (_: SecurityException) {
                null
            }
            resolveDeviceIdentityWithStore(
                existingDeviceId = SyncStorage.creds?.deviceId,
                packageName = packageName,
                androidId = androidId,
                readPersistedFallback = { SyncStorage.installDeviceIdFallback },
                persistInstallFallback = { SyncStorage.installDeviceIdFallback = it },
                newInstallFallback = { UUID.randomUUID().toString() },
            )
        }

    fun md5(input: String): String =
        MessageDigest.getInstance("MD5").digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }

    // ------------------------------------------------------------------- //
    // Manifest
    // ------------------------------------------------------------------- //

    // Typed failures prevent an unavailable manifest from looking like an empty cloud.
    internal suspend fun fetchManifest(
        credentials: SyncCredentialsSnapshot,
        transport: SyncHttpTransport = appTransport,
        currentCredentials: () -> SyncCredentialsSnapshot? = {
            SyncStorage.creds?.immutableSnapshot()
        },
    ): SyncCallResult<SyncManifestObservation> {
        val response = try {
            executeIfCredentialsCurrent(credentials, currentCredentials) {
                transport.get("${credentials.baseUrl}v1/sync/manifest", headers(credentials))
            } ?: return SyncCallResult.Aborted
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SyncLog.e("fetchManifest failed")
            return SyncCallResult.Failure(retryable = true)
        }
        if (response.code != 200) {
            SyncLog.e("GET manifest -> HTTP ${response.code}")
            return SyncCallResult.Failure(SyncRequestPolicy.shouldRetryHttpStatus(response.code))
        }
        return try {
            SyncLog.d("GET manifest -> 200 (${response.text.length} bytes)")
            val manifest = Gson().fromJson(response.text, SyncManifest::class.java)
                ?: return SyncCallResult.Failure(retryable = true)
            val supportsCas = response.header(SyncConditionalWritePolicy.CAPABILITY_HEADER) ==
                SyncConditionalWritePolicy.CAPABILITY_HASH_V1
            SyncCallResult.Success(SyncManifestObservation(manifest, supportsCas))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SyncLog.e("manifest parsing failed")
            SyncCallResult.Failure(retryable = true)
        }
    }

    // ------------------------------------------------------------------- //
    // Categories
    // ------------------------------------------------------------------- //

    // The manifest decides whether a category is absent; failures here stay failures.
    internal suspend fun fetchCategory(
        category: SyncCategory,
        credentials: SyncCredentialsSnapshot,
        transport: SyncHttpTransport = appTransport,
        currentCredentials: () -> SyncCredentialsSnapshot? = {
            SyncStorage.creds?.immutableSnapshot()
        },
    ): SyncCallResult<SyncCategoryPayload> {
        val response = try {
            executeIfCredentialsCurrent(credentials, currentCredentials) {
                transport.get(
                    "${credentials.baseUrl}v1/sync/categories/${category.key}",
                    headers(credentials),
                )
            } ?: return SyncCallResult.Aborted
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SyncLog.e("fetchCategory(${category.key}) failed")
            return SyncCallResult.Failure(retryable = true)
        }
        if (response.code != 200) {
            SyncLog.d("GET ${category.key} -> HTTP ${response.code}")
            return SyncCallResult.Failure(SyncRequestPolicy.shouldRetryHttpStatus(response.code))
        }
        return try {
            SyncLog.d("GET ${category.key} -> 200 (${response.text.length} bytes)")
            val payload = Gson().fromJson(response.text, SyncCategoryPayload::class.java)
                ?: return SyncCallResult.Failure(retryable = true)
            SyncCallResult.Success(payload.copy(data = decompressData(payload.data)))
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            SyncLog.e("category parsing failed for ${category.key}")
            SyncCallResult.Failure(retryable = true)
        }
    }

    /**
     * Push categories in parallel. The server auto-updates the manifest.
     * @param categoryData map of category to Pair(rawJsonData, hash)
     * @return per-category acknowledgements, retryable failures and permanent failures.
     * Час саме з відповіді сервера: годинник пристрою може розходитися,
     * а локальні ts порівнюються з ts manifest під час polling.
     */
    internal suspend fun pushCategories(
        categoryData: Map<SyncCategory, Pair<String, String>>,
        credentials: SyncCredentialsSnapshot,
        observation: SyncManifestObservation,
        transport: SyncHttpTransport = appTransport,
        currentCredentials: () -> SyncCredentialsSnapshot? = {
            SyncStorage.creds?.immutableSnapshot()
        },
    ): SyncPushResult {
        if (currentCredentials() != credentials) {
            return SyncPushResult(emptyMap(), emptySet(), emptySet(), aborted = true)
        }
        val allowedCategoryData = categoryData.filterKeys(credentials::isBackupEnabled)
        val successful = java.util.Collections.synchronizedMap(mutableMapOf<SyncCategory, Long>())
        val retryableFailures = java.util.Collections.synchronizedSet(mutableSetOf<SyncCategory>())
        val permanentFailures = java.util.Collections.synchronizedSet(
            (categoryData.keys - allowedCategoryData.keys).toMutableSet()
        )
        val aborted = java.util.concurrent.atomic.AtomicBoolean(false)

        coroutineScope {
            allowedCategoryData.map { (category, dataPair) ->
                async(Dispatchers.IO) {
                    try {
                        val body = mapOf(
                            "data" to compressData(dataPair.first),
                            "device" to (credentials.deviceName ?: "Unknown"),
                            "hash" to dataPair.second,
                        )
                        val response = executeIfCredentialsCurrent(credentials, currentCredentials) {
                            transport.put(
                                "${credentials.baseUrl}v1/sync/categories/${category.key}",
                                body,
                                SyncConditionalWritePolicy.categoryPutHeaders(
                                    headers(credentials), observation, category,
                                ),
                            )
                        }
                        if (response == null) {
                            aborted.set(true)
                        } else if (response.code in 200..299) {
                            val serverTs = SyncResponsePolicy.categoryPutTimestamp(response.text)
                            if (serverTs == null) {
                                SyncLog.e("pushCategories: ${category.key} response missing valid root timestamp")
                                permanentFailures.add(category)
                            } else {
                                successful[category] = serverTs
                                SyncLog.d(
                                    "PUT ${category.key} -> HTTP ${response.code}, " +
                                        "raw=${dataPair.first.length} chars, server ts=$serverTs"
                                )
                            }
                        } else {
                            SyncLog.e("pushCategories: ${category.key} HTTP ${response.code}")
                            val failures = if (SyncRequestPolicy.shouldRetryHttpStatus(response.code)) {
                                retryableFailures
                            } else {
                                permanentFailures
                            }
                            failures.add(category)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        SyncLog.e("pushCategories: ${category.key} request failed")
                        retryableFailures.add(category)
                    }
                }
            }.awaitAll()
        }
        return SyncPushResult(successful, retryableFailures, permanentFailures, aborted.get())
    }

    // ------------------------------------------------------------------- //
    // Devices
    // ------------------------------------------------------------------- //

    suspend fun registerDevice(credentials: SyncCreds? = SyncStorage.creds?.copy()): Boolean {
        val creds = credentials?.copy() ?: return false
        val request = buildSyncDeviceHttpRequest(creds, creds.deviceId.orEmpty()) ?: return false
        return try {
            val body = mapOf("name" to (creds.deviceName ?: "Unknown"))
            val res = app.put(request.url, json = body, headers = request.headers)
            SyncLog.d("PUT current device -> HTTP ${res.code}")
            res.code in 200..299
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "registerDevice failed")
            false
        }
    }

    suspend fun fetchDevices(credentials: SyncCreds? = SyncStorage.creds?.copy()): List<CloudSyncDevice>? {
        val creds = credentials?.copy() ?: return null
        val request = buildSyncDeviceHttpRequest(creds, "") ?: return null
        return try {
            val res = app.get(request.url, headers = request.headers)
            if (res.code == 200) {
                parseSyncDeviceList(res.text)
            } else {
                SyncLog.d("GET devices -> HTTP ${res.code}")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun removeDevice(
        deviceId: String,
        credentials: SyncCreds? = SyncStorage.creds?.copy(),
    ): Pair<Boolean, String?> {
        val creds = credentials?.copy() ?: return false to "Credentials not found"
        if (deviceId.isBlank()) return false to "Invalid device ID"
        val request = buildSyncDeviceHttpRequest(creds, deviceId) ?: return false to "Invalid credentials"
        return try {
            val res = app.delete(request.url, headers = request.headers)
            if (res.code in 200..299) true to "Device removed" else false to "HTTP ${res.code}"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false to "Network request failed"
        }
    }

    suspend fun deregisterThisDevice(
        credentials: SyncCreds? = SyncStorage.creds?.copy(),
    ): Pair<Boolean, String?> {
        val creds = credentials?.copy() ?: return false to "Credentials not found"
        if (!creds.isLoggedIn()) return false to "Not logged in"
        val deviceId = creds.deviceId?.takeIf(String::isNotBlank)
            ?: return false to "No device id"
        return removeDevice(deviceId, creds)
    }
}
