package io.reclone.app

import android.app.Application
import android.content.Context
import io.reclone.crash.CrashHandler
import io.reclone.engine.ReClone

/**
 * Installs crash reporting before anything that can throw, then boots the engine.
 *
 * The handler must be in place before [ReClone.initialize] so failures in engine
 * startup are reported by the dedicated :crash process instead of being lost.
 */
class ReCloneApplication : Application() {

    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base)
        CrashHandler.install(this)
    }

    override fun onCreate() {
        super.onCreate()
        // The report screen runs with a healthy looper but must not boot the engine,
        // otherwise a startup failure would relaunch it forever.
        if (CrashHandler.isCrashScreen()) return
        val ready = ReClone.initialize(this)
        CrashHandler.setStage(
            if (ready) CrashHandler.STAGE_RUNTIME else CrashHandler.STAGE_STARTUP
        )
    }
}
