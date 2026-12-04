"""Cross-check C++ constant identifiers used against where they are declared.

Catches the class of error that broke CI: an identifier used in a .cpp that no header
declares (e.g. `kHiddenApiOk` when the enum is `HIDDEN_API_OK`). Static only - no compiler.
"""
import os
import re
import sys

CPP_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'reclone', 'src', 'main', 'cpp')

# Identifiers that come from system headers / Dobby / the NDK and are legitimately external.
EXTERNAL_PREFIXES = ('kDobby', 'kNone', 'kMem', 'kHook', 'kFunction')

sources = []
for root, dirs, files in os.walk(CPP_DIR):
    dirs[:] = [d for d in dirs if d not in ('third_party', 'build', '.cxx')]
    for name in files:
        if name.endswith(('.cpp', '.h')):
            sources.append(os.path.join(root, name))

text = {}
for path in sources:
    with open(path, encoding='utf-8', errors='replace') as handle:
        text[path] = handle.read()

# Any identifier that is declared or defined somewhere in the project sources.
declared = set()
for path, body in text.items():
    # `constexpr ... kFoo`, `enum ... kFoo =`, `static const int kFoo`, `#define kFoo`
    for match in re.finditer(r'\bk[A-Z][A-Za-z0-9_]*\b', body):
        declared.add(match.group(0))

problems = []
for path, body in text.items():
    rel = os.path.relpath(path, os.path.join(CPP_DIR, '..', '..', '..'))
    for match in re.finditer(r'\bk[A-Z][A-Za-z0-9_]*\b', body):
        name = match.group(0)
        if name.startswith(EXTERNAL_PREFIXES):
            continue
        # Must appear as a declaration/definition somewhere, not only as a use.
        defining = re.compile(
            r'(?:constexpr|const|#define|enum)\b[^\n;]*\b' + re.escape(name) + r'\b'
            r'|\b' + re.escape(name) + r'\s*=\s*[-0-9A-Za-z_]'
        )
        if not any(defining.search(other) for other in text.values()):
            line = body[:match.start()].count('\n') + 1
            problems.append('%s:%d uses %s, which nothing declares' % (rel, line, name))

for problem in problems:
    print('FAIL  ' + problem)
print('      %d cpp/h files scanned' % len(sources))
sys.exit(1 if problems else 0)
