package io.reclone.engine.install;

import android.os.Bundle;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The parts of a guest's {@code AndroidManifest.xml} the engine has to know about.
 *
 * <p>Read straight from the compiled manifest by {@link AxmlParser}. Everything here is missing from
 * (or unreliable in) {@code getPackageArchiveInfo}: per-component meta-data, intent filters, and the
 * application-level flags a guest relies on.
 */
public final class GuestManifest {

    /** Meta-data key a {@code NativeActivity} reads to decide which library to load. */
    public static final String META_DATA_LIB_NAME = "android.app.lib_name";

    /** One {@code <activity>} or {@code <activity-alias>} declaration. */
    public static final class Activity {
        public final String name;
        public final String targetActivity;
        public final String process;
        public final Boolean exported;
        public final Boolean enabled;
        public final Bundle metaData;
        public final List<String> actions;
        public final List<String> categories;

        Activity(String name, String targetActivity, String process, Boolean exported, Boolean enabled,
                 Bundle metaData, List<String> actions, List<String> categories) {
            this.name = name;
            this.targetActivity = targetActivity;
            this.process = process;
            this.exported = exported;
            this.enabled = enabled;
            this.metaData = metaData;
            this.actions = actions;
            this.categories = categories;
        }

        /** True when this activity declares a launcher intent filter. */
        public boolean isLauncher() {
            return actions.contains("android.intent.action.MAIN")
                    && categories.contains("android.intent.category.LAUNCHER");
        }
    }

    private final String packageName;
    private final int targetSdk;
    private final Boolean usesCleartextTraffic;
    private final Boolean requestLegacyExternalStorage;
    private final Boolean extractNativeLibs;
    private final Bundle applicationMetaData;
    private final Map<String, Activity> activities;

    private GuestManifest(String packageName, int targetSdk, Boolean usesCleartextTraffic,
                           Boolean requestLegacyExternalStorage, Boolean extractNativeLibs,
                           Bundle applicationMetaData, Map<String, Activity> activities) {
        this.packageName = packageName;
        this.targetSdk = targetSdk;
        this.usesCleartextTraffic = usesCleartextTraffic;
        this.requestLegacyExternalStorage = requestLegacyExternalStorage;
        this.extractNativeLibs = extractNativeLibs;
        this.applicationMetaData = applicationMetaData;
        this.activities = activities;
    }

    /**
     * Parses an installed APK's manifest. Returns {@code null} when it cannot be read: callers treat
     * that as "no extra information", never as a fatal error.
     */
    public static GuestManifest read(File apk) {
        try {
            return from(AxmlParser.readManifest(apk));
        } catch (RuntimeException error) {
            return null;
        }
    }

    static GuestManifest from(AxmlParser.Element root) {
        if (root == null || !"manifest".equals(root.name)) {
            return null;
        }
        String packageName = root.string("package");
        if (packageName == null || packageName.isEmpty()) {
            return null;
        }

        int targetSdk = 0;
        AxmlParser.Element usesSdk = root.child("uses-sdk");
        if (usesSdk != null) {
            targetSdk = usesSdk.integer("targetSdkVersion", 0);
        }

        AxmlParser.Element application = root.child("application");
        Bundle applicationMetaData = new Bundle();
        Map<String, Activity> activities = new LinkedHashMap<>();
        Boolean usesCleartextTraffic = null;
        Boolean requestLegacyExternalStorage = null;
        Boolean extractNativeLibs = null;

        if (application != null) {
            usesCleartextTraffic = application.bool("usesCleartextTraffic");
            requestLegacyExternalStorage = application.bool("requestLegacyExternalStorage");
            extractNativeLibs = application.bool("extractNativeLibs");
            collectMetaData(application, applicationMetaData);

            List<AxmlParser.Element> declared = new ArrayList<>();
            declared.addAll(application.children("activity"));
            declared.addAll(application.children("activity-alias"));
            for (int i = 0; i < declared.size(); i++) {
                AxmlParser.Element element = declared.get(i);
                String name = qualify(packageName, element.string("name"));
                if (name == null) {
                    continue;
                }
                Bundle metaData = new Bundle();
                collectMetaData(element, metaData);

                List<String> actions = new ArrayList<>();
                List<String> categories = new ArrayList<>();
                List<AxmlParser.Element> filters = element.children("intent-filter");
                for (int f = 0; f < filters.size(); f++) {
                    AxmlParser.Element filter = filters.get(f);
                    collectNames(filter.children("action"), actions);
                    collectNames(filter.children("category"), categories);
                }

                activities.put(name, new Activity(name,
                        qualify(packageName, element.string("targetActivity")),
                        element.string("process"),
                        element.bool("exported"),
                        element.bool("enabled"),
                        metaData,
                        Collections.unmodifiableList(actions),
                        Collections.unmodifiableList(categories)));
            }
        }

        return new GuestManifest(packageName, targetSdk, usesCleartextTraffic,
                requestLegacyExternalStorage, extractNativeLibs, applicationMetaData,
                Collections.unmodifiableMap(activities));
    }

    private static void collectNames(List<AxmlParser.Element> elements, List<String> out) {
        for (int i = 0; i < elements.size(); i++) {
            String name = elements.get(i).string("name");
            if (name != null && !out.contains(name)) {
                out.add(name);
            }
        }
    }

    private static void collectMetaData(AxmlParser.Element parent, Bundle into) {
        List<AxmlParser.Element> declarations = parent.children("meta-data");
        for (int i = 0; i < declarations.size(); i++) {
            AxmlParser.Element declaration = declarations.get(i);
            String name = declaration.string("name");
            if (name == null) {
                continue;
            }
            AxmlParser.Attribute value = declaration.attribute("value");
            AxmlParser.Attribute resource = declaration.attribute("resource");
            if (value != null) {
                putValue(into, name, value);
            } else if (resource != null) {
                // A resource reference: keep the id, which is what the guest's resources expect.
                into.putInt(name, resource.data);
            }
        }
    }

    private static void putValue(Bundle into, String name, AxmlParser.Attribute value) {
        if (value.string != null) {
            into.putString(name, value.string);
        } else if (value.type == AxmlParser.TYPE_INT_BOOLEAN) {
            into.putBoolean(name, value.data != 0);
        } else if (value.type == AxmlParser.TYPE_INT_DEC || value.type == AxmlParser.TYPE_INT_HEX) {
            into.putInt(name, value.data);
        } else if (value.type == AxmlParser.TYPE_REFERENCE) {
            into.putInt(name, value.data);
        }
    }

    /** Expands the {@code .Main} and {@code Main} shorthand the manifest allows. */
    static String qualify(String packageName, String className) {
        if (className == null || className.isEmpty()) {
            return null;
        }
        if (className.startsWith(".")) {
            return packageName + className;
        }
        if (className.indexOf('.') < 0) {
            return packageName + "." + className;
        }
        return className;
    }

    public String packageName() {
        return packageName;
    }

    public int targetSdk() {
        return targetSdk;
    }

    /** {@code android:usesCleartextTraffic}, or {@code null} when the manifest omits it. */
    public Boolean usesCleartextTraffic() {
        return usesCleartextTraffic;
    }

    /** {@code android:requestLegacyExternalStorage}, or {@code null} when it is omitted. */
    public Boolean requestLegacyExternalStorage() {
        return requestLegacyExternalStorage;
    }

    /** {@code android:extractNativeLibs}, or {@code null} when it is omitted. */
    public Boolean extractNativeLibs() {
        return extractNativeLibs;
    }

    public Bundle applicationMetaData() {
        return applicationMetaData;
    }

    public Map<String, Activity> activities() {
        return activities;
    }

    /** The declaration for a fully-qualified activity class, or {@code null}. */
    public Activity activity(String className) {
        if (className == null) {
            return null;
        }
        Activity found = activities.get(className);
        if (found != null) {
            return found;
        }
        return activities.get(qualify(packageName, className));
    }

    /** The first declared launcher activity, or {@code null}. */
    public Activity launcher() {
        for (Activity activity : activities.values()) {
            if (activity.isLauncher()) {
                return activity;
            }
        }
        return null;
    }

    /** The library name this app's {@code NativeActivity} should load, or {@code null}. */
    public String nativeLibraryName(String activityClassName) {
        Activity activity = activity(activityClassName);
        if (activity == null || !activity.metaData.containsKey(META_DATA_LIB_NAME)) {
            return null;
        }
        return activity.metaData.getString(META_DATA_LIB_NAME);
    }
}
