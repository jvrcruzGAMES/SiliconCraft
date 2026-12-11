package games.jvrcruz.siliconcraft.network;

import games.jvrcruz.siliconcraft.vm.VirtualCpu;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

public final class FramebufferCodec {
    public static final int PACKET_PIXELS = VirtualCpu.FB_WIDTH * 90;
    public static final int PACKET_BYTES = 512 * 1024;
    private static final int DELTA_MAGIC = 0x53434431; // "SCD1"

    public record DecodedDelta(
            VirtualCpu.ScrollCommand scroll,
            List<VirtualCpu.DirtyRect> rects,
            List<int[]> rectPixels
    ) {}

    private FramebufferCodec() {}

    public static byte[] compress(int[] pixels) {
        return pixels == null ? new byte[0] : compress(pixels, 0, pixels.length);
    }

    public static byte[] compress(int[] pixels, int offset, int count) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new DeflaterOutputStream(baos), 32 * 1024))) {
                out.writeInt(count);
                for (int i = offset; i < offset + count; i++) {
                    out.writeInt(pixels[i]);
                }
            }
            return baos.toByteArray();
        } catch (Exception e) {
            return new byte[0];
        }
    }

    public static int[] decompress(byte[] compressed) {
        if (compressed == null || compressed.length == 0) return new int[0];
        try {
            ByteArrayInputStream bais = new ByteArrayInputStream(compressed);
            try (InflaterInputStream iis = new InflaterInputStream(bais);
                 DataInputStream in = new DataInputStream(new BufferedInputStream(iis, 32 * 1024))) {
                int len = in.readInt();
                if (len < 0 || len > VirtualCpu.FB_WIDTH * VirtualCpu.FB_HEIGHT) return new int[0];
                int[] pixels = new int[len];
                for (int i = 0; i < len; i++) {
                    pixels[i] = in.readInt();
                }
                return pixels;
            }
        } catch (Exception e) {
            return new int[0];
        }
    }

    public static byte[] compressDelta(
            VirtualCpu.ScrollCommand scroll,
            List<VirtualCpu.DirtyRect> rects,
            List<int[]> rectPixels
    ) {
        if (scroll == null && (rects == null || rects.isEmpty())) {
            return new byte[0];
        }
        int rectCount = rects == null ? 0 : rects.size();
        if (rectPixels == null || rectPixels.size() < rectCount) {
            return new byte[0];
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new DeflaterOutputStream(baos), 32 * 1024))) {
                out.writeInt(DELTA_MAGIC);
                out.writeBoolean(scroll != null);
                if (scroll != null) {
                    out.writeInt(scroll.x());
                    out.writeInt(scroll.y());
                    out.writeInt(scroll.w());
                    out.writeInt(scroll.h());
                    out.writeInt(scroll.dx());
                    out.writeInt(scroll.dy());
                    out.writeInt(scroll.fillColor());
                }
                out.writeInt(rectCount);
                for (int i = 0; i < rectCount; i++) {
                    VirtualCpu.DirtyRect r = rects.get(i);
                    int[] px = rectPixels.get(i);
                    int expected = r.w() * r.h();
                    if (r.w() <= 0 || r.h() <= 0 || px == null || px.length < expected) {
                        return new byte[0];
                    }
                    out.writeInt(r.x());
                    out.writeInt(r.y());
                    out.writeInt(r.w());
                    out.writeInt(r.h());
                    for (int p = 0; p < expected; p++) {
                        out.writeInt(px[p]);
                    }
                }
            }
            return baos.toByteArray();
        } catch (Exception e) {
            return new byte[0];
        }
    }

    public static DecodedDelta decompressDelta(byte[] compressed) {
        if (compressed == null || compressed.length == 0) {
            return null;
        }
        try {
            ByteArrayInputStream bais = new ByteArrayInputStream(compressed);
            try (InflaterInputStream iis = new InflaterInputStream(bais);
                 DataInputStream in = new DataInputStream(new BufferedInputStream(iis, 32 * 1024))) {
                if (in.readInt() != DELTA_MAGIC) {
                    return null;
                }
                VirtualCpu.ScrollCommand scroll = null;
                if (in.readBoolean()) {
                    int sx = in.readInt();
                    int sy = in.readInt();
                    int sw = in.readInt();
                    int sh = in.readInt();
                    int sdx = in.readInt();
                    int sdy = in.readInt();
                    int fillColor = in.readInt();
                    if (sw <= 0 || sh <= 0) {
                        return null;
                    }
                    scroll = new VirtualCpu.ScrollCommand(sx, sy, sw, sh, sdx, sdy, fillColor);
                }
                int rectCount = in.readInt();
                if (rectCount < 0 || rectCount > 64) {
                    return null;
                }
                List<VirtualCpu.DirtyRect> rects = new ArrayList<>(rectCount);
                List<int[]> rectPixels = new ArrayList<>(rectCount);
                long totalRectPixels = 0;
                for (int i = 0; i < rectCount; i++) {
                    int rx = in.readInt();
                    int ry = in.readInt();
                    int rw = in.readInt();
                    int rh = in.readInt();
                    if (rw <= 0 || rh <= 0
                            || rx < 0 || ry < 0
                            || rx + rw > VirtualCpu.FB_WIDTH
                            || ry + rh > VirtualCpu.FB_HEIGHT) {
                        return null;
                    }
                    long count = (long) rw * rh;
                    totalRectPixels += count;
                    if (totalRectPixels > (long) VirtualCpu.FB_WIDTH * VirtualCpu.FB_HEIGHT) {
                        return null;
                    }
                    int[] px = new int[(int) count];
                    for (int p = 0; p < px.length; p++) {
                        px[p] = in.readInt();
                    }
                    rects.add(new VirtualCpu.DirtyRect(rx, ry, rw, rh));
                    rectPixels.add(px);
                }
                return new DecodedDelta(scroll, List.copyOf(rects), List.copyOf(rectPixels));
            }
        } catch (Exception e) {
            return null;
        }
    }

    public static void restore(int[] saved, int[] framebuffer) {
        if (saved.length == framebuffer.length) {
            System.arraycopy(saved, 0, framebuffer, 0, saved.length);
        } else if (saved.length == 480 * 270) {
            for (int y = 0; y < VirtualCpu.FB_HEIGHT; y++) {
                for (int x = 0; x < VirtualCpu.FB_WIDTH; x++) {
                    framebuffer[y * VirtualCpu.FB_WIDTH + x] = saved[(y / 2) * 480 + x / 2];
                }
            }
        }
    }

}
