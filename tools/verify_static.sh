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
                        'reclone', 'virtual', 'components')
if not (os.path.isfile(manifest) and os.path.isdir(java_dir)):
    # Generation runs at configuration time in Gradle; outside Gradle we only assert the wiring.
    print('      generated output not present (Gradle not run); wiring verified')
    sys.exit(0)

problems = []
ns = '{http://schemas.android.com/apk/res/android}'
tree = ET.parse(manifest)
declared = {}
by_type = {}
for tag in ('activity', 'service', 'provider', 'receiver'):
    for node in tree.getroot().iter(tag):
        name = node.attrib.get(ns + 'name')
        if name:
            short = name.rsplit('.', 1)[-1]
            declared[short] = node
            by_type.setdefault(tag, []).append(short)

implemented = {name[:-5] for name in os.listdir(java_dir) if name.endswith('.java')}
missing = sorted(set(declared) - implemented)
extra = sorted(implemented - set(declared))

for name in missing:
    problems.append('declared in manifest but not generated: %s' % name)
for name in extra:
    problems.append('generated but not declared in manifest: %s' % name)

# One pool per component type. The engine addresses a slot's proxies by name
# (GuestProxyActivity<N> and friends), so a type that is short of slots is a
# ClassNotFoundException waiting for the slot that is missing.
MIN_SLOTS = 20
prefixes = {'activity': 'GuestProxyActivity', 'service': 'GuestProxyService',
            'provider': 'GuestProxyProvider', 'receiver': 'GuestProxyReceiver'}
slots = set()
for tag, prefix in prefixes.items():
    names = by_type.get(tag, [])
    if len(names) < MIN_SLOTS:
        problems.append('only %d %s component(s); at least %d slots are required'
                        % (len(names), tag, MIN_SLOTS))
    for name in names:
        index = name[len(prefix):]
        if not name.startswith(prefix) or not index.isdigit():
            problems.append('%s does not follow the %s<N> naming the catalog addresses'
                            % (name, prefix))
            continue
        slots.add(int(index))

for index in sorted(slots):
    for tag, prefix in prefixes.items():
        if '%s%d' % (prefix, index) not in declared:
            problems.append('slot %d has no %s (%s%d)' % (index, tag, prefix, index))

if sorted(slots) != list(range(len(slots))):
    problems.append('slot indexes are not contiguous: %s' % sorted(slots))

sizes = {tag: len(by_type.get(tag, [])) for tag in prefixes}
if len(set(sizes.values())) > 1:
    problems.append('component types have different pool sizes: %s' % sizes)

# The engine reads its pool size from the same Gradle property, and BuildConfig carries it into
# VirtualComponentCatalog.slotCount. A mismatch means the engine will ask for a proxy that was
# never generated, so it is checked here rather than discovered on a device.
properties = os.path.join(os.path.dirname(module), 'gradle.properties')
if os.path.isfile(properties):
    match = re.search(r'^virtualSlotCount\s*=\s*(\d+)',
                      open(properties, encoding='utf-8').read(), re.M)
    if match and int(match.group(1)) != len(slots):
        problems.append('generated %d slots but gradle.properties says virtualSlotCount=%s'
                        % (len(slots), match.group(1)))

processes = set()
for name, node in declared.items():
    process = node.attrib.get(ns + 'process')
    if not process:
        problems.append('%s has no android:process; virtual apps would run in the host process'
                        % name)
    else:
        processes.add(process)
    exported = node.attrib.get(ns + 'exported')
    if exported != 'false':
        problems.append('%s must be android:exported="false"' % name)

if not declared:
    print('FAIL  generated manifest declares no components')
    sys.exit(1)

for problem in problems:
    print('FAIL  ' + problem)
if not problems:
    print('      %d components, %d guest processes, %d slots per type'
          % (len(declared), len(processes), len(slots)))
sys.exit(1 if problems else 0)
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
    # Natives bound by their conventional symbol name instead of the RegisterNatives table.
    # nativeRegisterNatives itself has to be one of them: it is what performs the registration.
    symbol_bound = set(re.findall(
        r'Java_io_reclone_engine_nativebridge_NativeCore_([A-Za-z0-9_]+)\s*\(', jni))
    for name in declared:
        if name not in registered and name not in symbol_bound:
            problems.append('native method %s has no JNI registration in JniBridge.cpp' % name)
    for name in registered | symbol_bound:
        if name not in declared:
            problems.append('JNI binding %s has no native declaration in NativeCore.java' % name)

    if 'JNI_OnLoad' not in jni:
        problems.append('JniBridge.cpp has no JNI_OnLoad')
    else:
        # JNI_OnLoad must always accept the library. Returning JNI_ERR makes ART reject the whole
        # .so ("UnsatisfiedLinkError: JNI_ERR returned from JNI_OnLoad in .../libreclone.so"), which
        # took the hidden-API exemption, the libc IO hooks and the nativeLoad redirect down
        # together. Registration is a separate step whose result NativeCore reports.
        onload = re.search(r'JNI_OnLoad\s*\(\s*JavaVM[^)]*\)\s*\{(.*?)\n\}', jni, re.DOTALL)
        if onload and 'JNI_ERR' in onload.group(1):
            problems.append('JNI_OnLoad can return JNI_ERR, which rejects the whole library')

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

    # Symbol resolution must stay on Bcore's path. DobbySymbolResolver used to hand back an
    # address that crashed the guest with SEGV_MAPERR on its first call.
    hook = open(os.path.join(cpp_dir, 'HookEngine.cpp'), encoding='utf-8').read()
    if re.search(r'DobbySymbolResolver\s*\(', hook) is not None:
        problems.append('HookEngine.cpp still calls DobbySymbolResolver')
    if 'SandHook::ElfImg' not in hook or 'getSymbAddress' not in hook:
        problems.append('HookEngine.cpp does not resolve libart symbols through SandHook ElfImg')
    if 'xdl_sym' not in hook:
        problems.append('HookEngine.cpp does not use xdl for loaded-library symbols')

    vendored = [
        'third_party/sandhook/elf_util.h',
        'third_party/sandhook/elf_util.cpp',
        'third_party/xdl/xdl.h',
        'third_party/xdl/xdl.c',
        'third_party/xdl/xdl_iterate.c',
        'third_party/xdl/xdl_linker.c',
        'third_party/xdl/xdl_lzma.c',
        'third_party/xdl/xdl_util.c',
    ]
    for rel in vendored:
        if not os.path.isfile(os.path.join(cpp_dir, rel)):
            problems.append('vendored Bcore source %s is missing' % rel)
    compiled = [rel for rel in vendored if rel.endswith(('.cpp', '.c'))]
    for rel in compiled:
        if rel not in cmake:
            problems.append('CMakeLists.txt does not compile %s' % rel)
    if re.search(r'target_link_libraries\([^)]*\bz\b', cmake, re.DOTALL) is None:
        problems.append('CMakeLists.txt does not link z for vendored xdl')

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
    # invariant is enforced here instead of by a unit test. `copyApk()` is the one place that
    # writes an APK (base and splits), and the base copy must go through it.
    if ! grep -q 'setReadOnly()' "$installer"; then
        printf 'FAIL  the installer must mark the copied APK read-only\n'
        problems=1
    fi
    if ! grep -q 'copyApk(sourceApk, layout.getApkFile())' "$installer"; then
        printf 'FAIL  the base APK must be copied through the read-only copy helper\n'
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

check_launch_ids() {
    printf '== Guest slot identity\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys

root = sys.argv[1]
problems = []


def read(rel):
    with open(os.path.join(root, rel), encoding='utf-8') as handle:
        return handle.read()


sources = []
for directory in ('reclone/src/main/java', 'app/src/main/java'):
    for base, _, files in os.walk(os.path.join(root, directory)):
        for name in files:
            if name.endswith(('.java', '.kt')):
                sources.append(os.path.join(base, name))

# A guest has exactly one identity: the component-pool index (the :guestN number). The host used
# to mint a second, 1-based id while the guest reported the 0-based index, so no registration ever
# matched and every launch waited the full timeout for a runtime that had in fact booted.
for path in sources:
    with open(path, encoding='utf-8') as handle:
        if 'allocateSlot(' in handle.read():
            problems.append('%s still calls EngineBinderRegistry.allocateSlot()'
                            % os.path.relpath(path, root))

registry = read('reclone/src/main/java/io/reclone/engine/ipc/EngineBinderRegistry.kt')
if 'fun expectGuest(' not in registry:
    problems.append('EngineBinderRegistry has no expectGuest(): slot ids must be the pool index')
if 'nextSlot' in registry:
    problems.append('EngineBinderRegistry still keeps its own 1-based slot counter')

service = read('reclone/src/main/java/io/reclone/engine/runtime/GuestProcessService.kt')
if re.search(r'slotId\s*<=\s*0', service):
    problems.append('GuestProcessService rejects slot 0; pool indexes are 0-based')

# The guest half of the same rule. registerGuest() answers with the slot id it registered, and 0 is
# a real answer: a "> 0" test told the guest in :guest0 that the host had refused it, so it unbound
# from the engine service it had just registered with, dropped its host handle and never reported
# its launch result — the host then saw the guest die right after attaching.
framework = read('reclone/src/main/java/io/reclone/engine/runtime/GuestFramework.kt')
if re.search(r'if\s*\(\s*slot\s*>\s*0\s*\)', framework):
    problems.append('GuestFramework treats slot 0 as a rejected registration')
if not re.search(r'if\s*\(\s*slot\s*>=\s*0\s*\)', framework):
    problems.append('GuestFramework does not accept the slot id registerGuest() returned')

allocator = read('reclone/src/main/java/io/reclone/engine/process/BinderProcessAllocator.kt')
if 'expectGuest(index' not in allocator:
    problems.append('BinderProcessAllocator does not register the pool index as the slot id')

contract = read('reclone/src/main/java/io/reclone/engine/runtime/GuestProcessContract.kt')
if 'putExtra(EXTRA_SLOT_INDEX, spec.slot)' not in contract:
    problems.append('GuestProcessContract does not send the slot index to the guest')

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      one slot id: the component-pool index')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'guest slot identity is inconsistent'; fi
}

check_storage_layout() {
    printf '== Virtual storage layout\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys

root = sys.argv[1]
problems = []


def read(rel):
    with open(os.path.join(root, rel), encoding='utf-8') as handle:
        return handle.read()


# Only the migration code may name the pre-rename tree. Any other source file naming it as a path
# means a new install can land in the old layout again.
migration_files = {
    'reclone/src/main/java/io/reclone/engine/install/VirtualPackageLayout.kt',
    'reclone/src/main/java/io/reclone/engine/install/VirtualStorage.kt',
    'reclone/src/main/java/io/reclone/engine/ReCloneEngine.kt',
}

legacy = re.compile(r'blackbox/|/blackbox', re.IGNORECASE)
for directory in ('reclone/src/main/java', 'app/src/main/java'):
    for base, _, files in os.walk(os.path.join(root, directory)):
        for name in files:
            if not name.endswith(('.java', '.kt')):
                continue
            path = os.path.join(base, name)
            relative = os.path.relpath(path, root)
            if relative in migration_files:
                continue
            with open(path, encoding='utf-8') as handle:
                if legacy.search(handle.read()):
                    problems.append('%s builds a legacy blackbox path' % relative)

layout = read('reclone/src/main/java/io/reclone/engine/install/VirtualPackageLayout.kt')
# The guest's own path is preserved below virtual/<uid>/: storage/emulated/<n>/Android/{data,obb}.
for needle in ('STORAGE_DIR', 'EMULATED_DIR', 'externalUserDirFor(', 'externalRules('):
    if needle not in layout:
        problems.append('VirtualPackageLayout lost %s' % needle)
for needle in ('"$ANDROID_DIR/$DATA_DIR/', '"$ANDROID_DIR/$OBB_DIR/'):
    if needle not in layout:
        problems.append('VirtualPackageLayout no longer maps %s' % needle)
if 'emulatedUser' not in layout:
    problems.append('VirtualPackageLayout ignores the emulated user in its paths')

storage = read('reclone/src/main/java/io/reclone/engine/install/VirtualStorage.kt')
if 'emulatedUser = emulatedUserId()' not in storage:
    problems.append('VirtualStorage does not pass the emulated user to the layout')

guest = read('reclone/src/main/java/io/reclone/engine/runtime/guest/GuestRuntime.java')
if 'VirtualPackageLayout.externalRules(' not in guest:
    problems.append('GuestRuntime does not use the single alias table')
# Aliases must stay in that one table; a hardcoded one would drift and write elsewhere.
for alias in ('"/sdcard/Android', '"/mnt/sdcard', '"/storage/self/primary'):
    if alias in guest:
        problems.append('GuestRuntime hardcodes the %s storage alias' % alias)

# The sandbox covers the whole storage root, not only Android/data/<pkg>.
if 'rules[root] = externalUserDir' not in layout:
    problems.append('VirtualPackageLayout no longer maps the storage root itself')
for alias in ('"/sdcard"', '"/mnt/sdcard"', '"/storage/self/primary"',
              '/mnt/user/', '/data/media/'):
    if alias not in layout:
        problems.append('VirtualPackageLayout lost the %s alias' % alias)

for needle in ('prepareExternalSandbox(', 'addHostExternalWhitelists('):
    if needle not in guest:
        problems.append('GuestRuntime no longer sets up the file sandbox (%s)' % needle)

uniformer = read('reclone/src/main/cpp/IOUniformer.cpp')
# Every path-taking libc entry point an app can reach has to be redirected, or a file operation
# escapes the sandbox through a call that was simply not hooked.
for symbol in ('open', 'openat', 'fopen', 'stat', 'lstat', 'fstatat', 'statx', 'access',
               'faccessat', 'readlink', 'readlinkat', 'opendir', 'scandir', 'mkdir',
               'mkdirat', 'rmdir', 'unlink', 'unlinkat', 'remove', 'rename', 'renameat',
               'link', 'linkat', 'symlink', 'symlinkat', 'chmod', 'fchmodat', 'chown',
               'fchownat', 'lchown', 'truncate', 'utimensat', 'creat'):
    if '{"%s",' % symbol not in uniformer:
        problems.append('IOUniformer does not hook %s()' % symbol)

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      whole storage root sandboxed in virtual/<uid>/storage/emulated/<n>')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'virtual storage layout drifted'; fi
}

check_source_syntax() {
    printf '== Source syntax (comments and braces)\n'
    python3 - "$ROOT" <<'PY'
import os
import sys

SKIP = {'.git', 'build', '.gradle', '.idea', 'reference', 'uploads', '.base', '.polydev', 'tmp'}
root = sys.argv[1]
problems = []


def scan(path, relative):
    """Blanks out strings and comments, then checks every brace/comment closes.

    A source file that was cut short or written twice (the build then fails with
    "Unclosed comment" / "Missing '}'" far from the real spot) is caught here instead.

    Kotlin block comments **nest** (unlike C/Java), so a `/*` inside a KDoc — a glob such as
    `docs/*.md` in a comment is enough — opens a second comment that needs its own `*/`.
    That single rule turned one doc line into "Unclosed comment" plus a dozen missing symbols.
    """
    # Kotlin nests block comments, C/Java do not.
    nest = relative.endswith('.kt')
    text = open(path, encoding='utf-8').read()
    i = 0
    line = 1
    n = len(text)
    depth = 0
    comment = 0
    state = 'code'
    opened_at = 0
    while i < n:
        char = text[i]
        if char == '\n':
            line += 1
        if state == 'code':
            if text.startswith('//', i):
                end = text.find('\n', i)
                i = n if end < 0 else end
                continue
            if text.startswith('/*', i):
                state, opened_at, comment = 'block', line, 1
                i += 2
                continue
            if char == '"':
                # Kotlin raw strings: """ ... """
                state, opened_at = ('raw', line) if text.startswith('"""', i) else ('str', line)
                i += 3 if state == 'raw' else 1
                continue
            if char == "'":
                # A Kotlin backticked identifier (`fun `name with 'quotes'``) is not a char
                # literal: skip to the closing backtick and keep going.
                if i > 0 and text[i - 1] == '`':
                    end = text.find('`', i + 1)
                    i = n if end < 0 else end + 1
                    continue
                state, opened_at = 'chr', line
                i += 1
                continue
            if char == '`':
                end = text.find('`', i + 1)
                i = n if end < 0 else end + 1
                continue
            if char == '{':
                depth += 1
            elif char == '}':
                depth -= 1
                if depth < 0:
                    problems.append('%s:%d closes a brace that was never opened'
                                    % (relative, line))
                    return
        elif state == 'block':
            if nest and text.startswith('/*', i):
                comment += 1
                i += 2
                continue
            if text.startswith('*/', i):
                comment -= 1
                i += 2
                if comment == 0:
                    state = 'code'
                continue
        elif state in ('str', 'raw'):
            if text.startswith('${', i) and state == 'str':
                # Template expression: braces inside it are code, not string content.
                brace = 1
                i += 2
                while i < n and brace:
                    if text[i] == '{':
                        brace += 1
                    elif text[i] == '}':
                        brace -= 1
                    elif text[i] == '\n':
                        line += 1
                    i += 1
                continue
            if char == '\\' and state == 'str':
                i += 2
                continue
            if state == 'raw' and text.startswith('"""', i):
                state = 'code'
                i += 3
                continue
            if state == 'str' and char == '"':
                state = 'code'
        elif state == 'chr':
            if char == '\\':
                i += 2
                continue
            if char == "'":
                state = 'code'
        i += 1

    if state == 'block':
        problems.append('%s: comment opened on line %d is never closed'
                        % (relative, opened_at))
    elif state in ('str', 'raw', 'chr'):
        problems.append('%s: %s opened on line %d is never closed'
                        % (relative, state, opened_at))
    elif depth != 0:
        problems.append('%s ends with %d unclosed brace(s)' % (relative, depth))


for project in ('reclone/src', 'app/src'):
    for base, dirs, files in os.walk(os.path.join(root, project)):
        dirs[:] = [d for d in dirs if d not in SKIP]
        for name in files:
            if not name.endswith(('.kt', '.java')):
                continue
            path = os.path.join(base, name)
            scan(path, os.path.relpath(path, root))

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      every source file has balanced comments and braces')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'a source file is truncated or unbalanced'; fi
}

check_guest_application() {
    printf '== Guest application identity\n'
    python3 - "$ROOT" <<'PY'
import os
import sys

root = sys.argv[1]
problems = []

def read(rel):
    path = os.path.join(root, rel)
    try:
        with open(path, encoding='utf-8') as handle:
            return handle.read()
    except OSError:
        problems.append('%s is missing' % rel)
        return ''

guest_dir = os.path.join('reclone', 'src', 'main', 'java', 'io', 'reclone', 'engine', 'runtime', 'guest')
context = read(os.path.join(guest_dir, 'GuestContext.java'))
runtime = read(os.path.join(guest_dir, 'GuestRuntime.java'))
instrumentation = read(os.path.join(guest_dir, 'GuestInstrumentation.java'))

# getApplicationContext() must answer with an Application: libraries cast the result to one.
if 'setGuestApplication' not in context:
    problems.append('GuestContext has no guest Application to answer getApplicationContext() with')
if 'return application != null ? application : this;' not in context:
    problems.append('GuestContext.getApplicationContext() does not return the guest Application')

if 'guestContext.setGuestApplication(application)' not in runtime:
    problems.append('GuestRuntime never registers the guest Application on the context')
if 'mInitialApplication' not in runtime:
    problems.append('GuestRuntime does not bind the guest Application to ActivityThread')

# Activity.getApplication() reads mApplication directly, bypassing the swapped base context.
if '"mApplication"' not in instrumentation:
    problems.append('GuestInstrumentation does not correct Activity.mApplication')

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      guest Application answers getApplicationContext, getApplication and the process')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'the guest Application identity chain is incomplete'; fi
}

check_hidden_api() {
    printf '== Hidden API exemption\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys

root = sys.argv[1]
problems = []


def read(rel):
    with open(os.path.join(root, rel), encoding='utf-8') as handle:
        return handle.read()


bypass = read('reclone/src/main/java/io/reclone/engine/hook/HiddenApiBypass.java')
facade = read('reclone/src/main/java/io/reclone/engine/hook/HiddenApi.java')
runtime = read('reclone/src/main/java/io/reclone/engine/runtime/guest/GuestRuntime.java')
consumer = read('reclone/consumer-rules.pro')

# The mirrors repeat ART's field declarations; losing one makes every derived offset wrong.
for field in ('classLoader', 'componentType', 'dexCache', 'ifTable', 'iFields', 'methods',
              'sFields', 'artFieldOrMethod', 'handleKind'):
    if field not in bypass:
        problems.append('HiddenApiBypass lost the mirror field %r' % field)

for mirror in ('Mirrors.MethodHandleImpl', 'Mirrors.HandleInfo', 'Mirrors.NeverCall'):
    if mirror not in bypass:
        problems.append('HiddenApiBypass is missing %s' % mirror)

# Inside `Mirrors` the nested type named `Class` shadows java.lang.Class, so a bare `Class<...>`
# is "type Class does not take parameters". Every such use has to be fully qualified.
mirrors = bypass[bypass.index('static final class Mirrors {'):]
for match in re.finditer(r'(?<![\w.$])Class\s*[<;]', mirrors):
    line = mirrors.count('\n', 0, match.start()) + 1
    problems.append('Mirrors uses an unqualified Class at mirror line %d; write java.lang.Class'
                    % line)

# The ArtMethod array pointer is a raw address, so its count must be read through the address
# overload; the object+offset form reads from the wrong place without failing.
if 'getIntAt(' not in bypass:
    problems.append('HiddenApiBypass no longer reads the ArtMethod count by address')
if re.search(r'getInt\(\s*methods\s*\)', bypass):
    problems.append('HiddenApiBypass reads the ArtMethod count with getInt(Object, long)')

# Without these keeps R8 reorders the mirrors in release builds and the Unsafe reads crash.
for keep in ('-keep class io.reclone.engine.hook.HiddenApiBypass$Mirrors$* { *; }',
             '-keepclassmembers class io.reclone.engine.hook.HiddenApiBypass$Mirrors$*'):
    if keep not in consumer:
        problems.append('consumer-rules.pro is missing: %s' % keep)

# -dontoptimize/-dontshrink/-dontobfuscate are program-wide switches that take no argument. Given a
# class spec they are a syntax error and R8 refuses to run at all ("Expected char '-'"), failing the
# release build at :app:minifyReleaseWithR8. Per-class protection is -keep, which already disables
# shrinking, optimisation and renaming for the kept members.
for rule_file in ('reclone/consumer-rules.pro', 'app/proguard-rules.pro'):
    try:
        text = read(rule_file)
    except OSError:
        continue
    for number, line in enumerate(text.splitlines(), 1):
        stripped = line.strip()
        if stripped.startswith('#'):
            continue
        match = re.match(r'-(?:dontoptimize|dontshrink|dontobfuscate)\s+\S', stripped)
        if match:
            problems.append('%s:%d: %s takes no argument; use -keep for that class'
                            % (rule_file, number, match.group(0).split()[0]))


# API 30+ is exactly where the native path is a dead end, so Unsafe has to be tried first there.
if 'API_STRIPPED_ART = 30' not in facade:
    problems.append('HiddenApi no longer treats API 30 as the stripped-ART boundary')
if 'attemptUnsafe()' not in facade:
    problems.append('HiddenApi does not use the Unsafe bypass')

# A raw NativeCore call in the guest bypasses the ordering and reports the misleading
# "all exemption paths failed" line even though the Unsafe path would have worked.
if 'HiddenApi.prepareCode()' not in runtime:
    problems.append('GuestRuntime does not apply the exemption through the HiddenApi facade')
if re.search(r'NativeCore\.prepareHiddenApi\(\)', runtime):
    problems.append('GuestRuntime still calls NativeCore.prepareHiddenApi directly')

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      Unsafe bypass first on API 30+, mirrors kept for R8')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'the hidden-API exemption chain regressed'; fi
}

check_guest_lifecycle() {
    printf '== Guest lifecycle and permission requests\n'
    python3 - "$ROOT" <<'PY'
import os
import sys

root = sys.argv[1]
problems = []

def read(rel):
    path = os.path.join(root, rel)
    try:
        with open(path, encoding='utf-8') as handle:
            return handle.read()
    except OSError:
        problems.append('missing file: %s' % rel)
        return ''

instrumentation = read('reclone/src/main/java/io/reclone/engine/runtime/guest/'
                       'GuestInstrumentation.java')
coordinator = read('reclone/src/main/java/io/reclone/engine/launch/LaunchCoordinator.kt')
service = read('reclone/src/main/java/io/reclone/engine/runtime/GuestProcessService.kt')
requests = read('reclone/src/main/java/io/reclone/engine/runtime/guest/'
                'GuestPermissionRequests.java')
atm_hook = read('reclone/src/main/java/io/reclone/engine/hook/hooks/'
                'ActivityTaskManagerHook.java')
am_hook = read('reclone/src/main/java/io/reclone/engine/hook/hooks/ActivityManagerHook.java')

# A running app is not a late launch. sweep() runs from activeSessions(), which the app list
# polls, so treating RUNNING as stale failed and stopped every guest older than the timeout.
# Scoped to the sweep() body: LaunchStage.RUNNING also appears in onGuestDetached(), and matching
# that occurrence would make this check pass while sweep() still killed live apps.
sweep_at = coordinator.find('fun sweep()')
sweep_body = coordinator[sweep_at:sweep_at + 900] if sweep_at >= 0 else ''
if not sweep_body:
    problems.append('LaunchCoordinator has no sweep() to inspect')
elif 'LaunchStage.RUNNING' not in sweep_body:
    problems.append('sweep() no longer exempts RUNNING sessions; polling the app list will '
                    'fail and stop live guests')

# The framework uses the PersistableBundle variants whenever a launch record carries one.
for signature in ('callActivityOnCreate(Activity activity, Bundle icicle,',
                  'callActivityOnPostCreate(Activity activity, Bundle icicle)',
                  'callActivityOnRestoreInstanceState(Activity activity, Bundle state)',
                  'callActivityOnResume(Activity activity)',
                  'callActivityOnStart(Activity activity)',
                  'callActivityOnStop(Activity activity)'):
    if signature not in instrumentation:
        problems.append('GuestInstrumentation does not override %s'
                        % signature.split('(')[0])

# Without a tracked resumed activity there is nowhere to deliver the permission answer.
if 'GuestInstrumentation.currentActivity()' not in requests:
    problems.append('GuestPermissionRequests does not target the resumed activity')

if 'GuestPermissionRequests.deliver' not in service:
    problems.append('the guest never delivers a permission result to the activity')

if 'GuestPermissionRequests.setSink' not in service:
    problems.append('the guest never installs the permission channel to the host')

for name, text in (('ActivityTaskManagerHook', atm_hook), ('ActivityManagerHook', am_hook)):
    if 'GuestPermissionRequests.tryHandle' not in text:
        problems.append('%s lets requestPermissions reach the platform, which crashes the guest'
                        % name)

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      every lifecycle entry point is wrapped; permission requests stay in the guest')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'the guest lifecycle or permission routing regressed'; fi
}

check_activity_redirect() {
    printf '== In-guest activity redirect\n'
    python3 - "$ROOT" <<'PY'
import os
import sys

root = sys.argv[1]
problems = []

def read(rel):
    path = os.path.join(root, rel)
    try:
        with open(path, encoding='utf-8') as handle:
            return handle.read()
    except OSError:
        problems.append('missing file: %s' % rel)
        return ''

interceptor = read('reclone/src/main/java/io/reclone/engine/hook/ActivityStartInterceptor.java')
task_hook = read('reclone/src/main/java/io/reclone/engine/hook/hooks/ActivityTaskManagerHook.java')
runtime = read('reclone/src/main/java/io/reclone/engine/runtime/guest/GuestRuntime.java')
catalog = read('reclone/src/main/java/io/reclone/engine/virtual/VirtualComponentCatalog.kt')
generator = read('virtual-components/build.gradle')
theme = read('reclone/src/main/java/io/reclone/engine/runtime/guest/GuestTheme.java')
instrumentation = read('reclone/src/main/java/io/reclone/engine/runtime/guest/GuestInstrumentation.java')
engine_gradle = read('reclone/build.gradle')

# The redirect is only correct if it both swaps the component and clears the package: with the
# package left set, the system resolves against the guest package and rejects our own component.
if 'replacement.setComponent(proxy)' not in interceptor:
    problems.append('ActivityStartInterceptor does not repoint the start onto a proxy component')
if 'replacement.setPackage(null)' not in interceptor:
    problems.append('ActivityStartInterceptor leaves the guest package on the intent')
if 'PendingActivityPool.acquire' not in interceptor:
    problems.append('ActivityStartInterceptor does not take a spare from the pool')

# API 29+ starts go through ActivityTaskManager, not the IActivityManager hook.
if 'IActivityTaskManagerSingleton' not in task_hook:
    problems.append('ActivityTaskManagerHook does not wrap the task manager singleton')
if 'new ActivityTaskManagerHook()' not in runtime:
    problems.append('GuestRuntime does not install ActivityTaskManagerHook')

# The proxies have to exist as real components, or the redirect targets an undeclared activity.
if 'GuestProxyActivity${i}_${j}' not in generator:
    problems.append(':virtual-components does not generate the spare proxy activities')
if 'pendingActivityClassName' not in catalog:
    problems.append('VirtualComponentCatalog has no pending-activity names')
if 'VIRTUAL_PENDING_ACTIVITY_COUNT' not in engine_gradle:
    problems.append(':reclone does not expose VIRTUAL_PENDING_ACTIVITY_COUNT')

# Replacing mTheme is what removes the host status bar; setTheme only merges on top of it.
if '"mTheme"' not in theme:
    problems.append('GuestTheme does not replace Activity.mTheme')
if 'GuestTheme.apply' not in instrumentation:
    problems.append('GuestInstrumentation does not apply the guest theme')
if 'PendingActivityPool.release' not in instrumentation:
    problems.append('GuestInstrumentation never releases a spare proxy activity')

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      in-guest starts land on spare proxies; the guest theme replaces the host one')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'the in-guest activity redirect regressed'; fi
}

check_instrumentation_overrides() {
    printf '== Instrumentation overrides\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys

root = sys.argv[1]
problems = []

# Public API of android.app.Instrumentation. There is no callActivityOnActivityResult, and
# execStartActivity is @hide; overriding either stops :reclone:compileDebugJavaWithJavac with
# "method does not override or implement a method from a supertype". One invented name costs a
# whole CI run, so check the names here instead of finding out from the compiler.
VALID = {
    'callActivityOnCreate', 'callActivityOnDestroy', 'callActivityOnNewIntent',
    'callActivityOnPause', 'callActivityOnPictureInPictureRequested', 'callActivityOnPostCreate',
    'callActivityOnRestart', 'callActivityOnRestoreInstanceState', 'callActivityOnResume',
    'callActivityOnSaveInstanceState', 'callActivityOnStart', 'callActivityOnStop',
    'callActivityOnUserLeaving', 'newActivity', 'callApplicationOnCreate',
}

path = os.path.join(root, 'reclone/src/main/java/io/reclone/engine/runtime/guest/'
                          'GuestInstrumentation.java')
try:
    text = open(path, encoding='utf-8').read()
except OSError:
    problems.append('cannot read GuestInstrumentation.java')
    text = ''

# Only names that belong to the Instrumentation surface, so an anonymous inner class overriding
# Runnable.run() is not reported.
for name in re.findall(r'@Override\s+public\s+[\w.<>\[\]]+\s+(\w+)\s*\(', text):
    if not name.startswith('callActivityOn') and name not in VALID:
        continue
    if name not in VALID:
        problems.append('GuestInstrumentation overrides %s(), which android.app.Instrumentation '
                        'does not declare' % name)

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      every overridden Instrumentation method exists in the public SDK')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'an override does not exist on Instrumentation'; fi
}

check_log_tags() {
    printf '== Engine log tags\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys

root = sys.argv[1]
problems = []
engine = os.path.join(root, 'reclone/src/main/java/io/reclone/engine')
diagnostics = os.path.join(engine, 'diagnostics')

poller_path = os.path.join(diagnostics, 'LogcatPoller.java')
filter_path = os.path.join(diagnostics, 'TagFilter.java')
poller = open(poller_path, encoding='utf-8').read() if os.path.exists(poller_path) else ''
tag_filter = open(filter_path, encoding='utf-8').read() if os.path.exists(filter_path) else ''

if not poller:
    problems.append('cannot read LogcatPoller.java')

# A duplicated array is a compile error, and it happened once already.
declarations = len(re.findall(r'public static final String\[\] ENGINE_TAGS', poller))
if declarations != 1:
    problems.append('LogcatPoller declares ENGINE_TAGS %d times, expected 1' % declarations)

block = re.search(r'ENGINE_TAGS\s*=\s*\{(.*?)\}', poller, re.S)
declared = set(re.findall(r'"([^"]+)"', block.group(1))) if block else set()

# An engine class writing with the platform logger produces a tag the engine channel never sees.
# If the tag is not listed, logcat is never asked for it and the Debug tab silently loses the line,
# which reads as "that code never ran".
for dirpath, _dirnames, filenames in os.walk(engine):
    if os.path.abspath(dirpath) == os.path.abspath(diagnostics):
        continue
    for name in filenames:
        if not name.endswith(('.java', '.kt')):
            continue
        path = os.path.join(dirpath, name)
        text = open(path, encoding='utf-8', errors='replace').read()
        if 'android.util.Log' not in text:
            continue
        for tag in re.findall(r'TAG\s*=\s*"([^"]+)"', text):
            if tag not in declared:
                problems.append('%s logs via android.util.Log under tag %s, missing from '
                                'LogcatPoller.ENGINE_TAGS' % (os.path.relpath(path, root), tag))

# A listed tag only works when all three places use the list.
if poller.count('ENGINE_TAGS') < 2:
    problems.append('LogcatPoller declares ENGINE_TAGS but never asks logcat for it')
if 'ENGINE_TAGS' not in tag_filter:
    problems.append('TagFilter ignores ENGINE_TAGS, so ingest drops those lines again')

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      every engine log tag is requested by logcat and kept by ingest')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'an engine log tag is not captured'; fi
}

check_ci_cache() {
    printf '== CI build caching\n'
    python3 - "$ROOT" <<'PY'
import os
import re
import sys

root = sys.argv[1]
problems = []

props_path = os.path.join(root, 'gradle.properties')
props = open(props_path, encoding='utf-8').read() if os.path.exists(props_path) else ''


def prop(name):
    match = re.search(r'^%s\s*=\s*(\S+)' % re.escape(name), props, re.M)
    return match.group(1) if match else ''


# Declared in gradle.properties so local builds behave like CI. Passing them as workflow flags
# instead would be a second source of truth that drifts.
for name in ('org.gradle.parallel', 'org.gradle.caching'):
    value = prop(name)
    if value != 'true':
        problems.append('gradle.properties sets %s=%s, expected true'
                        % (name, value or '<missing>'))

workflow_path = os.path.join(root, '.github/workflows/android.yml')
workflow = open(workflow_path, encoding='utf-8').read() if os.path.exists(workflow_path) else ''
if not workflow:
    problems.append('cannot read .github/workflows/android.yml')

# `cache-enabled` is not an input of gradle/actions/setup-gradle (only cache-disabled,
# cache-read-only, cache-write-only and friends). Actions only warns about an unknown input, so the
# line reads as "caching is switched on here" while doing nothing at all.
if re.search(r'^\s*cache-enabled\s*:', workflow, re.M):
    problems.append('android.yml passes cache-enabled to setup-gradle, which has no such input '
                    '(ignored; caching is already on by default)')

if 'gradle/actions/setup-gradle@' not in workflow:
    problems.append('android.yml never sets up Gradle, so the Gradle User Home is not cached')

# AGP installs the NDK and CMake into the SDK, and the runner discards the SDK afterwards. Without a
# cache every run pays the download again.
if 'actions/cache@' not in workflow or 'ANDROID_SDK_ROOT' not in workflow:
    problems.append('android.yml does not cache the Android native toolchain (ndk/cmake)')

# The NDK cache key is hashed from this file: it declares ndkVersion and the CMake version, so a
# toolchain bump has to change the key or the cache serves a stale NDK.
if 'hashFiles(' not in workflow:
    problems.append('the native toolchain cache is not keyed on a hash of the Gradle files')

# Toolchains alone do not make Gradle faster: the task graph still re-executes. The build cache
# covers individual tasks, but CMake/NDK objects under .cxx and the AGP intermediates are not
# reliably restored by it, so the project's own build directories need their own entry.
for needed in ('reclone/build', 'app/build', '.cxx'):
    if needed not in workflow:
        problems.append('android.yml does not cache %s, so native/intermediate outputs are '
                        'rebuilt from scratch on every run' % needed)

# A GitHub cache entry is immutable. Keyed without anything that changes per run it is written
# once and then restored unchanged forever; keyed with run_id and no restore-keys it never matches
# at all. Only the pair behaves like a rolling cache.
if 'restore-keys' not in workflow:
    problems.append('android.yml caches build outputs without restore-keys, so an immutable key '
                    'never matches an earlier run')

# A run that restores nothing looks exactly like one that restored everything. FROM-CACHE lines
# are the only direct evidence that the build cache is doing its job.
if 'FROM-CACHE' not in workflow:
    problems.append('android.yml never reports FROM-CACHE, so a cache miss is indistinguishable '
                    'from a cache hit')

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      parallel + task cache on; Gradle home, NDK/CMake and build outputs restored')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'the CI build cache regressed'; fi
}

check_service_virtualization() {
    printf '== Guest service virtualization\n'
    python3 - <<'PY'
import os
import re
import sys

problems = []

hook = open('reclone/src/main/java/io/reclone/engine/hook/hooks/ActivityManagerHook.java').read()
interceptor_path = 'reclone/src/main/java/io/reclone/engine/hook/ServiceStartInterceptor.java'
if not os.path.exists(interceptor_path):
    problems.append('ServiceStartInterceptor is missing')
    interceptor = ''
else:
    interceptor = open(interceptor_path).read()

if 'ServiceStartInterceptor.intercept(args, environment)' not in hook:
    problems.append('ActivityManagerHook no longer virtualizes startService')

# The redirect must return the component the guest asked for instead of calling through, or the
# real ActivityManagerService still sees a guest component and throws "not exported from uid".
call = hook.find('ServiceStartInterceptor.intercept(args, environment)')
super_call = hook.find('return super.invoke(proxy, method, args);')
if call >= 0 and super_call >= 0 and call > super_call:
    problems.append('startService redirect runs after the binder call, so it cannot stop the crash')

if 'guestPackage' in interceptor or 'packageName()' not in interceptor:
    problems.append('ServiceStartInterceptor does not compare against the guest package')

instrumentation = open('reclone/src/main/java/io/reclone/engine/runtime/guest/GuestInstrumentation.java').read()
stop = re.search(r'callActivityOnStop\(Activity activity\)\s*\{(.*?)\n    \}', instrumentation, re.S)
if not stop:
    problems.append('GuestInstrumentation.callActivityOnStop is gone')
elif 'catch (Throwable' not in stop.group(1):
    problems.append('callActivityOnStop lets a guest exception kill the host process')

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      guest service starts never reach AMS; a guest crash in onStop cannot kill the host')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'guest service starts can still kill the process'; fi
}

check_release_signing() {
    printf '== Release signing\n'
    python3 - <<'PY'
import os
import sys

problems = []

workflow = '.github/workflows/android.yml'
text = open(workflow, encoding='utf-8').read() if os.path.exists(workflow) else ''

# The keystore is no longer committed, so CI must rebuild it from repository secrets.
for name in ('ANDROID_KEYSTORE_BASE64', 'ANDROID_KEYSTORE_PASSWORD',
             'ANDROID_KEY_ALIAS', 'ANDROID_KEY_PASSWORD'):
    if name not in text:
        problems.append('the workflow never reads the %s secret' % name)

if 'base64 -d' not in text:
    problems.append('the workflow does not decode ANDROID_KEYSTORE_BASE64 back into a keystore')

if 'signing.properties' not in text:
    problems.append('the workflow never writes signing.properties, so canSign stays false')

# A recreate step after the build is useless: Gradle has already looked for the keystore.
for task in ('assembleDebug', 'assembleRelease'):
    at = text.find(task)
    if at < 0:
        problems.append('the workflow no longer builds %s' % task)
        continue
    if text.rfind('Recreate signing material', 0, at) < 0:
        problems.append('%s runs before the signing material is recreated' % task)

# And the local files must stay untracked, or the secret is published again on the next push.
ignored = open('.gitignore', encoding='utf-8').read() if os.path.exists('.gitignore') else ''
for entry in ('signing.properties', '*.jks'):
    if entry not in ignored.split():
        problems.append('.gitignore does not ignore %s' % entry)

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      CI rebuilds the keystore from secrets before Gradle; the files stay untracked')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'signing material is either committed or not recreated in CI'; fi
}

check_permission_host_fallback() {
    printf '== Permission host fallback\n'
    python3 - <<'PY'
import os
import sys

path = 'reclone/src/main/java/io/reclone/engine/hook/hooks/PackageManagerHook.java'
problems = []

if not os.path.exists(path):
    print('FAIL  PackageManagerHook.java is missing')
    sys.exit(1)

text = open(path, encoding='utf-8').read()

# The guest runs under the host UID, so the real service is the only authority on whether a
# permission is actually held. Answering from GuestPermissionState alone reports DENIED for
# everything until a per-guest decision exists -- which is exactly the "host granted it in
# Settings but the guest still cannot use it" bug. No decision must mean "ask the service".
if 'GuestPermissionState.isKnown(' not in text:
    problems.append('PackageManagerHook answers permission checks without consulting the host')
if 'method.invoke(who, args)' not in text:
    problems.append('PackageManagerHook never delegates to the real package manager')
# Both check hooks must route through the shared resolver, which is what consults isKnown() and
# falls back to the service. A call count keeps one of them from being quietly reverted.
if text.count('resolve(permission, who, method, args)') < 2:
    problems.append('checkPermission/checkSelfPermission do not both use the host fallback')

for method in ('checkPermission', 'checkSelfPermission'):
    if 'super("%s")' % method not in text:
        problems.append('the %s hook is missing' % method)

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      unknown permissions defer to the real service, so host grants apply to guests')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'a guest permission check can shadow the real grant'; fi
}

check_activity_metadata() {
    printf '== Guest activity meta-data\n'
    python3 - <<'PY'
import os
import sys

root = 'reclone/src/main/java/io/reclone/engine'
hook = os.path.join(root, 'hook/hooks/PackageManagerHook.java')
instrumentation = os.path.join(root, 'runtime/guest/GuestInstrumentation.java')
runtime = os.path.join(root, 'runtime/guest/GuestRuntime.java')
manifest = os.path.join(root, 'install/GuestManifest.java')
parser = os.path.join(root, 'install/AxmlParser.java')
registry = os.path.join(root, 'runtime/guest/GuestActivityRegistry.java')

problems = []
texts = {}
for path in (hook, instrumentation, runtime, manifest, parser, registry):
    if not os.path.exists(path):
        problems.append('%s is missing' % os.path.basename(path))
        continue
    texts[path] = open(path, encoding='utf-8').read()

if problems:
    for problem in problems:
        print('FAIL  %s' % problem)
    sys.exit(1)

# NativeActivity reads android.app.lib_name from the *activity's* meta-data and falls back to
# "main" when it cannot. The guest declares it in its own manifest; the platform's archive
# parser and a plain getActivityInfo() for the proxy component both lose it, so the app died
# in onCreate looking for libmain.so that its APK never contained.
if '@Hooks.ProxyMethod("getActivityInfo")' not in texts[hook]:
    problems.append('getActivityInfo is not bound to the proxy; the guest keeps the host answer')
if 'GuestActivityRegistry' not in texts[hook]:
    problems.append('getActivityInfo cannot map a proxy component back to its guest activity')
if 'activityInfoFor(' not in texts[hook]:
    problems.append('getActivityInfo does not read the guest declaration')
if 'GuestActivityRegistry.register(' not in texts[instrumentation]:
    problems.append('nothing records which guest activity a proxy stands for')
if 'GuestManifest.read(' not in texts[runtime]:
    problems.append('the guest manifest is never parsed')
if 'GuestManifest' not in texts[runtime]:
    problems.append('GuestRuntime does not expose the parsed manifest')
if 'android.app.lib_name' not in texts[manifest]:
    problems.append('the manifest model does not resolve android.app.lib_name')
# A parser is the only way to read a compiled manifest without hidden platform APIs.
if 'readManifest' not in texts[parser]:
    problems.append('the binary manifest parser is missing')

for problem in problems:
    print('FAIL  %s' % problem)
if not problems:
    print('      the guest activity keeps its declared meta-data, so lib_name reaches NativeActivity')
sys.exit(1 if problems else 0)
PY
    if [ $? -eq 0 ]; then pass; else fail 'a guest activity loses its declared meta-data'; fi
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
check_launch_ids
check_storage_layout
check_source_syntax
check_guest_application
check_hidden_api
check_guest_lifecycle
check_instrumentation_overrides
check_log_tags
check_ci_cache
check_service_virtualization
check_release_signing
check_permission_host_fallback
check_activity_metadata
check_activity_redirect

printf '\n%d checks, %d failure(s)\n' "$CHECKS" "$FAILURES"
[ "$FAILURES" -eq 0 ]
