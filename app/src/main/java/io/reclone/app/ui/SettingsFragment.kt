package io.reclone.app.ui

import android.os.Bundle
import android.view.View
import android.widget.CompoundButton
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import io.reclone.app.R
import io.reclone.app.databinding.FragmentSettingsBinding
import io.reclone.app.ui.widget.SwitchCompatGuard
import io.reclone.engine.api.EngineConfiguration

/** Isolation options exposed by the engine; no engine internals here. */
class SettingsFragment : Fragment(R.layout.fragment_settings) {
    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: AppViewModel by activityViewModels()
    private var applyingState = false

    private val toggleListener = CompoundButton.OnCheckedChangeListener { _, _ -> save() }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        _binding = FragmentSettingsBinding.bind(view)
        val switches = listOf(
            binding.switchIsolation,
            binding.switchHideRoot,
            binding.switchDaemon,
            binding.switchVpn,
            binding.switchScreenshots
        )
        // The layout style already guarantees non-null on/off text; normalising here as well
        // keeps code-created or re-themed switches from reaching SwitchCompat.makeLayout(null).
        switches.forEach { SwitchCompatGuard.applyDefaults(it) }
        switches.forEach { it.setOnCheckedChangeListener(toggleListener) }

        viewModel.configuration.observe(viewLifecycleOwner) { config -> render(config) }
    }

    private fun render(config: EngineConfiguration) {
        applyingState = true
        binding.switchIsolation.isChecked = config.isolatedProcesses
        binding.switchHideRoot.isChecked = config.hideRoot
        binding.switchDaemon.isChecked = config.daemonEnabled
        binding.switchVpn.isChecked = config.vpnNetworkMode
        binding.switchScreenshots.isChecked = config.allowScreenshots
        applyingState = false
    }

    private fun save() {
        if (applyingState) return
        val current = viewModel.configuration.value ?: EngineConfiguration()
        viewModel.updateConfiguration(
            current.copy(
                isolatedProcesses = binding.switchIsolation.isChecked,
                hideRoot = binding.switchHideRoot.isChecked,
                daemonEnabled = binding.switchDaemon.isChecked,
                vpnNetworkMode = binding.switchVpn.isChecked,
                allowScreenshots = binding.switchScreenshots.isChecked
            )
        )
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
