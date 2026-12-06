package io.reclone.engine.install;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Minimal reader for Android binary XML (AXML).
 *
 * <p>{@code PackageManager.getPackageArchiveInfo} is not enough for a virtual app: it reports
 * activities but drops per-component meta-data on several platform versions, and it never reports
 * intent filters at all. A {@code NativeActivity} resolves the library it loads from
 * {@code android.app.lib_name} meta-data, so losing that turns into
 * "Unable to find native library main" at start. Parsing the compiled manifest ourselves keeps that
 * data intact and independent of the platform's archive parsing.
 *
 * <p>This reads the documented AXML chunk layout directly and needs no hidden API, so it cannot be
 * broken by a framework change. It is intentionally forgiving: malformed input yields {@code null}
 * rather than an exception, because a guest must never be crashed by a bad manifest.
 */
public final class AxmlParser {

    private static final int CHUNK_STRING_POOL = 0x0001;
    private static final int CHUNK_XML = 0x0003;
    private static final int CHUNK_RESOURCE_MAP = 0x0180;
    private static final int CHUNK_START_ELEMENT = 0x0102;
    private static final int CHUNK_END_ELEMENT = 0x0103;

    /** The android attribute namespace used by every framework attribute. */
    public static final String ANDROID_NAMESPACE = "http://schemas.android.com/apk/res/android";

    public static final int TYPE_REFERENCE = 0x01;
    public static final int TYPE_STRING = 0x03;
    public static final int TYPE_INT_DEC = 0x10;
    public static final int TYPE_INT_HEX = 0x11;
    public static final int TYPE_INT_BOOLEAN = 0x12;

    private static final int NO_ENTRY = -1;
    private static final int STRING_POOL_UTF8 = 0x100;
    private static final int MAX_STRINGS = 1 << 20;

    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final Charset UTF_16LE = Charset.forName("UTF-16LE");

    /** One resolved XML attribute. */
    public static final class Attribute {
        /** Namespace URI, or {@code null} for an unqualified attribute such as {@code package}. */
        public final String namespace;
        public final String name;
        /** Text value when the attribute is a string, otherwise {@code null}. */
        public final String string;
        /** {@code Res_value} data type; 0 when the attribute carried no typed value. */
        public final int type;
        /** Raw typed data. For booleans 0 is false, for references this is the resource id. */
        public final int data;

        Attribute(String namespace, String name, String string, int type, int data) {
            this.namespace = namespace;
            this.name = name;
            this.string = string;
            this.type = type;
            this.data = data;
        }

        public boolean isAndroid() {
            return ANDROID_NAMESPACE.equals(namespace);
        }

        /** The attribute as text, falling back to the typed data for integers and booleans. */
        public String text() {
            if (string != null) {
                return string;
            }
            if (type == TYPE_INT_BOOLEAN) {
                return data != 0 ? "true" : "false";
            }
            if (type == TYPE_INT_DEC || type == TYPE_INT_HEX) {
                return Integer.toString(data);
            }
            return null;
        }
    }

    /** One XML element with its attributes and children. */
    public static final class Element {
        public final String name;
        private final List<Attribute> attributes = new ArrayList<>();
        private final List<Element> children = new ArrayList<>();

        Element(String name) {
            this.name = name;
        }

        public List<Attribute> attributes() {
            return Collections.unmodifiableList(attributes);
        }

        public List<Element> children() {
            return Collections.unmodifiableList(children);
        }

        /** Looks an attribute up by name, preferring the android namespace. */
        public Attribute attribute(String name) {
            for (int i = 0; i < attributes.size(); i++) {
                Attribute attribute = attributes.get(i);
                if (name.equals(attribute.name) && attribute.isAndroid()) {
                    return attribute;
                }
            }
            for (int i = 0; i < attributes.size(); i++) {
                Attribute attribute = attributes.get(i);
                if (name.equals(attribute.name)) {
                    return attribute;
                }
            }
            return null;
        }

        public String string(String name) {
            Attribute attribute = attribute(name);
            return attribute != null ? attribute.string : null;
        }

        /** Boolean attribute, or {@code null} when it is absent. */
        public Boolean bool(String name) {
            Attribute attribute = attribute(name);
            if (attribute == null) {
                return null;
            }
            if (attribute.type == TYPE_INT_BOOLEAN) {
                return attribute.data != 0;
            }
            String text = attribute.text();
            if (text == null) {
                return null;
            }
            return "true".equalsIgnoreCase(text) || "1".equals(text);
        }

        /** Integer attribute, or {@code defaultValue} when it is absent or not a number. */
        public int integer(String name, int defaultValue) {
            Attribute attribute = attribute(name);
            if (attribute == null) {
                return defaultValue;
            }
            if (attribute.type == TYPE_INT_DEC || attribute.type == TYPE_INT_HEX) {
                return attribute.data;
            }
            String text = attribute.text();
            if (text == null) {
                return defaultValue;
            }
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return defaultValue;
            }
        }

        public Element child(String name) {
            for (int i = 0; i < children.size(); i++) {
                if (name.equals(children.get(i).name)) {
                    return children.get(i);
                }
            }
            return null;
        }

        public List<Element> children(String name) {
            List<Element> matches = new ArrayList<>();
            for (int i = 0; i < children.size(); i++) {
                if (name.equals(children.get(i).name)) {
                    matches.add(children.get(i));
                }
            }
            return matches;
        }
    }

    private final ByteBuffer buffer;
    private String[] strings = new String[0];
    private int[] resourceMap = new int[0];

    private AxmlParser(byte[] xml) {
        buffer = ByteBuffer.wrap(xml).order(ByteOrder.LITTLE_ENDIAN);
    }

    /** Reads {@code AndroidManifest.xml} from an APK, or {@code null} when it is missing or broken. */
    public static Element readManifest(File apk) {
        if (apk == null || !apk.isFile()) {
            return null;
        }
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry("AndroidManifest.xml");
            if (entry == null) {
                return null;
            }
            try (InputStream input = zip.getInputStream(entry)) {
                return parse(readAll(input));
            }
        } catch (IOException | RuntimeException error) {
            return null;
        }
    }

    /** Parses compiled binary XML into its root element. */
    public static Element parse(byte[] xml) {
        if (xml == null || xml.length < 8) {
            return null;
        }
        try {
            return new AxmlParser(xml).readTree();
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static byte[] readAll(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, input.available()));
        byte[] chunk = new byte[8192];
        int read;
        while ((read = input.read(chunk)) != -1) {
            out.write(chunk, 0, read);
        }
        return out.toByteArray();
    }

    private Element readTree() {
        List<Element> stack = new ArrayList<>();
        return walk(0, buffer.limit(), stack);
    }

    /**
     * Walks one chunk sequence, building elements onto {@code stack}. Returns the first start
     * element seen at this level, which is the document root for the top-level call.
     */
    private Element walk(int start, int end, List<Element> stack) {
        Element root = null;
        int at = start;
        while (at >= 0 && at + 8 <= end) {
            int type = u16(at);
            int headerSize = u16(at + 2);
            int size = u32(at + 4);
            if (size < 8 || at + size > end) {
                // Truncated or hostile: stop rather than read past the chunk.
                break;
            }
            switch (type) {
                case CHUNK_XML: {
                    Element nested = walk(at + headerSize, at + size, stack);
                    if (root == null) {
                        root = nested;
                    }
                    break;
                }
                case CHUNK_STRING_POOL:
                    readStringPool(at, headerSize, size);
                    break;
                case CHUNK_RESOURCE_MAP:
                    readResourceMap(at, headerSize, size);
                    break;
                case CHUNK_START_ELEMENT: {
                    Element element = readElement(at);
                    if (element != null) {
                        if (stack.isEmpty()) {
                            if (root == null) {
                                root = element;
                            }
                        } else {
                            stack.get(stack.size() - 1).children.add(element);
                        }
                        stack.add(element);
                    }
                    break;
                }
                case CHUNK_END_ELEMENT:
                    if (!stack.isEmpty()) {
                        stack.remove(stack.size() - 1);
                    }
                    break;
                default:
                    break;
            }
            at += size;
        }
        return root;
    }

    private void readStringPool(int chunkStart, int headerSize, int size) {
        int count = u32(chunkStart + 8);
        int flags = u32(chunkStart + 16);
        int stringsStart = u32(chunkStart + 20);
        if (count <= 0 || count > MAX_STRINGS) {
            return;
        }
        int offsetsBase = chunkStart + headerSize;
        if (offsetsBase + count * 4 > chunkStart + size) {
            return;
        }
        boolean utf8 = (flags & STRING_POOL_UTF8) != 0;
        String[] parsed = new String[count];
        int dataStart = chunkStart + stringsStart;
        for (int i = 0; i < count; i++) {
            int offset = u32(offsetsBase + i * 4);
            parsed[i] = utf8 ? readUtf8(dataStart + offset) : readUtf16(dataStart + offset);
        }
        strings = parsed;
    }

    private void readResourceMap(int chunkStart, int headerSize, int size) {
        int count = (size - headerSize) / 4;
        if (count <= 0) {
            return;
        }
        int[] map = new int[count];
        for (int i = 0; i < count; i++) {
            map[i] = u32(chunkStart + headerSize + i * 4);
        }
        resourceMap = map;
    }

    private Element readElement(int chunkStart) {
        // ResXMLTree_node is 16 bytes (8 byte chunk header + line + comment).
        int nameIndex = u32(chunkStart + 20);
        int attributeStart = u16(chunkStart + 24);
        int attributeSize = u16(chunkStart + 26);
        int attributeCount = u16(chunkStart + 28);
        String name = stringAt(nameIndex);
        if (name == null) {
            return null;
        }
        Element element = new Element(name);
        if (attributeSize < 20) {
            attributeSize = 20;
        }
        int base = chunkStart + 16 + attributeStart;
        for (int i = 0; i < attributeCount; i++) {
            int at = base + i * attributeSize;
            if (at + 20 > buffer.limit()) {
                break;
            }
            int namespaceIndex = u32(at);
            int attributeNameIndex = u32(at + 4);
            int rawValueIndex = u32(at + 8);
            int valueType = u8(at + 15);
            int valueData = u32(at + 16);

            String attributeName = stringAt(attributeNameIndex);
            if (attributeName == null) {
                continue;
            }
            String namespace = stringAt(namespaceIndex);
            String value = null;
            if (rawValueIndex != NO_ENTRY) {
                value = stringAt(rawValueIndex);
            } else if (valueType == TYPE_STRING) {
                value = stringAt(valueData);
            }
            element.attributes.add(
                    new Attribute(namespace, attributeName, value, valueType, valueData));
        }
        return element;
    }

    private String stringAt(int index) {
        if (index == NO_ENTRY || index < 0 || index >= strings.length) {
            return null;
        }
        return strings[index];
    }

    private String readUtf8(int at) {
        int[] cursor = {at};
        readVarint(cursor); // length in UTF-16 units, unused: the byte length is authoritative
        int byteLength = readVarint(cursor);
        if (byteLength < 0 || cursor[0] + byteLength > buffer.limit()) {
            return null;
        }
        byte[] bytes = new byte[byteLength];
        for (int i = 0; i < byteLength; i++) {
            bytes[i] = buffer.get(cursor[0] + i);
        }
        return new String(bytes, UTF_8);
    }

    private String readUtf16(int at) {
        int length = u16(at);
        int dataAt = at + 2;
        if ((length & 0x8000) != 0) {
            length = ((length & 0x7FFF) << 16) | u16(at + 2);
            dataAt = at + 4;
        }
        if (length < 0 || dataAt + length * 2 > buffer.limit()) {
            return null;
        }
        byte[] bytes = new byte[length * 2];
        for (int i = 0; i < length * 2; i++) {
            bytes[i] = buffer.get(dataAt + i);
        }
        return new String(bytes, UTF_16LE);
    }

    private int readVarint(int[] cursor) {
        int value = u8(cursor[0]++);
        if ((value & 0x80) != 0) {
            value = ((value & 0x7F) << 8) | u8(cursor[0]++);
        }
        return value;
    }

    private int u8(int at) {
        return at >= 0 && at < buffer.limit() ? buffer.get(at) & 0xFF : 0;
    }

    private int u16(int at) {
        return at >= 0 && at + 1 < buffer.limit() ? buffer.getShort(at) & 0xFFFF : 0;
    }

    private int u32(int at) {
        return at >= 0 && at + 3 < buffer.limit() ? buffer.getInt(at) : 0;
    }
}
