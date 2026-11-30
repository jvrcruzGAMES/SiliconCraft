package games.jvrcruz.siliconcraft.vm;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Native, uncompressed Game assets. See engine/game/formatmaster/README.md for the wire layout. */
public final class GameAssetFormats {
    public static final int TEXTURE_MAGIC = 0x58544353; // SCTX
    public static final int MESH_MAGIC = 0x334d4353; // SCM3
    public static final int SHEET_MAGIC = 0x48534353; // SCSH
    public static final int MAX_SHEET_FRAMES = 1024;
    public static final int MAX_SHEET_BYTES = 64 * 1024 * 1024;
    public static final int VERSION = 1;
    public static final int HEADER_BYTES = 32;

    public record Texture(int width, int height, int frameWidth, int frameHeight, int[] pixels) {}
    public record Mesh(float[] x, float[] y, float[] z, int[] i0, int[] i1, int[] i2) {}
    public record Sheet(List<Texture> frames, List<Integer> durations) {}

    private GameAssetFormats() {}

    private static ByteBuffer header(byte[] raw, int magic) {
        if (raw == null || raw.length < HEADER_BYTES) return null;
        ByteBuffer data = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        if (data.getInt() != magic || Short.toUnsignedInt(data.getShort()) != VERSION
                || Short.toUnsignedInt(data.getShort()) != HEADER_BYTES) return null;
        return data;
    }

    public static Texture decodeTexture(byte[] raw) {
        ByteBuffer data = header(raw, TEXTURE_MAGIC);
        if (data == null) return null;
        int width = data.getInt(), height = data.getInt();
        int frameWidth = data.getInt(), frameHeight = data.getInt();
        int pixelFormat = data.getInt(), flags = data.getInt();
        if (width <= 0 || height <= 0 || width > VirtualGameEngine.MAX_SPRITE_DIM
                || height > VirtualGameEngine.MAX_SPRITE_DIM || frameWidth <= 0 || frameHeight <= 0
                || width % frameWidth != 0 || height % frameHeight != 0 || pixelFormat != 1 || flags != 0) return null;
        long count = (long) width * height;
        if (count > VirtualGameEngine.MAX_SPRITE_PIXELS || HEADER_BYTES + count * 4 != raw.length) return null;
        int[] pixels = new int[(int) count];
        data.asIntBuffer().get(pixels);
        return new Texture(width, height, frameWidth, frameHeight, pixels);
    }

    /** Manifest and each SCTX section are independent Zstandard frames; there is no atlas. */
    public static Sheet decodeSheet(byte[] raw) {
        ByteBuffer data = header(raw, SHEET_MAGIC);
        if (data == null || raw.length > 16 * 1024 * 1024) return null;
        int count = data.getInt(), storedManifest = data.getInt(), manifestSize = data.getInt();
        int totalSize = data.getInt(), fileSize = data.getInt(), flags = data.getInt();
        if (count <= 0 || count > MAX_SHEET_FRAMES || storedManifest <= 0
                || manifestSize != 16 + count * 32 || (long) HEADER_BYTES + storedManifest > raw.length
                || totalSize < manifestSize || totalSize > MAX_SHEET_BYTES || fileSize != raw.length || flags != 1) return null;
        try {
            byte[] manifest = ByteCompression.decompress(0,
                    java.util.Arrays.copyOfRange(raw, HEADER_BYTES, HEADER_BYTES + storedManifest), manifestSize);
            if (manifest.length != manifestSize) return null;
            ByteBuffer entries = ByteBuffer.wrap(manifest).order(ByteOrder.LITTLE_ENDIAN);
            if (entries.getInt() != 0x464d4353 || entries.getShort() != 1 || entries.getShort() != 32
                    || entries.getInt() != count || entries.getInt() != 0) return null;
            int[] offsets = new int[count], sizes = new int[count], decodedSizes = new int[count];
            int[] widths = new int[count], heights = new int[count], durations = new int[count];
            int base = HEADER_BYTES + storedManifest;
            long cursor = 0, decodedTotal = manifestSize;
            for (int i = 0; i < count; i++) {
                int id = entries.getInt();
                offsets[i] = entries.getInt(); sizes[i] = entries.getInt(); decodedSizes[i] = entries.getInt();
                widths[i] = entries.getInt(); heights[i] = entries.getInt(); durations[i] = entries.getInt();
                int entryFlags = entries.getInt();
                if (id != i || offsets[i] != cursor || sizes[i] <= 0 || base + cursor + sizes[i] > raw.length
                        || widths[i] <= 0 || widths[i] > VirtualGameEngine.MAX_SPRITE_DIM
                        || heights[i] <= 0 || heights[i] > VirtualGameEngine.MAX_SPRITE_DIM
                        || decodedSizes[i] != HEADER_BYTES + (long) widths[i] * heights[i] * 4
                        || durations[i] < 1 || durations[i] > 60_000 || entryFlags != 0) return null;
                cursor += sizes[i]; decodedTotal += decodedSizes[i];
            }
            if (base + cursor != raw.length || decodedTotal != totalSize) return null;
            List<Texture> frames = new ArrayList<>(count);
            List<Integer> timing = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] pixels = ByteCompression.decompress(0,
                        java.util.Arrays.copyOfRange(raw, base + offsets[i], base + offsets[i] + sizes[i]), decodedSizes[i]);
                Texture texture = decodeTexture(pixels);
                if (texture == null || texture.width() != widths[i] || texture.height() != heights[i]
                        || texture.frameWidth() != widths[i] || texture.frameHeight() != heights[i]) return null;
                frames.add(texture); timing.add(durations[i]);
            }
            return new Sheet(List.copyOf(frames), List.copyOf(timing));
        } catch (IOException e) { return null; }
    }

    public static Mesh decodeMesh(byte[] raw) {
        ByteBuffer data = header(raw, MESH_MAGIC);
        if (data == null) return null;
        int vertices = data.getInt(), triangles = data.getInt();
        int vertexFormat = data.getInt(), indexFormat = data.getInt();
        int flags = data.getInt(), reserved = data.getInt();
        if (vertices <= 0 || vertices > VirtualGameEngine.MAX_OBJ_VERTICES
                || triangles <= 0 || triangles > VirtualGameEngine.MAX_OBJ_TRIS
                || vertexFormat != 1 || indexFormat != 1 || flags != 0 || reserved != 0
                || HEADER_BYTES + 12L * vertices + 12L * triangles != raw.length) return null;
        float[] x = new float[vertices], y = new float[vertices], z = new float[vertices];
        var floats = data.asFloatBuffer();
        floats.get(x).get(y).get(z);
        for (int i = 0; i < vertices; i++) {
            if (!Float.isFinite(x[i]) || !Float.isFinite(y[i]) || !Float.isFinite(z[i])) return null;
        }
        data.position(HEADER_BYTES + vertices * 12);
        int[] i0 = new int[triangles], i1 = new int[triangles], i2 = new int[triangles];
        var indices = data.asIntBuffer();
        indices.get(i0).get(i1).get(i2);
        for (int i = 0; i < triangles; i++) {
            if (i0[i] < 0 || i0[i] >= vertices || i1[i] < 0 || i1[i] >= vertices
                    || i2[i] < 0 || i2[i] >= vertices) return null;
        }
        return new Mesh(x, y, z, i0, i1, i2);
    }
}
