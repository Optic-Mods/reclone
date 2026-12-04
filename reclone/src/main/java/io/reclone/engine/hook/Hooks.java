package io.reclone.engine.hook;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declarative hook registration.
 *
 * A stub lists its hooks as annotated inner classes instead of a long `onBindMethod` body; the
 * annotation is read at install time, so a hook can be enabled or removed by deleting one class.
 */
public final class Hooks {

    private Hooks() {
    }

    /** Binds one method name to the annotated {@link MethodHook} subclass. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    public @interface ProxyMethod {
        String value();
    }

    /** Binds several method names to the same hook. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    public @interface ProxyMethods {
        String[] value();
    }

    /** Extra classes to scan for annotated hooks when they do not live inside the stub. */
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.TYPE)
    public @interface ScanClass {
        Class<?>[] value();
    }
}
