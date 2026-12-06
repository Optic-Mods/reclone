p = 'reclone/src/main/java/io/reclone/engine/hook/hooks/PackageManagerHook.java'
t = open(p, encoding='utf-8').read()
# Revert only the second call site: checkSelfPermission stops consulting the host.
i = t.rfind('resolve(permission, who, method, args)')
t = t[:i] + 'GuestPermissionState.checkResult(permission)' + t[i + len('resolve(permission, who, method, args)'):]
open(p, 'w', encoding='utf-8').write(t)
print('mutated: only checkSelfPermission reverted')
