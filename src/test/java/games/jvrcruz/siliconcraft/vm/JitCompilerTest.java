package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.TestScc;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

public class JitCompilerTest {

    private static VirtualCpu runProgram(List<String> lines, int ramSize, int maxCycles, boolean jitEnabled) {
        return runProgram(InstructionSet.ALL_INSTRUCTIONS_SET, lines, ramSize, maxCycles, jitEnabled);
    }

    private static VirtualCpu runProgram(Set<String> isa, List<String> lines, int ramSize, int maxCycles, boolean jitEnabled) {
        var asm = TestScc.assemble(lines);
        assertTrue(asm.success(), "Assembly failed: " + asm.errors());
        VirtualCpu cpu = new VirtualCpu();
        cpu.setJitEnabled(jitEnabled);
        cpu.configure(isa, ramSize, asm.bytecode(), false, 0);
        cpu.powerOn();
        cpu.tick(maxCycles, 2_000_000_000L);
        return cpu;
    }

    private static void assertCpuParity(VirtualCpu expectedInterp, VirtualCpu actualJit, int ramCheckWords) {
        assertEquals(expectedInterp.getState(), actualJit.getState(), "State mismatch: jit err=" + actualJit.getErrorMessage());
        assertEquals(expectedInterp.getPc(), actualJit.getPc(), "PC mismatch");
        assertEquals(expectedInterp.getRegA(), actualJit.getRegA(), "RegA mismatch");
        assertEquals(expectedInterp.getRegB(), actualJit.getRegB(), "RegB mismatch");
        assertEquals(expectedInterp.getRegC(), actualJit.getRegC(), "RegC mismatch");
        assertEquals(expectedInterp.getRegD(), actualJit.getRegD(), "RegD mismatch");
        assertEquals(expectedInterp.isFlagZ(), actualJit.isFlagZ(), "FlagZ mismatch");
        assertEquals(expectedInterp.isFlagS(), actualJit.isFlagS(), "FlagS mismatch");
        assertEquals(expectedInterp.getErrorMessage(), actualJit.getErrorMessage(), "Error message mismatch");
        assertEquals(expectedInterp.getTerminalOutput(), actualJit.getTerminalOutput(), "Terminal output mismatch");
        assertEquals(List.copyOf(expectedInterp.getCallStack()), List.copyOf(actualJit.getCallStack()), "Call stack mismatch");
        assertEquals(List.copyOf(expectedInterp.getDataStack()), List.copyOf(actualJit.getDataStack()), "Data stack mismatch");
        for (int i = 0; i < ramCheckWords; i++) {
            assertEquals(expectedInterp.getRam()[i], actualJit.getRam()[i], "RAM[" + i + "] mismatch");
        }
    }

    @Test
    void cpuJitMatchesInterpreterAcrossAluFlagsBranchesAndAddressingModes() {
        List<String> program = List.of(
                "MOV A, 15",
                "MOV B, -4",
                "ADD A, B",          // A = 11, Z=0, S=0
                "MOV C, FLAGS",      // C = 0
                "MOV [0], C",
                "SUB B, 10",         // B = -14, Z=0, S=1
                "MOV D, FLAGS",      // D = 2
                "MOV [1], D",
                "CMP A, 11",         // Z=1, S=0
                "MOV [2], FLAGS",    // 1
                "JNZ fail",
                "MOV A, -5",
                "CMP A, 5",          // -10 -> S=1, Z=0 (signed <)
                "JL lt_ok",
                "JMP fail",
                "lt_ok:",
                "JLE le_ok",
                "JMP fail",
                "le_ok:",
                "MOV A, 20",
                "CMP A, 10",         // +10 -> S=0, Z=0 (signed >)
                "JG gt_ok",
                "JMP fail",
                "gt_ok:",
                "JGE ge_ok",
                "JMP fail",
                "ge_ok:",
                "MOV B, 10",
                "MOV [B], 1234",
                "MOV [B + 3], 5678",
                "MOV A, [B + 3]",
                "ADD A, [B]",        // 6912
                "MUL A, 2",          // 13824
                "DIV A, 3",          // 4608
                "MOD A, 100",        // 8
                "SHL A, 4",          // 128
                "SHR A, 2",          // 32
                "OR A, 5",           // 37
                "XOR A, 3",          // 38
                "AND A, 0xFF",       // 38
                "NOT B",             // ~10 = -11
                "INC B",             // -10
                "DEC B",             // -11
                "MOV [4], B",
                "MOV C, PC",         // nextPc
                "MOV [5], C",
                "OUT \"VAL=\", 0",
                "OUT A",
                "HLT",
                "fail:",
                "MOV [99], -1",
                "HLT"
        );

        VirtualCpu interp = runProgram(program, 256, 1000, false);
        VirtualCpu jit = runProgram(program, 256, 1000, true);

        assertTrue(jit.isJitCompiled());
        assertEquals(VirtualCpu.State.HALTED, jit.getState());
        assertEquals(38, jit.getRegA());
        assertEquals(-11, jit.getRam()[4]);
        assertCpuParity(interp, jit, 128);
    }

    @Test
    void cpuJitMatchesInterpreterOnRecursionStackPcWriteAndGalloc() {
        List<String> program = List.of(
                "GALLOC 0, 128",
                "GALLOC 16, 128",
                "MOV [10], A",
                "MOV [A], 0xCAFE",
                "PUSH 11",
                "PUSH 22",
                "MOV A, 6",
                "CALL fact",
                "MOV [11], A",
                "POP C",
                "POP D",
                "MOV [12], C",
                "MOV [13], D",
                "MOV PC, done_label",
                "MOV [14], 999", // skipped by MOV PC
                "done_label:",
                "HLT",
                "fact:",
                "CMP A, 1",
                "JLE fact_base",
                "PUSH A",
                "DEC A",
                "CALL fact",
                "POP B",
                "MUL A, B",
                "RET",
                "fact_base:",
                "MOV A, 1",
                "RET"
        );

        VirtualCpu interp = runProgram(program, 512, 5000, false);
        VirtualCpu jit = runProgram(program, 512, 5000, true);

        assertEquals(VirtualCpu.State.HALTED, jit.getState());
        assertEquals(720, jit.getRam()[11]);
        assertEquals(22, jit.getRam()[12]);
        assertEquals(11, jit.getRam()[13]);
        assertEquals(0, jit.getRam()[14]);
        assertCpuParity(interp, jit, 256);
    }

    @Test
    void cpuJitPreservesExactExceptionMessagesAndIvtHandlers() {
        // 1. Unhandled div by zero exact message
        List<String> divZero = List.of("MOV A, 10", "MOV B, 0", "DIV A, B", "HLT");
        VirtualCpu divInterp = runProgram(divZero, 64, 50, false);
        VirtualCpu divJit = runProgram(divZero, 64, 50, true);
        assertEquals(VirtualCpu.State.ERROR, divJit.getState());
        assertTrue(divJit.getErrorMessage().contains("Exception not handled: Division by zero"));
        assertCpuParity(divInterp, divJit, 64);

        // 2. Unhandled out-of-bounds exact message
        List<String> oob = List.of("MOV A, [500]", "HLT");
        VirtualCpu oobInterp = runProgram(oob, 64, 50, false);
        VirtualCpu oobJit = runProgram(oob, 64, 50, true);
        assertEquals(VirtualCpu.State.ERROR, oobJit.getState());
        assertTrue(oobJit.getErrorMessage().contains("Exception not handled: RAM address 500 out of bounds"));
        assertCpuParity(oobInterp, oobJit, 64);

        // 3. Handled div zero, OOB, stack fault, and software INT
        List<String> handled = List.of(
                "IVEC 0, h_div",
                "IVEC 2, h_oob",
                "IVEC 3, h_stk",
                "IVEC 5, h_sw",
                "MOV A, 10",
                "DIV A, 0",
                "MOV [0], A",
                "MOV A, [999]",
                "MOV [1], A",
                "POP B",
                "MOV [2], B",
                "INT 5",
                "MOV [3], A",
                "HLT",
                "h_div:",
                "MOV A, 111",
                "IRET",
                "h_oob:",
                "MOV A, 222",
                "IRET",
                "h_stk:",
                "MOV B, 333",
                "IRET",
                "h_sw:",
                "MOV A, 444",
                "IRET"
        );
        VirtualCpu hInterp = runProgram(handled, 64, 500, false);
        VirtualCpu hJit = runProgram(handled, 64, 500, true);
        assertEquals(VirtualCpu.State.HALTED, hJit.getState());
        assertEquals(111, hJit.getRam()[0]);
        assertEquals(222, hJit.getRam()[1]);
        assertEquals(333, hJit.getRam()[2]);
        assertEquals(444, hJit.getRam()[3]);
        assertCpuParity(hInterp, hJit, 16);

        // 4. Illegal instruction handled via VEC_ILLEGAL_OPCODE (1)
        Set<String> noMulIsa = Set.of("MOV", "IVEC", "IRET", "HLT");
        List<String> illegalProg = List.of(
                "IVEC 1, h_ill",
                "MOV A, 7",
                "MUL A, 3",
                "MOV [0], A",
                "HLT",
                "h_ill:",
                "MOV A, 777",
                "IRET"
        );
        VirtualCpu illInterp = runProgram(noMulIsa, illegalProg, 64, 200, false);
        VirtualCpu illJit = runProgram(noMulIsa, illegalProg, 64, 200, true);
        assertEquals(VirtualCpu.State.HALTED, illJit.getState());
        assertEquals(777, illJit.getRam()[0]);
        assertCpuParity(illInterp, illJit, 16);
    }

    @Test
    void cpuJitHandlesInterruptsSleepEmptyEofAndSexec() {
        List<String> irqProg = List.of(
                "IVEC 10, on_key",
                "SLEEP 2",
                "wait_loop:",
                "CMP [0], 0",
                "JZ wait_loop",
                "HLT",
                "on_key:",
                "MOV [1], A",
                "MOV [0], 1",
                "IRET"
        );
        var asm = TestScc.assemble(irqProg);
        assertTrue(asm.success());
        VirtualCpu jit = new VirtualCpu();
        jit.setJitEnabled(true);
        jit.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, asm.bytecode(), false, 0);
        jit.powerOn();
        VirtualCpu interp = new VirtualCpu();
        interp.setJitEnabled(false);
        interp.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, asm.bytecode(), false, 0);
        interp.powerOn();
        interp.tick(20);

        jit.tick(20); // executes SLEEP 2 and pauses
        assertEquals(VirtualCpu.State.RUNNING, jit.getState());
        assertEquals(interp.getSleepTicksRemaining(), jit.getSleepTicksRemaining());
        assertEquals(2, jit.getSleepTicksRemaining());
        jit.tick(20); // decrements sleepTicksRemaining -> 1
        assertEquals(1, jit.getSleepTicksRemaining());

        jit.queueKeyboardInterrupt('K');
        jit.tick(50);
        assertEquals(VirtualCpu.State.HALTED, jit.getState());
        assertEquals('K', jit.getRam()[1]);

        // Empty program terminates cleanly at EOF
        VirtualCpu emptyJit = new VirtualCpu();
        emptyJit.setJitEnabled(true);
        emptyJit.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, new byte[0], false, 0);
        emptyJit.powerOn();
        emptyJit.tick(10);
        assertEquals(VirtualCpu.State.HALTED, emptyJit.getState());
        assertTrue(emptyJit.getTerminalOutput().contains("[PROGRAM TERMINATED: END OF FILE]"));

        // SEXEC replaces program and recompiles JIT
        var driveProg = TestScc.assemble(List.of("MOV A, 9876", "MOV [5], A", "HLT"));
        assertTrue(driveProg.success());
        var launcher = TestScc.assemble(List.of("MOV A, 1234", "SEXEC 0", "HLT"));
        assertTrue(launcher.success());

        VirtualCpu sexecJit = new VirtualCpu();
        sexecJit.setJitEnabled(true);
        sexecJit.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, launcher.bytecode(), true, 1024);
        sexecJit.setDriveBinary(0, driveProg.bytecode());
        sexecJit.powerOn();
        sexecJit.tick(100);
        assertEquals(VirtualCpu.State.HALTED, sexecJit.getState(), sexecJit.getErrorMessage());
        assertEquals(9876, sexecJit.getRegA());
        assertEquals(9876, sexecJit.getRam()[5]);
        assertTrue(sexecJit.getJitCompileCount() >= 2, "SEXEC should recompile target binary");
    }

    @Test
    void cpuJitMultiChunkCrossChunkBranchesAndCallsMatchInterpreter() {
        List<String> lines = new ArrayList<>();
        lines.add("MOV A, 1");
        lines.add("JMP chunk2_start");
        for (int i = 0; i < 130; i++) {
            lines.add("NOP");
        }
        lines.add("chunk1_fn:");
        lines.add("ADD A, 40");
        lines.add("RET");
        for (int i = 0; i < 130; i++) {
            lines.add("NOP");
        }
        lines.add("chunk2_start:");
        lines.add("CALL chunk1_fn");
        lines.add("MUL A, 3");
        lines.add("MOV [0], A");
        lines.add("HLT");

        assertTrue(lines.size() > CpuJitCompiler.CHUNK_SIZE * 2);

        VirtualCpu interp = runProgram(lines, 64, 500, false);
        VirtualCpu jit = runProgram(lines, 64, 500, true);

        assertEquals(VirtualCpu.State.HALTED, jit.getState());
        assertEquals(123, jit.getRam()[0]);
        assertCpuParity(interp, jit, 16);
    }

    @Test
    void cpuClockSliceTargetsExecuteCleanlyWithinBudget() {
        assertEquals(485_000, ComputerThreadManager.CYCLES_PER_SLICE);

        List<String> tightLoop = List.of(
                "MOV A, 0",
                "loop:",
                "INC A",
                "JMP loop"
        );
        var asm = TestScc.assemble(tightLoop);
        assertTrue(asm.success());
        VirtualCpu cpu = new VirtualCpu();
        cpu.setJitEnabled(true);
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 256, asm.bytecode(), false, 0);
        cpu.powerOn();

        cpu.tick(ComputerThreadManager.CYCLES_PER_SLICE);
        int before = cpu.getRegA();
        long t0 = System.nanoTime();
        cpu.tick(ComputerThreadManager.CYCLES_PER_SLICE);
        long cpuElapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        int delta = cpu.getRegA() - before;

        assertTrue(delta > 100_000, "485k JIT slice should execute well over 100k loop iterations, got " + delta);
        assertTrue(cpuElapsedMs < 25, "485k JIT slice should run in a few ms, took " + cpuElapsedMs + " ms");
    }

    @Test
    void hugeMillionInstructionProgramCompilesLazilyAndEvictsChunksSafely() {
        int totalInstructions = 1_300_000;
        long[] code = new long[totalInstructions];
        List<BinaryBytecode.ExtOperand> ext = new ArrayList<>();
        long nop = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_NOP, List.of(), 0, ext);
        Arrays.fill(code, nop);

        int subPc = 650_000;
        int farPc = 1_299_000;

        code[0] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_MOV, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_REG, BinaryBytecode.REG_A, 0),
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_IMM, 0, 10)
        ), 0, ext);
        code[1] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_JMP, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_IMM, 0, farPc)
        ), 0, ext);

        code[subPc] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_ADD, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_REG, BinaryBytecode.REG_A, 0),
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_IMM, 0, 5)
        ), 0, ext);
        code[subPc + 1] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_RET, List.of(), 0, ext);

        code[farPc] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_ADD, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_REG, BinaryBytecode.REG_A, 0),
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_IMM, 0, 32)
        ), 0, ext);
        code[farPc + 1] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_CALL, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_IMM, 0, subPc)
        ), 0, ext);
        code[farPc + 2] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_MUL, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_REG, BinaryBytecode.REG_A, 0),
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_IMM, 0, 2)
        ), 0, ext);
        code[farPc + 3] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_MOV, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_RAM_IMM, 0, 0),
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_REG, BinaryBytecode.REG_A, 0)
        ), 0, ext);
        code[farPc + 4] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_HLT, List.of(), 0, ext);

        byte[] scbc = BinaryBytecode.encodeScbc(new BinaryBytecode.ProgramImage(
                code, new String[0], ext.toArray(new BinaryBytecode.ExtOperand[0]), List.of()
        ));

        VirtualCpu jit = new VirtualCpu();
        jit.setJitEnabled(true);
        jit.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 256, scbc, false, 0);
        jit.powerOn();

        VirtualCpu interp = new VirtualCpu();
        interp.setJitEnabled(false);
        interp.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 256, scbc, false, 0);
        interp.powerOn();

        long t0 = System.nanoTime();
        for (int s = 0; s < 5 && jit.getState() == VirtualCpu.State.RUNNING; s++) {
            jit.tick(1000);
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        interp.tick(1000);

        assertEquals(VirtualCpu.State.HALTED, jit.getState(), jit.getErrorMessage());
        assertEquals(94, jit.getRegA());
        assertEquals(94, jit.getRam()[0]);
        assertCpuParity(interp, jit, 16);
        assertTrue(jit.jitProgram.getCompiledChunkCount() <= 10,
                "Only reached chunks should compile, got " + jit.jitProgram.getCompiledChunkCount());
        assertTrue(elapsedMs < 1000, "Lazy 1.3M-instruction JIT should initialize & run cleanly, took " + elapsedMs + " ms");

        // Exercise cache eviction across > maxResidentChunks distinct chunks and re-enter evicted chunk 0
        int residentCap = 16;
        int totalSweepChunks = 24;
        int sweepCount = totalSweepChunks * CpuJitCompiler.CHUNK_SIZE;
        long[] sweepCode = new long[sweepCount];
        long incA = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_INC, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_REG, BinaryBytecode.REG_A, 0)
        ), 0, ext);
        Arrays.fill(sweepCode, incA);
        sweepCode[0] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_CMP, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_REG, BinaryBytecode.REG_B, 0),
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_IMM, 0, 0)
        ), 0, ext);
        sweepCode[1] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_JZ, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_IMM, 0, 4)
        ), 0, ext);
        sweepCode[2] = incA;
        sweepCode[3] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_HLT, List.of(), 0, ext);
        sweepCode[4] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_MOV, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_REG, BinaryBytecode.REG_B, 0),
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_IMM, 0, 1)
        ), 0, ext);
        sweepCode[sweepCount - 1] = BinaryBytecode.encodeInstruction(BinaryBytecode.OP_JMP, List.of(
                new BinaryBytecode.ExtOperand(BinaryBytecode.MODE_IMM, 0, 0)
        ), 0, ext);

        byte[] sweepScbc = BinaryBytecode.encodeScbc(new BinaryBytecode.ProgramImage(
                sweepCode, new String[0], ext.toArray(new BinaryBytecode.ExtOperand[0]), List.of()
        ));
        VirtualCpu sweepCpu = new VirtualCpu();
        sweepCpu.setJitEnabled(true);
        sweepCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 256, sweepScbc, false, 0);
        sweepCpu.powerOn();
        boolean[] isaMask = new boolean[BinaryBytecode.MAX_OPCODE_ID + 1];
        Arrays.fill(isaMask, true);
        sweepCpu.jitProgram = CpuJitCompiler.compileForTest(
                sweepCode, ext.toArray(new BinaryBytecode.ExtOperand[0]), isaMask, residentCap
        );
        for (int s = 0; s < 10 && sweepCpu.getState() == VirtualCpu.State.RUNNING; s++) {
            sweepCpu.tick(ComputerThreadManager.CYCLES_PER_SLICE, 200_000_000L);
        }
        assertEquals(VirtualCpu.State.HALTED, sweepCpu.getState(), sweepCpu.getErrorMessage());
        assertEquals(sweepCount - 5, sweepCpu.getRegA());
        assertEquals(1, sweepCpu.getRegB());
        assertEquals(totalSweepChunks + 1, sweepCpu.jitProgram.getCompiledChunkCount());
    }

    @Test
    void boundedStacksRaiseStackFaultInsteadOfOutOfMemory() {
        List<String> recCall = List.of("loop:", "CALL loop");
        VirtualCpu callCpu = runProgram(recCall, 64, 200_000, true);
        assertEquals(VirtualCpu.State.ERROR, callCpu.getState());
        assertTrue(callCpu.getErrorMessage().contains("Call stack overflow"), callCpu.getErrorMessage());

        List<String> handledCall = List.of(
                "IVEC 3, on_fault",
                "loop:",
                "CALL loop",
                "HLT",
                "on_fault:",
                "MOV [0], 777",
                "HLT"
        );
        VirtualCpu handledCpu = runProgram(handledCall, 64, 200_000, true);
        assertEquals(VirtualCpu.State.HALTED, handledCpu.getState(), handledCpu.getErrorMessage());
        assertEquals(777, handledCpu.getRam()[0]);

        List<String> pushLoop = List.of("loop:", "PUSH 42", "JMP loop");
        VirtualCpu pushCpu = runProgram(pushLoop, 64, 200_000, true);
        assertEquals(VirtualCpu.State.ERROR, pushCpu.getState());
        assertTrue(pushCpu.getErrorMessage().contains("Data stack overflow"), pushCpu.getErrorMessage());

        List<String> intLoop = List.of("IVEC 5, isr", "INT 5", "HLT", "isr:", "INT 5", "IRET");
        VirtualCpu intCpu = runProgram(intLoop, 64, 20_000, true);
        assertEquals(VirtualCpu.State.ERROR, intCpu.getState());
        assertTrue(intCpu.getErrorMessage().contains("Interrupt stack overflow"), intCpu.getErrorMessage());
    }

    @Test
    void boundedAudioQueueAndLineBufferPreventUnboundedGrowth() {
        List<String> audioProg = List.of(
                "ATONE 440, 1000000",
                "ABUFW 0, 1000000",
                "ASTAT A",
                "MOV [0], A",
                "HLT"
        );
        VirtualCpu audioCpu = runProgram(audioProg, 256, 100, true);
        assertEquals(VirtualCpu.State.HALTED, audioCpu.getState(), audioCpu.getErrorMessage());
        assertTrue(audioCpu.getRam()[0] <= 262_144, "Audio queue must remain strictly bounded");
        byte[] drained = audioCpu.pollAudioSamples();
        assertNotNull(drained);
        assertEquals(audioCpu.getRam()[0], drained.length);
        assertEquals(0, audioCpu.jitAStat());

        List<String> outProg = List.of(
                "MOV A, 1500",
                "loop:",
                "OUT \"AAAA\", 0",
                "DEC A",
                "JNZ loop",
                "HLT"
        );
        VirtualCpu outCpu = runProgram(outProg, 64, 20_000, true);
        assertEquals(VirtualCpu.State.HALTED, outCpu.getState(), outCpu.getErrorMessage());
        assertFalse(outCpu.getTerminalOutput().isEmpty());
        assertTrue(outCpu.getTerminalOutput().size() <= 61);
    }

    @Test
    void cpuJitTier2SingleAndMultiBankRegionsMatchInterpreter() {
        List<String> sparseLines = new ArrayList<>();
        sparseLines.add("MOV B, 60");
        sparseLines.add("loop:");
        for (int c = 1; c <= 14; c++) {
            sparseLines.add("CALL fn_" + c);
        }
        sparseLines.add("DEC B");
        sparseLines.add("JNZ loop");
        sparseLines.add("MOV [0], A");
        sparseLines.add("HLT");
        for (int c = 1; c <= 14; c++) {
            while (sparseLines.size() < c * 130) {
                sparseLines.add("NOP");
            }
            sparseLines.add("fn_" + c + ":");
            sparseLines.add("INC A");
            sparseLines.add("RET");
        }

        VirtualCpu sparseInterp = runProgram(sparseLines, 128, 200_000, false);
        VirtualCpu sparseJit = runProgram(sparseLines, 128, 200_000, true);
        assertEquals(VirtualCpu.State.HALTED, sparseJit.getState(), sparseJit.getErrorMessage());
        assertEquals(60 * 14, sparseJit.getRegA());
        assertCpuParity(sparseInterp, sparseJit, 32);

        List<String> denseLines = new ArrayList<>();
        denseLines.add("MOV B, 40");
        denseLines.add("dense_loop:");
        denseLines.add("CALL d1");
        denseLines.add("DEC B");
        denseLines.add("JNZ dense_loop");
        denseLines.add("MOV [1], A");
        denseLines.add("HLT");
        while (denseLines.size() < CpuJitCompiler.CHUNK_SIZE) {
            denseLines.add("INC C");
        }
        for (int c = 1; c <= 3; c++) {
            int chunkEndTarget = (c + 1) * CpuJitCompiler.CHUNK_SIZE;
            denseLines.add("d" + c + ":");
            for (int j = 0; j < 110; j++) {
                denseLines.add("INC A");
            }
            if (c < 3) {
                denseLines.add("CALL d" + (c + 1));
            }
            denseLines.add("RET");
            while (denseLines.size() < chunkEndTarget + c) {
                denseLines.add("INC D");
            }
        }

        VirtualCpu denseInterp = runProgram(denseLines, 128, 500_000, false);
        VirtualCpu denseJit = runProgram(denseLines, 128, 500_000, true);
        assertEquals(VirtualCpu.State.HALTED, denseJit.getState(), denseJit.getErrorMessage());
        assertEquals(40 * 330, denseJit.getRegA());
        assertCpuParity(denseInterp, denseJit, 32);

        var targetAsm = TestScc.assemble(List.of("ADD A, 500", "MOV [3], A", "HLT"));
        assertTrue(targetAsm.success());
        List<String> launcherLines = new ArrayList<>();
        launcherLines.add("MOV B, 50");
        launcherLines.add("warm:");
        launcherLines.add("CALL step_fn");
        launcherLines.add("DEC B");
        launcherLines.add("JNZ warm");
        launcherLines.add("SEXEC 0");
        launcherLines.add("HLT");
        while (launcherLines.size() < 135) {
            launcherLines.add("NOP");
        }
        launcherLines.add("step_fn:");
        launcherLines.add("INC A");
        launcherLines.add("RET");
        var launcherAsm = TestScc.assemble(launcherLines);
        assertTrue(launcherAsm.success());

        VirtualCpu sexecInterp = new VirtualCpu();
        sexecInterp.setJitEnabled(false);
        sexecInterp.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 128, launcherAsm.bytecode(), true, 1024);
        sexecInterp.setDriveBinary(0, targetAsm.bytecode());
        sexecInterp.powerOn();
        sexecInterp.tick(50_000);

        VirtualCpu sexecJit = new VirtualCpu();
        sexecJit.setJitEnabled(true);
        sexecJit.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 128, launcherAsm.bytecode(), true, 1024);
        sexecJit.setDriveBinary(0, targetAsm.bytecode());
        sexecJit.powerOn();
        sexecJit.tick(50_000);

        assertEquals(VirtualCpu.State.HALTED, sexecJit.getState(), sexecJit.getErrorMessage());
        assertEquals(550, sexecJit.getRam()[3]);
        assertCpuParity(sexecInterp, sexecJit, 32);
    }

    @Test
    void cpuJitFastForwardsLeadingAndTrailingNopsWithExactCyclesAndEof() {
        List<String> lines = new ArrayList<>();
        lines.add("MOV B, 40");
        lines.add("loop:");
        lines.add("CALL chunk1_lead");
        lines.add("DEC B");
        lines.add("JNZ loop");
        lines.add("JMP chunk2_tail");
        while (lines.size() < CpuJitCompiler.CHUNK_SIZE + 5) {
            lines.add("NOP");
        }
        lines.add("chunk1_lead:");
        lines.add("INC A");
        lines.add("RET");
        while (lines.size() < CpuJitCompiler.CHUNK_SIZE * 2 + 2) {
            lines.add("NOP");
        }
        lines.add("chunk2_tail:");
        lines.add("MOV [0], A");
        for (int i = 0; i < 45; i++) {
            lines.add("NOP");
        }

        VirtualCpu interp = runProgram(lines, 64, 100_000, false);
        VirtualCpu jit = runProgram(lines, 64, 100_000, true);
        assertEquals(VirtualCpu.State.HALTED, jit.getState(), jit.getErrorMessage());
        assertEquals(40, jit.getRam()[0]);
        assertTrue(jit.getTerminalOutput().contains("[PROGRAM TERMINATED: END OF FILE]"));
        assertCpuParity(interp, jit, 16);
    }

    @Test
    void cpuJitMatchesInterpreterOnPadAxisAndInputInterrupts() {
        List<String> lines = new ArrayList<>();
        lines.add("IVEC KEYBOARD, kb_isr");
        lines.add("IVEC MOUSE_CLICK, click_isr");
        lines.add("IVEC MOUSE_MOVE, move_isr");
        lines.add("MOV [6], 0");
        lines.add("wait_events:");
        lines.add("CMP [6], 3");
        lines.add("JL wait_events");
        lines.add("INPAD A");
        lines.add("MOV [10], A");
        lines.add("INPAD A, 1");
        lines.add("MOV [11], A");
        lines.add("INAXIS A, 0, 0");
        lines.add("MOV [12], A");
        lines.add("INAXIS A, 0, 4");
        lines.add("MOV [13], A");
        lines.add("INPAD A, -2");
        lines.add("MOV [14], A");
        lines.add("INPAD A, -1");
        lines.add("MOV [15], A");
        lines.add("INPAD A, -1");
        lines.add("MOV [16], A");
        lines.add("HLT");
        while (lines.size() < CpuJitCompiler.CHUNK_SIZE + 8) {
            lines.add("NOP");
        }
        lines.add("kb_isr:");
        lines.add("MOV [0], A");
        lines.add("INC [6]");
        lines.add("IRET");
        lines.add("click_isr:");
        lines.add("MOV [1], A");
        lines.add("MOV [2], B");
        lines.add("MOV [3], C");
        lines.add("INC [6]");
        lines.add("IRET");
        lines.add("move_isr:");
        lines.add("MOV [4], A");
        lines.add("MOV [5], B");
        lines.add("INC [6]");
        lines.add("IRET");

        var asm = TestScc.assemble(lines);
        assertTrue(asm.success(), "Assembly failed: " + asm.errors());

        VirtualCpu interp = new VirtualCpu();
        VirtualCpu jit = new VirtualCpu();
        jit.setJitEnabled(true);
        interp.setJitEnabled(false);

        for (VirtualCpu cpu : List.of(interp, jit)) {
            cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 256, asm.bytecode(), false, 0);
            cpu.powerOn();
            cpu.setGamepadState(0, new GamepadState(VirtualCpu.PAD_A | VirtualCpu.PAD_RIGHT, -600, 250, 0, 0, 875, 0));
            cpu.setGamepadState(1, GamepadState.NEUTRAL.withButtons(VirtualCpu.PAD_START));
            cpu.tick(20);
            cpu.queueKeyboardInterrupt('Z');
            cpu.queueMouseMoveInterrupt(320, 180);
            cpu.queueMouseClickInterrupt(400, 220, 1);
            cpu.tick(200_000, 100_000_000L);
        }

        assertEquals(VirtualCpu.State.HALTED, jit.getState(), jit.getErrorMessage());
        assertEquals('Z', jit.getRam()[0]);
        assertEquals(400, jit.getRam()[1]);
        assertEquals(220, jit.getRam()[2]);
        assertEquals(1, jit.getRam()[3]);
        assertEquals(320, jit.getRam()[4]);
        assertEquals(180, jit.getRam()[5]);
        assertEquals(VirtualCpu.PAD_A | VirtualCpu.PAD_RIGHT, jit.getRam()[10]);
        assertEquals(VirtualCpu.PAD_START, jit.getRam()[11]);
        assertEquals(-600, jit.getRam()[12]);
        assertEquals(875, jit.getRam()[13]);
        assertEquals('Z', jit.getRam()[14]);
        assertEquals('Z', jit.getRam()[15]);
        assertEquals(-1, jit.getRam()[16]);
        assertCpuParity(interp, jit, 32);
    }

    @Test
    void unhandledMouseMoveDoesNotMaskKeyboardInterruptOrSleepWake() {
        List<String> lines = List.of(
                "IVEC KEYBOARD, on_key",
                "SLEEP 100",
                "HLT",
                "on_key:",
                "MOV [0], A",
                "IRET"
        );
        var asm = TestScc.assemble(lines);
        assertTrue(asm.success(), "Assembly failed: " + asm.errors());

        VirtualCpu cpu = new VirtualCpu();
        cpu.setJitEnabled(true);
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, asm.bytecode(), false, 0);
        cpu.powerOn();
        cpu.tick(50);
        assertEquals(VirtualCpu.State.RUNNING, cpu.getState());

        cpu.queueMouseMoveInterrupt(10, 20);
        cpu.queueMouseMoveInterrupt(15, 25);
        cpu.queueKeyboardInterrupt('K');

        cpu.tick(100);
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        assertEquals('K', cpu.getRam()[0]);
        assertEquals(0, cpu.getInterruptQueueSize());
    }

    @Test
    void vblankTimerRespectsWallClockCadenceAndDoesNotStarveInputsUnderJit() throws InterruptedException {
        List<String> lines = List.of(
                "IVEC VBLANK, on_vblank",
                "IVEC KEYBOARD, on_key",
                "VBLANK 1",
                "loop:",
                "INPAD A, 0",
                "MOV [2], A",
                "INAXIS A, 0, 0",
                "MOV [3], A",
                "JMP loop",
                "on_vblank:",
                "INC [0]",
                "IRET",
                "on_key:",
                "MOV [1], A",
                "IRET"
        );
        var asm = TestScc.assemble(lines);
        assertTrue(asm.success(), "Assembly failed: " + asm.errors());

        VirtualCpu cpu = new VirtualCpu();
        cpu.setJitEnabled(true);
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, asm.bytecode(), false, 0);
        cpu.powerOn();

        ComputerHost host = new ComputerHost() {
            @Override
            public VirtualCpu getCpu() {
                return cpu;
            }

            @Override
            public boolean isRemoved() {
                return false;
            }

            @Override
            public void tickAsyncCpu(int cycles) {
                cpu.tick(cycles, 1_500_000L);
            }
        };

        ComputerThreadManager.shutdown();
        try {
            ComputerThreadManager.register(host);
            Thread.sleep(160);

            cpu.queueKeyboardInterrupt('Q');
            cpu.setGamepadState(0, new GamepadState(VirtualCpu.PAD_B, 777, 0, 0, 0, 0, 0));

            long deadline = System.currentTimeMillis() + 1000L;
            while ((cpu.getRam()[1] != 'Q'
                    || cpu.getRam()[2] != VirtualCpu.PAD_B
                    || cpu.getRam()[3] != 777)
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(5);
            }

            int vblanks = cpu.getRam()[0];
            assertEquals('Q', cpu.getRam()[1], "Keyboard interrupt must not be starved by VBLANK");
            assertEquals(VirtualCpu.PAD_B, cpu.getRam()[2], "INPAD must update promptly under JIT worker");
            assertEquals(777, cpu.getRam()[3], "INAXIS must update promptly under JIT worker");
            assertTrue(vblanks >= 3 && vblanks <= 40,
                    "60 Hz VBLANK over ~160ms should stay near wall-clock cadence (got " + vblanks + " interrupts)");
            assertEquals(VirtualCpu.State.RUNNING, cpu.getState(), cpu.getErrorMessage());
        } finally {
            ComputerThreadManager.shutdown();
        }
    }

    @Test
    void longExecutionAndResetRemainHealthyDuringTightJitLoops() {
        List<String> lines = List.of(
                "MOV C, 0",
                "loop:",
                "INC C",
                "CMP C, 5000000",
                "JL loop",
                "MOV [0], C",
                "HLT"
        );
        var asm = TestScc.assemble(lines);
        assertTrue(asm.success(), "Assembly failed: " + asm.errors());

        VirtualCpu cpu = new VirtualCpu();
        cpu.setJitEnabled(true);
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, asm.bytecode(), false, 0);
        cpu.powerOn();

        for (int i = 0; i < 40 && cpu.getState() == VirtualCpu.State.RUNNING; i++) {
            cpu.tick(1_000_000, 100_000_000L);
        }
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        assertEquals(5_000_000, cpu.getRam()[0]);

        cpu.reset();
        cpu.powerOn();
        for (int i = 0; i < 40 && cpu.getState() == VirtualCpu.State.RUNNING; i++) {
            cpu.tick(1_000_000, 100_000_000L);
        }
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        assertEquals(5_000_000, cpu.getRam()[0]);
    }

    @Test
    void heavyFramebufferSlicesRespectWallTimeBudget() {
        var fbAsm = TestScc.assemble(List.of(
                "FBMODE 1",
                "MOV A, 0xFF010203",
                "loop:",
                "FBCLR A",
                "ADD A, 0x00010203",
                "JMP loop"
        ));
        assertTrue(fbAsm.success(), "Assembly failed: " + fbAsm.errors());

        VirtualCpu cpu = new VirtualCpu();
        cpu.setJitEnabled(true);
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, fbAsm.bytecode(), false, 0);
        cpu.powerOn();

        for (int i = 0; i < 6; i++) {
            cpu.tick(ComputerThreadManager.CYCLES_PER_SLICE, 1_500_000L);
        }
        long cpuStart = System.nanoTime();
        cpu.tick(ComputerThreadManager.CYCLES_PER_SLICE, 1_500_000L);
        long cpuSliceMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cpuStart);
        assertTrue(cpuSliceMs < 25, "Tight JIT FBCLR slice must respect 1.5 ms budget, took " + cpuSliceMs + " ms");
    }

    @Test
    void asyncSleepUsesWallClockCadenceAndWakesImmediatelyOnInterrupt() throws Exception {
        var sleepAsm = TestScc.assemble(List.of(
                "MOV A, 1",
                "SLEEP 100",
                "MOV A, 2",
                "HLT"
        ));
        assertTrue(sleepAsm.success(), "Assembly failed: " + sleepAsm.errors());

        VirtualCpu timedCpu = new VirtualCpu();
        timedCpu.setJitEnabled(true);
        timedCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, sleepAsm.bytecode(), false, 0);
        timedCpu.powerOn();

        ComputerHost timedHost = new ComputerHost() {
            @Override
            public VirtualCpu getCpu() {
                return timedCpu;
            }

            @Override
            public boolean isRemoved() {
                return false;
            }

            @Override
            public void tickAsyncCpu(int cycles) {
                timedCpu.tickAsync(cycles, 1_500_000L);
            }
        };

        long startMs = System.currentTimeMillis();
        ComputerThreadManager.register(timedHost);
        try {
            long deadline = startMs + 2000;
            while (timedCpu.getState() != VirtualCpu.State.HALTED && System.currentTimeMillis() < deadline) {
                Thread.sleep(2);
            }
            long elapsedMs = System.currentTimeMillis() - startMs;
            assertEquals(VirtualCpu.State.HALTED, timedCpu.getState());
            assertEquals(2, timedCpu.getRegA());
            assertTrue(elapsedMs >= 75 && elapsedMs < 400,
                    "SLEEP 100 on async worker must wait ~100 ms (1 ms/tick), took " + elapsedMs + " ms");
        } finally {
            ComputerThreadManager.unregister(timedHost);
            ComputerThreadManager.shutdown();
        }

        var frameSleepAsm = TestScc.assemble(List.of(
                "MOV A, 1",
                "SLEEP 20",
                "MOV A, 2",
                "HLT"
        ));
        assertTrue(frameSleepAsm.success(), "Assembly failed: " + frameSleepAsm.errors());

        VirtualCpu frameCpu = new VirtualCpu();
        frameCpu.setJitEnabled(true);
        frameCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, frameSleepAsm.bytecode(), false, 0);
        frameCpu.powerOn();

        ComputerHost frameHost = new ComputerHost() {
            @Override
            public VirtualCpu getCpu() {
                return frameCpu;
            }

            @Override
            public boolean isRemoved() {
                return false;
            }

            @Override
            public void tickAsyncCpu(int cycles) {
                frameCpu.tickAsync(cycles, 1_500_000L);
            }
        };

        long frameStartMs = System.currentTimeMillis();
        ComputerThreadManager.register(frameHost);
        try {
            long deadline = frameStartMs + 1000;
            while (frameCpu.getState() != VirtualCpu.State.HALTED && System.currentTimeMillis() < deadline) {
                Thread.sleep(2);
            }
            long frameElapsedMs = System.currentTimeMillis() - frameStartMs;
            assertEquals(VirtualCpu.State.HALTED, frameCpu.getState());
            assertEquals(2, frameCpu.getRegA());
            assertTrue(frameElapsedMs >= 15 && frameElapsedMs < 150,
                    "SLEEP 20 on async worker must wait ~20 ms (1 ms/tick), took " + frameElapsedMs + " ms");
        } finally {
            ComputerThreadManager.unregister(frameHost);
            ComputerThreadManager.shutdown();
        }

        var wakeAsm = TestScc.assemble(List.of(
                "IVEC 10, on_key",
                "SLEEP 2000",
                "MOV [0], 99",
                "HLT",
                "on_key:",
                "MOV [1], A",
                "IRET"
        ));
        assertTrue(wakeAsm.success(), "Assembly failed: " + wakeAsm.errors());

        VirtualCpu irqCpu = new VirtualCpu();
        irqCpu.setJitEnabled(true);
        irqCpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 64, wakeAsm.bytecode(), false, 0);
        irqCpu.powerOn();

        ComputerHost irqHost = new ComputerHost() {
            @Override
            public VirtualCpu getCpu() {
                return irqCpu;
            }

            @Override
            public boolean isRemoved() {
                return false;
            }

            @Override
            public void tickAsyncCpu(int cycles) {
                irqCpu.tickAsync(cycles, 1_500_000L);
            }
        };

        ComputerThreadManager.register(irqHost);
        try {
            long sleepWaitDeadline = System.currentTimeMillis() + 500;
            while (irqCpu.getSleepTicksRemaining() == 0 && System.currentTimeMillis() < sleepWaitDeadline) {
                Thread.sleep(2);
            }
            assertTrue(irqCpu.getSleepTicksRemaining() > 0, "CPU should have entered SLEEP 2000");

            long irqStartMs = System.currentTimeMillis();
            irqCpu.queueKeyboardInterrupt('Z');
            long wakeDeadline = irqStartMs + 500;
            while (irqCpu.getState() != VirtualCpu.State.HALTED && System.currentTimeMillis() < wakeDeadline) {
                Thread.sleep(2);
            }
            long wakeElapsedMs = System.currentTimeMillis() - irqStartMs;
            assertEquals(VirtualCpu.State.HALTED, irqCpu.getState());
            assertEquals('Z', irqCpu.getRam()[1]);
            assertEquals(99, irqCpu.getRam()[0]);
            assertTrue(wakeElapsedMs < 200, "Keyboard IRQ must wake SLEEP immediately, took " + wakeElapsedMs + " ms");
        } finally {
            ComputerThreadManager.unregister(irqHost);
            ComputerThreadManager.shutdown();
        }
    }

    @Test
    void cpuJitMatchesInterpreterOnScrollCopyClipAndExtendedBlit() {
        List<String> program = List.of(
                "FBMODE 1",
                "FBCLR 0xFF102030",

                // Draw distinct 4x4 grid cells at (10, 10) for scroll/copy verification
                "FBRECT 10, 10, 4, 4, 0xFFFF0000",
                "FBRECT 14, 10, 4, 4, 0xFF00FF00",
                "FBRECT 10, 14, 4, 4, 0xFF0000FF",

                // Scroll inside clipped region [10, 10, 12, 12] right by +2 and down by +1
                "FBCLIP 10, 10, 12, 12",
                "FBSCROLL 10, 10, 12, 12, 2, 1, 0xFF445566",

                // Attempts outside clip must be clipped out
                "FBSET 5, 5, 0xFFFFFFFF",
                "FBRECT 5, 5, 10, 10, 0xFFABCDEF",
                "FBLINE 0, 0, 30, 30, 0xFF778899",

                // Reset clip and draw full marker + overlapping FBCOPY_RECT in backward & forward directions
                "FBCLIP",
                "FBRECT 40, 40, 4, 4, 0xFF112233",
                "FBRECT 44, 40, 4, 4, 0xFF445566",
                "FBCOPY_RECT 40, 40, 8, 4, 42, 41", // overlapping right+down
                "FBCOPY_RECT 42, 41, 8, 4, 40, 39", // overlapping left+up

                // Prepare 4x2 source atlas in RAM at [100..] with alpha=0, alpha=128, alpha=255
                "MOV [100], 0x00111111", // transparent
                "MOV [101], 0xFF224466", // opaque
                "MOV [102], 0x80FF0000", // 50% red
                "MOV [103], 0xFF00FF00", // opaque green
                "MOV [104], 0xFFFFFFFF", // row 2
                "MOV [105], 0x00999999", // transparent
                "MOV [106], 0xFF123456",
                "MOV [107], 0x800000FF", // 50% blue

                // Draw background under target sprite at (80, 80)
                "FBRECT 80, 80, 12, 12, 0xFF004080",

                // Clip partially and blit 2x2 subrect (sx=1, sy=0, sw=2, sh=2, stride=4) scaled to 4x4 flipped X
                "FBCLIP 81, 81, 6, 6",
                "FBLITX 80, 80, 4, 4, 100, 4, 1, 0, 2, 2, 1", // FLIP_X=1 with alpha blending

                // Reset clip and blit same with FLIP_Y=2 | OPAQUE=4 (flags=6) at (90, 80)
                "FBCLIP",
                "FBLITX 90, 80, 2, 2, 100, 4, 0, 0, 2, 2, 6",

                // Scroll another viewport beyond bounds to test full-fill clamp
                "FBSCROLL 120, 20, 6, 6, 10, 0, 0xFF55AA00",
                "FBSWAP",
                "HLT"
        );

        VirtualCpu interp = runProgram(program, 512, 2000, false);
        VirtualCpu jit = runProgram(program, 512, 2000, true);

        assertEquals(VirtualCpu.State.HALTED, interp.getState(), interp.getErrorMessage());
        assertEquals(VirtualCpu.State.HALTED, jit.getState(), jit.getErrorMessage());
        assertTrue(jit.isJitCompiled());
        assertCpuParity(interp, jit, 128);
        assertArrayEquals(interp.getFramebuffer(), jit.getFramebuffer(),
                "Interpreter and JIT framebuffers must match pixel-for-pixel");

        int[] fb = jit.getFramebuffer();
        // Clip test: (5, 5) stayed clear color 0xFF102030; (11, 10) inside clip became rect 0xFFABCDEF; diagonal (10,10) took FBLINE 0xFF778899
        assertEquals(0xFF102030, fb[5 * VirtualCpu.FB_WIDTH + 5]);
        assertEquals(0xFFABCDEF, fb[10 * VirtualCpu.FB_WIDTH + 11]);
        assertEquals(0xFF778899, fb[10 * VirtualCpu.FB_WIDTH + 10]);

        // Scroll full fill clamp at (120, 20)
        assertEquals(0xFF55AA00, fb[20 * VirtualCpu.FB_WIDTH + 120]);
        assertEquals(0xFF55AA00, fb[25 * VirtualCpu.FB_WIDTH + 125]);

        // OPAQUE flag=6 (FLIP_Y | OPAQUE) at (90, 80):
        // Source row 1 (y=1 because FLIP_Y): col0=[104]=0xFFFFFFFF, col1=[105]=0x00999999 -> forced alpha 0xFF999999
        assertEquals(0xFFFFFFFF, fb[80 * VirtualCpu.FB_WIDTH + 90]);
        assertEquals(0xFF999999, fb[80 * VirtualCpu.FB_WIDTH + 91]);
        // Source row 0 (mapped to dst y=81): col0=[100]=0x00111111 -> 0xFF111111, col1=[101]=0xFF224466
        assertEquals(0xFF111111, fb[81 * VirtualCpu.FB_WIDTH + 90]);
        assertEquals(0xFF224466, fb[81 * VirtualCpu.FB_WIDTH + 91]);

        // Clipped/blended FBLITX at (80, 80..84): clip started at x=81,y=81 so (80,80) stayed 0xFF004080
        assertEquals(0xFF004080, fb[80 * VirtualCpu.FB_WIDTH + 80]);
        assertEquals(0xFF004080, fb[81 * VirtualCpu.FB_WIDTH + 80]);
        // At (81, 81): relX=1->sxOff=0->flipX=1 -> col sx=2 -> [102]=0x80FF0000 blended over 0xFF004080!
        int blendedPx = fb[81 * VirtualCpu.FB_WIDTH + 81];
        assertNotEquals(0xFF004080, blendedPx);
        assertEquals(0xFF, (blendedPx >>> 24) & 0xFF);
        assertTrue(((blendedPx >>> 16) & 0xFF) > 0x70); // Red blended in!
    }
}
