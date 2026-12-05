import re
import sys

wf = '.github/workflows/android.yml'
props = 'gradle.properties'

w = open(wf, encoding='utf-8').read()
if re.search(r'^\s*cache-enabled\s*:', w, re.M):
    print('ALREADY-PRESENT')
    sys.exit(3)
# Re-introduce the input that is silently ignored, as a real YAML key (not inside a comment).
w = w.replace('      - uses: gradle/actions/setup-gradle@v4\n',
              '      - uses: gradle/actions/setup-gradle@v4\n'
              '        with:\n'
              '          cache-enabled: true\n', 1)
open(wf, 'w', encoding='utf-8').write(w)

p = open(props, encoding='utf-8').read()
open(props, 'w', encoding='utf-8').write(p.replace('org.gradle.parallel=true',
                                                   'org.gradle.parallel=false'))
print('injected')
