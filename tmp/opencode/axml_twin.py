"""Python twin of AxmlParser.java, used to validate the binary format assumptions.

Mirrors the Java implementation exactly: same chunk walk, same string-pool decoding,
same attribute base (chunkStart + 16 + attrStart) and 20-byte attribute stride.
"""
import struct
import sys

ANDROID_NS = "http://schemas.android.com/apk/res/android"
CHUNK_STRING_POOL = 0x0001
CHUNK_XML = 0x0003
CHUNK_RESOURCE_MAP = 0x0180
CHUNK_START_ELEMENT = 0x0102
CHUNK_END_ELEMENT = 0x0103

TYPE_REFERENCE, TYPE_STRING, TYPE_INT_DEC, TYPE_INT_HEX, TYPE_INT_BOOLEAN = 0x01, 0x03, 0x10, 0x11, 0x12


class Attribute:
    def __init__(self, ns, name, string, type_, data):
        self.ns, self.name, self.string, self.type, self.data = ns, name, string, type_, data


class Element:
    def __init__(self, name):
        self.name = name
        self.attributes = []
        self.children = []

    def attribute(self, name):
        for a in self.attributes:
            if a.name == name and a.ns == ANDROID_NS:
                return a
        for a in self.attributes:
            if a.name == name:
                return a
        return None

    def string(self, name):
        a = self.attribute(name)
        return a.string if a is not None else None

    def bool_(self, name):
        a = self.attribute(name)
        if a is None:
            return None
        if a.type == TYPE_INT_BOOLEAN:
            return a.data != 0
        if a.string is not None:
            return a.string.lower() == "true"
        return None

    def child(self, name):
        for c in self.children:
            if c.name == name:
                return c
        return None

    def children_named(self, name):
        return [c for c in self.children if c.name == name]


class Parser:
    def __init__(self, data):
        self.data = data
        self.strings = []

    def u8(self, at):
        return self.data[at] if 0 <= at < len(self.data) else 0

    def u16(self, at):
        if at < 0 or at + 1 >= len(self.data):
            return 0
        return struct.unpack_from("<H", self.data, at)[0]

    def u32(self, at):
        if at < 0 or at + 3 >= len(self.data):
            return 0
        return struct.unpack_from("<I", self.data, at)[0]

    def string_at(self, idx):
        if idx == 0xFFFFFFFF or idx < 0 or idx >= len(self.strings):
            return None
        return self.strings[idx]

    def read_string_pool(self, start, header_size, size):
        count = self.u32(start + 8)
        flags = self.u32(start + 16)
        strings_start = self.u32(start + 20)
        utf8 = (flags & 0x100) != 0
        offset_base = start + header_size
        if count > 1_000_000 or offset_base + count * 4 > start + size:
            return
        base = start + strings_start
        out = []
        for i in range(count):
            off = self.u32(offset_base + i * 4)
            out.append(self.read_utf8(base + off) if utf8 else self.read_utf16(base + off))
        self.strings = out

    def read_utf8(self, at):
        pos = at
        def varint():
            nonlocal pos
            b = self.u8(pos)
            pos += 1
            if b & 0x80:
                b = ((b & 0x7F) << 8) | self.u8(pos)
                pos += 1
            return b
        varint()          # utf-16 length, unused
        n = varint()      # byte length
        if n < 0 or pos + n > len(self.data):
            return None
        return self.data[pos:pos + n].decode("utf-8", "replace")

    def read_utf16(self, at):
        length = self.u16(at)
        pos = at + 2
        if length & 0x8000:
            length = ((length & 0x7FFF) << 16) | self.u16(at + 2)
            pos = at + 4
        if length < 0 or pos + length * 2 > len(self.data):
            return None
        return self.data[pos:pos + length * 2].decode("utf-16-le", "replace")

    def read_element(self, start, header_size):
        name = self.string_at(self.u32(start + 20))
        attr_start = self.u16(start + 24)
        attr_size = self.u16(start + 26)
        attr_count = self.u16(start + 28)
        if name is None:
            return None
        if attr_size < 20:
            attr_size = 20
        element = Element(name)
        base = start + 16 + attr_start
        for i in range(attr_count):
            a = base + i * attr_size
            if a + 20 > len(self.data):
                break
            ns = self.string_at(self.u32(a))
            an = self.string_at(self.u32(a + 4))
            raw = self.u32(a + 8)
            type_ = self.u8(a + 15)
            data = self.u32(a + 16)
            if an is None:
                continue
            if raw != 0xFFFFFFFF:
                value = self.string_at(raw)
            elif type_ == TYPE_STRING:
                value = self.string_at(data)
            else:
                value = None
            element.attributes.append(Attribute(ns, an, value, type_, data))
        return element

    def walk(self, start, end, stack, root_holder):
        at = start
        while at + 8 <= end:
            type_ = self.u16(at)
            header_size = self.u16(at + 2)
            size = self.u32(at + 4)
            if size < 8 or at + size > end:
                break
            if type_ == CHUNK_XML:
                self.walk(at + header_size, at + size, stack, root_holder)
            elif type_ == CHUNK_STRING_POOL:
                self.read_string_pool(at, header_size, size)
            elif type_ == CHUNK_START_ELEMENT:
                element = self.read_element(at, header_size)
                if element is not None:
                    if not stack:
                        if root_holder[0] is None:
                            root_holder[0] = element
                    else:
                        stack[-1].children.append(element)
                    stack.append(element)
            elif type_ == CHUNK_END_ELEMENT:
                if stack:
                    stack.pop()
            at += size

    def parse(self):
        holder = [None]
        self.walk(0, len(self.data), [], holder)
        return holder[0]


def main(path):
    data = open(path, "rb").read()
    root = Parser(data).parse()
    if root is None:
        print("FAIL: no root element")
        return 1
    print("root element:", root.name)
    print("package     :", root.string("package"))
    app = root.child("application")
    if app is None:
        print("no <application>")
        return 0
    print("application meta-data:")
    for md in app.children_named("meta-data"):
        a = md.attribute("value")
        print("   ", md.string("name"), "=", a.string if a else None,
              "(type 0x%02x data 0x%x)" % (a.type, a.data) if a else "")
    print("activities:")
    for act in app.children_named("activity") + app.children_named("activity-alias"):
        mds = act.children_named("meta-data")
        print("   ", act.string("name"), "meta-data:", [m.string("name") for m in mds])
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
