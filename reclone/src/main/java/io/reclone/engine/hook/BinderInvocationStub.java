package io.reclone.engine.hook;

import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;

/**
 * Base class for hooks that replace a system Binder service.
 *
 * The proxy has to behave like a Binder itself, because the framework stores the service as an
 * {@link IBinder} and calls {@code transact} on it directly. Every Binder method is delegated to
 * the real service; only {@code queryLocalInterface} answers with the proxy, which is what makes
 * typed calls (for example {@code IPackageManager.Stub.asInterface(...)}) reach the interceptors.
 */
public abstract class BinderInvocationStub extends ClassInvocationStub implements IBinder {

    private final IBinder mBaseBinder;

    protected BinderInvocationStub(String name, IBinder base) {
        super(name);
        mBaseBinder = base;
    }

    /** The service that will be replaced. */
    @Override
    public final Object getWho() {
        return mBaseBinder;
    }

    /** Writes the proxy into the framework's service slot. */
    @Override
    public abstract void inject(Object base, Object proxy);

    @Override
    public String getInterfaceDescriptor() throws RemoteException {
        return mBaseBinder.getInterfaceDescriptor();
    }

    @Override
    public boolean pingBinder() {
        return mBaseBinder.pingBinder();
    }

    @Override
    public boolean isBinderAlive() {
        return mBaseBinder.isBinderAlive();
    }

    @Override
    public IInterface queryLocalInterface(String descriptor) {
        return (IInterface) getProxyInvocation();
    }

    @Override
    public void dump(java.io.FileDescriptor fd, String[] args) throws RemoteException {
        mBaseBinder.dump(fd, args);
    }

    @Override
    public void dumpAsync(java.io.FileDescriptor fd, String[] args) throws RemoteException {
        mBaseBinder.dumpAsync(fd, args);
    }

    @Override
    public boolean transact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        return mBaseBinder.transact(code, data, reply, flags);
    }

    @Override
    public void linkToDeath(DeathRecipient recipient, int flags) throws RemoteException {
        mBaseBinder.linkToDeath(recipient, flags);
    }

    @Override
    public boolean unlinkToDeath(DeathRecipient recipient, int flags) {
        return mBaseBinder.unlinkToDeath(recipient, flags);
    }
}
