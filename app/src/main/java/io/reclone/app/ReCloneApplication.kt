package io.reclone.app

import android.app.Application
import io.reclone.engine.ReClone

/** Initializes the engine once, before any UI component asks for it. */
class ReCloneApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        ReClone.initialize(this)
    }
}
