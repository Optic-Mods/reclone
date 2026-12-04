package io.reclone.app.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Menu
import android.view.MenuItem
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import io.reclone.app.R
import io.reclone.app.data.HostAppRepository
import io.reclone.app.databinding.ActivityAddAppBinding

/** Picker for host apps and APK files; returns a selection, never installs anything itself. */
class AddAppActivity : AppCompatActivity() {
    private lateinit var binding: ActivityAddAppBinding
    private lateinit var adapter: AddAppAdapter
    private lateinit var allApps: List<io.reclone.app.data.HostAppInfo>

    private val apkLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri == null) return@registerForActivityResult
            setResult(RESULT_OK, Intent().putExtra(EXTRA_APK_URI, uri.toString()))
            finish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAddAppBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        binding.toolbar.setNavigationOnClickListener { finish() }

        allApps = HostAppRepository(this).launchableApps()
        adapter = AddAppAdapter { app ->
            setResult(RESULT_OK, Intent().putExtra(EXTRA_PACKAGE_NAME, app.packageName))
            finish()
        }
        binding.hostRecycler.layoutManager = LinearLayoutManager(this)
        binding.hostRecycler.adapter = adapter
        showApps(allApps)

        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString().orEmpty().trim()
                showApps(
                    if (query.isEmpty()) allApps else allApps.filter {
                        it.label.contains(query, ignoreCase = true) ||
                            it.packageName.contains(query, ignoreCase = true)
                    }
                )
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun showApps(apps: List<io.reclone.app.data.HostAppInfo>) {
        adapter.submit(apps)
        binding.emptyView.visibility = if (apps.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_add_app, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.action_choose_apk) {
            try {
                apkLauncher.launch("application/vnd.android.package-archive")
            } catch (error: Exception) {
                Toast.makeText(this, "No app can open APK files", Toast.LENGTH_SHORT).show()
            }
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    companion object {
        const val EXTRA_PACKAGE_NAME = "io.reclone.app.extra.PACKAGE_NAME"
        const val EXTRA_APK_URI = "io.reclone.app.extra.APK_URI"
    }
}
