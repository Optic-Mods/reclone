package io.reclone.engine.runtime

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.Process
import io.reclone.engine.diagnostics.Log
import io.reclone.engine.ipc.GuestProcessInfo
import io.reclone.engine.ipc.IGuestCallback
import io.reclone.engine.ipc.IGuestProcess
import io.reclone.engine.ipc.PermissionRequest
import io.reclone.engine.runtime.guest.GuestPermissionRequests
import io.reclone.engine.runtime.guest.GuestPermissionState

/**
 * Runs inside one of the :guestN processes. It reports its real pid/process name
 * to the host and exposes an AIDL handle the host can stop.
 */
open class GuestProcessService : Service() {

    private var processInfo = GuestProcessInfo(-1, "", 0, Process.myPid(), "", "")

    /** Launch session this process serves; the host keys permission requests on it. */
    private var sessionId = -1

    private val guestBinder = object : IGuestProcess.Stub() {
        override fun getSlotId(): Int = processInfo.slotId

        override fun getInfo(): GuestProcessInfo = processInfo

        override fun stop() {
            stopSelf()
        }

        override fun onLaunchResult(sessionId: Int, success: Boolean, message: String?) {
            runCatching { GuestFramework.host?.reportLaunchResult(sessionId, success, message.orEmpty()) }
                .onFailure { Log.w(TAG, "reportLaunchResult failed", it) }
        }

        override fun onPermissionRequest(
            sessionId: Int,
            requestId: Int,
            permissions: Array<out String>?
        ) {
            val request = PermissionRequest(
                sessionId,
                requestId,
                processInfo.packageName,
                processInfo.userId,
                permissions ?: emptyArray()
            )
            runCatching { GuestFramework.host?.requestGuestPermission(request) }
                .onFailure { Log.w(TAG, "requestGuestPermission failed", it) }
        }

        override fun onPermissionResult(
            sessionId: Int,
            requestId: Int,
            permissions: Array<out String>?,
            grantResults: IntArray?
        ) {
            // The decision lands in the guest's own state; every later permission check is answered
            // from there by the package/activity/app-ops hooks, so it is enforced for the session.
            GuestPermissionState.apply(permissions, grantResults)
            // ...and it is handed to the activity that asked, so the app's
            // onRequestPermissionsResult actually runs. Without this the guest recorded the answer
            // but the app waited forever for a callback it never received.
            GuestPermissionRequests.deliver(requestId, permissions, grantResults)
            Log.i(TAG, "permission decision for request $requestId applied in the guest")
        }

        override fun onSessionCancelled(sessionId: Int, reason: String?) {
            Log.i(TAG, "session $sessionId cancelled: ${reason.orEmpty()}")
            stopSelf()
        }
    }

    private val callback = object : IGuestCallback.Stub() {
        override fun onAttached(info: GuestProcessInfo?) {
            // Registration is already complete on the host side; nothing to do here yet.
        }

        override fun onStopRequested() {
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) return START_NOT_STICKY
        val slotId = intent.getIntExtra(EXTRA_SLOT_ID, -1)
        val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME) ?: return START_NOT_STICKY
        // Slot 0 is a real slot: the index is 0-based, so only a missing extra (-1) is invalid.
        if (slotId < 0) return START_NOT_STICKY
        sessionId = intent.getIntExtra(GuestProcessContract.EXTRA_SESSION_ID, -1)

        // GuestProcessInfo is a Java parcelable: positional args only.
        processInfo = GuestProcessInfo(
            slotId,
            packageName,
            intent.getIntExtra(EXTRA_USER_ID, 0),
            Process.myPid(),
            intent.getStringExtra(EXTRA_PROCESS_NAME).orEmpty(),
            intent.getStringExtra(EXTRA_TOKEN).orEmpty()
        )
        // Makes the host's permission dialog reachable from guest code: the activity-start hook
        // hands a requestPermissions() call to GuestPermissionRequests, which sends it here and
        // over the existing binder to the host.
        GuestPermissionRequests.setSink { requestId, permissions ->
            guestBinder.onPermissionRequest(sessionId, requestId, permissions)
        }
        // An exception here would be an uncaught one on the main thread, and the platform answers
        // that by killing the guest process: the host would report "The virtual process stopped
        // unexpectedly" with nothing to act on. Report and stop instead.
        val attached = try {
            VirtualFramework.initialize(this, processInfo, guestBinder, callback)
        } catch (error: Throwable) {
            Log.e(TAG, "guest could not attach to the host", error)
            false
        }
        if (!attached) {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = guestBinder

    override fun onDestroy() {
        GuestPermissionRequests.clear()
        VirtualFramework.shutdown(this)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SLOT_ID = "io.reclone.engine.extra.SLOT_ID"
        const val EXTRA_PACKAGE_NAME = "io.reclone.engine.extra.PACKAGE_NAME"
        const val EXTRA_USER_ID = "io.reclone.engine.extra.USER_ID"
        const val EXTRA_TOKEN = "io.reclone.engine.extra.TOKEN"
        const val EXTRA_PROCESS_NAME = "io.reclone.engine.extra.PROCESS_NAME"

        private const val TAG = "ReCloneGuestService"
    }
}

