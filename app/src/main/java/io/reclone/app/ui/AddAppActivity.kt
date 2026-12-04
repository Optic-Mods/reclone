package io.reclone.app.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import io.reclone.app.R
import io.reclone.app.ui.addapps.AddAppsScreen
import io.reclone.app.ui.theme.ReCloneTheme

/**
 * Picker for host apps and APK files; returns a selection, never installs anything itself.
 *
 * Same class name and extras as before, so `MainActivity`'s launcher contract is untouched.
 */
class AddAppActivity : ComponentActivity() {

    private val apkLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            setResult(RESULT_OK, Intent().putExtra(EXTRA_APK_URI, uri.toString()))
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ReCloneTheme {
                AddAppsScreen(
                    onBack = { finish() },
                    onPickApk = {
                        try {
                            apkLauncher.launch("application/vnd.android.package-archive")
                        } catch (error: Exception) {
                            Toast.makeText(
                                this,
                                R.string.apk_picker_unavailable,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    },
                    onSelect = { packageName ->
                        setResult(RESULT_OK, Intent().putExtra(EXTRA_PACKAGE_NAME, packageName))
                        finish()
                    }
                )
            }
        }
    }

    companion object {
        const val EXTRA_PACKAGE_NAME = "io.reclone.app.extra.PACKAGE_NAME"
        const val EXTRA_APK_URI = "io.reclone.app.extra.APK_URI"
    }
}
