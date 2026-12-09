package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import com.velvet.core.model.TelemetryRedactor

/**
 * Media3 logger that passes every message and throwable text through [TelemetryRedactor]
 * before it reaches logcat, so URLs, hosts, IP addresses and infoHashes in Media3 or OkHttp
 * exception messages never leave the process unredacted.
 */
@OptIn(UnstableApi::class)
internal object RedactingMedia3Logger : Log.Logger {
    @Volatile
    private var installed = false

    fun install() {
        if (installed) return
        installed = true
        Log.setLogger(this)
    }

    internal fun format(message: String, throwable: Throwable?): String {
        val full = if (throwable == null) message else message + "\n" + android.util.Log.getStackTraceString(throwable)
        return TelemetryRedactor.redactText(full)
    }

    override fun d(tag: String, message: String, throwable: Throwable?) {
        android.util.Log.d(tag, format(message, throwable))
    }

    override fun i(tag: String, message: String, throwable: Throwable?) {
        android.util.Log.i(tag, format(message, throwable))
    }

    override fun w(tag: String, message: String, throwable: Throwable?) {
        android.util.Log.w(tag, format(message, throwable))
    }

    override fun e(tag: String, message: String, throwable: Throwable?) {
        android.util.Log.e(tag, format(message, throwable))
    }
}
