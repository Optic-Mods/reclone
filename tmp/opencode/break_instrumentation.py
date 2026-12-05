import sys

path = 'reclone/src/main/java/io/reclone/engine/runtime/guest/GuestInstrumentation.java'
text = open(path, encoding='utf-8').read()

declaration = 'public void callActivityOnActivityResult('
if declaration in text:
    print('ALREADY-PRESENT')
    sys.exit(3)

# Insert a method that does not exist on android.app.Instrumentation, the exact mistake that
# failed CI. Anchored on a real override so the insertion point is unambiguous.
anchor = '    @Override\n    public void callActivityOnDestroy(Activity activity) {'
if anchor not in text:
    print('ANCHOR-MISSING')
    sys.exit(2)

injected = (
    '    @Override\n'
    '    public void callActivityOnActivityResult(Activity activity, int requestCode,\n'
    '                                             int resultCode, Intent data) {\n'
    '        super.callActivityOnActivityResult(activity, requestCode, resultCode, data);\n'
    '    }\n\n'
)

open(path, 'w', encoding='utf-8').write(text.replace(anchor, injected + anchor, 1))
print('injected')
