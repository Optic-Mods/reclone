#!/bin/sh
# Static verification for ReClone.
#
# There is no Android SDK/JDK toolchain in this environment, so this script is the
# local gate: it checks what a compiler would otherwise catch first -- malformed XML,
# dangling resource references, broken AIDL declarations, manifest entries without a
# class, placeholder code and generated virtual components that drift from their
# generated manifest.
#
# Usage: sh tools/verify_static.sh
set -u

ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cd "$ROOT" || exit 1

FAILURES=0
CHECKS=0

pass() { CHECKS=$((CHECKS + 1)); }
fail() {
    CHECKS=$((CHECKS + 1))
    FAILURES=$((FAILURES + 1))
    printf 'FAIL  %s\n' "$1"
}
info() { printf '      %s\n' "$1"; }

# ---------------------------------------------------------------- XML well-formed
check_xml() {
    printf '== XML well-formedness\n'
    python3 - "$ROOT" <<'PY'
import os
import sys
import xml.etree.ElementTree as ET

SKIP = {'.git', 'build', '.gradle', '.idea', 'reference', 'uploads', '.base', '.polydev'}
root = sys.argv[1]
targets = []
for base, dirs, files in os.walk(root):
    dirs[:] = [d for d in dirs if d not in SKIP]
    for name in files:
        if name.endswith('.xml'):
            targets.append(os.path.join(base, name))

bad = 0
for path in sorted(targets):
    try:
        ET.parse(path)
    except Exception as error:  # noqa: BLE001 - report every malformed file
        print('FAIL  malformed XML: %s (%s)' % (os.path.relpath(path, root), error))
        bad += 1
print('      parsed %d XML files' % len(targets))
sys.exit(1 if bad else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'malformed XML resources'; fi
}

# ------------------------------------------------------- resource reference graph
check_resources() {
    printf '== Resource references\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys
import xml.etree.ElementTree as ET

SKIP = {'.git', 'build', '.gradle', '.idea', 'reference', 'uploads', '.base', '.polydev'}
root = sys.argv[1]
modules = []
for entry in sorted(os.listdir(root)):
    if entry in SKIP or not os.path.isdir(os.path.join(root, entry)):
        continue
    res = os.path.join(root, entry, 'src', 'main', 'res')
    if os.path.isdir(res):
        modules.append(res)

known = set()
for res in modules:
    for base, _dirs, files in os.walk(res):
        folder = os.path.basename(base)
        kind = folder.split('-', 1)[0]
        for name in files:
            stem = name.split('.', 1)[0]
            if kind == 'values':
                try:
                    tree = ET.parse(os.path.join(base, name))
                except Exception:
                    continue
                for node in tree.getroot():
                    tag = node.tag.split(':', 1)[-1]
                    if tag in ('string', 'color', 'style', 'dimen', 'integer', 'bool', 'array'):
                        attr = node.attrib.get('name')
                        if attr:
                            known.add('%s/%s' % (tag, attr))
            elif kind in ('drawable', 'menu', 'layout', 'xml', 'anim', 'animator'):
                known.add('%s/%s' % (kind, stem))
            elif kind.startswith('mipmap'):
                known.add('mipmap/%s' % stem)

external_prefixes = ('android/', 'androidx/', 'mtrl_', 'abc_', 'design_', 'material_')
external_styles = {
    'Theme.MaterialComponents.Light.NoActionBar',
    'Widget.MaterialComponents.Button',
    'Widget.MaterialComponents.Button.OutlinedButton',
    'Widget.MaterialComponents.Button.TextButton',
    'Widget.MaterialComponents.Button.Icon',
    'Widget.Material3.CompoundButton.MaterialSwitch',
    'Widget.AppCompat.CompoundButton.Switch',
}
# Library-provided resources that this project legitimately references.
external_resources = {
    'string/appbar_scrolling_view_behavior',
}

reference = re.compile(
    r'@(?:\+)?(string|color|style|dimen|integer|bool|array|drawable|layout|menu|mipmap|xml)/'
    r'([A-Za-z0-9_.]+)'
)

problems = []
for module in sorted(os.listdir(root)):
    src = os.path.join(root, module, 'src', 'main')
    if module in SKIP or not os.path.isdir(src):
        continue
    for base, dirs, files in os.walk(src):
        dirs[:] = [d for d in dirs if d not in ('build',)]
        for name in files:
            if not name.endswith(('.xml', '.java', '.kt')):
                continue
            path = os.path.join(base, name)
            try:
                text = open(path, encoding='utf-8').read()
            except OSError:
                continue
            for kind, value in reference.findall(text):
                key = '%s/%s' % (kind, value)
                if key in known or key in external_resources:
                    continue
                if kind == 'style' and value in external_styles:
                    continue
                if value.startswith(external_prefixes):
                    continue
                line = text[: text.find(value)].count('\n') + 1
                problems.append(
                    '%s:%d unknown @%s/%s' % (os.path.relpath(path, root), line, kind, value)
                )

if problems:
    for problem in sorted(set(problems)):
        print('FAIL  ' + problem)
    sys.exit(1)
print('      %d resource names known, no dangling references' % len(known))
PY
    if [ $? -eq 0 ]; then pass; else fail 'dangling resource references'; fi
}

# -------------------------------------------------------------------- AIDL sanity
check_aidl() {
    printf '== AIDL declarations\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys

SKIP = {'.git', 'build', '.gradle', '.idea', 'reference', 'uploads', '.base', '.polydev'}
root = sys.argv[1]
problems = []
count = 0
decl = re.compile(r'^(?:oneway\s+)?(?:interface|parcelable)\s+([A-Za-z0-9_]+)')
aidl_roots = []
for entry in sorted(os.listdir(root)):
    if entry in SKIP:
        continue
    candidate = os.path.join(root, entry, 'src', 'main', 'aidl')
    if os.path.isdir(candidate):
        aidl_roots.append(candidate)
for base, dirs, files in os.walk(root):
    dirs[:] = [d for d in dirs if d not in SKIP]
    for name in files:
        if not name.endswith('.aidl'):
            continue
        count += 1
        path = os.path.join(base, name)
        rel = os.path.relpath(path, root)
        text = open(path, encoding='utf-8').read()
        lines = [line.strip() for line in text.splitlines()]
        if not any(line.startswith('package ') and line.endswith(';') for line in lines):
            problems.append('%s: missing package declaration' % rel)
        declared = [decl.match(line) for line in lines]
        names = [match.group(1) for match in declared if match]
        if not names:
            problems.append('%s: missing interface/parcelable declaration' % rel)
        elif name[:-5] != names[0]:
            problems.append(
                '%s: file is named %s but declares %s' % (rel, name[:-5], names[0])
            )
        # Imported types must reference a sibling .aidl file in any module's aidl source set.
        for line in lines:
            if not line.startswith('import '):
                continue
            imported = line[len('import '):].rstrip(';').strip()
            matches = []
            for aidl_root in aidl_roots:
                candidate = os.path.join(aidl_root, *imported.split('.')) + '.aidl'
                if os.path.isfile(candidate):
                    matches.append(candidate)
            if not matches:
                problems.append('%s: import %s has no AIDL source' % (rel, imported))
for problem in problems:
    print('FAIL  ' + problem)
if count == 0:
    print('FAIL  no AIDL files found')
print('      %d AIDL files checked' % count)
sys.exit(1 if (problems or count == 0) else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'AIDL declarations'; fi
}

# ------------------------------------------------- generated virtual component sync
check_virtual_components() {
    printf '== Virtual component consistency\n'
    module='virtual-components'
    if [ ! -d "$module" ]; then
        info 'module not present yet; skipping'
        return
    fi
    python3 - "$ROOT/$module" <<'PY'
import os
import re
import sys
import xml.etree.ElementTree as ET

module = sys.argv[1]
gradle = os.path.join(module, 'build.gradle')
if not os.path.isfile(gradle):
    print('FAIL  virtual-components/build.gradle missing')
    sys.exit(1)

source = open(gradle, encoding='utf-8').read()
manifest_match = re.search(r'manifest\.srcFile\s*[= ]\s*[^\n]+', source)
java_match = re.search(r'java\.srcDir\s*[^\n]+', source)
if not manifest_match or not java_match:
    print('FAIL  build.gradle does not register the generated manifest and java source dir')
    sys.exit(1)

manifest = os.path.join(module, 'build', 'generated', 'virtualComponents', 'AndroidManifest.xml')
java_dir = os.path.join(module, 'build', 'generated', 'virtualComponents', 'java', 'io',
                        'reclone', 'engine', 'components', 'stub')
if not (os.path.isfile(manifest) and os.path.isdir(java_dir)):
    # Generation runs at configuration time in Gradle; outside Gradle we only assert the wiring.
    print('      generated output not present (Gradle not run); wiring verified')
    sys.exit(0)

ns = '{http://schemas.android.com/apk/res/android}'
tree = ET.parse(manifest)
declared = {}
for tag in ('activity', 'service', 'provider', 'receiver'):
    for node in tree.getroot().iter(tag):
        name = node.attrib.get(ns + 'name')
        if name:
            declared[name.rsplit('.', 1)[-1]] = node

implemented = {name[:-5] for name in os.listdir(java_dir) if name.endswith('.java')}
missing = sorted(set(declared) - implemented)
extra = sorted(implemented - set(declared))

for name in missing:
    print('FAIL  declared in manifest but not generated: %s' % name)
for name in extra:
    print('FAIL  generated but not declared in manifest: %s' % name)

processes = set()
for name, node in declared.items():
    process = node.attrib.get(ns + 'process')
    if not process:
        print('FAIL  %s has no android:process; virtual apps would run in the host process' % name)
    else:
        processes.add(process)
    exported = node.attrib.get(ns + 'exported')
    if exported != 'false':
        print('FAIL  %s must be android:exported="false"' % name)

if not declared:
    print('FAIL  generated manifest declares no components')
    sys.exit(1)
print('      %d components, %d guest processes' % (len(declared), len(processes)))
sys.exit(1 if (missing or extra) else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'generated components out of sync with manifest'; fi
}

# ---------------------------------------------------------------- source hygiene
check_sources() {
    printf '== Source hygiene\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys

SKIP = {'.git', 'build', '.gradle', '.idea', 'reference', 'uploads', '.base', '.polydev'}
root = sys.argv[1]

classes = set()
declared_type = re.compile(
    r'^\s*(?:@\w+(?:\([^)]*\))?\s*)*'
    r'(?:(?:public|internal|private|protected|open|abstract|final|sealed|data|enum|annotation)\s+)*'
    r'(?:class|interface|object)\s+([A-Za-z0-9_]+)',
    re.MULTILINE,
)
for base, dirs, files in os.walk(root):
    dirs[:] = [d for d in dirs if d not in SKIP]
    for name in files:
        if not name.endswith(('.java', '.kt')):
            continue
        try:
            text = open(os.path.join(base, name), encoding='utf-8').read()
        except OSError:
            continue
        for match in declared_type.finditer(text):
            classes.add(match.group(1))

# Full class names for generated stubs are not on disk until Gradle runs; the
# generator writes them into the components module, so match those by convention.
problems = []
for base, dirs, files in os.walk(root):
    dirs[:] = [d for d in dirs if d not in SKIP]
    for name in files:
        if name != 'AndroidManifest.xml':
            continue
        path = os.path.join(base, name)
        rel = os.path.relpath(path, root)
        text = open(path, encoding='utf-8').read()
        # <uses-permission> carries android:name but names a permission, not a class; the
        # engine declares ~250 of them, so they must not be scanned as component references.
        text = re.sub(r'<uses-permission\b[^>]*>', '', text, flags=re.S)
        namespace = None
        module_dir = os.path.dirname(path)
        while module_dir != root and not os.path.isfile(os.path.join(module_dir, 'build.gradle')):
            module_dir = os.path.dirname(module_dir)
        gradle = os.path.join(module_dir, 'build.gradle')
        if os.path.isfile(gradle):
            match = re.search(r"namespace\s+['\"]([^'\"]+)['\"]", open(gradle, encoding='utf-8').read())
            if match:
                namespace = match.group(1)
        for match in re.finditer(r'android:name="([A-Za-z0-9_.]+)"', text):
            value = match.group(1)
            if value.startswith('android.'):
                continue
            if value.startswith('.'):
                if namespace is None:
                    problems.append('%s: relative class %s without a namespace' % (rel, value))
                    continue
                value = namespace + value
            short = value.rsplit('.', 1)[-1]
            if short in classes:
                continue
            if rel.startswith('virtual-components') and ('GuestProxy' in short or 'GuestBootstrap' in short):
                continue
            problems.append('%s: android:name="%s" has no class' % (rel, value))
for problem in problems:
    print('FAIL  ' + problem)
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'manifest references missing classes'; fi

    if grep -rIl -e '^<<<<<<<' -e '^>>>>>>>' --include='*.kt' --include='*.java' --include='*.xml' . \
        --exclude-dir=reference --exclude-dir=.base --exclude-dir=.polydev 2>/dev/null | grep -q .; then
        fail 'merge conflict markers present'
    else
        pass
    fi
    if grep -rIn -e 'TODO: implement' -e 'NotImplementedError' --include='*.kt' --include='*.java' . \
        --exclude-dir=reference --exclude-dir=.base --exclude-dir=.polydev 2>/dev/null | grep -q .; then
        fail 'placeholder implementations found'
    else
        pass
    fi
    # The engine must never install an uncaught-exception handler: guest processes run a
    # virtualized app that may set its own, and replacing it would break that app's crash
    # reporting. Errors are captured by try/catch and written to the diagnostics log instead.
    if grep -rIn 'setDefaultUncaughtExceptionHandler' reclone/src 2>/dev/null | grep -q .; then
        fail 'engine installs an uncaught-exception handler (forbidden in guest processes)'
    else
        pass
    fi
}

# ------------------------------------------------------------ native core (JNI + CMake)
check_native() {
    printf '== Native core\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys

root = sys.argv[1]
problems = []

module = os.path.join(root, 'reclone')
java_path = os.path.join(module, 'src', 'main', 'java', 'io', 'reclone', 'engine',
                         'nativebridge', 'NativeCore.java')
jni_path = os.path.join(module, 'src', 'main', 'cpp', 'JniBridge.cpp')
cmake_path = os.path.join(module, 'src', 'main', 'cpp', 'CMakeLists.txt')
gradle_path = os.path.join(module, 'build.gradle')

if not os.path.isfile(java_path):
    problems.append('NativeCore.java is missing')
if not os.path.isfile(jni_path):
    problems.append('JniBridge.cpp is missing')
if not os.path.isfile(cmake_path):
    problems.append('CMakeLists.txt is missing')

if not problems:
    java = open(java_path, encoding='utf-8').read()
    jni = open(jni_path, encoding='utf-8').read()
    cmake = open(cmake_path, encoding='utf-8').read()
    gradle = open(gradle_path, encoding='utf-8').read()

    declared = re.findall(
        r'native\s+[A-Za-z0-9_.<>\[\]]+\s+([A-Za-z0-9_]+)\s*\([^;]*\)\s*;', java)
    registered = set(re.findall(r'\{"([A-Za-z0-9_]+)"\s*,', jni))
    for name in declared:
        if name not in registered:
            problems.append('native method %s has no JNI registration in JniBridge.cpp' % name)
    for name in registered:
        if name not in declared:
            problems.append('JNI registration %s has no native declaration in NativeCore.java' % name)

    if 'JNI_OnLoad' not in jni:
        problems.append('JniBridge.cpp has no JNI_OnLoad')

    load = re.search(r'System\.loadLibrary\("([A-Za-z0-9_]+)"\)', java)
    if not load:
        problems.append('NativeCore.java does not load a native library')
    elif ('add_library(%s SHARED' % load.group(1)) not in cmake:
        problems.append('CMake has no shared target named %s' % load.group(1))

    sources = re.findall(r'^\s{4}([A-Za-z0-9_]+\.cpp)\s*$', cmake, re.MULTILINE)
    if not sources:
        problems.append('CMakeLists.txt lists no .cpp sources')
    for source in sources:
        if not os.path.isfile(os.path.join(module, 'src', 'main', 'cpp', source)):
            problems.append('CMake source %s does not exist' % source)

    abi_filters = set(re.findall(r"abiFilters\s+([^\n]+)", gradle))
    if not abi_filters:
        problems.append('reclone/build.gradle declares no abiFilters')
    else:
        listed = set(re.findall(r"'([a-z0-9_-]+)'", ' '.join(abi_filters)))
        dobby_root = os.path.join(module, 'src', 'main', 'cpp', 'third_party', 'dobby')
        available = {d for d in os.listdir(dobby_root)
                     if os.path.isfile(os.path.join(dobby_root, d, 'libdobby.a'))} \
            if os.path.isdir(dobby_root) else set()
        for abi in sorted(listed - available):
            problems.append('abiFilters lists %s but no Dobby prebuilt exists for it' % abi)
        for abi in sorted(available - listed):
            problems.append('Dobby prebuilt for %s is not in abiFilters' % abi)

    # Every C++ translation unit must include its own header's declarations rather than
    # declaring JNI entry points ad hoc.
    cpp_dir = os.path.join(module, 'src', 'main', 'cpp')
    for name in sorted(os.listdir(cpp_dir)):
        if not name.endswith('.cpp'):
            continue
        text = open(os.path.join(cpp_dir, name), encoding='utf-8').read()
        if 'JNIEXPORT' in text and name != 'JniBridge.cpp':
            problems.append('%s exports JNI symbols; keep JNI entry points in JniBridge.cpp' % name)

for problem in problems:
    print('FAIL  ' + problem)
print('      %d native checks' % (6 if not problems else 6))
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'native core inconsistency'; fi
}

check_permissions() {
    printf '== Permission surface\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys
import xml.etree.ElementTree as ET

root = sys.argv[1]
NS = '{http://schemas.android.com/apk/res/android}'

manifest = os.path.join(root, 'reclone/src/main/AndroidManifest.xml')
reference = os.path.join(root, 'reference/NewBlackbox/Bcore/src/main/AndroidManifest.xml')

problems = []


def permissions_of(path):
    tree = ET.parse(path)
    out = []
    for element in tree.getroot().findall('uses-permission'):
        name = element.get(NS + 'name')
        if name:
            out.append(name.strip())
    return out


declared = permissions_of(manifest)

seen = set()
for name in declared:
    if name in seen:
        problems.append('duplicate uses-permission: %s' % name)
    seen.add(name)

# The engine can only delegate a permission the host declares, so the manifest must cover
# everything the reference engine exposes. A missing entry fails silently at runtime (the
# guest is simply denied forever), which is exactly the kind of bug this check must catch.
if os.path.isfile(reference):
    for name in permissions_of(reference):
        if name not in seen:
            problems.append('reference permission not declared: %s' % name)
else:
    print('      reference manifest absent; drift check skipped')

# Every permission the hooks reason about must also be declared, or the hook answers a
# question the platform will never let the host exercise.
engine_dir = os.path.join(root, 'reclone/src/main/java/io/reclone/engine')
pattern = re.compile(r'"(android\.permission\.[A-Z0-9_]+)"')
for dirpath, _, filenames in os.walk(engine_dir):
    for filename in filenames:
        if not filename.endswith(('.java', '.kt')):
            continue
        path = os.path.join(dirpath, filename)
        try:
            text = open(path, encoding='utf-8', errors='replace').read()
        except OSError:
            continue
        for match in pattern.findall(text):
            if match not in seen:
                problems.append('%s references undeclared %s'
                                % (os.path.relpath(path, root), match))

for problem in problems:
    print('FAIL  ' + problem)
print('      %d permissions declared, %d problem(s)' % (len(seen), len(problems)))
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'permission manifest is incomplete'; fi
}

check_cpp_symbols() {
    printf '== Native symbol references\n'
    python3 "$ROOT/tools/check_cpp_symbols.py"
    if [ $? -eq 0 ]; then pass; else fail 'native code uses an undeclared identifier'; fi
}

check_readonly_apk() {
    printf '== Virtual APK loadability\n'
    local installer="$ROOT/reclone/src/main/java/io/reclone/engine/install/VirtualPackageInstaller.java"
    local runtime="$ROOT/reclone/src/main/java/io/reclone/engine/runtime/guest/GuestRuntime.java"
    local problems=0
    # ART refuses to open a dex from a writable file. Nothing catches that on the JVM, so the
    # invariant is enforced here instead of by a unit test.
    if ! grep -q 'getApkFile().setReadOnly()' "$installer"; then
        printf 'FAIL  the installer must mark the copied APK read-only\n'
        problems=1
    fi
    if ! grep -q 'setReadOnly()' "$runtime"; then
        printf 'FAIL  the guest must repair a writable APK before loading it\n'
        problems=1
    fi
    if [ $problems -eq 0 ]; then
        printf '      APK is read-only before the guest loader opens it\n'
        pass
    else
        fail 'the virtual APK can reach the guest loader writable'
    fi
}

# ------------------------------------------------------------- ABI target consistency
check_abi_targets() {
    printf '== ABI targets\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys

root = sys.argv[1]
engine = os.path.join(root, 'reclone', 'build.gradle')
app = os.path.join(root, 'app', 'build.gradle')
problems = []


def filters(path):
    """abiFilters lists declared in a build file, as a flat set of ABI names."""
    if not os.path.isfile(path):
        return set()
    with open(path, 'r', encoding='utf-8') as handle:
        text = handle.read()
    found = set()
    for line in re.findall(r'abiFilters\s+([^\n]+)', text):
        found.update(re.findall(r"'([a-z0-9_-]+)'", line))
    return found


engine_abis = filters(engine)
app_abis = filters(app)
# The engine's native core only exists for these; anything else cannot run a guest.
expected = {'arm64-v8a', 'armeabi-v7a'}

if not engine_abis:
    problems.append('reclone/build.gradle declares no abiFilters')
elif engine_abis != expected:
    problems.append('reclone abiFilters is %s, expected %s'
                    % (sorted(engine_abis), sorted(expected)))

if not app_abis:
    problems.append('app/build.gradle declares no abiFilters: the APK would ship every ABI '
                    'a dependency bundles')
elif app_abis != engine_abis:
    problems.append('app abiFilters %s differ from the engine %s'
                    % (sorted(app_abis), sorted(engine_abis)))

# The runtime filters device ABIs against this list, so it must match the build filters.
if os.path.isfile(engine):
    with open(engine, 'r', encoding='utf-8') as handle:
        match = re.search(
            r"buildConfigField\s+'String'\s*,\s*'SUPPORTED_ABIS'\s*,\s*'?\"([^\"]*)\"'?",
            handle.read())
    if not match:
        problems.append('reclone/build.gradle has no SUPPORTED_ABIS buildConfigField')
    else:
        declared = set(part for part in match.group(1).split(',') if part)
        if declared != engine_abis:
            problems.append('SUPPORTED_ABIS %s differs from abiFilters %s'
                            % (sorted(declared), sorted(engine_abis)))

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      app and engine target %s' % ', '.join(sorted(engine_abis)))
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'ABI targets disagree'; fi
}

printf 'ReClone static verification\n\n'
check_xml
check_resources
check_aidl
check_virtual_components
check_native
check_abi_targets
check_cpp_symbols
check_readonly_apk
check_sources
check_permissions

printf '\n%d checks, %d failure(s)\n' "$CHECKS" "$FAILURES"
[ "$FAILURES" -eq 0 ]
