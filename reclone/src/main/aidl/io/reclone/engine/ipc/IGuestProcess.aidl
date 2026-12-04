package io.reclone.engine.ipc;

/** Host-side handle to one guest process. */
interface IGuestProcess {
    int getSlotId();
    GuestProcessInfo getInfo();
    void stop();
}
