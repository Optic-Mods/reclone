package io.reclone.engine.ipc;

import io.reclone.engine.ipc.GuestProcessInfo;
import io.reclone.engine.ipc.IGuestProcess;
import io.reclone.engine.ipc.IGuestCallback;
import io.reclone.engine.ipc.PermissionRequest;

/**
 * Host registry that guest processes attach to. Never exported outside ReClone.
 *
 * The interface carries both directions: guests register themselves and report results, the
 * host delivers permission answers and cancellation back to the guest that is waiting for them.
 */
interface IVirtualEngineService {
    /** @return the slot id, or -1 when the info/token is invalid. */
    int registerGuest(in GuestProcessInfo info, IGuestProcess guest, IGuestCallback callback);
    void unregisterGuest(int slotId);
    List<GuestProcessInfo> registeredGuests();
    IGuestProcess guestForSlot(int slotId);

    /** Guest -> host: the guest activity is up, or the launch failed with [message]. */
    void reportLaunchResult(int sessionId, boolean success, String message);

    /** Guest -> host: run the platform permission flow for a virtual app. */
    boolean requestGuestPermission(in PermissionRequest request);

    /** Host -> guest: answer to [requestGuestPermission], correlated by request id. */
    void deliverPermissionResult(int sessionId, int requestId, in String[] permissions,
            in int[] grantResults);

    /** Host -> guest: the launch was cancelled; finish whatever is on screen. */
    void cancelSession(int sessionId);
}
