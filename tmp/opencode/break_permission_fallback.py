p = 'reclone/src/main/java/io/reclone/engine/hook/hooks/PackageManagerHook.java'
t = open(p, encoding='utf-8').read()
# Simulate the old, unconditional behaviour: no host consult, no delegation.
t = t.replace('GuestPermissionState.isKnown(', 'GuestPermissionState.alwaysDenied(')
t = t.replace('return method.invoke(who, args);', 'return Integer.valueOf(-1);')
open(p, 'w', encoding='utf-8').write(t)
print('mutated: removed isKnown() and the host delegation')
