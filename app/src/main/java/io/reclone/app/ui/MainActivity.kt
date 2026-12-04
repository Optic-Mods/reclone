package io.reclone.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import io.reclone.app.ui.theme.ReCloneTheme

/**
 * Single host activity: UI navigation only, no virtualization logic.
 *
 * The add-app flow still goes through [AddAppActivity] and the same result extras, so the
 * install path is unchanged; only the rendering moved to Compose.
 */
class MainActivity : ComponentActivity() {
    private val viewModel: AppViewModel by viewModels()

    private val addAppLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val data = result.data ?: return@registerForActivityResult
            data.getStringExtra(AddAppActivity.EXTRA_PACKAGE_NAME)?.let(viewModel::addHostApp)
            data.getStringExtra(AddAppActivity.EXTRA_APK_URI)?.let { Uri.parse(it) }
                ?.let(viewModel::addApk)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Must run before super.onCreate so the splash icon is ready for the first frame.
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ReCloneTheme {
                ReCloneApp(
                    viewModel = viewModel,
                    onAddApp = {
                        addAppLauncher.launch(Intent(this, AddAppActivity::class.java))
                    }
                )
            }
        }
    }
}
