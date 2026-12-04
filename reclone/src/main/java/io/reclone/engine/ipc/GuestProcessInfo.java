package io.reclone.engine.ipc;

import android.os.Parcel;
import android.os.Parcelable;

/** Immutable snapshot of a guest process, passed across Binder by value. */
public final class GuestProcessInfo implements Parcelable {

    public final int slotId;
    public final String packageName;
    public final int userId;
    public final int pid;
    public final String processName;
    public final String token;

    public GuestProcessInfo(int slotId, String packageName, int userId, int pid,
                            String processName, String token) {
        this.slotId = slotId;
        this.packageName = packageName;
        this.userId = userId;
        this.pid = pid;
        this.processName = processName;
        this.token = token;
    }

    protected GuestProcessInfo(Parcel in) {
        slotId = in.readInt();
        packageName = in.readString();
        userId = in.readInt();
        pid = in.readInt();
        processName = in.readString();
        token = in.readString();
    }

    public static final Creator<GuestProcessInfo> CREATOR = new Creator<GuestProcessInfo>() {
        @Override
        public GuestProcessInfo createFromParcel(Parcel in) {
            return new GuestProcessInfo(in);
        }

        @Override
        public GuestProcessInfo[] newArray(int size) {
            return new GuestProcessInfo[size];
        }
    };

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(slotId);
        dest.writeString(packageName);
        dest.writeInt(userId);
        dest.writeInt(pid);
        dest.writeString(processName);
        dest.writeString(token);
    }

    @Override
    public String toString() {
        return "GuestProcessInfo{slot=" + slotId + ", package=" + packageName
                + ", user=" + userId + ", pid=" + pid + ", process=" + processName + '}';
    }
}
