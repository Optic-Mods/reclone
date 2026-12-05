# Public engine API is kept intact for consuming applications.
-keep class io.reclone.engine.api.** { *; }

# JNI surface: the native library resolves these by their Java names, so a rename or a shrink
# silently breaks the binding. This is not theoretical: -keepclasseswithmembernames (the AGP
# default) preserves the *names* of native methods but still lets R8 remove an unused one, and
# RegisterNatives is all-or-nothing. One removed method therefore turned the whole native core
# off in release builds ("native methods not registered, engine runs in Java-only mode"), taking
# the hidden-API exemption, the libc IO hooks and the native activity-thread hooks with it.
-keep class io.reclone.engine.nativebridge.NativeCore { *; }
# Called from libreclone.so through the jclass handed to nativeAttachLogSink.
-keep class io.reclone.engine.diagnostics.NativeLog { *; }
