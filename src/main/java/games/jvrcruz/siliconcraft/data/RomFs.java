package games.jvrcruz.siliconcraft.data;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Canonical read-only filesystem image ({@code ROMF} v1) stored in {@code SCPK} section {@code 0x0004}.
 * <p>
 * Layout (little-endian):
 * <ul>
 *   <li>Header (16 bytes): {@code "ROMF"} (4B), {@code version=1} (u16), {@code flags=0} (u16),
 *       {@code entryCount} (u32), {@code dataOffset} (u32)</li>
 *   <li>Directory table ({@code entryCount * 16} bytes), sorted lexicographically by UTF-8 path:
 *       {@code pathOffset} (u32), {@code pathLen} (u16), {@code entryFlags} (u16),
 *       {@code payloadOffset} (u32), {@code payloadSize} (u32)</li>
 *   <li>UTF-8 string table ({@code pathOffset} absolute from byte 0)</li>
 *   <li>Contiguous file payloads starting at {@code dataOffset}</li>
 * </ul>
 */
public final class RomFs {
    public static final byte[] MAGIC = {'R', 'O', 'M', 'F'};
    public static final int VERSION = 1;
    public static final int HEADER_BYTES = 16;
    public static final int ENTRY_BYTES = 16;
    public static final int MAX_IMAGE_BYTES = 16 * 1024 * 1024;
    public static final int MAX_ENTRIES = 65_535;

    public static final RomFs EMPTY = new RomFs(List.of(), new byte[0]);

    public record Entry(String path, byte[] data, int offset, int size) {
        public Entry {
            data = data == null ? new byte[0] : data;
        }
    }

    private final List<Entry> entries;
    private final Map<String, Integer> pathToHandle; // normalized path -> 1-based handle
    private final byte[] rawBytes;

    private RomFs(List<Entry> entries, byte[] rawBytes) {
        this.entries = List.copyOf(entries);
        this.rawBytes = rawBytes == null ? new byte[0] : Arrays.copyOf(rawBytes, rawBytes.length);
        Map<String, Integer> map = new HashMap<>(Math.max(4, entries.size() * 2));
        for (int i = 0; i < entries.size(); i++) {
            map.put(entries.get(i).path(), i + 1);
        }
        this.pathToHandle = Collections.unmodifiableMap(map);
    }

    public static boolean isRomFs(byte[] raw) {
        return raw != null
                && raw.length >= HEADER_BYTES
                && raw[0] == MAGIC[0]
                && raw[1] == MAGIC[1]
                && raw[2] == MAGIC[2]
                && raw[3] == MAGIC[3];
    }

    public static String normalizePath(String rawPath) {
        if (rawPath == null) {
            throw new IllegalArgumentException("romfs path cannot be null");
        }
        String replaced = rawPath.replace('\\', '/').trim();
        if (replaced.isEmpty()) {
            throw new IllegalArgumentException("romfs path cannot be empty");
        }
        for (int i = 0; i < replaced.length(); i++) {
            char c = replaced.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new IllegalArgumentException("romfs path contains control character: " + rawPath);
            }
        }
        String[] segments = replaced.split("/");
        List<String> clean = new ArrayList<>(segments.length);
        for (String seg : segments) {
            if (seg.isEmpty()) {
                continue;
            }
            if (seg.equals(".") || seg.equals("..")) {
                throw new IllegalArgumentException("Invalid '.' or '..' segment in romfs path: " + rawPath);
            }
            clean.add(seg);
        }
        if (clean.isEmpty()) {
            throw new IllegalArgumentException("romfs path cannot be root or empty: " + rawPath);
        }
        String normalized = String.join("/", clean);
        byte[] utf8 = normalized.getBytes(StandardCharsets.UTF_8);
        if (utf8.length > 65535) {
            throw new IllegalArgumentException("romfs path exceeds 65535 UTF-8 bytes: " + normalized);
        }
        return normalized;
    }

    public static byte[] encode(Map<String, byte[]> files) {
        if (files == null || files.isEmpty()) {
            return new byte[0];
        }
        if (files.size() > MAX_ENTRIES) {
            throw new IllegalArgumentException("Too many romfs entries: " + files.size());
        }

        record RawItem(String path, byte[] pathBytes, byte[] data) {}
        List<RawItem> items = new ArrayList<>(files.size());
        Set<String> seen = new HashSet<>(files.size() * 2);
        for (var e : files.entrySet()) {
            String norm = normalizePath(e.getKey());
            if (!seen.add(norm)) {
                throw new IllegalArgumentException("Duplicate normalized romfs path: " + norm);
            }
            byte[] data = e.getValue() == null ? new byte[0] : e.getValue();
            items.add(new RawItem(norm, norm.getBytes(StandardCharsets.UTF_8), data));
        }

        items.sort((a, b) -> Arrays.compareUnsigned(a.pathBytes(), b.pathBytes()));

        long stringTableLen = 0;
        long totalPayloadBytes = 0;
        for (RawItem item : items) {
            stringTableLen += item.pathBytes().length;
            totalPayloadBytes += item.data().length;
        }
        long headerAndDir = HEADER_BYTES + (long) items.size() * ENTRY_BYTES;
        long dataOffsetLong = headerAndDir + stringTableLen;
        long totalBytesLong = dataOffsetLong + totalPayloadBytes;
        if (totalBytesLong > MAX_IMAGE_BYTES) {
            throw new IllegalArgumentException("romfs image exceeds max size of " + MAX_IMAGE_BYTES + " bytes");
        }

        int totalBytes = (int) totalBytesLong;
        ByteBuffer buf = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN);
        buf.put(MAGIC);
        buf.putShort((short) VERSION);
        buf.putShort((short) 0);
        buf.putInt(items.size());
        buf.putInt((int) dataOffsetLong);

        int strCursor = (int) headerAndDir;
        int dataCursor = (int) dataOffsetLong;
        ByteArrayOutputStream strTable = new ByteArrayOutputStream((int) stringTableLen);
        ByteArrayOutputStream payloadTable = new ByteArrayOutputStream((int) totalPayloadBytes);

        for (RawItem item : items) {
            int pLen = item.pathBytes().length;
            int dLen = item.data().length;
            buf.putInt(strCursor);
            buf.putShort((short) pLen);
            buf.putShort((short) 0);
            buf.putInt(dataCursor);
            buf.putInt(dLen);

            strTable.writeBytes(item.pathBytes());
            payloadTable.writeBytes(item.data());
            strCursor += pLen;
            dataCursor += dLen;
        }

        buf.put(strTable.toByteArray());
        buf.put(payloadTable.toByteArray());
        return buf.array();
    }

    public static RomFs decode(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return EMPTY;
        }
        if (raw.length > MAX_IMAGE_BYTES) {
            throw new IllegalArgumentException("romfs exceeds max size (" + raw.length + " bytes)");
        }
        if (raw.length < HEADER_BYTES) {
            throw new IllegalArgumentException("Truncated ROMF header (" + raw.length + " bytes)");
        }
        if (!isRomFs(raw)) {
            throw new IllegalArgumentException("Invalid ROMF magic header");
        }
        ByteBuffer buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        buf.position(4);
        int version = Short.toUnsignedInt(buf.getShort());
        if (version != VERSION) {
            throw new IllegalArgumentException("Unsupported ROMF version: " + version);
        }
        buf.getShort(); // flags
        long entryCountLong = Integer.toUnsignedLong(buf.getInt());
        long dataOffsetLong = Integer.toUnsignedLong(buf.getInt());
        if (entryCountLong > MAX_ENTRIES) {
            throw new IllegalArgumentException("Invalid ROMF entry count: " + entryCountLong);
        }
        int entryCount = (int) entryCountLong;
        long dirEnd = HEADER_BYTES + entryCountLong * ENTRY_BYTES;
        if (dirEnd > raw.length || dataOffsetLong < dirEnd || dataOffsetLong > raw.length) {
            throw new IllegalArgumentException("Corrupt ROMF directory/data offset");
        }

        List<Entry> entries = new ArrayList<>(entryCount);
        Set<String> seen = new HashSet<>(Math.max(4, entryCount * 2));
        for (int i = 0; i < entryCount; i++) {
            long pathOffset = Integer.toUnsignedLong(buf.getInt());
            int pathLen = Short.toUnsignedInt(buf.getShort());
            buf.getShort(); // entryFlags
            long payloadOffset = Integer.toUnsignedLong(buf.getInt());
            long payloadSize = Integer.toUnsignedLong(buf.getInt());

            if (pathOffset < dirEnd || pathOffset + pathLen > dataOffsetLong) {
                throw new IllegalArgumentException("Corrupt ROMF path slice for entry " + i);
            }
            if (payloadOffset < dataOffsetLong || payloadOffset + payloadSize > raw.length) {
                throw new IllegalArgumentException("Corrupt ROMF payload slice for entry " + i);
            }

            String rawPath = new String(raw, (int) pathOffset, pathLen, StandardCharsets.UTF_8);
            String norm = normalizePath(rawPath);
            if (!seen.add(norm)) {
                throw new IllegalArgumentException("Duplicate ROMF path: " + norm);
            }
            byte[] slice = Arrays.copyOfRange(raw, (int) payloadOffset, (int) (payloadOffset + payloadSize));
            entries.add(new Entry(norm, slice, (int) payloadOffset, (int) payloadSize));
        }

        return new RomFs(entries, raw);
    }

    public int count() {
        return entries.size();
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public List<Entry> entries() {
        return entries;
    }

    public byte[] toBytes() {
        return Arrays.copyOf(rawBytes, rawBytes.length);
    }

    public int open(String rawPath) {
        if (entries.isEmpty() || rawPath == null || rawPath.isEmpty()) {
            return -1;
        }
        String norm;
        try {
            norm = normalizePath(rawPath);
        } catch (IllegalArgumentException e) {
            return -1;
        }
        return pathToHandle.getOrDefault(norm, -1);
    }

    public Entry getByHandle(int handle) {
        int idx = handle - 1;
        if (idx < 0 || idx >= entries.size()) {
            return null;
        }
        return entries.get(idx);
    }

    public Entry getByIndex(int index) {
        if (index < 0 || index >= entries.size()) {
            return null;
        }
        return entries.get(index);
    }

    public int size(int handle) {
        Entry e = getByHandle(handle);
        return e == null ? -1 : e.data().length;
    }

    public String name(int index) {
        Entry e = getByIndex(index);
        return e == null ? null : e.path();
    }
}
