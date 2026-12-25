package com.stremio.mobile

import android.app.Application
import android.util.Log

/**
 * Minimal Application: no SDK initialization, no analytics, no crash reporting.
 * Kept as a named class (instead of the default) so future process-wide setup has a home
 * and so the manifest documents the deliberate absence of telemetry initializers.
 */
class TuliApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "Tuli Stremio ${BuildConfig.VERSION_NAME} (${BuildConfig.TULI_BUILD_FLAVOR}) starting")
    }

    companion object {
        private const val TAG = "TuliApplication"
    }
}
