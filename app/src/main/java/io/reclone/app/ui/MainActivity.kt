package io.reclone.app.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.fragment.app.commit
import io.reclone.app.R
import io.reclone.app.databinding.ActivityMainBinding

/** Single host activity: UI navigation only, no virtualization logic. */
class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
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
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        binding.addFab.setOnClickListener {
            addAppLauncher.launch(Intent(this, AddAppActivity::class.java))
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_apps -> switchFragment(AppsFragment())
                R.id.nav_engine -> switchFragment(EngineStatusFragment())
                R.id.nav_debug -> switchFragment(DebugFragment())
                R.id.nav_settings -> switchFragment(SettingsFragment())
            }
            true
        }

        if (savedInstanceState == null) switchFragment(AppsFragment())

        viewModel.message.observe(this) { message ->
            if (!message.isNullOrBlank()) Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun switchFragment(fragment: Fragment) {
        supportFragmentManager.commit { replace(R.id.contentFrame, fragment) }
    }
}
