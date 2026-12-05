import re
import sys

path = sys.argv[1]
s = open(path, encoding='utf-8').read()

decls = set(re.findall(r'^(?:int|ssize_t|DIR \*)\s+\(\*(orig_\w+)\)', s, re.M))
hooks = set(re.findall(r'^(?:int|ssize_t|DIR \*)\s+(hooked_\w+)\(', s, re.M))
table = re.findall(
    r'\{"(\w+)",\s*reinterpret_cast<void \*>\((\w+)\),\s*\n?\s*reinterpret_cast<void \*\*>\(&(\w+)\)',
    s,
)

print('originals declared: %d, hook fns: %d, table entries: %d' % (len(decls), len(hooks), len(table)))

bad = [(n, h, o) for (n, h, o) in table if h not in hooks or o not in decls]
print('table entries without a hook/original: %s' % (bad or 'none'))

installed = {h for (_, h, _) in table}
orphans = sorted(hooks - installed)
print('hook functions never installed: %s' % (orphans or 'none'))

duplicates = [n for n in {t[0] for t in table} if [t[0] for t in table].count(n) > 1]
print('duplicate symbols: %s' % (duplicates or 'none'))
