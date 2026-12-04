package io.reclone.app.ui

import android.os.Bundle
import android.view.View
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import io.reclone.app.R
import io.reclone.app.databinding.FragmentEngineStatusBinding

/** Diagnostics view: reports engine state and version-dependent capabilities. */
class EngineStatusFragment : Fragment(R.layout.fragment_engine_status) {
    private var _binding: FragmentEngineStatusBinding? = null
    private val binding get() = _binding!!
    private val viewModel: AppViewModel by activityViewModels()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        _binding = FragmentEngineStatusBinding.bind(view)
        viewModel.info.observe(viewLifecycleOwner) { info ->
            binding.stateValue.text = getString(R.string.state_label, info.state.name)
            binding.versionValue.text = getString(R.string.version_label, info.versionName)
            binding.sdkValue.text = getString(
                R.string.sdk_label,
                info.currentSdk,
                info.minSupportedSdk,
                info.targetSdk
            )
            binding.processValue.text = getString(
                R.string.process_label,
                info.processName ?: "unknown"
            )
            binding.capabilitiesValue.text = info.capabilities.joinToString("\n\n") { capability ->
                val availability = if (capability.available) "used" else "not used"
                "• ${capability.name} ($availability)\n${capability.detail}"
            }
        }
        viewModel.apps.observe(viewLifecycleOwner) { apps ->
            binding.appsValue.text = getString(R.string.apps_label, apps.size)
        }
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }
}
