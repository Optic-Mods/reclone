package io.reclone.engine.ipc;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * Everything a guest process needs to start one virtual app, handed over by value so the
 * guest never has to query the host for its own identity.
 *
 * The APK path points into engine-owned storage; the guest builds its class loader and
 * resources from it. [slotId] doubles as the Binder registry slot and as the `:guestN`
 * process index, which is what makes the process identity verifiable on both sides.
 */
public final class LaunchRequest implements Parcelable {

    public final int sessionId;
    public final String packageName;
    public final int userId;
    public final int slotId;
    public final String apkPath;
    public final String mainActivity;
    public final String processName;
    public final String token;
    public final String label;
    /** Permissions the virtual app declared, as recorded at install time. */
    public final String[] declaredPermissions;

    public LaunchRequest(int sessionId, String packageName, int userId, int slotId,
                         String apkPath, String mainActivity, String processName, String token,
                         String label, String[] declaredPermissions) {
        this.sessionId = sessionId;
        this.packageName = packageName;
        this.userId = userId;
        this.slotId = slotId;
        this.apkPath = apkPath;
        this.mainActivity = mainActivity;
        this.processName = processName;
        this.token = token;
        this.label = label;
        this.declaredPermissions = declaredPermissions == null
                ? new String[0] : declaredPermissions;
    }

    protected LaunchRequest(Parcel in) {
        sessionId = in.readInt();
        packageName = in.readString();
        userId = in.readInt();
        slotId = in.readInt();
        apkPath = in.readString();
        mainActivity = in.readString();
        processName = in.readString();
        token = in.readString();
        label = in.readString();
        declaredPermissions = in.createStringArray();
        if (declaredPermissions == null) {
            throw new IllegalStateException("LaunchRequest without permissions");
        }
    }

    public static final Creator<LaunchRequest> CREATOR = new Creator<LaunchRequest>() {
        @Override
        public LaunchRequest createFromParcel(Parcel in) {
            return new LaunchRequest(in);
        }

        @Override
        public LaunchRequest[] newArray(int size) {
            return new LaunchRequest[size];
        }
    };

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(sessionId);
        dest.writeString(packageName);
        dest.writeInt(userId);
        dest.writeInt(slotId);
        dest.writeString(apkPath);
        dest.writeString(mainActivity);
        dest.writeString(processName);
        dest.writeString(token);
        dest.writeString(label);
        dest.writeStringArray(declaredPermissions);
    }

    @Override
    public String toString() {
        return "LaunchRequest{session=" + sessionId + ", package=" + packageName
                + ", slot=" + slotId + ", activity=" + mainActivity + '}';
    }
}
