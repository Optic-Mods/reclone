wf = '.github/workflows/android.yml'
t = open(wf).read()
t = t.replace('ANDROID_KEY_ALIAS', 'OOPS_ALIAS')
open(wf, 'w').write(t)

g = open('.gitignore').read().replace('signing.properties\n', '', 1)
open('.gitignore', 'w').write(g)
print('injected: renamed one secret, stopped ignoring signing.properties')
