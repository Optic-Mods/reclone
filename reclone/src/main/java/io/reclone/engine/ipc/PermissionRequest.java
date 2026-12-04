package io.reclone.engine.ipc;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * A permission request forwarded from a guest process to the host.
 *
 * [requestId] correlates the answer with the waiting guest activity; [sessionId] identifies the
 * virtual app, so the host never has to trust a package name sent by the guest.
 */
public final class PermissionRequest implements Parcelable {

    public final int sessionId;
    public final int requestId;
    public final String packageName;
    public final int userId;
    public final String[] permissions;

    public PermissionRequest(int sessionId, int requestId, String packageName, int userId,
                             String[] permissions) {
        this.sessionId = sessionId;
        this.requestId = requestId;
        this.packageName = packageName;
        this.userId = userId;
        this.permissions = permissions == null ? new String[0] : permissions;
    }

    protected PermissionRequest(Parcel in) {
        sessionId = in.readInt();
        requestId = in.readInt();
        packageName = in.readString();
        userId = in.readInt();
        permissions = in.createStringArray();
        if (permissions == null) {
            throw new IllegalStateException("PermissionRequest without permissions");
        }
    }

    public static final Creator<PermissionRequest> CREATOR = new Creator<PermissionRequest>() {
        @Override
        public PermissionRequest createFromParcel(Parcel in) {
            return new PermissionRequest(in);
        }

        @Override
        public PermissionRequest[] newArray(int size) {
            return new PermissionRequest[size];
        }
    };

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(sessionId);
        dest.writeInt(requestId);
        dest.writeString(packageName);
        dest.writeInt(userId);
        dest.writeStringArray(permissions);
    }
}
