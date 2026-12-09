package com.velvet.player

import java.util.Locale

/** Telemetry numbers are parsed by bench scripts, so they never follow the device locale. */
internal object TelemetryNumbers {
    fun fixed(value: Double, decimals: Int): String = String.format(Locale.ROOT, "%.${decimals}f", value)
}
