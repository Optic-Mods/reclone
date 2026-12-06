import sys
sys.path.insert(0, 'tmp/opencode')
from axml_twin import Parser


def walk(element, depth=0):
    pad = '  ' * depth
    print('%s<%s>' % (pad, element.name))
    for a in element.attributes:
        print('%s  @ns=%s name=%r string=%r type=0x%02x data=0x%08x' % (
            pad, a.ns, a.name, a.string, a.type, a.data))
    for c in element.children:
        walk(c, depth + 1)


data = open(sys.argv[1], 'rb').read()
root = Parser(data).parse()
walk(root)
