import sys
import zipfile

sys.path.insert(0, 'tmp/opencode')
from axml_twin import Parser


def load(path):
    if zipfile.is_zipfile(path):
        with zipfile.ZipFile(path) as archive:
            return archive.read('AndroidManifest.xml')
    with open(path, 'rb') as handle:
        return handle.read()


def qualify(package, name):
    if name is None:
        return None
    if name.startswith('.'):
        return package + name
    if '.' not in name:
        return package + '.' + name
    return name


def dump(path):
    root = Parser(load(path)).parse()
    package = root.string('package')
    print('==', path)
    print('   root      :', root.name)
    print('   package   :', package)
    application = root.child('application')
    if application is None:
        print('   ERROR: no <application>')
        return
    meta = [c for c in application.children if c.name == 'meta-data']
    print('   app meta  :', len(meta))
    for entry in meta:
        print('      ', entry.string('name'), '=', entry.string('value'))
    print('   cleartext :', application.bool_('usesCleartextTraffic'))
    print('   legacy    :', application.bool_('requestLegacyExternalStorage'))
    activities = [c for c in application.children if c.name in ('activity', 'activity-alias')]
    print('   activities:', len(activities))
    for entry in activities:
        declared = qualify(package, entry.string('name'))
        inner = [c for c in entry.children if c.name == 'meta-data']
        print('      ', declared, 'meta:', len(inner))
        for item in inner:
            print('           ', item.string('name'), '=', item.string('value'))


for target in sys.argv[1:]:
    dump(target)
