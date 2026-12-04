package io.reclone.engine.ipc;

import io.reclone.engine.ipc.GuestProcessInfo;

/** Host-side handle to one guest process. */
interface IGuestProcess {
    int getSlotId();
    GuestProcessInfo getInfo();
    void stop();

    /** Guest -> host: the launched activity is up (or the launch failed). */
    void onLaunchResult(int sessionId, boolean success, String message);

    /** Guest -> host: a permission request needs the host UI. */
    void onPermissionRequest(int sessionId, int requestId, in String[] permissions);

    /** Host -> guest: permission answer for a pending request. */
    void onPermissionResult(int sessionId, int requestId, in String[] permissions,
            in int[] grantResults);

    /** Host -> guest: abandon a session (timeout, cancel, stop). */
    void onSessionCancelled(int sessionId, String reason);
}
