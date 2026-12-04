package io.reclone.engine.permission

import io.reclone.engine.api.PermissionState

/** Minimal persistence boundary so the store can be unit tested without Android. */
interface PermissionStorage {
    fun read(): String?
    fun write(value: String)
}

/**
 * Per-virtual-app permission decisions.
 *
 * The store is the single source of truth for what a guest process may use. A permission is
 * only [PermissionState.GRANTED] when the user granted it to the host *and* to the virtual app;
 * anything else stays [PermissionState.DENIED] or [PermissionState.ASK]. Nothing here ever
 * upgrades a platform denial: [PermissionState.GRANTED] can only be written by an explicit
 * user decision or by an already-granted host permission.
 *
 * Format is versioned and line based:
 * `v1` then `<userId>|<package>|<permission>|<STATE>` per entry, with `|` escaped.
 */
class PermissionStore(private val storage: PermissionStorage) {

    private val lock = Any()

    fun states(packageName: String, userId: Int): Map<String, PermissionState> = synchronized(lock) {
        readAll()
            .filterKeys { it.first == userId && it.second == packageName }
            .mapKeys { it.key.third }
    }

    fun state(packageName: String, userId: Int, permission: String): PermissionState =
        synchronized(lock) {
            readAll()[Triple(userId, packageName, permission)] ?: PermissionState.ASK
        }

    fun set(packageName: String, userId: Int, permission: String, state: PermissionState) {
        synchronized(lock) {
            val entries = readAll()
            entries[Triple(userId, packageName, permission)] = state
            writeAll(entries)
        }
    }

    fun setAll(
        packageName: String,
        userId: Int,
        decisions: Map<String, PermissionState>
    ) {
        if (decisions.isEmpty()) return
        synchronized(lock) {
            val entries = readAll()
            decisions.forEach { (permission, state) ->
                entries[Triple(userId, packageName, permission)] = state
            }
            writeAll(entries)
        }
    }

    /** Clears decisions for one app (uninstall or "clear data"). */
    fun remove(packageName: String, userId: Int) {
        synchronized(lock) {
            val entries = readAll()
            entries.keys.removeAll { it.first == userId && it.second == packageName }
            writeAll(entries)
        }
    }

    private fun readAll(): MutableMap<Triple<Int, String, String>, PermissionState> {
        val raw = storage.read() ?: return LinkedHashMap()
        val lines = raw.split('\n').filter { it.isNotEmpty() }
        if (lines.isEmpty() || lines.first() != VERSION) return LinkedHashMap()
        val result = LinkedHashMap<Triple<Int, String, String>, PermissionState>()
        lines.drop(1).forEach { line ->
            val fields = line.split('|')
            if (fields.size != 4) return@forEach
            val userId = fields[0].toIntOrNull() ?: return@forEach
            val state = runCatching { PermissionState.valueOf(fields[3]) }.getOrNull()
                ?: return@forEach
            result[Triple(userId, unescape(fields[1]), unescape(fields[2]))] = state
        }
        return result
    }

    private fun writeAll(entries: Map<Triple<Int, String, String>, PermissionState>) {
        val builder = StringBuilder(VERSION)
        entries.forEach { (key, state) ->
            builder.append('\n')
                .append(key.first).append('|')
                .append(escape(key.second)).append('|')
                .append(escape(key.third)).append('|')
                .append(state.name)
        }
        storage.write(builder.toString())
    }

    private fun escape(value: String): String =
        value.replace("%", "%25").replace("|", "%7C").replace("\n", "%0A")

    private fun unescape(value: String): String =
        value.replace("%0A", "\n").replace("%7C", "|").replace("%25", "%")

    companion object {
        const val VERSION = "v1"
    }
}
