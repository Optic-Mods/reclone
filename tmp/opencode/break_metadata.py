p = 'reclone/src/main/java/io/reclone/engine/hook/hooks/PackageManagerHook.java'
t = open(p, encoding='utf-8').read()
t = t.replace('@Hooks.ProxyMethod("getActivityInfo")', '')
open(p, 'w', encoding='utf-8').write(t)
print('mutated: removed the getActivityInfo hook')
