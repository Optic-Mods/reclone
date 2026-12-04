package io.reclone.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import io.reclone.app.data.AppRepository
import io.reclone.engine.ReClone
import io.reclone.engine.api.EngineConfiguration
import io.reclone.engine.api.EngineInfo
import io.reclone.engine.api.VirtualAppInfo
import io.reclone.engine.api.VirtualEngineCallback

/** Shared UI state. All engine access goes through AppRepository. */
class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val repository = AppRepository(ReClone.engine())

    private val _apps = MutableLiveData<List<VirtualAppInfo>>(emptyList())
    val apps: LiveData<List<VirtualAppInfo>> = _apps

    private val _info = MutableLiveData<EngineInfo>()
    val info: LiveData<EngineInfo> = _info

    private val _configuration = MutableLiveData<EngineConfiguration>()
    val configuration: LiveData<EngineConfiguration> = _configuration

    private val _message = MutableLiveData<String>()
    val message: LiveData<String> = _message

    private val callback = object : VirtualEngineCallback {
        override fun onAppsChanged() = refresh()
        override fun onConfigurationChanged(configuration: EngineConfiguration) {
            _configuration.postValue(configuration)
        }
    }

    init {
        ReClone.engine().addCallback(callback)
        refresh()
    }

    override fun onCleared() {
        ReClone.engine().removeCallback(callback)
        super.onCleared()
    }

    fun refresh() {
        _apps.postValue(repository.apps())
        _info.postValue(repository.info())
        _configuration.postValue(repository.configuration())
    }

    fun addHostApp(packageName: String) {
        val result = repository.installHostApp(packageName)
        _message.postValue(result.message.ifBlank {
            if (result.success) "Added to ReClone" else "Could not add app"
        })
        refresh()
    }

    fun addApk(uri: Uri) {
        val result = repository.installApk(uri)
        _message.postValue(result.message.ifBlank {
            if (result.success) "Added to ReClone" else "Could not install APK"
        })
        refresh()
    }

    fun remove(packageName: String) {
        val removed = repository.uninstall(packageName)
        _message.postValue(if (removed) "Removed from ReClone" else "Could not remove app")
        refresh()
    }

    fun launch(packageName: String) {
        val result = repository.launch(packageName)
        _message.postValue(result.message.ifBlank {
            if (result.success) "Launched" else "Launch failed"
        })
        refresh()
    }

    fun stop(packageName: String) {
        _message.postValue(
            if (repository.stop(packageName)) "Stopped virtual app" else "App is not running"
        )
        refresh()
    }

    fun clearData(packageName: String) {
        _message.postValue(
            if (repository.clearData(packageName)) "App data cleared" else "Could not clear data"
        )
        refresh()
    }

    fun updateConfiguration(configuration: EngineConfiguration) {
        repository.updateConfiguration(configuration)
        _configuration.postValue(repository.configuration())
        _message.postValue("Setting saved; restart ReClone to apply it")
    }

    /** Engine + guest-process log text for the Debug tab. */
    fun diagnostics(): String = try {
        repository.diagnostics()
    } catch (error: Throwable) {
        "Diagnostics could not be read: $error"
    }

    fun clearDiagnostics() {
        val cleared = try {
            repository.clearDiagnostics()
        } catch (error: Throwable) {
            false
        }
        _message.postValue(if (cleared) "Log cleared" else "Log could not be cleared")
    }
}
