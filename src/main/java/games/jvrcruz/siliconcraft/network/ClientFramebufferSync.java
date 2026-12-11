package games.jvrcruz.siliconcraft.network;

import games.jvrcruz.siliconcraft.vm.VirtualCpu;

public class ClientFramebufferSync {
    public enum ApplyResult {
        UPDATED,
        IGNORED,
        NEED_RESYNC
    }

    private static final int TOTAL_PIXELS = VirtualCpu.FB_WIDTH * VirtualCpu.FB_HEIGHT;

    private boolean hasSyncedBase = false;
    private long syncedSeq = 0L;
    private int syncedMode = 0;

    private long pendingFullSeq = -1L;
    private int pendingFullMode = 0;
    private int[] pendingFullBuffer = null;
    private int pendingFullReceivedPixels = 0;

    private long lastResyncRequestedSeq = -1L;

    public synchronized void reset() {
        hasSyncedBase = false;
        syncedSeq = 0L;
        syncedMode = 0;
        clearPendingFull();
        lastResyncRequestedSeq = -1L;
    }

    public synchronized boolean hasSyncedBase() {
        return hasSyncedBase;
    }

    public synchronized long getSyncedSeq() {
        return syncedSeq;
    }

    public synchronized ApplyResult apply(SyncFramebufferPacket packet, VirtualCpu cpu) {
        if (packet == null || cpu == null) {
            return ApplyResult.IGNORED;
        }

        if (packet.mode() != 1) {
            if (hasSyncedBase && packet.seq() < syncedSeq && packet.seq() != 0L) {
                return ApplyResult.IGNORED;
            }
            clearPendingFull();
            cpu.applyClientFullFramebuffer(packet.mode(), null);
            hasSyncedBase = true;
            syncedSeq = packet.seq();
            syncedMode = packet.mode();
            lastResyncRequestedSeq = -1L;
            return ApplyResult.UPDATED;
        }

        if (packet.kind() == SyncFramebufferPacket.KIND_FULL_STRIP) {
            return applyFullStrip(packet, cpu);
        }
        if (packet.kind() == SyncFramebufferPacket.KIND_DELTA) {
            return applyDelta(packet, cpu);
        }
        return requestResync(packet.seq());
    }

    private ApplyResult applyFullStrip(SyncFramebufferPacket packet, VirtualCpu cpu) {
        if (hasSyncedBase && packet.seq() < syncedSeq) {
            return ApplyResult.IGNORED;
        }

        int[] strip = FramebufferCodec.decompress(packet.compressedPayload());
        int offset = packet.offset();
        if (strip.length == 0 || offset < 0 || offset > TOTAL_PIXELS - strip.length) {
            clearPendingFull();
            return requestResync(packet.seq());
        }

        if (packet.seq() != pendingFullSeq) {
            if (offset != 0) {
                clearPendingFull();
                return requestResync(packet.seq());
            }
            pendingFullSeq = packet.seq();
            pendingFullMode = packet.mode();
            pendingFullBuffer = new int[TOTAL_PIXELS];
            pendingFullReceivedPixels = 0;
        }

        if (offset != pendingFullReceivedPixels) {
            clearPendingFull();
            return requestResync(packet.seq());
        }

        System.arraycopy(strip, 0, pendingFullBuffer, offset, strip.length);
        pendingFullReceivedPixels += strip.length;

        if (pendingFullReceivedPixels == TOTAL_PIXELS) {
            cpu.applyClientFullFramebuffer(pendingFullMode, pendingFullBuffer);
            hasSyncedBase = true;
            syncedSeq = pendingFullSeq;
            syncedMode = pendingFullMode;
            lastResyncRequestedSeq = -1L;
            clearPendingFull();
            return ApplyResult.UPDATED;
        }

        return ApplyResult.IGNORED;
    }

    private ApplyResult applyDelta(SyncFramebufferPacket packet, VirtualCpu cpu) {
        if (hasSyncedBase && packet.seq() <= syncedSeq) {
            return ApplyResult.IGNORED;
        }
        if (!hasSyncedBase || syncedMode != 1 || packet.baseSeq() != syncedSeq) {
            clearPendingFull();
            return requestResync(packet.seq());
        }

        FramebufferCodec.DecodedDelta delta = FramebufferCodec.decompressDelta(packet.compressedPayload());
        if (delta == null) {
            clearPendingFull();
            return requestResync(packet.seq());
        }

        clearPendingFull();
        cpu.applyClientDisplayDelta(packet.mode(), delta.scroll(), delta.rects(), delta.rectPixels());
        syncedSeq = packet.seq();
        syncedMode = packet.mode();
        lastResyncRequestedSeq = -1L;
        return ApplyResult.UPDATED;
    }

    private ApplyResult requestResync(long packetSeq) {
        if (lastResyncRequestedSeq == packetSeq) {
            return ApplyResult.IGNORED;
        }
        lastResyncRequestedSeq = packetSeq;
        return ApplyResult.NEED_RESYNC;
    }

    private void clearPendingFull() {
        pendingFullSeq = -1L;
        pendingFullMode = 0;
        pendingFullBuffer = null;
        pendingFullReceivedPixels = 0;
    }
}
