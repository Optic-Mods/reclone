package io.reclone.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent

/**
 * Copy/share for the debug log.
 *
 * Kept out of the screen so the composable stays declarative and the fallbacks (no clipboard
 * service, no app able to receive a text share) are handled in one place instead of inside a
 * click lambda.
 */
object LogSharing {

    fun copy(context: Context, text: String): Boolean {
        if (text.isBlank()) return false
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("ReClone log", text))
        return true
    }

    fun share(context: Context, text: String, subject: String): Boolean {
        if (text.isBlank()) return false
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        return try {
            context.startActivity(Intent.createChooser(intent, subject))
            true
        } catch (error: Throwable) {
            false
        }
    }
}
