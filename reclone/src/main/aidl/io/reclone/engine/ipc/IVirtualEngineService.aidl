package io.reclone.engine.ipc;

import io.reclone.engine.ipc.GuestProcessInfo;
import io.reclone.engine.ipc.IGuestProcess;
import io.reclone.engine.ipc.IGuestCallback;

/** Host registry that guest processes attach to. Never exported outside ReClone. */
interface IVirtualEngineService {
    /** @return the slot id, or -1 when the info/token is invalid. */
    int registerGuest(in GuestProcessInfo info, IGuestProcess guest, IGuestCallback callback);
    void unregisterGuest(int slotId);
    List<GuestProcessInfo> registeredGuests();
    IGuestProcess guestForSlot(int slotId);
}
