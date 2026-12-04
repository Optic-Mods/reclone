package io.reclone.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import io.reclone.app.R
import io.reclone.app.databinding.FragmentDebugBinding

/**
 * Debug tab: shows the engine log and lets the user get it out of the device.
 *
 * The target setup has no adb, so the only way to report a failure is to copy or share the text
 * from here. That is why the log is plain text with one line per event and a timestamp on every
 * line: it stays readable when pasted into a chat.
 */
class DebugFragment : Fragment(R.layout.fragment_debug) {

    private val viewModel: AppViewModel by activityViewModels()
    private var binding: FragmentDebugBinding? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val bound = FragmentDebugBinding.bind(view)
        binding = bound

        bound.copyButton.setOnClickListener { copyLog() }
        bound.shareButton.setOnClickListener { shareLog() }
        bound.refreshButton.setOnClickListener { render() }
        bound.clearButton.setOnClickListener {
            viewModel.clearDiagnostics()
            render()
        }
    }

    override fun onResume() {
        super.onResume()
        // Re-read on every resume so the tab reflects events that happened while it was hidden.
        render()
    }

    override fun onDestroyView() {
        binding = null
        super.onDestroyView()
    }

    private fun render() {
        val view = binding ?: return
        val text = viewModel.diagnostics()
        view.summaryText.text = getString(
            R.string.debug_summary,
            text.lineSequence().count { it.isNotBlank() }
        )
        view.logText.text = text.ifBlank { getString(R.string.debug_empty) }
        view.logScroll.post { view.logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun copyLog() {
        val text = viewModel.diagnostics()
        if (text.isBlank()) {
            toast(R.string.debug_empty)
            return
        }
        val clipboard = requireContext()
            .getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            toast(R.string.debug_copy_failed)
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("ReClone log", text))
        toast(R.string.debug_copied)
    }

    private fun shareLog() {
        val text = viewModel.diagnostics()
        if (text.isBlank()) {
            toast(R.string.debug_empty)
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.debug_share_subject))
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            startActivity(Intent.createChooser(intent, getString(R.string.debug_share)))
        } catch (error: Throwable) {
            toast(R.string.debug_copy_failed)
        }
    }

    private fun toast(message: Int) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }
}
