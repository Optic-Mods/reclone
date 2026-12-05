package io.reclone.app.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import io.reclone.app.data.AppRepository
import io.reclone.engine.ReClone
import io.reclone.engine.api.DiagnosticsObserver
import io.reclone.engine.api.EngineConfiguration
import io.reclone.engine.api.EngineInfo
import io.reclone.engine.api.VirtualAppInfo
import io.reclone.engine.api.VirtualEngineCallback
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Everything the screens render, in one immutable snapshot.
 *
 * [loaded] separates "no apps installed" from "the engine has not answered yet", so the Apps
 * screen can show a progress indicator instead of the empty state on first frame.
 */
data class UiState(
    val apps: List<VirtualAppInfo> = emptyList(),
    /** Virtual users that exist; the Apps tab renders one chip per entry. */
    val users: List<Int> = listOf(AppRepository.DEFAULT_USER_ID),
    /** The user the UI is currently acting as. */
    val activeUserId: Int = AppRepository.DEFAULT_USER_ID,
    val info: EngineInfo? = null,
    val configuration: EngineConfiguration = EngineConfiguration(),
    val loaded: Boolean = false
)

/**
 * Shared UI state. All engine access goes through [AppRepository]; this class never touches
 * engine internals, which keeps the `:app` module on the documented `VirtualEngine` boundary.
 *
 * State is a [StateFlow] because the UI is Compose: it is the same single source of truth the
 * fragments used, without the LiveData lifecycle hand-off. One-shot user feedback (the old
 * `Toast` messages) is a [SharedFlow] consumed by the snackbar host.
 */
class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = AppRepository(
        ReClone.engine(),
        application.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val diagnosticsBuffer = StringBuilder()

    private val _diagnostics = MutableStateFlow("")

    /**
     * The engine log as text, newest last.
     *
     * Fed by [DiagnosticsObserver] instead of being re-read on a timer: the previous version
     * re-read the whole log every frame, and the log itself was a file that survived process
     * death, so the Debug tab could show lines from a session that had already ended.
     */
    val diagnostics: StateFlow<String> = _diagnostics.asStateFlow()

    private var diagnosticsHandle: AutoCloseable? = null

    private val diagnosticsObserver = object : DiagnosticsObserver {
        override fun onSnapshot(lines: List<String>) {
            synchronized(diagnosticsBuffer) {
                diagnosticsBuffer.setLength(0)
                lines.forEach { diagnosticsBuffer.append(it).append('\n') }
                _diagnostics.value = diagnosticsBuffer.toString()
            }
        }

        override fun onLine(line: String) {
            synchronized(diagnosticsBuffer) {
                diagnosticsBuffer.append(line).append('\n')
                trimDiagnostics()
                _diagnostics.value = diagnosticsBuffer.toString()
            }
        }
    }

    private val callback = object : VirtualEngineCallback {
        // Called from whichever thread the engine changes state on; StateFlow.update is safe.
        override fun onAppsChanged() = refresh()

        override fun onConfigurationChanged(configuration: EngineConfiguration) {
            _state.update { it.copy(configuration = configuration) }
        }
    }

    init {
        ReClone.engine().addCallback(callback)
        diagnosticsHandle = repository.observeDiagnostics(diagnosticsObserver)
        refresh()
    }

    override fun onCleared() {
        ReClone.engine().removeCallback(callback)
        diagnosticsHandle?.close()
        diagnosticsHandle = null
        super.onCleared()
    }

    fun refresh() {
        val apps = repository.apps()
        val info = repository.info()
        val configuration = repository.configuration()
        val activeUserId = repository.activeUserId
        // The active user is always shown, even before its first app is installed: otherwise a
        // freshly created user would be invisible in the switcher until something was added to it.
        val users = (repository.users() + activeUserId).distinct().sorted()
        _state.update {
            it.copy(
                apps = apps,
                users = users,
                activeUserId = activeUserId,
                info = info,
                configuration = configuration,
                loaded = true
            )
        }
    }

    /** Switches which virtual user the whole UI acts as. */
    fun switchUser(userId: Int) {
        if (userId == repository.activeUserId) return
        repository.activeUserId = userId
        refresh()
        _messages.tryEmit("Showing user $userId")
    }

    /** Creates the next virtual user and switches to it; apps are added afterwards. */
    fun addUser() {
        val next = (repository.users() + repository.activeUserId).maxOrNull()?.plus(1) ?: 1
        repository.activeUserId = next
        refresh()
        _messages.tryEmit("User $next created; add an app to it")
    }

    fun addHostApp(packageName: String) {
        val result = repository.installHostApp(packageName)
        _messages.tryEmit(
            result.message.ifBlank { if (result.success) "Added to ReClone" else "Could not add app" }
        )
        refresh()
    }

    fun addApk(uri: Uri) {
        val result = repository.installApk(uri)
        _messages.tryEmit(
            result.message.ifBlank {
                if (result.success) "Added to ReClone" else "Could not install APK"
            }
        )
        refresh()
    }

    fun remove(packageName: String) {
        val removed = repository.uninstall(packageName)
        _messages.tryEmit(if (removed) "Removed from ReClone" else "Could not remove app")
        refresh()
    }

    fun launch(packageName: String) {
        val result = repository.launch(packageName)
        _messages.tryEmit(
            result.message.ifBlank { if (result.success) "Launched" else "Launch failed" }
        )
        refresh()
    }

    fun stop(packageName: String) {
        _messages.tryEmit(
            if (repository.stop(packageName)) "Stopped virtual app" else "App is not running"
        )
        refresh()
    }

    fun clearData(packageName: String) {
        _messages.tryEmit(
            if (repository.clearData(packageName)) "App data cleared" else "Could not clear data"
        )
        refresh()
    }

    /**
     * The configuration is written once and re-read from the engine, so the UI always renders
     * what the engine actually stored. Because the screens read that value and never keep a
     * local copy of a switch, the old `applyingState` re-entrancy guard is no longer needed:
     * a programmatic update cannot echo back as a user edit.
     */
    fun updateConfiguration(configuration: EngineConfiguration) {
        repository.updateConfiguration(configuration)
        _state.update { it.copy(configuration = repository.configuration()) }
        _messages.tryEmit("Setting saved; restart ReClone to apply it")
    }

    /** Re-reads the buffer; the stream keeps it live, this only covers a missed hand-off. */
    fun refreshDiagnostics() {
        val text = try {
            repository.diagnostics()
        } catch (error: Throwable) {
            "Diagnostics could not be read: $error"
        }
        synchronized(diagnosticsBuffer) {
            diagnosticsBuffer.setLength(0)
            diagnosticsBuffer.append(text)
            _diagnostics.value = diagnosticsBuffer.toString()
        }
    }

    fun clearDiagnostics() {
        val cleared = try {
            repository.clearDiagnostics()
        } catch (error: Throwable) {
            false
        }
        _messages.tryEmit(if (cleared) "Log cleared" else "Log could not be cleared")
    }

    /**
     * Keeps the buffer bounded. The engine already rings its own buffer; this one can be larger
     * because it only exists while the UI observes it, but it must not grow without limit when
     * a chatty app logs for hours.
     */
    private fun trimDiagnostics() {
        if (diagnosticsBuffer.length <= MAX_DIAGNOSTICS_CHARS) return
        // Drop the oldest half at a line boundary so the cost is amortised, not paid per line.
        val cutoff = diagnosticsBuffer.indexOf(
            "\n",
            diagnosticsBuffer.length - MAX_DIAGNOSTICS_CHARS / 2
        )
        if (cutoff > 0) diagnosticsBuffer.delete(0, cutoff + 1)
    }

    /** One-shot feedback for the snackbar host (copy/share results and similar). */
    fun notify(message: String) {
        _messages.tryEmit(message)
    }

    private companion object {
        /** ~500 KB of text, roughly the engine's own 4000-line ring once formatted. */
        const val MAX_DIAGNOSTICS_CHARS = 512 * 1024

        /** UI preferences: which virtual user the app was last acting as. */
        const val PREFERENCES_NAME = "reclone_ui"
    }
}
