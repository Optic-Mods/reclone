package io.reclone.app

import android.app.Application
import android.content.Context
import io.reclone.crash.CrashHandler
import io.reclone.engine.ReClone
import io.reclone.engine.diagnostics.Log

/**
 * Installs diagnostics, then boots the engine.
 *
 * Two deliberate rules:
 *
 * 1. [Log] is installed first, in every process, so engine failures reach the log file the Debug
 *    tab shows — there is no adb in the target setup.
 * 2. [CrashHandler] is installed **only in the main process**. Guest processes (`:guestN`) run a
 *    virtualized app that may install its own uncaught-exception handler; replacing it would break
 *    that app's crash reporting and change its behaviour. Guest failures are captured by the
 *    engine's own try/catch instead, never by an uncaught handler.
 */
class ReCloneApplication : Application() {

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        Log.install(this)
        if (isMainProcess()) {
            CrashHandler.install(this)
        }
    }

    override fun onCreate() {
        super.onCreate()
        // The report screen runs with a healthy looper but must not boot the engine,
        // otherwise a startup failure would relaunch it forever.
        if (CrashHandler.isCrashScreen()) return
        val ready = try {
            ReClone.initialize(this)
        } catch (error: Throwable) {
            Log.e(TAG, "engine initialization failed", error)
            false
        }
        if (isMainProcess()) {
            CrashHandler.setStage(
                if (ready) CrashHandler.STAGE_RUNTIME else CrashHandler.STAGE_STARTUP
            )
        }
        Log.i(TAG, "host started (engine ready=$ready, process=${Log.processName()})")
    }

    /**
     * True only for the process that owns the UI. Guest processes must not install the crash
     * handler or run host-only startup work.
     */
    private fun isMainProcess(): Boolean = try {
        Application.getProcessName() == packageName
    } catch (error: Throwable) {
        true
    }

    private companion object {
        const val TAG = "ReCloneApp"
    }
}
