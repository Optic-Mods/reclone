package io.reclone.engine.ipc;

import io.reclone.engine.ipc.GuestProcessInfo;

/** Host-to-guest lifecycle events; oneway so a stalled guest never blocks the host. */
oneway interface IGuestCallback {
    void onAttached(in GuestProcessInfo info);
    void onStopRequested();
}
