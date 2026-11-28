package com.lagradost.sync

import com.lagradost.api.Log

/**
 * Детальний лог синхронізації. Типово вимкнений; вмикається перемикачем
 * «Детальний лог синхронізації» у налаштуваннях плагіна (SyncStorage.debugLogs),
 * щоб не створювати шум у Logcat для звичайних користувачів.
 *
 * Помилки пишуться напряму через Log.e (без перемикача) — вони мають бути
 * видимі завжди. Усі повідомлення під спільним тегом «CloudSync».
 * Токен та інші секрети логувати заборонено.
 */
object SyncLog {
    private const val TAG = "CloudSync"

    private fun isDebugEnabled(): Boolean = try {
        SyncStorage.debugLogs
    } catch (_: Throwable) {
        false
    }

    fun d(message: String) {
        if (isDebugEnabled()) Log.d(TAG, message)
    }

    fun d(message: () -> String) {
        if (isDebugEnabled()) Log.d(TAG, message())
    }

    fun e(message: String) {
        try {
            Log.e(TAG, message)
        } catch (_: Throwable) {
        }
    }

    fun i(message: String) {
        if (isDebugEnabled()) Log.i(TAG, message)
    }
}
