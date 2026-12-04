package io.reclone.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.activityViewModels
import io.reclone.app.R
import io.reclone.app.databinding.DialogAppDetailsBinding
import io.reclone.engine.api.VirtualAppInfo

/** Details and actions for one virtual app; delegates every action to AppViewModel. */
class AppDetailsDialogFragment : DialogFragment() {
    private var _binding: DialogAppDetailsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: AppViewModel by activityViewModels()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = DialogAppDetailsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val packageName = requireArguments().getString(ARG_PACKAGE_NAME).orEmpty()
        val app = viewModel.apps.value?.firstOrNull { it.packageName == packageName }
        if (app == null) {
            dismissAllowingStateLoss()
            return
        }
        render(app)
        binding.buttonLaunch.setOnClickListener {
            viewModel.launch(app.packageName)
            dismissAllowingStateLoss()
        }
        binding.buttonStop.setOnClickListener { viewModel.stop(app.packageName) }
        binding.buttonClear.setOnClickListener { viewModel.clearData(app.packageName) }
        binding.buttonUninstall.setOnClickListener {
            AlertDialog.Builder(requireContext())
                .setTitle(R.string.uninstall_title)
                .setMessage(getString(R.string.uninstall_message, app.label))
                .setPositiveButton(R.string.uninstall) { _, _ ->
                    viewModel.remove(app.packageName)
                    dismissAllowingStateLoss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun render(app: VirtualAppInfo) {
        binding.detailTitle.text = app.label
        binding.detailPackage.text = app.packageName
        binding.detailVersion.text = getString(
            R.string.version_label,
            "${app.versionName} (${app.versionCode})"
        )
        binding.detailStatus.text = getString(R.string.state_label, app.status.name)
        binding.detailSource.text = app.sourcePath
    }

    override fun onDestroyView() {
        _binding = null
        super.onDestroyView()
    }

    companion object {
        private const val ARG_PACKAGE_NAME = "package_name"

        fun newInstance(packageName: String): AppDetailsDialogFragment =
            AppDetailsDialogFragment().apply {
                arguments = Bundle().apply { putString(ARG_PACKAGE_NAME, packageName) }
            }
    }
}
