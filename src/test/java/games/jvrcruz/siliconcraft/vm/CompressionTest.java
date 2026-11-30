package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.compiler.Assembler;
import games.jvrcruz.siliconcraft.compiler.InstructionValidator;
import games.jvrcruz.siliconcraft.compiler.n2.N2Compiler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.*;

class CompressionTest {
    @AfterEach void stopServices() { ByteCompression.shutdown(); }

    private static void runUntilHalted(VirtualCpu cpu) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (cpu.getState() == VirtualCpu.State.RUNNING && System.nanoTime() < deadline) {
            cpu.tickAsync(100_000, 1_500_000L);
            if (cpu.getState() == VirtualCpu.State.RUNNING) Thread.sleep(1);
        }
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
    }

    @Test void allCodecsRoundTripEmptyAndBinaryDataAndHonorOutputLimits() throws Exception {
        byte[] binary = new byte[4096]; new Random(7).nextBytes(binary);
        for (int algorithm = 0; algorithm < 5; algorithm++) {
            for (byte[] input : List.of(new byte[0], binary)) {
                byte[] encoded = ByteCompression.compress(algorithm, input, 8192);
                assertArrayEquals(input, ByteCompression.decompress(algorithm, encoded, input.length));
                int kind = algorithm;
                assertThrows(ByteCompression.CapacityException.class, () -> ByteCompression.compress(kind, input, 0));
                if (input.length > 0) {
                    assertThrows(ByteCompression.CapacityException.class, () -> ByteCompression.decompress(kind, encoded, input.length - 1));
                    assertThrows(java.io.IOException.class, () -> ByteCompression.decompress(kind, Arrays.copyOf(encoded, encoded.length / 2), 8192));
                }
            }
        }
        byte[] text = "standard gzip stream".getBytes(StandardCharsets.UTF_8);
        byte[] gzip = ByteCompression.compress(2, text, 128);
        assertArrayEquals(text, new GZIPInputStream(new java.io.ByteArrayInputStream(gzip)).readAllBytes());
    }

    @Test void existingIntInstructionServicesWorkInInterpreterAndCompiledJit() throws Exception {
        for (int algorithm = 0; algorithm < 5; algorithm++) {
            for (boolean jit : new boolean[]{false, true}) {
                int vector = ByteCompression.FIRST_VECTOR + algorithm * 2;
                var asm = Assembler.assemble(List.of("MOV C, 2000", "warm: DEC C", "JNZ warm",
                        "MOV A, 100", "MOV B, 1024", "MOV C, 2000", "MOV D, 2000", "INT " + vector,
                        "MOV [0], A", "MOV B, A", "MOV A, 2000", "MOV C, 5000", "MOV D, 1024", "INT " + (vector + 1),
                        "MOV [1], A", "HLT"));
                assertTrue(asm.success(), asm.errors().toString());
                VirtualCpu cpu = new VirtualCpu(); cpu.setJitEnabled(jit);
                cpu.configure(Set.of("MOV", "DEC", "JNZ", "INT", "HLT"), 8192, asm.bytecode(), false, 0);
                cpu.powerOn();
                for (int i = 0; i < 1024; i++) cpu.getRam()[100 + i] = i & 255;
                runUntilHalted(cpu);
                assertTrue(cpu.getRam()[0] > 0);
                assertEquals(1024, cpu.getRam()[1]);
                assertArrayEquals(Arrays.copyOfRange(cpu.getRam(), 100, 1124), Arrays.copyOfRange(cpu.getRam(), 5000, 6024));
                if (jit) assertTrue(cpu.jitProgram.getCompiledChunkCount() > 0);
            }
        }
    }

    @Test void compressN2LibraryHandlesRuntimePointersAndRequiresNoGameOpcode() throws Exception {
        String zeros = String.join(",", Collections.nCopies(128, "0"));
        for (String algorithm : List.of("zstd", "lzma", "gzip", "zlib", "deflate")) {
            String source = """
                    import <std>
                    import <Compress>
                    func main()
                        local source = [0, 127, 128, 255]
                        local packed = [%s]
                        local restored = [0, 0, 0, 0]
                        local size = %s_compress(source + 2, 4, packed + 2, 128)
                        local count = %s_decompress(packed + 2, size, restored + 2, 4)
                        println(count)
                        println(restored[0])
                        println(restored[3])
                    end
                    """.formatted(zeros, algorithm, algorithm);
            var result = N2Compiler.compile(source);
            assertTrue(result.success(), result.errors().toString());
            var asm = Assembler.assemble(result.assembly());
            assertTrue(asm.success(), asm.errors().toString());
            assertTrue(asm.requiredInstructions().contains("INT"));
            assertFalse(asm.requiredInstructions().contains("GMATH"));
            for (boolean jit : new boolean[]{false, true}) {
                VirtualCpu cpu = new VirtualCpu(); cpu.setJitEnabled(jit);
                cpu.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 65536, asm.bytecode(), false, 0);
                cpu.powerOn(); runUntilHalted(cpu);
                assertEquals(List.of("4", "0", "255", "[EXECUTION HALTED]"), cpu.getTerminalOutput());
            }
        }
        for (String call : List.of("zstd_compress(1)", "lzma_decompress(1,2,3,4,5)")) {
            assertFalse(N2Compiler.compile("import <Compress>\nfunc main()\n" + call + "\nend").success());
        }
    }

    @Test void publishedRoundTripExampleCompilesAndRuns() throws Exception {
        String source = java.nio.file.Files.readString(java.nio.file.Path.of("engine/compress/examples/roundtrip.n2"));
        var compiled = N2Compiler.compile(source); assertTrue(compiled.success(), compiled.errors().toString());
        var asm = Assembler.assemble(compiled.assembly()); assertTrue(asm.success(), asm.errors().toString());
        VirtualCpu cpu = new VirtualCpu();
        cpu.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 65536, asm.bytecode(), false, 0);
        cpu.powerOn(); runUntilHalted(cpu);
        var lines = cpu.getTerminalOutput();
        assertTrue(Integer.parseInt(lines.getFirst()) > 0);
        assertEquals(List.of("4", "255", "[EXECUTION HALTED]"), lines.subList(1, lines.size()));
    }

    @Test void inputCopiesAndFailuresNeverPartiallyOverwriteDestination() throws Exception {
        int[] ram = new int[4096];
        for (int i = 0; i < 1024; i++) ram[i] = i & 255;
        byte[] original = new byte[1024]; for (int i = 0; i < 1024; i++) original[i] = (byte) ram[i];
        var task = ByteCompression.submit(ByteCompression.FIRST_VECTOR, ram, 0, 1024, 2048, 1024);
        Arrays.fill(ram, 0, 1024, 0);
        var outcome = task.future().get(5, TimeUnit.SECONDS);
        assertEquals(0, outcome.error());
        assertArrayEquals(original, ByteCompression.decompress(0, outcome.bytes(), 1024));
        Arrays.fill(ram, 77);
        assertEquals(ByteCompression.OUTPUT_TOO_SMALL, ByteCompression.submit(4096, ram, 0, 1024, 2000, 1).future().get().error());
        assertEquals(77, ram[2000]);
        ram[0] = 256;
        assertEquals(ByteCompression.INVALID_ARGUMENT, ByteCompression.submit(4096, ram, 0, 1, 2000, 128).poll().error());
        assertEquals(ByteCompression.INVALID_ARGUMENT, ByteCompression.submit(4096, ram, -1, 1, 0, 128).poll().error());
    }

    @Test void resetAndPowerOffCancelPendingWorkAndUserInterruptVectorsKeepPriority() throws Exception {
        VirtualCpu cpu = new VirtualCpu();
        var asm = Assembler.assemble(List.of("IVEC 4096, handler", "INT 4096", "HLT", "handler: MOV [0], 42", "IRET"));
        cpu.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 128, asm.bytecode(), false, 0);
        cpu.powerOn(); cpu.tick(1000);
        assertEquals(VirtualCpu.State.HALTED, cpu.getState()); assertEquals(42, cpu.getRam()[0]);
        var field = VirtualCpu.class.getDeclaredField("pendingCompression"); field.setAccessible(true);
        for (boolean reset : new boolean[]{false, true}) {
            FutureTask<ByteCompression.Outcome> future = new FutureTask<>(() -> new ByteCompression.Outcome(new byte[]{99}, 0));
            field.set(cpu, new ByteCompression.Task(future, 0));
            if (reset) cpu.reset(); else cpu.powerOff();
            assertTrue(future.isCancelled()); assertNull(field.get(cpu));
            assertEquals(42, cpu.getRam()[0]);
        }
    }

    @Test void savedPendingCallCanReplayFromItsIntWithoutLosingInputOrPublishingPartialOutput() throws Exception {
        var pool = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), task -> {
            Thread thread = new Thread(task, "compression-save-test"); thread.setDaemon(true); return thread;
        });
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        pool.submit(() -> { started.countDown(); release.await(); return null; });
        assertTrue(started.await(2, TimeUnit.SECONDS));
        var executorField = ByteCompression.class.getDeclaredField("executor"); executorField.setAccessible(true);
        executorField.set(null, pool);
        try {
            var asm = Assembler.assemble(List.of("MOV A, 100", "MOV B, 4", "MOV C, 200", "MOV D, 128", "INT 4096", "MOV [0], A", "HLT"));
            VirtualCpu original = new VirtualCpu();
            original.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 1024, asm.bytecode(), false, 0); original.powerOn();
            for (int i = 0; i < 4; i++) original.getRam()[100 + i] = i + 1;
            Arrays.fill(original.getRam(), 200, 328, 77);
            original.tick(1000);
            assertEquals(4, original.getPc(), "A save must resume at the pure INT operation until it commits");
            assertEquals(100, original.getRegA()); assertEquals(77, original.getRam()[200]);
            int[] savedRam = original.getRam().clone();
            int savedPc = original.getPc();
            int[] registers = {original.getRegA(), original.getRegB(), original.getRegC(), original.getRegD()};
            original.powerOff();
            ByteCompression.shutdown(); release.countDown();

            VirtualCpu restored = new VirtualCpu();
            restored.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 1024, asm.bytecode(), false, 0); restored.powerOn();
            System.arraycopy(savedRam, 0, restored.getRam(), 0, savedRam.length);
            restored.setPc(savedPc); restored.setRegA(registers[0]); restored.setRegB(registers[1]);
            restored.setRegC(registers[2]); restored.setRegD(registers[3]);
            runUntilHalted(restored);
            int length = restored.getRam()[0]; assertTrue(length > 0);
            byte[] packed = new byte[length]; for (int i = 0; i < length; i++) packed[i] = (byte) restored.getRam()[200 + i];
            assertArrayEquals(new byte[]{1, 2, 3, 4}, ByteCompression.decompress(0, packed, 4));
        } finally { release.countDown(); pool.shutdownNow(); }
    }
}
