import sys

path = 'reclone/src/main/java/io/reclone/engine/launch/LaunchCoordinator.kt'
text = open(path, encoding='utf-8').read()
needle = "            if (session.stage == LaunchStage.RUNNING) return@forEach\n"
if needle not in text:
    print('NEEDLE-MISSING')
    sys.exit(2)
open(path, 'w', encoding='utf-8').write(text.replace(needle, ''))
print('removed-guard')
