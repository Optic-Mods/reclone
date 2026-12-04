package io.reclone.engine.ipc;

import io.reclone.engine.ipc.GuestProcessInfo;

/** Host-side handle to one guest process. */
interface IGuestProcess {
    int getSlotId();
    GuestProcessInfo getInfo();
    void stop();
}
