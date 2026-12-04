package io.reclone.engine.permission

import android.content.Context
import io.reclone.engine.api.PermissionState

/**
 * SharedPreferences-backed [PermissionStorage].
 *
 * Kept in the host's private storage: permission decisions must survive a process restart so a
 * denial cannot be reset by simply killing the app.
 */
class SharedPreferencesPermissionStorage(context: Context) : PermissionStorage {

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun read(): String? = prefs.getString(KEY_STATE, null)

    override fun write(value: String) {
        prefs.edit().putString(KEY_STATE, value).apply()
    }

    private companion object {
        const val PREFS_NAME = "reclone_permissions"
        const val KEY_STATE = "state"
    }
}

/** In-memory storage for tests and for engines without a Context. */
class MemoryPermissionStorage(initial: String? = null) : PermissionStorage {
    private var value: String? = initial

    override fun read(): String? = value

    override fun write(value: String) {
        this.value = value
    }
}

/** Convenience for the engine: a store over shared preferences. */
fun permissionStore(context: Context): PermissionStore =
    PermissionStore(SharedPreferencesPermissionStorage(context))

/** Snapshot helper used by diagnostics. */
fun PermissionStore.summary(packageName: String, userId: Int): Map<String, PermissionState> =
    states(packageName, userId)
