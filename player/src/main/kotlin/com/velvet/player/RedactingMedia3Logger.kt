package com.velvet.player

import androidx.annotation.OptIn
import androidx.media3.common.util.Log
import androidx.media3.common.util.UnstableApi
import com.velvet.core.model.TelemetryRedactor

/** Routes all Media3 logs and throwable stack traces through [TelemetryRedactor]. */
@OptIn(UnstableApi::class)
internal object RedactingMedia3Logger : Log.Logger {
    @Volatile private var installed = false

    fun install() {
        if (installed) return
        installed = true
        Log.setLogger(this)
    }

    internal fun format(message: String, throwable: Throwable?): String =
        TelemetryRedactor.redactText(if (throwable == null) message else "$message\n${android.util.Log.getStackTraceString(throwable)}")

    override fun d(tag: String, message: String, throwable: Throwable?) { android.util.Log.d(tag, format(message, throwable)) }
    override fun i(tag: String, message: String, throwable: Throwable?) { android.util.Log.i(tag, format(message, throwable)) }
    override fun w(tag: String, message: String, throwable: Throwable?) { android.util.Log.w(tag, format(message, throwable)) }
    override fun e(tag: String, message: String, throwable: Throwable?) { android.util.Log.e(tag, format(message, throwable)) }
}
