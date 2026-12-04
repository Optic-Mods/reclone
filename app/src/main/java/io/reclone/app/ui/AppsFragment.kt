package io.reclone.app.ui

import android.os.Bundle
import android.view.View
import android.widget.PopupMenu
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.recyclerview.widget.GridLayoutManager
import io.reclone.app.R
import io.reclone.app.databinding.FragmentAppsBinding
import io.reclone.engine.api.VirtualAppInfo

/** NewBlackbox-inspired app grid with tap-to-launch and long-press actions. */
class AppsFragment : Fragment(R.layout.fragment_apps) {
    private var _binding: FragmentAppsBinding? = null
    private val binding get() = _binding!!
    private val viewModel: AppViewModel by activityViewModels()
    private lateinit var adapter: AppsAdapter

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        _binding = FragmentAppsBinding.bind(view)
        adapter = AppsAdapter(
            onClick = { app -> viewModel.launch(app.packageName) },
            onLongClick = { app, anchor -> showActions(app, anchor) }
        )
        binding.appsRecycler.layoutManager =
            GridLayoutManager(requireContext(), resources.getInteger(R.integer.app_grid_columns))
        binding.appsRecycler.adapter = adapter

        viewModel.apps.observe(viewLifecycleOwner) { apps ->
            adapter.submit(apps)
            binding.emptyView.visibility = if (apps.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun showActions(app: VirtualAppInfo, anchor: View) {
        PopupMenu(requireContext(), anchor).apply {
            inflate(R.menu.menu_app_actions)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_launch -> viewModel.launch(app.packageName)
                    R.id.action_details -> AppDetailsDialogFragment.newInstance(app.packageName)
                        .show(parentFragmentManager, "app_details")
                    R.id.action_stop -> viewModel.stop(app.packageName)
                    R.id.action_uninstall -> confirmUninstall(app)
                }
                true
            }
            show()
        }
    }

    private fun confirmUninstall(app: VirtualAppInfo) {
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle(R.string.uninstall_title)
            .setMessage(getString(R.string.uninstall_message, app.label))
            .setPositiveButton(R.string.uninstall) { _, _ -> viewModel.remove(app.packageName) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onDestroyView() {
        binding.appsRecycler.adapter = null
        _binding = null
        super.onDestroyView()
    }
}
