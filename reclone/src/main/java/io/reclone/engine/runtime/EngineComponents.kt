package io.reclone.engine.runtime

import android.app.Service
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.IBinder

/**
 * Placeholder for the engine-owned host service.
 *
 * A future implementation will expose a Binder facade here so virtual apps can
 * run in separate processes while sharing one engine registry. It is declared
 * non-exported so only ReClone's own process can bind to it.
 */
class VirtualEngineService : Service() {
    private val binder = Binder()

    override fun onBind(intent: Intent?): IBinder = binder
}

/**
 * Placeholder content provider for engine-internal data sharing.
 *
 * Future work: proxy file and settings access through this provider so guest
 * apps receive redirected paths instead of the host's real storage.
 */
class VirtualEngineProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun getType(uri: Uri): String? = null
}
