package io.reclone.engine.hook;

/**
 * A hook that replaces a live object with a dynamic proxy and swaps that proxy into the framework.
 *
 * The pattern is the one BCore uses: capture the real object, build a proxy over the interfaces it
 * already implements, then write the proxy back into the field or service slot the framework reads.
 * Nothing is reimplemented wholesale, so unhandled calls keep their original behaviour.
 */
public interface IInjectHook extends IHook {

    /** The live framework object being wrapped. */
    Object getWho();

    /**
     * Installs the proxy.
     *
     * @param base  the object returned by {@link #getWho()}
     * @param proxy the dynamic proxy that must be written into the framework
     */
    void inject(Object base, Object proxy);
}
