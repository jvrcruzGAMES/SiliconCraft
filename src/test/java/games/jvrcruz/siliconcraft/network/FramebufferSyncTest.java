package games.jvrcruz.siliconcraft.network;

import games.jvrcruz.siliconcraft.TestScc;
import games.jvrcruz.siliconcraft.vm.InstructionSet;
import games.jvrcruz.siliconcraft.vm.VirtualCpu;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

public class FramebufferSyncTest {

    private static final BlockPos POS = new BlockPos(10, 64, 20);

    @Test
    void scrollPlusSmallDirtyRectsStayCompactAndSyncClientBitExact() {
        VirtualCpu serverCpu = new VirtualCpu();
        VirtualCpu clientCpu = new VirtualCpu();
        ClientFramebufferSync clientSync = new ClientFramebufferSync();

        // Initialize checkerboard tiles + player marker, then enter loop that scrolls left by 4px and updates exposed strip + player sprite
        var asm = TestScc.assemble(List.of(
                "IVEC 10, on_key",
                "FBMODE 1",
                "FBCLR 0xFF102030",
                "FBRECT 0, 480, 960, 60, 0xFF553311",
                "FBRECT 900, 440, 16, 40, 0xFF00CC44",
                "FBRECT 120, 448, 16, 32, 0xFFFF0000",
                "FBSWAP",
                "SLEEP 5000",
                // Frame 2: scroll -4, redraw exposed right strip & player
                "FBSCROLL 0, 0, 960, 540, -4, 0, 0xFF102030",
                "FBRECT 956, 480, 4, 60, 0xFF664422",
                "FBRECT 124, 448, 16, 32, 0xFFFFFF00",
                "FBSWAP",
                "SLEEP 5000",
                // Frame 3: scroll -8, draw exposed strip & different player location
                "FBSCROLL 0, 0, 960, 540, -8, 0, 0xFF102030",
                "FBRECT 952, 460, 8, 80, 0xFF775533",
                "FBRECT 200, 448, 16, 32, 0xFF00FFFF",
                "FBSWAP",
                "HLT",
                "on_key:",
                "IRET"
        ));
        assertTrue(asm.success(), asm.errors().toString());

        serverCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 512, asm.bytecode(), false, 0);
        serverCpu.powerOn();

        // Advance until first SLEEP (first frame painted)
        serverCpu.tick(20);
        assertEquals(VirtualCpu.State.RUNNING, serverCpu.getState());
        VirtualCpu.DisplaySnapshot snap1 = serverCpu.consumeDisplayDelta(false);
        assertNotNull(snap1);
        assertTrue(snap1.fullFrame());
        assertEquals(1, snap1.mode());

        long seq = 1L;
        for (SyncFramebufferPacket strip : SyncFramebufferPacket.fullFrame(POS, snap1.mode(), seq, snap1.fullPixels())) {
            clientSync.apply(strip, clientCpu);
        }
        assertTrue(clientSync.hasSyncedBase());
        assertEquals(1L, clientSync.getSyncedSeq());
        assertArrayEquals(serverCpu.snapshotActiveFramebufferForSave(), clientCpu.getFramebuffer());

        // Wake and run frame 2
        serverCpu.queueKeyboardInterrupt(' ');
        serverCpu.tick(20);
        VirtualCpu.DisplaySnapshot snap2 = serverCpu.consumeDisplayDelta(false);
        assertNotNull(snap2);
        assertFalse(snap2.fullFrame(), "Scroll + small strip + sprite must stay a delta snapshot");
        assertNotNull(snap2.scroll());
        assertEquals(-4, snap2.scroll().dx());
        assertEquals(0, snap2.scroll().dy());
        assertTrue(snap2.dirtyRects().size() <= 3, "Unexpected dirty rect count: " + snap2.dirtyRects());

        byte[] delta2 = FramebufferCodec.compressDelta(snap2.scroll(), snap2.dirtyRects(), snap2.dirtyRectPixels());
        byte[] full2 = FramebufferCodec.compress(serverCpu.snapshotActiveFramebufferForSave());
        assertTrue(delta2.length < full2.length, "Delta payload should stay strictly smaller than full snapshot");

        SyncFramebufferPacket pkt2 = SyncFramebufferPacket.delta(POS, snap2.mode(), seq, ++seq, delta2);
        assertEquals(ClientFramebufferSync.ApplyResult.UPDATED, clientSync.apply(pkt2, clientCpu));
        assertEquals(seq, clientSync.getSyncedSeq());
        assertArrayEquals(serverCpu.snapshotActiveFramebufferForSave(), clientCpu.getFramebuffer());

        // Wake and run frame 3
        serverCpu.queueKeyboardInterrupt(' ');
        serverCpu.tick(20);
        VirtualCpu.DisplaySnapshot snap3 = serverCpu.consumeDisplayDelta(false);
        assertNotNull(snap3);
        assertFalse(snap3.fullFrame());
        assertNotNull(snap3.scroll());
        assertEquals(-8, snap3.scroll().dx());

        byte[] delta3 = FramebufferCodec.compressDelta(snap3.scroll(), snap3.dirtyRects(), snap3.dirtyRectPixels());
        SyncFramebufferPacket pkt3 = SyncFramebufferPacket.delta(POS, snap3.mode(), seq, ++seq, delta3);
        assertEquals(ClientFramebufferSync.ApplyResult.UPDATED, clientSync.apply(pkt3, clientCpu));
        assertEquals(VirtualCpu.State.HALTED, serverCpu.getState());
        assertArrayEquals(serverCpu.snapshotActiveFramebufferForSave(), clientCpu.getFramebuffer());
    }

    @Test
    void largeChangesPromoteToFullFrameAndMissedPacketsTriggerResync() {
        VirtualCpu serverCpu = new VirtualCpu();
        VirtualCpu clientCpu = new VirtualCpu();
        ClientFramebufferSync clientSync = new ClientFramebufferSync();

        var asm = TestScc.assemble(List.of(
                "FBMODE 1",
                "FBCLR 0xFF010203",
                "FBSWAP",
                "HLT"
        ));
        assertTrue(asm.success());
        serverCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 256, asm.bytecode(), false, 0);
        serverCpu.powerOn();
        serverCpu.tick(20);

        VirtualCpu.DisplaySnapshot fullSnap = serverCpu.consumeDisplayDelta(false);
        assertNotNull(fullSnap);
        assertTrue(fullSnap.fullFrame());

        List<SyncFramebufferPacket> strips = SyncFramebufferPacket.fullFrame(POS, 1, 1L, fullSnap.fullPixels());
        assertTrue(strips.size() >= 3);

        // Simulate dropped middle strip -> client rejects partial frame and requests resync cleanly
        assertEquals(ClientFramebufferSync.ApplyResult.IGNORED, clientSync.apply(strips.get(0), clientCpu));
        assertEquals(ClientFramebufferSync.ApplyResult.NEED_RESYNC, clientSync.apply(strips.get(2), clientCpu));
        assertFalse(clientSync.hasSyncedBase());

        // Re-deliver full frame at seq 2 -> succeeds
        List<SyncFramebufferPacket> retryStrips = SyncFramebufferPacket.fullFrame(POS, 1, 2L, fullSnap.fullPixels());
        for (int i = 0; i < retryStrips.size() - 1; i++) {
            assertEquals(ClientFramebufferSync.ApplyResult.IGNORED, clientSync.apply(retryStrips.get(i), clientCpu));
        }
        assertEquals(ClientFramebufferSync.ApplyResult.UPDATED, clientSync.apply(retryStrips.getLast(), clientCpu));
        assertEquals(2L, clientSync.getSyncedSeq());
        assertArrayEquals(fullSnap.fullPixels(), clientCpu.getFramebuffer());

        // Sending delta with stale baseSeq -> requests resync (and deduplicates repeated request for same seq)
        VirtualCpu.ScrollCommand scroll = new VirtualCpu.ScrollCommand(0, 0, 960, 540, -2, 0, 0xFF000000);
        byte[] deltaBytes = FramebufferCodec.compressDelta(scroll, List.of(), List.of());
        SyncFramebufferPacket gapDelta = SyncFramebufferPacket.delta(POS, 1, 99L, 100L, deltaBytes);
        assertEquals(ClientFramebufferSync.ApplyResult.NEED_RESYNC, clientSync.apply(gapDelta, clientCpu));
        assertEquals(ClientFramebufferSync.ApplyResult.IGNORED, clientSync.apply(gapDelta, clientCpu));

        // Corrupt delta bytes fail closed and request resync
        SyncFramebufferPacket badDelta = SyncFramebufferPacket.delta(POS, 1, 2L, 3L, new byte[]{1, 2, 3, 4});
        assertEquals(ClientFramebufferSync.ApplyResult.NEED_RESYNC, clientSync.apply(badDelta, clientCpu));

        // Server drawing >50% of screen area promotes cleanly to fullFrame
        VirtualCpu bigChangeCpu = new VirtualCpu();
        var bigAsm = TestScc.assemble(List.of(
                "FBMODE 1",
                "FBSWAP",
                "HLT"
        ));
        bigChangeCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 256, bigAsm.bytecode(), false, 0);
        bigChangeCpu.powerOn();
        bigChangeCpu.tick(20);
        bigChangeCpu.consumeDisplayDelta(false); // drain initial mode transition

        var rectAsm = TestScc.assemble(List.of(
                "FBRECT 0, 0, 800, 400, 0xFFABCDEF",
                "FBSWAP",
                "HLT"
        ));
        bigChangeCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 256, rectAsm.bytecode(), false, 0);
        bigChangeCpu.powerOn();
        bigChangeCpu.setDisplayMode(1);
        bigChangeCpu.consumeDisplayDelta(false); // drain setDisplayMode full dirty
        bigChangeCpu.tick(20);
        VirtualCpu.DisplaySnapshot bigSnap = bigChangeCpu.consumeDisplayDelta(false);
        assertNotNull(bigSnap);
        assertTrue(bigSnap.fullFrame(), "Dirty area > 50% must promote to fullFrame");
    }
}
