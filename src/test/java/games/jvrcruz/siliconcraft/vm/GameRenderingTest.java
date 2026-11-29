package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.compiler.Assembler;
import games.jvrcruz.siliconcraft.compiler.InstructionValidator;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class GameRenderingTest {
    private static VirtualCpu cpu(boolean jit, boolean gpu, List<String> program, AtomicLong clock) {
        var asm = Assembler.assemble(program);
        assertTrue(asm.success(), asm.errors().toString());
        VirtualCpu cpu = new VirtualCpu();
        cpu.setJitEnabled(jit);
        cpu.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 128, asm.bytecode(), false, 0);
        if (gpu) cpu.configureGpu(true, "Game test", VirtualGpu.RAM_MODULE_BYTES, 4);
        cpu.setFrameTimeSupplier(clock::get);
        cpu.setTimeSupplier(() -> clock.get() / 1_000_000L);
        cpu.powerOn();
        return cpu;
    }

    private static void tick(VirtualCpu cpu) {
        cpu.tickAsync(100_000, 1_000_000_000L);
        assertNotEquals(VirtualCpu.State.ERROR, cpu.getState(), cpu.getErrorMessage());
    }

    @Test
    void frameDeadlineYieldsAndServicesKeyboardWithoutStartingAnotherFrame() {
        for (boolean jit : new boolean[]{false, true}) {
            AtomicLong clock = new AtomicLong();
            VirtualCpu cpu = cpu(jit, false, List.of(
                    "IVEC KEYBOARD, key", "MOV C, 2000", "warm: DEC C", "JNZ warm",
                    "loop: GFRAME A, 0, 60", "GFRAME A, 1, 0xff123456", "GFRAME B, 6",
                    "INC [0]", "JMP loop", "key: MOV [1], A", "IRET"), clock);
            tick(cpu);
            assertEquals(1, cpu.getRegB());
            assertEquals(0, cpu.getRam()[0]);
            if (jit) assertTrue(cpu.jitProgram.getCompiledChunkCount() > 0);
            for (int i = 0; i < 5; i++) tick(cpu);
            assertEquals(1, cpu.getRegB(), "Repeated worker slices must not bypass the frame deadline");
            cpu.queueKeyboardInterrupt('Z');
            tick(cpu);
            assertEquals('Z', cpu.getRam()[1]);
            assertFalse(cpu.isInInterruptHandler());
            assertEquals(0, cpu.getRam()[0], "IRET must return to the pacing wait");
            clock.set(16_666_665L);
            tick(cpu);
            assertEquals(1, cpu.getRegB());
            clock.incrementAndGet();
            tick(cpu);
            assertEquals(2, cpu.getRegB());
            assertEquals(1, cpu.getRam()[0]);
            // A late frame starts a fresh period instead of rendering a burst of missed frames.
            clock.set(1_000_000_000L);
            tick(cpu);
            assertEquals(3, cpu.getRegB());
            tick(cpu);
            assertEquals(3, cpu.getRegB());
            cpu.reset();
            tick(cpu);
            assertEquals(1, cpu.getRegB(), "Reset clears the previous pacing deadline and frame counter");
        }
    }

    @Test
    void gameFlipKeepsOneFrameInFlightAndPreservesPixelsAcrossBufferReuse() throws Exception {
        for (boolean jit : new boolean[]{false, true}) {
            VirtualCpu cpu = cpu(jit, true, List.of(
                    "MOV C, 2000", "warm: DEC C", "JNZ warm", "GFRAME A, 0, 0",
                    "GFRAME A, 1, 0xff123456", "GFRAME B, 6", "MOV [0], B",
                    "GFRAME A, 1, 0xffabcdef", "GFRAME B, 6", "MOV [1], B", "HLT"), new AtomicLong());
            VirtualGpu gpu = cpu.getGpu();
            gpu.setJitEnabled(jit);
            try (StalledWorker ignored = new StalledWorker(gpu)) {
                tick(cpu);
                assertEquals(2, gpu.getPendingCommands());
                assertEquals(1, cpu.getRegB());
                for (int i = 0; i < 5; i++) tick(cpu);
                assertEquals(2, gpu.getPendingCommands(), "A stalled GPU must not accumulate Game frames");
                gpu.tick(2);
                assertEquals(0xff123456, gpu.getFrontBuffer()[0]);
                tick(cpu);
                assertEquals(1, cpu.getRam()[0]);
                assertEquals(2, cpu.getRegB());
                assertEquals(2, gpu.getPendingCommands());
                assertEquals(0xff123456, gpu.getFrontBuffer()[0], "The second canvas must not overwrite the published frame");
                gpu.tick(2);
                tick(cpu);
                assertEquals(VirtualCpu.State.HALTED, cpu.getState());
                assertEquals(2, cpu.getRam()[1]);
                assertEquals(0xffabcdef, gpu.getFrontBuffer()[0]);
                assertEquals(0xffabcdef, gpu.getFrontBuffer()[VirtualGpu.FB_PIXELS - 1]);
            }
        }
    }

    @Test
    void nearlyFullQueueRetriesFlipAtomicallyWithoutCountingOrAllocatingPartialFrames() throws Exception {
        for (boolean jit : new boolean[]{false, true}) {
            VirtualCpu cpu = cpu(jit, true, List.of("GFRAME A, 1, 0xff123456", "GFRAME B, 6", "MOV [0], B", "HLT"), new AtomicLong());
            VirtualGpu gpu = cpu.getGpu();
            try (StalledWorker ignored = new StalledWorker(gpu)) {
                for (int i = 0; i < VirtualGpu.MAX_COMMAND_QUEUE - 1; i++) gpu.submitSetPixel(0, 0, 0xff000000);
                tick(cpu);
                int waitingPc = cpu.getPc();
                assertEquals(1, waitingPc);
                assertEquals(VirtualGpu.MAX_COMMAND_QUEUE - 1, gpu.getPendingCommands());
                assertEquals(0, cpu.getRegB());
                tick(cpu);
                assertEquals(waitingPc, cpu.getPc());
                gpu.tick(VirtualGpu.MAX_COMMAND_QUEUE);
                tick(cpu);
                assertEquals(1, cpu.getRegB(), "The retried flip must count exactly once");
                assertEquals(2, gpu.getPendingCommands());
                gpu.tick(2);
                tick(cpu);
                assertEquals(VirtualCpu.State.HALTED, cpu.getState());
                assertEquals(1, cpu.getRam()[0]);
                assertEquals(0xff123456, gpu.getFrontBuffer()[0]);
            }
        }
    }

    @Test
    void presentationRejectsAnotherFrameUntilSwapCompletesAndCopiesCallerPixels() {
        VirtualGpu gpu = new VirtualGpu();
        gpu.configureHardware(true, "Game test", VirtualGpu.RAM_MODULE_BYTES, 4);
        gpu.powerOn();
        int[] pixels = new int[VirtualGpu.FB_PIXELS];
        Arrays.fill(pixels, 0xff123456);
        assertTrue(gpu.trySubmitPresentFrame(pixels));
        Arrays.fill(pixels, 0xffabcdef);
        assertFalse(gpu.trySubmitPresentFrame(pixels));
        gpu.tick(1); // The blit completed, but its swap has not.
        assertFalse(gpu.trySubmitPresentFrame(pixels));
        gpu.tick(1);
        assertEquals(0xff123456, gpu.getFrontBuffer()[0]);
        assertTrue(gpu.trySubmitPresentFrame(pixels));
        gpu.tick(2);
        assertEquals(0xffabcdef, gpu.getFrontBuffer()[0]);
        gpu.reset();
        assertTrue(gpu.trySubmitPresentFrame(pixels));
    }

    @Test
    void uncappedAndSlowFramesDoNotWaitAndInitialDeltaStaysBounded() {
        VirtualGameEngine engine = new VirtualGameEngine();
        assertEquals(100, engine.beginFrame(0, 1, 0));
        engine.finishFrame();
        assertTrue(engine.isFramePacingPending(999_999_999L));
        assertFalse(engine.isFramePacingPending(1_000_000_000L));
        assertEquals(16, engine.beginFrame(16, 60, 2_000_000_000L));
        engine.finishFrame();
        assertFalse(engine.isFramePacingPending(3_000_000_000L));
        engine.beginFrame(32, 0, 3_000_000_000L);
        engine.finishFrame();
        assertFalse(engine.isFramePacingPending(3_000_000_000L));
    }

    private static final class StalledWorker implements AutoCloseable {
        private final VirtualGpu gpu;
        private final CountDownLatch stop = new CountDownLatch(1);
        private final Thread thread;

        StalledWorker(VirtualGpu gpu) {
            this.gpu = gpu;
            thread = new Thread(() -> {
                try { stop.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }, "game-stalled-gpu-test");
            thread.start();
            gpu.attachWorkerThread(thread);
        }

        public void close() throws InterruptedException {
            gpu.detachWorkerThread(thread);
            stop.countDown();
            thread.join(2000);
            assertFalse(thread.isAlive());
        }
    }
}
