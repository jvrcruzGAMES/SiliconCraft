package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.Siliconcraft;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.invoke.MethodHandles;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tiered ASM-based JIT compiler translating SiliconCraft 64-bit {@code SCBC} bytecode directly into
 * Java 21 JVM bytecode using {@link MethodHandles.Lookup#defineHiddenClass}.
 *
 * <p>Execution uses three cooperative tiers to minimize startup latency while maximizing steady-state
 * throughput and keeping every generated JVM method well below HotSpot's 8 KB C2 HugeMethodLimit:
 * <ol>
 *   <li><b>Tier 0 (Fast Chunk-Aware Interpreter):</b> Cold/one-shot initialization code executes directly
 *       without JIT compilation delay or classloading spikes.</li>
 *   <li><b>Tier 1 (Per-Chunk JIT):</b> Once a 128-instruction chunk crosses its hot threshold, it compiles
 *       using {@link ClassWriter#COMPUTE_MAXS} and basic-block hoisted budget/timer/IRQ checks.</li>
 *   <li><b>Tier 2 (Monomorphic Compiled Region):</b> Frequently cross-jumping hot chunks consolidate into
 *       a single {@code CompiledRegion} hidden class with zero megamorphic dispatch and zero per-transition
 *       interrupt-JNI or field-sync exits.</li>
 * </ol>
 */
public final class CpuJitCompiler implements Opcodes {

    static final int CHUNK_SHIFT = 7;
    static final int CHUNK_SIZE = 1 << CHUNK_SHIFT; // 128 instructions per chunk method
    static final int MAX_RESIDENT_CHUNKS = 2048;    // Cap live hidden classes (~262k active instructions)

    static final int DEFAULT_HOT_THRESHOLD = 8;
    static final int MAX_BLOCK_LEN = 12;
    static final int PERIODIC_INTERVAL = 512;
    static final int PERIODIC_MASK = -PERIODIC_INTERVAL;
    static final int MAX_REGION_CHUNKS = 64;
    static final int REGION_BUILD_TRANSITIONS = 32;
    static final int MAX_REGION_REBUILDS = 12;
    static final int MAX_BANK_BYTECODE_ESTIMATE = 4200;

    private static final String CPU_INTERNAL = "games/jvrcruz/siliconcraft/vm/VirtualCpu";
    private static final String STATE_DESC = "Lgames/jvrcruz/siliconcraft/vm/VirtualCpu$State;";
    private static final String STATE_INTERNAL = "games/jvrcruz/siliconcraft/vm/VirtualCpu$State";
    private static final String PROGRAM_INTERNAL = "games/jvrcruz/siliconcraft/vm/CpuJitCompiler$CompiledCpuProgram";
    private static final String PROGRAM_DESC = "L" + PROGRAM_INTERNAL + ";";
    private static final String CHUNK_INTERNAL = "games/jvrcruz/siliconcraft/vm/CpuJitCompiler$CompiledChunk";
    private static final AtomicInteger CLASS_COUNTER = new AtomicInteger(1);

    private static final Object[] EMPTY_STACK = new Object[0];
    private static final Object[] EXCEPTION_STACK = new Object[]{"java/lang/Exception"};

    private static final String CHUNK_METHOD_DESC = "(L" + CPU_INTERNAL + ";IIIJ[II)J";

    // Local variable indices for static runChunk*(VirtualCpu cpu, int pc, int executed, int maxCycles, long startNanos, int[] ram, int nextPeriodic)
    private static final int L_CPU = 0;
    private static final int L_PC = 1;
    private static final int L_EXECUTED = 2;
    private static final int L_MAX_CYCLES = 3;
    private static final int L_START_NANOS = 4; // long occupies 4 and 5
    private static final int L_RAM = 6;
    private static final int L_NEXT_PERIODIC = 7;
    private static final int L_REGA = 8;
    private static final int L_REGB = 9;
    private static final int L_REGC = 10;
    private static final int L_REGD = 11;
    private static final int L_FLAGZ = 12;
    private static final int L_FLAGS = 13;
    private static final int L_CUR_PC = 14;
    private static final int L_TMP0 = 15;
    private static final int L_TMP1 = 16;
    private static final int L_TMP2 = 17;
    private static final int L_TMP3 = 18;
    private static final int L_TMP4 = 19;
    private static final int L_EXC = 20;

    private static final Object[] RUN_CHUNK_LOCALS = new Object[]{
            CPU_INTERNAL, // 0: cpu
            INTEGER,      // 1: pc
            INTEGER,      // 2: executed
            INTEGER,      // 3: maxCycles
            LONG,         // 4..5: startNanos
            "[I",         // 6: ram
            INTEGER,      // 7: nextPeriodic
            INTEGER,      // 8: regA
            INTEGER,      // 9: regB
            INTEGER,      // 10: regC
            INTEGER,      // 11: regD
            INTEGER,      // 12: flagZ
            INTEGER,      // 13: flagS
            INTEGER,      // 14: curPc
            INTEGER,      // 15: tmp0
            INTEGER,      // 16: tmp1
            INTEGER,      // 17: tmp2
            INTEGER,      // 18: tmp3
            INTEGER       // 19: tmp4
    };

    private CpuJitCompiler() {}

    public interface CompiledCpuProgram {
        int execute(VirtualCpu cpu, int maxCycles, long startNanos);

        default int getCompiledChunkCount() {
            return 0;
        }
    }

    public interface CompiledChunk {
        long run(VirtualCpu cpu, int pc, int executed, int maxCycles, long startNanos);
    }

    public static CompiledCpuProgram compile(
            long[] code,
            BinaryBytecode.ExtOperand[] ext,
            boolean[] supportedOpcodeIds
    ) {
        return new LazyCompiledCpuProgram(code, ext, supportedOpcodeIds, MAX_RESIDENT_CHUNKS, DEFAULT_HOT_THRESHOLD, true);
    }

    static CompiledCpuProgram compileForTest(
            long[] code,
            BinaryBytecode.ExtOperand[] ext,
            boolean[] supportedOpcodeIds,
            int maxResidentChunks
    ) {
        return new LazyCompiledCpuProgram(code, ext, supportedOpcodeIds, Math.max(1, maxResidentChunks), 1, false);
    }

    static final class LazyCompiledCpuProgram implements CompiledCpuProgram {
        private final long[] code;
        private final int codeLen;
        private final BinaryBytecode.ExtOperand[] ext;
        private final boolean[] supportedOpcodeIds;
        private final int numChunks;
        private final int maxResidentChunks;
        private final int hotThreshold;
        private final boolean enableRegionConsolidation;

        private final CompiledChunk[] chunks;
        private final boolean[] chunkFailed;
        private final int[] chunkHits;
        private final boolean[] chunkRecentlyUsed;
        private final int[] residentRing;
        private int residentCount = 0;
        private int ringCursor = 0;
        private int compiledChunkCount = 0;

        private CompiledChunk activeRegion = null;
        private short[] regionChunkToSlot = null;
        private boolean regionNeedsRebuild = false;
        private int crossChunkTransitions = 0;
        private int regionRebuildCount = 0;
        private int nextRegionTransitionThreshold = REGION_BUILD_TRANSITIONS;

        LazyCompiledCpuProgram(
                long[] code,
                BinaryBytecode.ExtOperand[] ext,
                boolean[] supportedOpcodeIds,
                int maxResidentChunks,
                int hotThreshold,
                boolean enableRegionConsolidation
        ) {
            this.code = code == null ? new long[0] : code;
            this.codeLen = this.code.length;
            this.ext = ext == null ? new BinaryBytecode.ExtOperand[0] : ext;
            this.supportedOpcodeIds = supportedOpcodeIds == null ? new boolean[0] : supportedOpcodeIds;
            this.numChunks = this.codeLen == 0 ? 0 : ((this.codeLen + CHUNK_SIZE - 1) >>> CHUNK_SHIFT);
            this.maxResidentChunks = Math.max(1, maxResidentChunks);
            this.hotThreshold = Math.max(1, hotThreshold);
            this.enableRegionConsolidation = enableRegionConsolidation;
            this.chunks = new CompiledChunk[this.numChunks];
            this.chunkFailed = new boolean[this.numChunks];
            this.chunkHits = new int[this.numChunks];
            if (this.numChunks > this.maxResidentChunks) {
                this.chunkRecentlyUsed = new boolean[this.numChunks];
                this.residentRing = new int[this.maxResidentChunks];
            } else {
                this.chunkRecentlyUsed = null;
                this.residentRing = null;
            }
        }

        @Override
        public int getCompiledChunkCount() {
            return compiledChunkCount;
        }

        @Override
        public int execute(VirtualCpu cpu, int maxCycles, long startNanos) {
            if (codeLen == 0) {
                cpu.jitTerminateEof();
                return 0;
            }

            int pc = cpu.pc;
            int executed = 0;
            int prevChunkIdx = -1;
            cpu.jitSliceYielded = false;

            while (cpu.jitProgram == this
                    && cpu.state == VirtualCpu.State.RUNNING
                    && !cpu.jitSliceYielded
                    && executed < maxCycles) {
                if (cpu.pendingAssemblyError != null) {
                    cpu.jitHandlePendingAssemblyError();
                    break;
                }
                if (pc < 0 || pc >= codeLen) {
                    cpu.jitTerminateEof();
                    break;
                }

                // Finish tiny slice tails (< MAX_BLOCK_LEN) 1-by-1 cleanly
                if (maxCycles - executed < MAX_BLOCK_LEN) {
                    while (cpu.jitProgram == this
                            && cpu.state == VirtualCpu.State.RUNNING
                            && executed < maxCycles
                            && !cpu.jitSliceYielded
                            && cpu.sleepTicksRemaining == 0) {
                        if (executed > 0 && (executed & 63) == 0 && cpu.jitPeriodicCheck(startNanos)) {
                            break;
                        }
                        cpu.executeNextInstruction();
                        executed++;
                    }
                    break;
                }

                int chunkIdx = pc >>> CHUNK_SHIFT;
                if (chunkIdx < 0 || chunkIdx >= numChunks) {
                    cpu.jitTerminateEof();
                    break;
                }

                // Enter monomorphic compiled region directly whenever pc is inside it
                if (activeRegion != null && regionChunkToSlot[chunkIdx] >= 0) {
                    long packed = activeRegion.run(cpu, pc, executed, maxCycles, startNanos);
                    executed = (int) (packed >>> 32);
                    pc = (int) packed;
                    int nextChunk = pc >>> CHUNK_SHIFT;
                    if (nextChunk != chunkIdx) {
                        crossChunkTransitions++;
                    }
                    prevChunkIdx = nextChunk;
                    if (cpu.jitSliceYielded || cpu.sleepTicksRemaining > 0) {
                        break;
                    }
                    continue;
                }

                if (chunkFailed[chunkIdx]) {
                    if (executed > 0 && (executed & 63) == 0 && cpu.jitPeriodicCheck(startNanos)) {
                        break;
                    }
                    cpu.executeNextInstruction();
                    executed++;
                    pc = cpu.pc;
                    if (cpu.sleepTicksRemaining > 0) {
                        break;
                    }
                    continue;
                }

                CompiledChunk chunk = chunks[chunkIdx];
                if (chunk == null) {
                    int hits = ++chunkHits[chunkIdx];
                    if (hits >= hotThreshold) {
                        if (executed > 0 && (System.nanoTime() - startNanos > cpu.getActiveSliceBudgetNanos())) {
                            cpu.jitSliceYielded = true;
                            break;
                        }
                        chunk = compileAndCacheChunk(chunkIdx);
                        if (chunk == null) {
                            chunkFailed[chunkIdx] = true;
                            continue;
                        }
                        if (prevChunkIdx >= 0 && prevChunkIdx != chunkIdx) {
                            crossChunkTransitions++;
                        }
                    } else {
                        // Fast Tier-0 burst inside the cold chunk (up to 64 cycles)
                        int burst = 0;
                        while (cpu.jitProgram == this
                                && cpu.state == VirtualCpu.State.RUNNING
                                && executed < maxCycles
                                && !cpu.jitSliceYielded
                                && cpu.sleepTicksRemaining == 0
                                && (cpu.pc >>> CHUNK_SHIFT) == chunkIdx
                                && burst < 64) {
                            if (executed > 0 && (executed & 63) == 0 && cpu.jitPeriodicCheck(startNanos)) {
                                break;
                            }
                            cpu.executeNextInstruction();
                            executed++;
                            burst++;
                        }
                        pc = cpu.pc;
                        if (burst >= 64) {
                            chunkHits[chunkIdx] += 2;
                        }
                        if (cpu.jitSliceYielded || cpu.sleepTicksRemaining > 0) {
                            break;
                        }
                        prevChunkIdx = chunkIdx;
                        continue;
                    }
                } else {
                    chunkHits[chunkIdx]++;
                    if (chunkRecentlyUsed != null) {
                        chunkRecentlyUsed[chunkIdx] = true;
                    }
                    if (prevChunkIdx >= 0 && prevChunkIdx != chunkIdx) {
                        crossChunkTransitions++;
                    }
                }

                // Consolidate hot cross-jumping chunks into a multi-bank monomorphic region
                if (enableRegionConsolidation
                        && regionNeedsRebuild
                        && crossChunkTransitions >= nextRegionTransitionThreshold
                        && regionRebuildCount < MAX_REGION_REBUILDS
                        && (executed == 0 || (System.nanoTime() - startNanos < (cpu.getActiveSliceBudgetNanos() >>> 1)))) {
                    if (rebuildCompiledRegion()) {
                        if (regionChunkToSlot[chunkIdx] >= 0) {
                            long packed = activeRegion.run(cpu, pc, executed, maxCycles, startNanos);
                            executed = (int) (packed >>> 32);
                            pc = (int) packed;
                            int nextChunk = pc >>> CHUNK_SHIFT;
                            if (nextChunk != chunkIdx) {
                                crossChunkTransitions++;
                            }
                            prevChunkIdx = nextChunk;
                            if (cpu.jitSliceYielded || cpu.sleepTicksRemaining > 0) {
                                break;
                            }
                            continue;
                        }
                    }
                }

                long packed = chunk.run(cpu, pc, executed, maxCycles, startNanos);
                executed = (int) (packed >>> 32);
                pc = (int) packed;
                prevChunkIdx = chunkIdx;
                if (cpu.jitSliceYielded || cpu.sleepTicksRemaining > 0) {
                    break;
                }
            }

            return executed;
        }

        private CompiledChunk compileAndCacheChunk(int chunkIdx) {
            CompiledChunk compiled;
            try {
                int start = chunkIdx << CHUNK_SHIFT;
                int end = Math.min(codeLen, start + CHUNK_SIZE);
                compiled = compileChunk(chunkIdx, start, end, code, codeLen, ext, supportedOpcodeIds);
            } catch (LinkageError | RuntimeException e) {
                Siliconcraft.LOGGER.warn("CPU JIT chunk {} compilation failed, falling back to interpreter", chunkIdx, e);
                return null;
            }

            if (residentRing != null) {
                if (residentCount < maxResidentChunks) {
                    residentRing[residentCount++] = chunkIdx;
                } else {
                    while (true) {
                        int candidate = residentRing[ringCursor];
                        if (chunkRecentlyUsed[candidate]) {
                            chunkRecentlyUsed[candidate] = false;
                            ringCursor = (ringCursor + 1) % maxResidentChunks;
                        } else {
                            chunks[candidate] = null;
                            residentRing[ringCursor] = chunkIdx;
                            ringCursor = (ringCursor + 1) % maxResidentChunks;
                            break;
                        }
                    }
                }
                chunkRecentlyUsed[chunkIdx] = true;
            }

            chunks[chunkIdx] = compiled;
            compiledChunkCount++;
            if (enableRegionConsolidation && (regionChunkToSlot == null || regionChunkToSlot[chunkIdx] < 0)) {
                regionNeedsRebuild = true;
                if (regionRebuildCount > 0) {
                    crossChunkTransitions += 8;
                }
            }
            return compiled;
        }

        private boolean rebuildCompiledRegion() {
            int[] hotIds = new int[MAX_REGION_CHUNKS];
            int[] hotScores = new int[MAX_REGION_CHUNKS];
            int count = 0;

            for (int c = 0; c < numChunks; c++) {
                if (chunks[c] != null && !chunkFailed[c]) {
                    int score = chunkHits[c];
                    if (count < MAX_REGION_CHUNKS) {
                        hotIds[count] = c;
                        hotScores[count] = score;
                        count++;
                    } else {
                        int minIdx = 0;
                        for (int i = 1; i < count; i++) {
                            if (hotScores[i] < hotScores[minIdx]) {
                                minIdx = i;
                            }
                        }
                        if (score > hotScores[minIdx]) {
                            hotIds[minIdx] = c;
                            hotScores[minIdx] = score;
                        }
                    }
                }
            }

            regionNeedsRebuild = false;
            if (count < 2) {
                return false;
            }

            // Order selected chunks by hotness descending so the busiest chunks pack into the same bank
            Integer[] order = new Integer[count];
            for (int i = 0; i < count; i++) {
                order[i] = hotIds[i];
            }
            Arrays.sort(order, (a, b) -> {
                int cmp = Integer.compare(chunkHits[b], chunkHits[a]);
                return cmp != 0 ? cmp : Integer.compare(a, b);
            });

            int[][] banks = packChunksIntoBanks(order, code, codeLen, ext);
            short[] map = new short[numChunks];
            Arrays.fill(map, (short) -1);
            for (int b = 0; b < banks.length; b++) {
                for (int c : banks[b]) {
                    map[c] = (short) b;
                }
            }

            try {
                CompiledChunk region = compileRegion(banks, map, code, codeLen, ext, supportedOpcodeIds, this);
                this.regionChunkToSlot = map;
                this.activeRegion = region;
                this.regionRebuildCount++;
                this.crossChunkTransitions = 0;
                this.nextRegionTransitionThreshold = REGION_BUILD_TRANSITIONS * (1 << Math.min(3, regionRebuildCount));
                return true;
            } catch (LinkageError | RuntimeException e) {
                Siliconcraft.LOGGER.warn("CPU JIT region consolidation failed, continuing with per-chunk JIT", e);
                this.regionRebuildCount = MAX_REGION_REBUILDS;
                return false;
            }
        }
    }

    private static int[][] packChunksIntoBanks(
            Integer[] orderedChunks,
            long[] code,
            int codeLen,
            BinaryBytecode.ExtOperand[] ext
    ) {
        java.util.ArrayList<int[]> banks = new java.util.ArrayList<>();
        java.util.ArrayList<Integer> current = new java.util.ArrayList<>();
        int currentWeight = 320;

        for (int chunkIdx : orderedChunks) {
            int start = chunkIdx << CHUNK_SHIFT;
            int end = Math.min(codeLen, start + CHUNK_SIZE);
            int weight = estimateChunkBytecodeWeight(start, end, code, ext);
            if (!current.isEmpty() && currentWeight + weight > MAX_BANK_BYTECODE_ESTIMATE) {
                int[] arr = new int[current.size()];
                for (int i = 0; i < arr.length; i++) {
                    arr[i] = current.get(i);
                }
                Arrays.sort(arr);
                banks.add(arr);
                current.clear();
                currentWeight = 320;
            }
            current.add(chunkIdx);
            currentWeight += weight;
        }
        if (!current.isEmpty()) {
            int[] arr = new int[current.size()];
            for (int i = 0; i < arr.length; i++) {
                arr[i] = current.get(i);
            }
            Arrays.sort(arr);
            banks.add(arr);
        }
        return banks.toArray(new int[0][]);
    }

    private static int estimateChunkBytecodeWeight(int start, int end, long[] code, BinaryBytecode.ExtOperand[] ext) {
        int count = end - start;
        int firstActive = count;
        int lastActive = -1;
        int weight = 64;
        for (int k = 0; k < count; k++) {
            int op = BinaryBytecode.extractOpcode(code[start + k]);
            if (op != BinaryBytecode.OP_NOP) {
                if (k < firstActive) firstActive = k;
                lastActive = k;
                weight += 36;
                if (op >= BinaryBytecode.OP_FBRECT) {
                    weight += 24;
                }
            }
        }
        if (lastActive >= firstActive) {
            weight += 20 + (lastActive - firstActive + 1) * 4;
        }
        return weight;
    }

    private static CompiledChunk compileChunk(
            int chunkIdx,
            int chunkStart,
            int chunkEnd,
            long[] code,
            int codeLen,
            BinaryBytecode.ExtOperand[] ext,
            boolean[] supportedOpcodeIds
    ) {
        String className = "games/jvrcruz/siliconcraft/vm/CpuJitChunk_" + CLASS_COUNTER.getAndIncrement();
        ClassWriter cw = new SafeClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL, className, null, "java/lang/Object", new String[]{CHUNK_INTERNAL});

        emitDefaultConstructor(cw);
        emitDirectBridge(cw, className, "runChunk");
        emitChunkGroupMethod(cw, "runChunk", new int[]{chunkIdx}, code, codeLen, ext, supportedOpcodeIds);

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup().defineHiddenClass(
                    bytes, true, MethodHandles.Lookup.ClassOption.NESTMATE
            );
            return (CompiledChunk) lookup.lookupClass().getConstructor().newInstance();
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to define CPU JIT chunk class", t);
        }
    }

    private static void emitDirectBridge(ClassWriter cw, String className, String targetMethod) {
        MethodVisitor bridge = cw.visitMethod(ACC_PUBLIC, "run", "(L" + CPU_INTERNAL + ";IIIJ)J", null, null);
        bridge.visitCode();
        // Store nextPeriodic in local 7; packed result in 8,9
        bridge.visitVarInsn(ILOAD, 3);
        pushConst(bridge, PERIODIC_MASK);
        bridge.visitInsn(IAND);
        pushConst(bridge, PERIODIC_INTERVAL);
        bridge.visitInsn(IADD);
        bridge.visitVarInsn(ISTORE, 7);

        bridge.visitVarInsn(ALOAD, 1);
        bridge.visitVarInsn(ILOAD, 2);
        bridge.visitVarInsn(ILOAD, 3);
        bridge.visitVarInsn(ILOAD, 4);
        bridge.visitVarInsn(LLOAD, 5);
        bridge.visitVarInsn(ALOAD, 1);
        bridge.visitFieldInsn(GETFIELD, CPU_INTERNAL, "ram", "[I");
        bridge.visitVarInsn(ILOAD, 7);
        bridge.visitMethodInsn(INVOKESTATIC, className, targetMethod, CHUNK_METHOD_DESC, false);
        bridge.visitVarInsn(LSTORE, 8);

        bridge.visitVarInsn(ALOAD, 1);
        bridge.visitVarInsn(LLOAD, 8);
        bridge.visitInsn(L2I);
        bridge.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "pc", "I");

        bridge.visitVarInsn(LLOAD, 8);
        bridge.visitInsn(LRETURN);
        bridge.visitMaxs(0, 0);
        bridge.visitEnd();
    }

    private static CompiledChunk compileRegion(
            int[][] banks,
            short[] chunkToBank,
            long[] code,
            int codeLen,
            BinaryBytecode.ExtOperand[] ext,
            boolean[] supportedOpcodeIds,
            CompiledCpuProgram owner
    ) {
        String className = "games/jvrcruz/siliconcraft/vm/CpuJitRegion_" + CLASS_COUNTER.getAndIncrement();
        ClassWriter cw = new SafeClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL, className, null, "java/lang/Object", new String[]{CHUNK_INTERNAL});

        if (banks.length == 1) {
            emitDefaultConstructor(cw);
            emitDirectBridge(cw, className, "bank_0");
            emitChunkGroupMethod(cw, "bank_0", banks[0], code, codeLen, ext, supportedOpcodeIds);
            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup().defineHiddenClass(
                        bytes, true, MethodHandles.Lookup.ClassOption.NESTMATE
                );
                return (CompiledChunk) lookup.lookupClass().getConstructor().newInstance();
            } catch (Throwable t) {
                throw new IllegalStateException("Failed to define CPU JIT region class", t);
            }
        }

        cw.visitField(ACC_PRIVATE | ACC_FINAL, "chunkToSlot", "[S", null, null).visitEnd();
        cw.visitField(ACC_PRIVATE | ACC_FINAL, "owner", PROGRAM_DESC, null, null).visitEnd();

        MethodVisitor init = cw.visitMethod(ACC_PUBLIC, "<init>", "([S" + PROGRAM_DESC + ")V", null, null);
        init.visitCode();
        init.visitVarInsn(ALOAD, 0);
        init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitVarInsn(ALOAD, 0);
        init.visitVarInsn(ALOAD, 1);
        init.visitFieldInsn(PUTFIELD, className, "chunkToSlot", "[S");
        init.visitVarInsn(ALOAD, 0);
        init.visitVarInsn(ALOAD, 2);
        init.visitFieldInsn(PUTFIELD, className, "owner", PROGRAM_DESC);
        init.visitInsn(RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();

        // Locals:
        // 0=this, 1=cpu, 2=pc, 3=executed, 4=maxCycles, 5..6=startNanos
        // 7=ram, 8=nextPeriodic, 9=slot, 10=chunkToSlot, 11=chunkIdx, 12=newExec, 13=newPc, 14..15=packed
        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "run", "(L" + CPU_INTERNAL + ";IIIJ)J", null, null);
        mv.visitCode();

        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "ram", "[I");
        mv.visitVarInsn(ASTORE, 7);

        mv.visitVarInsn(ILOAD, 3);
        pushConst(mv, PERIODIC_MASK);
        mv.visitInsn(IAND);
        pushConst(mv, PERIODIC_INTERVAL);
        mv.visitInsn(IADD);
        mv.visitVarInsn(ISTORE, 8);

        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, className, "chunkToSlot", "[S");
        mv.visitVarInsn(ASTORE, 10);

        Object[] loopLocals = new Object[]{
                className, CPU_INTERNAL, INTEGER, INTEGER, INTEGER, LONG,
                "[I", INTEGER, INTEGER, "[S", INTEGER, INTEGER, INTEGER, LONG
        };
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, 9);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, 11);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, 12);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, 13);
        mv.visitInsn(LCONST_0);
        mv.visitVarInsn(LSTORE, 14);

        Label loopTop = new Label();
        Label loopExit = new Label();
        Label periodicOk = new Label();
        Label afterSwitch = new Label();

        mv.visitLabel(loopTop);
        mv.visitFrame(F_FULL, loopLocals.length, loopLocals, 0, EMPTY_STACK);

        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "state", STATE_DESC);
        mv.visitFieldInsn(GETSTATIC, STATE_INTERNAL, "RUNNING", STATE_DESC);
        mv.visitJumpInsn(IF_ACMPNE, loopExit);

        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "jitProgram", PROGRAM_DESC);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitFieldInsn(GETFIELD, className, "owner", PROGRAM_DESC);
        mv.visitJumpInsn(IF_ACMPNE, loopExit);

        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "jitSliceYielded", "Z");
        mv.visitJumpInsn(IFNE, loopExit);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "sleepTicksRemaining", "I");
        mv.visitJumpInsn(IFNE, loopExit);

        mv.visitVarInsn(ILOAD, 3);
        pushConst(mv, MAX_BLOCK_LEN);
        mv.visitInsn(IADD);
        mv.visitVarInsn(ILOAD, 4);
        mv.visitJumpInsn(IF_ICMPGT, loopExit);

        mv.visitVarInsn(ILOAD, 2);
        pushConst(mv, CHUNK_SHIFT);
        mv.visitInsn(IUSHR);
        mv.visitVarInsn(ISTORE, 11);
        mv.visitVarInsn(ILOAD, 11);
        mv.visitJumpInsn(IFLT, loopExit);
        mv.visitVarInsn(ILOAD, 11);
        mv.visitVarInsn(ALOAD, 10);
        mv.visitInsn(ARRAYLENGTH);
        mv.visitJumpInsn(IF_ICMPGE, loopExit);

        mv.visitVarInsn(ALOAD, 10);
        mv.visitVarInsn(ILOAD, 11);
        mv.visitInsn(SALOAD);
        mv.visitVarInsn(ISTORE, 9);
        mv.visitVarInsn(ILOAD, 9);
        mv.visitJumpInsn(IFLT, loopExit);

        mv.visitVarInsn(ILOAD, 3);
        mv.visitVarInsn(ILOAD, 8);
        mv.visitJumpInsn(IF_ICMPLT, periodicOk);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(LLOAD, 5);
        mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitPeriodicCheck", "(J)Z", false);
        mv.visitJumpInsn(IFNE, loopExit);
        mv.visitVarInsn(ILOAD, 3);
        pushConst(mv, PERIODIC_MASK);
        mv.visitInsn(IAND);
        pushConst(mv, PERIODIC_INTERVAL);
        mv.visitInsn(IADD);
        mv.visitVarInsn(ISTORE, 8);

        mv.visitLabel(periodicOk);
        mv.visitFrame(F_SAME, 0, null, 0, null);

        Label[] bankLabels = new Label[banks.length];
        for (int b = 0; b < banks.length; b++) {
            bankLabels[b] = new Label();
        }
        mv.visitVarInsn(ILOAD, 9);
        mv.visitTableSwitchInsn(0, banks.length - 1, loopExit, bankLabels);

        for (int b = 0; b < banks.length; b++) {
            mv.visitLabel(bankLabels[b]);
            mv.visitFrame(F_SAME, 0, null, 0, null);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitVarInsn(ILOAD, 2);
            mv.visitVarInsn(ILOAD, 3);
            mv.visitVarInsn(ILOAD, 4);
            mv.visitVarInsn(LLOAD, 5);
            mv.visitVarInsn(ALOAD, 7);
            mv.visitVarInsn(ILOAD, 8);
            mv.visitMethodInsn(INVOKESTATIC, className, "bank_" + b, CHUNK_METHOD_DESC, false);
            mv.visitVarInsn(LSTORE, 14);
            if (b < banks.length - 1) {
                mv.visitJumpInsn(GOTO, afterSwitch);
            }
        }

        mv.visitLabel(afterSwitch);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        mv.visitVarInsn(LLOAD, 14);
        mv.visitIntInsn(BIPUSH, 32);
        mv.visitInsn(LSHR);
        mv.visitInsn(L2I);
        mv.visitVarInsn(ISTORE, 12); // newExec

        mv.visitVarInsn(LLOAD, 14);
        mv.visitInsn(L2I);
        mv.visitVarInsn(ISTORE, 13); // newPc

        Label updateVars = new Label();
        mv.visitVarInsn(ILOAD, 12);
        mv.visitVarInsn(ILOAD, 3);
        mv.visitJumpInsn(IF_ICMPNE, updateVars);

        mv.visitVarInsn(ILOAD, 13);
        mv.visitVarInsn(ILOAD, 2);
        mv.visitJumpInsn(IF_ICMPEQ, loopExit);

        mv.visitLabel(updateVars);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        mv.visitVarInsn(ILOAD, 12);
        mv.visitVarInsn(ISTORE, 3);
        mv.visitVarInsn(ILOAD, 13);
        mv.visitVarInsn(ISTORE, 2);
        mv.visitVarInsn(ILOAD, 12);
        pushConst(mv, PERIODIC_MASK);
        mv.visitInsn(IAND);
        pushConst(mv, PERIODIC_INTERVAL);
        mv.visitInsn(IADD);
        mv.visitVarInsn(ISTORE, 8);
        mv.visitJumpInsn(GOTO, loopTop);

        mv.visitLabel(loopExit);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ILOAD, 2);
        mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "pc", "I");

        mv.visitVarInsn(ILOAD, 3);
        mv.visitInsn(I2L);
        mv.visitIntInsn(BIPUSH, 32);
        mv.visitInsn(LSHL);
        mv.visitVarInsn(ILOAD, 2);
        mv.visitInsn(I2L);
        mv.visitLdcInsn(0xFFFFFFFFL);
        mv.visitInsn(LAND);
        mv.visitInsn(LOR);
        mv.visitInsn(LRETURN);

        mv.visitMaxs(0, 0);
        mv.visitEnd();

        for (int b = 0; b < banks.length; b++) {
            emitChunkGroupMethod(cw, "bank_" + b, banks[b], code, codeLen, ext, supportedOpcodeIds);
        }

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup().defineHiddenClass(
                    bytes, true, MethodHandles.Lookup.ClassOption.NESTMATE
            );
            return (CompiledChunk) lookup.lookupClass()
                    .getConstructor(short[].class, CompiledCpuProgram.class)
                    .newInstance(chunkToBank, owner);
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to define CPU JIT region class", t);
        }
    }

    private static void emitDefaultConstructor(ClassWriter cw) {
        MethodVisitor init = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(ALOAD, 0);
        init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
    }

    private static int findGroupSlot(int[] sortedGroupChunks, int chunkIdx) {
        int len = sortedGroupChunks.length;
        if (len == 1) {
            return sortedGroupChunks[0] == chunkIdx ? 0 : -1;
        }
        return Arrays.binarySearch(sortedGroupChunks, chunkIdx);
    }

    private static void emitChunkGroupMethod(
            ClassWriter cw,
            String methodName,
            int[] groupChunks,
            long[] code,
            int codeLen,
            BinaryBytecode.ExtOperand[] ext,
            boolean[] supportedOpcodeIds
    ) {
        int groupLen = groupChunks.length;
        int[] chunkStarts = new int[groupLen];
        int[] chunkEnds = new int[groupLen];
        int[] counts = new int[groupLen];
        boolean[][] isHeader = new boolean[groupLen][];

        for (int s = 0; s < groupLen; s++) {
            chunkStarts[s] = groupChunks[s] << CHUNK_SHIFT;
            chunkEnds[s] = Math.min(codeLen, chunkStarts[s] + CHUNK_SIZE);
            counts[s] = chunkEnds[s] - chunkStarts[s];
            isHeader[s] = new boolean[counts[s]];
            isHeader[s][0] = true;
        }

        // Pass 1a: collect all jump/call/block-end headers across the entire group
        for (int s = 0; s < groupLen; s++) {
            int cs = chunkStarts[s];
            int count = counts[s];
            for (int k = 0; k < count; k++) {
                long word = code[cs + k];
                int opcodeId = BinaryBytecode.extractOpcode(word);
                if (opcodeId == BinaryBytecode.OP_JMP
                        || opcodeId == BinaryBytecode.OP_CALL
                        || (opcodeId >= BinaryBytecode.OP_JZ && opcodeId <= BinaryBytecode.OP_JGE)) {
                    if (BinaryBytecode.extractOpMode(word, 0, ext) == BinaryBytecode.MODE_IMM) {
                        int rawTarget = BinaryBytecode.extractOpImm(word, 0, ext);
                        int target = Math.max(0, Math.min(rawTarget, codeLen));
                        if (target < codeLen) {
                            int tSlot = findGroupSlot(groupChunks, target >>> CHUNK_SHIFT);
                            if (tSlot >= 0) {
                                int tOff = target - chunkStarts[tSlot];
                                if (tOff >= 0 && tOff < counts[tSlot]) {
                                    isHeader[tSlot][tOff] = true;
                                }
                            }
                        }
                    }
                }
                if (endsSequentialBlock(opcodeId) && k + 1 < count) {
                    isHeader[s][k + 1] = true;
                }
            }
        }

        // Pass 1b: compute compact [firstEmit .. lastEmit] BEFORE splitting long blocks so dead trailing NOPs never emit headers
        int[][] blockLen = new int[groupLen][];
        int[] firstEmit = new int[groupLen];
        int[] lastEmit = new int[groupLen];
        for (int s = 0; s < groupLen; s++) {
            int cs = chunkStarts[s];
            int count = counts[s];
            int first = count;
            int last = -1;
            for (int k = 0; k < count; k++) {
                int op = BinaryBytecode.extractOpcode(code[cs + k]);
                if (op != BinaryBytecode.OP_NOP || isHeader[s][k]) {
                    if (k < first) first = k;
                    last = k;
                }
            }
            if (last < first) {
                first = 0;
                last = 0;
            }
            firstEmit[s] = first;
            lastEmit[s] = last;

            int run = 0;
            for (int k = first; k <= last; k++) {
                if (isHeader[s][k]) {
                    run = 1;
                } else if (run >= MAX_BLOCK_LEN) {
                    isHeader[s][k] = true;
                    run = 1;
                } else {
                    run++;
                }
            }
            blockLen[s] = new int[count];
            for (int k = first; k <= last; k++) {
                if (isHeader[s][k]) {
                    int len = 1;
                    while (k + len <= last && !isHeader[s][k + len]) {
                        len++;
                    }
                    blockLen[s][k] = len;
                }
            }
        }

        MethodVisitor mv = cw.visitMethod(
                ACC_PRIVATE | ACC_STATIC,
                methodName,
                CHUNK_METHOD_DESC,
                null,
                null
        );
        mv.visitCode();

        // Initialize cached locals & scratch locals BEFORE tryStart
        emitReloadLocals(mv);
        mv.visitVarInsn(ILOAD, L_PC);
        mv.visitVarInsn(ISTORE, L_CUR_PC);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, L_TMP0);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, L_TMP1);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, L_TMP2);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, L_TMP3);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, L_TMP4);

        Label tryStart = new Label();
        Label tryEnd = new Label();
        Label catchHandler = new Label();
        mv.visitTryCatchBlock(tryStart, tryEnd, catchHandler, "java/lang/Exception");

        mv.visitLabel(tryStart);

        Label[][] instLabels = new Label[groupLen][];
        Label[][] headerLabels = new Label[groupLen][];
        Label[] chunkDispatchLabels = new Label[groupLen];
        Label[] chunkFallthrough = new Label[groupLen];
        for (int s = 0; s < groupLen; s++) {
            int count = counts[s];
            instLabels[s] = new Label[count];
            headerLabels[s] = new Label[count];
            for (int k = firstEmit[s]; k <= lastEmit[s]; k++) {
                instLabels[s][k] = new Label();
                if (isHeader[s][k]) {
                    headerLabels[s][k] = new Label();
                }
            }
            chunkDispatchLabels[s] = new Label();
            chunkFallthrough[s] = new Label();
        }

        Label entryGuardsAndDispatch = new Label();
        Label entryIrqCheck = new Label();
        Label dispatchBodySwitch = new Label();
        Label trampolineReturnPcLocal = new Label();
        Label trampolinePeriodic = new Label();
        Label trampolineIrq = new Label();

        // First explicit frame in the method establishes full 0..20 locals
        mv.visitLabel(entryGuardsAndDispatch);
        mv.visitFrame(F_FULL, RUN_CHUNK_LOCALS.length, RUN_CHUNK_LOCALS, 0, EMPTY_STACK);

        mv.visitVarInsn(ILOAD, L_EXECUTED);
        pushConst(mv, MAX_BLOCK_LEN);
        mv.visitInsn(IADD);
        mv.visitVarInsn(ILOAD, L_MAX_CYCLES);
        mv.visitJumpInsn(IF_ICMPGT, trampolineReturnPcLocal);

        mv.visitVarInsn(ILOAD, L_EXECUTED);
        mv.visitVarInsn(ILOAD, L_NEXT_PERIODIC);
        mv.visitJumpInsn(IF_ICMPGE, trampolinePeriodic);

        mv.visitLabel(entryIrqCheck);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "interruptQueueNonEmpty", "Z");
        mv.visitJumpInsn(IFEQ, dispatchBodySwitch);
        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "interruptsEnabled", "Z");
        mv.visitJumpInsn(IFEQ, dispatchBodySwitch);
        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "inInterruptHandler", "Z");
        mv.visitJumpInsn(IFEQ, trampolineIrq);

        mv.visitLabel(dispatchBodySwitch);
        mv.visitFrame(F_SAME, 0, null, 0, null);

        if (groupLen == 1) {
            mv.visitVarInsn(ILOAD, L_PC);
            pushConst(mv, chunkStarts[0]);
            mv.visitJumpInsn(IF_ICMPLT, trampolineReturnPcLocal);
            mv.visitVarInsn(ILOAD, L_PC);
            pushConst(mv, chunkEnds[0]);
            mv.visitJumpInsn(IF_ICMPGE, trampolineReturnPcLocal);
        } else {
            mv.visitVarInsn(ILOAD, L_PC);
            mv.visitJumpInsn(IFLT, trampolineReturnPcLocal);
            mv.visitVarInsn(ILOAD, L_PC);
            pushConst(mv, CHUNK_SHIFT);
            mv.visitInsn(IUSHR);
            mv.visitLookupSwitchInsn(trampolineReturnPcLocal, groupChunks, chunkDispatchLabels);
        }

        for (int s = 0; s < groupLen; s++) {
            if (groupLen > 1) {
                mv.visitLabel(chunkDispatchLabels[s]);
                mv.visitFrame(F_SAME, 0, null, 0, null);
            }
            int cs = chunkStarts[s];
            int count = counts[s];
            int fEmit = firstEmit[s];
            int lEmit = lastEmit[s];

            mv.visitVarInsn(ILOAD, L_PC);
            if (cs != 0) {
                pushConst(mv, cs);
                mv.visitInsn(ISUB);
            }
            mv.visitVarInsn(ISTORE, L_TMP0);

            if (fEmit > 0) {
                Label afterLeadCheck = new Label();
                mv.visitVarInsn(ILOAD, L_TMP0);
                pushConst(mv, fEmit);
                mv.visitJumpInsn(IF_ICMPGE, afterLeadCheck);
                pushConst(mv, fEmit);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitInsn(ISUB);
                pushConst(mv, MAX_BLOCK_LEN);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(II)I", false);
                mv.visitVarInsn(ISTORE, L_TMP1);
                mv.visitVarInsn(ILOAD, L_EXECUTED);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitInsn(IADD);
                mv.visitVarInsn(ISTORE, L_EXECUTED);
                mv.visitVarInsn(ILOAD, L_PC);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitInsn(IADD);
                mv.visitVarInsn(ISTORE, L_PC);
                mv.visitJumpInsn(GOTO, entryGuardsAndDispatch);
                mv.visitLabel(afterLeadCheck);
                mv.visitFrame(F_SAME, 0, null, 0, null);
            }

            if (lEmit < count - 1) {
                Label afterTrailCheck = new Label();
                mv.visitVarInsn(ILOAD, L_TMP0);
                pushConst(mv, lEmit);
                mv.visitJumpInsn(IF_ICMPLE, afterTrailCheck);
                pushConst(mv, count);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitInsn(ISUB);
                pushConst(mv, MAX_BLOCK_LEN);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(II)I", false);
                mv.visitVarInsn(ISTORE, L_TMP1);
                mv.visitVarInsn(ILOAD, L_EXECUTED);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitInsn(IADD);
                mv.visitVarInsn(ISTORE, L_EXECUTED);
                mv.visitVarInsn(ILOAD, L_PC);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitInsn(IADD);
                mv.visitVarInsn(ISTORE, L_PC);
                mv.visitJumpInsn(GOTO, entryGuardsAndDispatch);
                mv.visitLabel(afterTrailCheck);
                mv.visitFrame(F_SAME, 0, null, 0, null);
            }

            if (fEmit == lEmit) {
                mv.visitJumpInsn(GOTO, instLabels[s][fEmit]);
            } else {
                int span = lEmit - fEmit + 1;
                Label[] activeTargets = new Label[span];
                for (int idx = 0; idx < span; idx++) {
                    activeTargets[idx] = instLabels[s][fEmit + idx];
                }
                mv.visitVarInsn(ILOAD, L_TMP0);
                if (fEmit != 0) {
                    pushConst(mv, fEmit);
                    mv.visitInsn(ISUB);
                }
                mv.visitTableSwitchInsn(0, span - 1, trampolineReturnPcLocal, activeTargets);
            }
        }

        // Emit instructions for each chunk in the group
        for (int s = 0; s < groupLen; s++) {
            int cs = chunkStarts[s];
            int ce = chunkEnds[s];
            int fEmit = firstEmit[s];
            int lEmit = lastEmit[s];

            for (int k = fEmit; k <= lEmit; k++) {
                int i = cs + k;
                long word = code[i];
                int opcodeId = BinaryBytecode.extractOpcode(word);
                int nextPc = i + 1;
                Label nextInstLabel = (k < lEmit)
                        ? (isHeader[s][k + 1] ? headerLabels[s][k + 1] : instLabels[s][k + 1])
                        : chunkFallthrough[s];

                if (isHeader[s][k]) {
                    mv.visitLabel(headerLabels[s][k]);
                    mv.visitFrame(F_SAME, 0, null, 0, null);

                    int bLen = blockLen[s][k];
                    Label afterBudget = new Label();
                    mv.visitVarInsn(ILOAD, L_EXECUTED);
                    pushConst(mv, bLen);
                    mv.visitInsn(IADD);
                    mv.visitVarInsn(ILOAD, L_MAX_CYCLES);
                    mv.visitJumpInsn(IF_ICMPLE, afterBudget);
                    pushConst(mv, i);
                    mv.visitVarInsn(ISTORE, L_PC);
                    mv.visitJumpInsn(GOTO, trampolineReturnPcLocal);

                    mv.visitLabel(afterBudget);
                    mv.visitFrame(F_SAME, 0, null, 0, null);
                    Label afterPeriodic = new Label();
                    mv.visitVarInsn(ILOAD, L_EXECUTED);
                    mv.visitVarInsn(ILOAD, L_NEXT_PERIODIC);
                    mv.visitJumpInsn(IF_ICMPLT, afterPeriodic);
                    pushConst(mv, i);
                    mv.visitVarInsn(ISTORE, L_PC);
                    mv.visitJumpInsn(GOTO, trampolinePeriodic);

                    mv.visitLabel(afterPeriodic);
                    mv.visitFrame(F_SAME, 0, null, 0, null);
                    mv.visitVarInsn(ALOAD, L_CPU);
                    mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "interruptQueueNonEmpty", "Z");
                    mv.visitJumpInsn(IFEQ, instLabels[s][k]);
                    mv.visitVarInsn(ALOAD, L_CPU);
                    mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "interruptsEnabled", "Z");
                    mv.visitJumpInsn(IFEQ, instLabels[s][k]);
                    mv.visitVarInsn(ALOAD, L_CPU);
                    mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "inInterruptHandler", "Z");
                    mv.visitJumpInsn(IFNE, instLabels[s][k]);
                    pushConst(mv, i);
                    mv.visitVarInsn(ISTORE, L_PC);
                    mv.visitJumpInsn(GOTO, trampolineIrq);
                }

                mv.visitLabel(instLabels[s][k]);
                mv.visitFrame(F_SAME, 0, null, 0, null);

                if (canInstructionThrow(word, opcodeId, ext)) {
                    pushConst(mv, i);
                    mv.visitVarInsn(ISTORE, L_CUR_PC);
                }
                mv.visitIincInsn(L_EXECUTED, 1);

                if (opcodeId == BinaryBytecode.OP_NOP) {
                    continue;
                }

                if (opcodeId <= 0 || opcodeId >= supportedOpcodeIds.length || !supportedOpcodeIds[opcodeId]) {
                    emitSyncAll(mv, nextPc);
                    mv.visitVarInsn(ALOAD, L_CPU);
                    pushConst(mv, i);
                    mv.visitLdcInsn(word);
                    mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitTriggerIllegalOpcode", "(IJ)V", false);
                    mv.visitVarInsn(ALOAD, L_CPU);
                    mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "pc", "I");
                    mv.visitVarInsn(ISTORE, L_PC);
                    emitReturnPackedLocalPc(mv);
                    continue;
                }

                emitInstruction(
                        mv, i, nextPc, word, groupChunks, chunkStarts, counts, codeLen, ext,
                        headerLabels, nextInstLabel, entryGuardsAndDispatch, trampolineReturnPcLocal
                );
            }

            mv.visitLabel(chunkFallthrough[s]);
            mv.visitFrame(F_SAME, 0, null, 0, null);
            int resumePc = cs + lEmit + 1;
            if (lEmit == counts[s] - 1 && s + 1 < groupLen && ce == chunkStarts[s + 1] && firstEmit[s + 1] == 0) {
                mv.visitJumpInsn(GOTO, headerLabels[s + 1][0]);
            } else {
                pushConst(mv, resumePc);
                mv.visitVarInsn(ISTORE, L_PC);
                if (lEmit == counts[s] - 1 && findGroupSlot(groupChunks, resumePc >>> CHUNK_SHIFT) < 0) {
                    mv.visitJumpInsn(GOTO, trampolineReturnPcLocal);
                } else {
                    mv.visitJumpInsn(GOTO, entryGuardsAndDispatch);
                }
            }
        }

        // Shared return trampoline
        mv.visitLabel(trampolineReturnPcLocal);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        emitSyncRegFlags(mv);
        emitReturnPackedLocalPc(mv);

        // Shared periodic check trampoline
        mv.visitLabel(trampolinePeriodic);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        mv.visitVarInsn(ILOAD, L_EXECUTED);
        pushConst(mv, PERIODIC_INTERVAL);
        mv.visitInsn(IADD);
        mv.visitVarInsn(ISTORE, L_NEXT_PERIODIC);

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitVarInsn(LLOAD, L_START_NANOS);
        mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitPeriodicCheck", "(J)Z", false);
        mv.visitJumpInsn(IFNE, trampolineReturnPcLocal);
        mv.visitJumpInsn(GOTO, entryIrqCheck);

        // Shared IRQ dispatch trampoline
        mv.visitLabel(trampolineIrq);
        mv.visitFrame(F_SAME, 0, null, 0, null);
        emitSyncAllWithPcLocal(mv);
        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitCheckAndDispatchInterrupt", "()Z", false);
        mv.visitJumpInsn(IFEQ, dispatchBodySwitch);
        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "pc", "I");
        mv.visitVarInsn(ISTORE, L_PC);
        emitReturnPackedLocalPc(mv);

        mv.visitLabel(tryEnd);

        // Exception handler: exception reference on top of stack
        mv.visitLabel(catchHandler);
        mv.visitFrame(F_FULL, RUN_CHUNK_LOCALS.length, RUN_CHUNK_LOCALS, 1, EXCEPTION_STACK);
        mv.visitVarInsn(ASTORE, L_EXC);
        mv.visitVarInsn(ILOAD, L_CUR_PC);
        mv.visitInsn(ICONST_1);
        mv.visitInsn(IADD);
        mv.visitVarInsn(ISTORE, L_PC);
        emitSyncAllWithPcLocal(mv);
        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitVarInsn(ALOAD, L_EXC);
        mv.visitVarInsn(ILOAD, L_CUR_PC);
        mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitHandleException", "(Ljava/lang/Exception;I)V", false);
        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "pc", "I");
        mv.visitVarInsn(ISTORE, L_PC);
        emitReturnPackedLocalPc(mv);

        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static boolean endsSequentialBlock(int opcodeId) {
        return switch (opcodeId) {
            case BinaryBytecode.OP_JMP,
                 BinaryBytecode.OP_CALL,
                 BinaryBytecode.OP_RET,
                 BinaryBytecode.OP_IRET,
                 BinaryBytecode.OP_STI,
                 BinaryBytecode.OP_HLT,
                 BinaryBytecode.OP_GPUSYNC,
                 BinaryBytecode.OP_SLEEP -> true;
            default -> !isInlineOpcode(opcodeId);
        };
    }

    private static boolean isInlineOpcode(int opcodeId) {
        return switch (opcodeId) {
            case BinaryBytecode.OP_NOP,
                 BinaryBytecode.OP_MOV,
                 BinaryBytecode.OP_ADD,
                 BinaryBytecode.OP_SUB,
                 BinaryBytecode.OP_MUL,
                 BinaryBytecode.OP_DIV,
                 BinaryBytecode.OP_MOD,
                 BinaryBytecode.OP_INC,
                 BinaryBytecode.OP_DEC,
                 BinaryBytecode.OP_CMP,
                 BinaryBytecode.OP_AND,
                 BinaryBytecode.OP_OR,
                 BinaryBytecode.OP_XOR,
                 BinaryBytecode.OP_NOT,
                 BinaryBytecode.OP_SHL,
                 BinaryBytecode.OP_SHR,
                 BinaryBytecode.OP_JMP,
                 BinaryBytecode.OP_JZ,
                 BinaryBytecode.OP_JNZ,
                 BinaryBytecode.OP_JS,
                 BinaryBytecode.OP_JNS,
                 BinaryBytecode.OP_JL,
                 BinaryBytecode.OP_JLE,
                 BinaryBytecode.OP_JG,
                 BinaryBytecode.OP_JGE,
                 BinaryBytecode.OP_CALL,
                 BinaryBytecode.OP_RET,
                 BinaryBytecode.OP_PUSH,
                 BinaryBytecode.OP_POP,
                 BinaryBytecode.OP_IVEC,
                 BinaryBytecode.OP_IRET,
                 BinaryBytecode.OP_CLI,
                 BinaryBytecode.OP_STI,
                 BinaryBytecode.OP_SLEEP,
                 BinaryBytecode.OP_TIME,
                 BinaryBytecode.OP_RAND,
                 BinaryBytecode.OP_INPAD,
                 BinaryBytecode.OP_INAXIS,
                 BinaryBytecode.OP_FBWIDTH,
                 BinaryBytecode.OP_FBHEIGHT,
                 BinaryBytecode.OP_FBMODE,
                 BinaryBytecode.OP_FBSET,
                 BinaryBytecode.OP_FBGET,
                 BinaryBytecode.OP_FBCLR,
                 BinaryBytecode.OP_FBRECT,
                 BinaryBytecode.OP_FBLINE,
                 BinaryBytecode.OP_FBLIT,
                 BinaryBytecode.OP_FBSWAP,
                 BinaryBytecode.OP_GFXSEL,
                 BinaryBytecode.OP_GFXSTAT,
                 BinaryBytecode.OP_GPUCLR,
                 BinaryBytecode.OP_GPURECT,
                 BinaryBytecode.OP_GPULINE,
                 BinaryBytecode.OP_GPUCIRC,
                 BinaryBytecode.OP_GPUTRI,
                 BinaryBytecode.OP_GPUVRAM,
                 BinaryBytecode.OP_GPUBLIT,
                 BinaryBytecode.OP_GPUSWAP,
                 BinaryBytecode.OP_GPUSYNC,
                 BinaryBytecode.OP_APUSH,
                 BinaryBytecode.OP_ABUFW,
                 BinaryBytecode.OP_ACLR,
                 BinaryBytecode.OP_ASTAT,
                 BinaryBytecode.OP_ATONE,
                 BinaryBytecode.OP_APLAY,
                 BinaryBytecode.OP_HLT -> true;
            default -> false;
        };
    }

    private static boolean canInstructionThrow(long word, int opcodeId, BinaryBytecode.ExtOperand[] ext) {
        if (opcodeId == BinaryBytecode.OP_NOP
                || opcodeId == BinaryBytecode.OP_CLI
                || opcodeId == BinaryBytecode.OP_STI
                || opcodeId == BinaryBytecode.OP_HLT) {
            return false;
        }
        int opCount = BinaryBytecode.extractOpCount(word);
        for (int i = 0; i < opCount; i++) {
            int mode = BinaryBytecode.extractOpMode(word, i, ext);
            if (mode != BinaryBytecode.MODE_REG && mode != BinaryBytecode.MODE_IMM) {
                return true;
            }
            if (i == 0 && mode == BinaryBytecode.MODE_REG) {
                int reg = BinaryBytecode.extractOpReg(word, 0, ext);
                if (reg < BinaryBytecode.REG_A || reg > BinaryBytecode.REG_PC) {
                    return true;
                }
            }
        }
        return switch (opcodeId) {
            case BinaryBytecode.OP_MOV,
                 BinaryBytecode.OP_ADD,
                 BinaryBytecode.OP_SUB,
                 BinaryBytecode.OP_MUL,
                 BinaryBytecode.OP_CMP,
                 BinaryBytecode.OP_AND,
                 BinaryBytecode.OP_OR,
                 BinaryBytecode.OP_XOR,
                 BinaryBytecode.OP_SHL,
                 BinaryBytecode.OP_SHR -> opCount != 2;
            case BinaryBytecode.OP_INC,
                 BinaryBytecode.OP_DEC,
                 BinaryBytecode.OP_NOT,
                 BinaryBytecode.OP_JMP,
                 BinaryBytecode.OP_JZ,
                 BinaryBytecode.OP_JNZ,
                 BinaryBytecode.OP_JS,
                 BinaryBytecode.OP_JNS,
                 BinaryBytecode.OP_JL,
                 BinaryBytecode.OP_JLE,
                 BinaryBytecode.OP_JG,
                 BinaryBytecode.OP_JGE -> opCount != 1;
            default -> true;
        };
    }

    private static void emitInstruction(
            MethodVisitor mv,
            int curPc,
            int nextPc,
            long word,
            int[] groupChunks,
            int[] chunkStarts,
            int[] counts,
            int codeLen,
            BinaryBytecode.ExtOperand[] ext,
            Label[][] headerLabels,
            Label nextInstLabel,
            Label entryGuardsAndDispatch,
            Label trampolineReturnPcLocal
    ) {
        int opcodeId = BinaryBytecode.extractOpcode(word);
        int opCount = BinaryBytecode.extractOpCount(word);

        switch (opcodeId) {
            case BinaryBytecode.OP_MOV -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "MOV requires dest, src");
                    return;
                }
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, false, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_ADD -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "ADD requires dest, src");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitInsn(IADD);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_SUB -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "SUB requires dest, src");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitInsn(ISUB);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_MUL -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "MUL requires dest, src");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitInsn(IMUL);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_DIV -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "DIV requires dest, src");
                    return;
                }
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                Label nonZero = new Label();
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitJumpInsn(IFNE, nonZero);
                mv.visitMethodInsn(INVOKESTATIC, CPU_INTERNAL, "jitThrowDivZero", "()V", false);
                mv.visitLabel(nonZero);
                mv.visitFrame(F_SAME, 0, null, 0, null);
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitInsn(IDIV);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_MOD -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "MOD requires dest, src");
                    return;
                }
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                Label nonZero = new Label();
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitJumpInsn(IFNE, nonZero);
                mv.visitMethodInsn(INVOKESTATIC, CPU_INTERNAL, "jitThrowModZero", "()V", false);
                mv.visitLabel(nonZero);
                mv.visitFrame(F_SAME, 0, null, 0, null);
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitInsn(IREM);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_INC -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "INC requires dest");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitInsn(ICONST_1);
                mv.visitInsn(IADD);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_DEC -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "DEC requires dest");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitInsn(ICONST_1);
                mv.visitInsn(ISUB);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_CMP -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "CMP requires reg, val");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitInsn(ISUB);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitUpdateFlagsFromLocal(mv, L_TMP0);
            }
            case BinaryBytecode.OP_AND -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "AND requires dest, src");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitInsn(IAND);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_OR -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "OR requires dest, src");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitInsn(IOR);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_XOR -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "XOR requires dest, src");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitInsn(IXOR);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_NOT -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "NOT requires dest");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitInsn(ICONST_M1);
                mv.visitInsn(IXOR);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_SHL -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "SHL requires dest, count");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitInsn(ISHL);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_SHR -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "SHR requires dest, count");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitInsn(ISHR);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_JMP -> emitJump(mv, word, opCount, nextPc, groupChunks, chunkStarts, counts, codeLen, ext, headerLabels, nextInstLabel, entryGuardsAndDispatch, trampolineReturnPcLocal, JumpCond.ALWAYS);
            case BinaryBytecode.OP_JZ -> emitJump(mv, word, opCount, nextPc, groupChunks, chunkStarts, counts, codeLen, ext, headerLabels, nextInstLabel, entryGuardsAndDispatch, trampolineReturnPcLocal, JumpCond.Z);
            case BinaryBytecode.OP_JNZ -> emitJump(mv, word, opCount, nextPc, groupChunks, chunkStarts, counts, codeLen, ext, headerLabels, nextInstLabel, entryGuardsAndDispatch, trampolineReturnPcLocal, JumpCond.NZ);
            case BinaryBytecode.OP_JS -> emitJump(mv, word, opCount, nextPc, groupChunks, chunkStarts, counts, codeLen, ext, headerLabels, nextInstLabel, entryGuardsAndDispatch, trampolineReturnPcLocal, JumpCond.S);
            case BinaryBytecode.OP_JNS -> emitJump(mv, word, opCount, nextPc, groupChunks, chunkStarts, counts, codeLen, ext, headerLabels, nextInstLabel, entryGuardsAndDispatch, trampolineReturnPcLocal, JumpCond.NS);
            case BinaryBytecode.OP_JL -> emitJump(mv, word, opCount, nextPc, groupChunks, chunkStarts, counts, codeLen, ext, headerLabels, nextInstLabel, entryGuardsAndDispatch, trampolineReturnPcLocal, JumpCond.L);
            case BinaryBytecode.OP_JLE -> emitJump(mv, word, opCount, nextPc, groupChunks, chunkStarts, counts, codeLen, ext, headerLabels, nextInstLabel, entryGuardsAndDispatch, trampolineReturnPcLocal, JumpCond.LE);
            case BinaryBytecode.OP_JG -> emitJump(mv, word, opCount, nextPc, groupChunks, chunkStarts, counts, codeLen, ext, headerLabels, nextInstLabel, entryGuardsAndDispatch, trampolineReturnPcLocal, JumpCond.G);
            case BinaryBytecode.OP_JGE -> emitJump(mv, word, opCount, nextPc, groupChunks, chunkStarts, counts, codeLen, ext, headerLabels, nextInstLabel, entryGuardsAndDispatch, trampolineReturnPcLocal, JumpCond.GE);
            case BinaryBytecode.OP_CALL -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "CALL requires target");
                    return;
                }
                int mode = BinaryBytecode.extractOpMode(word, 0, ext);
                if (mode == BinaryBytecode.MODE_IMM) {
                    int rawTarget = BinaryBytecode.extractOpImm(word, 0, ext);
                    int target = Math.max(0, Math.min(rawTarget, codeLen));
                    mv.visitVarInsn(ALOAD, L_CPU);
                    pushConst(mv, nextPc);
                    mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitPushCall", "(I)V", false);
                    int targetSlot = target < codeLen ? findGroupSlot(groupChunks, target >>> CHUNK_SHIFT) : -1;
                    int targetOff = targetSlot >= 0 ? target - chunkStarts[targetSlot] : -1;
                    if (targetSlot >= 0 && targetOff >= 0 && targetOff < counts[targetSlot]) {
                        mv.visitJumpInsn(GOTO, headerLabels[targetSlot][targetOff]);
                    } else {
                        pushConst(mv, target);
                        mv.visitVarInsn(ISTORE, L_PC);
                        mv.visitJumpInsn(GOTO, trampolineReturnPcLocal);
                    }
                } else {
                    emitReadOperand(mv, word, 0, nextPc, ext);
                    mv.visitVarInsn(ISTORE, L_TMP0);
                    mv.visitVarInsn(ALOAD, L_CPU);
                    pushConst(mv, nextPc);
                    mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitPushCall", "(I)V", false);
                    emitClampToCodeLen(mv, L_TMP0, codeLen);
                    mv.visitVarInsn(ISTORE, L_PC);
                    mv.visitJumpInsn(GOTO, entryGuardsAndDispatch);
                }
            }
            case BinaryBytecode.OP_RET -> {
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitExecRet", "()I", false);
                mv.visitVarInsn(ISTORE, L_PC);
                mv.visitJumpInsn(GOTO, entryGuardsAndDispatch);
            }
            case BinaryBytecode.OP_PUSH -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "PUSH requires value");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitPushData", "(I)V", false);
            }
            case BinaryBytecode.OP_POP -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "POP requires dest");
                    return;
                }
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitPopData", "()I", false);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, false, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_IVEC -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "IVEC requires vector, handler");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitExecIvec", "(II)V", false);
            }
            case BinaryBytecode.OP_IRET -> {
                emitSyncAll(mv, nextPc);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitExecIret", "()I", false);
                mv.visitVarInsn(ISTORE, L_PC);
                emitReturnPackedLocalPc(mv);
            }
            case BinaryBytecode.OP_CLI -> {
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitInsn(ICONST_0);
                mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "interruptsEnabled", "Z");
            }
            case BinaryBytecode.OP_STI -> {
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitInsn(ICONST_1);
                mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "interruptsEnabled", "Z");
            }
            case BinaryBytecode.OP_SLEEP -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "SLEEP requires ticks");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitJumpInsn(IFLE, nextInstLabel);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "sleepTicksRemaining", "I");
                pushConst(mv, nextPc);
                mv.visitVarInsn(ISTORE, L_PC);
                mv.visitJumpInsn(GOTO, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_TIME -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "TIME requires dest");
                    return;
                }
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitReadTime", "()I", false);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, false, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_RAND -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "RAND requires dest, max");
                    return;
                }
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitNextRand", "(I)I", false);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, false, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_INPAD -> {
                if (opCount < 1 || opCount > 2) {
                    emitThrowIllegalArg(mv, "INPAD requires dest [, pad]");
                    return;
                }
                if (opCount == 2) {
                    emitReadOperand(mv, word, 1, nextPc, ext);
                    mv.visitVarInsn(ISTORE, L_TMP1);
                    mv.visitVarInsn(ALOAD, L_CPU);
                    mv.visitVarInsn(ILOAD, L_TMP1);
                } else {
                    mv.visitVarInsn(ALOAD, L_CPU);
                    mv.visitInsn(ICONST_0);
                }
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "getPadState", "(I)I", false);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, false, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_INAXIS -> {
                if (opCount != 3) {
                    emitThrowIllegalArg(mv, "INAXIS requires destination, pad, axis");
                    return;
                }
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                emitReadOperand(mv, word, 2, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP2);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitVarInsn(ILOAD, L_TMP2);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "getPadAxis", "(II)I", false);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, false, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_FBWIDTH -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "FBWIDTH requires dest");
                    return;
                }
                mv.visitIntInsn(SIPUSH, VirtualCpu.FB_WIDTH);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, false, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_FBHEIGHT -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "FBHEIGHT requires dest");
                    return;
                }
                mv.visitIntInsn(SIPUSH, VirtualCpu.FB_HEIGHT);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, false, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_FBMODE -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "FBMODE requires mode");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitFbMode", "(I)V", false);
            }
            case BinaryBytecode.OP_FBSET -> {
                if (opCount != 3) {
                    emitThrowIllegalArg(mv, "FBSET requires x, y, color");
                    return;
                }
                emitReadThreeOps(mv, word, 0, 1, 2, nextPc, ext);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitVarInsn(ILOAD, L_TMP2);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitFbSet", "(III)V", false);
            }
            case BinaryBytecode.OP_FBGET -> {
                if (opCount != 3) {
                    emitThrowIllegalArg(mv, "FBGET requires dest, x, y");
                    return;
                }
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                emitReadOperand(mv, word, 2, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP2);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitVarInsn(ILOAD, L_TMP2);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitFbGet", "(II)I", false);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, false, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_FBCLR -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "FBCLR requires color");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitFbClr", "(I)V", false);
                mv.visitVarInsn(ILOAD, L_EXECUTED);
                mv.visitVarInsn(ISTORE, L_NEXT_PERIODIC);
            }
            case BinaryBytecode.OP_FBRECT -> {
                if (opCount != 5) {
                    emitThrowIllegalArg(mv, "FBRECT requires x, y, w, h, color");
                    return;
                }
                emitCall5IntCpu(mv, word, nextPc, ext, "jitFbRect");
                emitAdvancePeriodicCheck(mv, 64);
            }
            case BinaryBytecode.OP_FBLINE -> {
                if (opCount != 5) {
                    emitThrowIllegalArg(mv, "FBLINE requires x1, y1, x2, y2, color");
                    return;
                }
                emitCall5IntCpu(mv, word, nextPc, ext, "jitFbLine");
                emitAdvancePeriodicCheck(mv, 64);
            }
            case BinaryBytecode.OP_FBLIT -> {
                if (opCount != 5) {
                    emitThrowIllegalArg(mv, "FBLIT requires x, y, ram_src, w, h");
                    return;
                }
                emitCall5IntCpu(mv, word, nextPc, ext, "jitFbLit");
                emitAdvancePeriodicCheck(mv, 64);
            }
            case BinaryBytecode.OP_FBSWAP -> {
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitFbSwap", "()V", false);
                mv.visitVarInsn(ILOAD, L_EXECUTED);
                mv.visitVarInsn(ISTORE, L_NEXT_PERIODIC);
            }
            case BinaryBytecode.OP_GFXSEL -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "GFXSEL requires mode");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitGfxSel", "(I)Z", false);
                mv.visitVarInsn(ISTORE, L_FLAGZ);
                mv.visitInsn(ICONST_0);
                mv.visitVarInsn(ISTORE, L_FLAGS);
            }
            case BinaryBytecode.OP_GFXSTAT -> {
                if (opCount < 1 || opCount > 2) {
                    emitThrowIllegalArg(mv, "GFXSTAT requires dest [, query]");
                    return;
                }
                if (opCount == 2) {
                    emitReadOperand(mv, word, 1, nextPc, ext);
                    mv.visitVarInsn(ISTORE, L_TMP1);
                    mv.visitVarInsn(ALOAD, L_CPU);
                    mv.visitVarInsn(ILOAD, L_TMP1);
                } else {
                    mv.visitVarInsn(ALOAD, L_CPU);
                    mv.visitInsn(ICONST_0);
                }
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitGfxStat", "(I)I", false);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, true, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_GPUCLR -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "GPUCLR requires color");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitGpuClr", "(I)V", false);
            }
            case BinaryBytecode.OP_GPURECT -> {
                if (opCount != 5) {
                    emitThrowIllegalArg(mv, "GPURECT requires x, y, w, h, color");
                    return;
                }
                emitCall5IntCpu(mv, word, nextPc, ext, "jitGpuRect");
            }
            case BinaryBytecode.OP_GPULINE -> {
                if (opCount != 5) {
                    emitThrowIllegalArg(mv, "GPULINE requires x1, y1, x2, y2, color");
                    return;
                }
                emitCall5IntCpu(mv, word, nextPc, ext, "jitGpuLine");
            }
            case BinaryBytecode.OP_GPUCIRC -> {
                if (opCount < 4 || opCount > 5) {
                    emitThrowIllegalArg(mv, "GPUCIRC requires cx, cy, r, color [, filled]");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                emitReadOperand(mv, word, 2, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP2);
                emitReadOperand(mv, word, 3, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP3);
                if (opCount == 5) {
                    emitReadOperand(mv, word, 4, nextPc, ext);
                    mv.visitVarInsn(ISTORE, L_TMP4);
                } else {
                    mv.visitInsn(ICONST_1);
                    mv.visitVarInsn(ISTORE, L_TMP4);
                }
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitVarInsn(ILOAD, L_TMP2);
                mv.visitVarInsn(ILOAD, L_TMP3);
                mv.visitVarInsn(ILOAD, L_TMP4);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitGpuCirc", "(IIIII)V", false);
            }
            case BinaryBytecode.OP_GPUTRI -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "GPUTRI requires addr");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitGpuTri", "(I)V", false);
            }
            case BinaryBytecode.OP_GPUVRAM -> {
                if (opCount != 3) {
                    emitThrowIllegalArg(mv, "GPUVRAM requires vram_offset, ram_src, count");
                    return;
                }
                emitReadThreeOps(mv, word, 0, 1, 2, nextPc, ext);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitVarInsn(ILOAD, L_TMP2);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitGpuVram", "(III)V", false);
            }
            case BinaryBytecode.OP_GPUBLIT -> {
                if (opCount != 5) {
                    emitThrowIllegalArg(mv, "GPUBLIT requires x, y, vram_offset, w, h");
                    return;
                }
                emitCall5IntCpu(mv, word, nextPc, ext, "jitGpuBlit");
            }
            case BinaryBytecode.OP_GPUSWAP -> {
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitGpuSwap", "()V", false);
                mv.visitVarInsn(ILOAD, L_EXECUTED);
                mv.visitVarInsn(ISTORE, L_NEXT_PERIODIC);
            }
            case BinaryBytecode.OP_GPUSYNC -> {
                emitSyncAll(mv, nextPc);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitGpuSync", "()V", false);
                emitReturnPackedConstPc(mv, nextPc);
            }
            case BinaryBytecode.OP_APUSH -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "APUSH requires sample");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitAPushVal", "(I)V", false);
            }
            case BinaryBytecode.OP_ABUFW -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "ABUFW requires ram_src, count");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitABufwVal", "(II)V", false);
            }
            case BinaryBytecode.OP_ACLR -> {
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitAClr", "()V", false);
            }
            case BinaryBytecode.OP_ASTAT -> {
                if (opCount != 1) {
                    emitThrowIllegalArg(mv, "ASTAT requires dest");
                    return;
                }
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitAStat", "()I", false);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitWriteOperandFromLocal(mv, word, 0, L_TMP0, nextPc, ext, false, trampolineReturnPcLocal);
            }
            case BinaryBytecode.OP_ATONE -> {
                if (opCount != 2) {
                    emitThrowIllegalArg(mv, "ATONE requires freq, duration_ms");
                    return;
                }
                emitReadOperand(mv, word, 0, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP0);
                emitReadOperand(mv, word, 1, nextPc, ext);
                mv.visitVarInsn(ISTORE, L_TMP1);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitVarInsn(ILOAD, L_TMP0);
                mv.visitVarInsn(ILOAD, L_TMP1);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitAToneVal", "(II)V", false);
            }
            case BinaryBytecode.OP_APLAY -> {
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitAPlay", "()V", false);
            }
            case BinaryBytecode.OP_HLT -> {
                emitSyncAll(mv, nextPc);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitExecHlt", "()V", false);
                emitReturnPackedConstPc(mv, nextPc);
            }
            default -> {
                // Tier 3 complex/IO instructions: sync all CPU fields, call jitExecComplex, reload & check control flow
                emitSyncAll(mv, nextPc);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitLdcInsn(word);
                pushConst(mv, curPc);
                mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, "jitExecComplex", "(JI)V", false);
                emitReloadLocals(mv);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "ram", "[I");
                mv.visitVarInsn(ASTORE, L_RAM);

                Label leaveChunk = new Label();
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "jitSliceYielded", "Z");
                mv.visitJumpInsn(IFNE, leaveChunk);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "state", STATE_DESC);
                mv.visitFieldInsn(GETSTATIC, STATE_INTERNAL, "RUNNING", STATE_DESC);
                mv.visitJumpInsn(IF_ACMPNE, leaveChunk);

                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "pc", "I");
                pushConst(mv, nextPc);
                mv.visitJumpInsn(IF_ICMPNE, leaveChunk);

                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "sleepTicksRemaining", "I");
                mv.visitJumpInsn(IFGT, leaveChunk);

                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "jitProgram", PROGRAM_DESC);
                mv.visitJumpInsn(IFNULL, leaveChunk);

                mv.visitJumpInsn(GOTO, nextInstLabel);

                mv.visitLabel(leaveChunk);
                mv.visitFrame(F_SAME, 0, null, 0, null);
                mv.visitVarInsn(ALOAD, L_CPU);
                mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "pc", "I");
                mv.visitVarInsn(ISTORE, L_PC);
                emitReturnPackedLocalPc(mv);
            }
        }
    }

    private enum JumpCond {
        ALWAYS, Z, NZ, S, NS, L, LE, G, GE
    }

    private static void emitJump(
            MethodVisitor mv,
            long word,
            int opCount,
            int nextPc,
            int[] groupChunks,
            int[] chunkStarts,
            int[] counts,
            int codeLen,
            BinaryBytecode.ExtOperand[] ext,
            Label[][] headerLabels,
            Label nextInstLabel,
            Label entryGuardsAndDispatch,
            Label trampolineReturnPcLocal,
            JumpCond cond
    ) {
        switch (cond) {
            case ALWAYS -> {}
            case Z -> {
                mv.visitVarInsn(ILOAD, L_FLAGZ);
                mv.visitJumpInsn(IFEQ, nextInstLabel);
            }
            case NZ -> {
                mv.visitVarInsn(ILOAD, L_FLAGZ);
                mv.visitJumpInsn(IFNE, nextInstLabel);
            }
            case S -> {
                mv.visitVarInsn(ILOAD, L_FLAGS);
                mv.visitJumpInsn(IFEQ, nextInstLabel);
            }
            case NS -> {
                mv.visitVarInsn(ILOAD, L_FLAGS);
                mv.visitJumpInsn(IFNE, nextInstLabel);
            }
            case L -> { // flagS && !flagZ
                mv.visitVarInsn(ILOAD, L_FLAGS);
                mv.visitJumpInsn(IFEQ, nextInstLabel);
                mv.visitVarInsn(ILOAD, L_FLAGZ);
                mv.visitJumpInsn(IFNE, nextInstLabel);
            }
            case LE -> { // flagS || flagZ
                Label taken = new Label();
                mv.visitVarInsn(ILOAD, L_FLAGS);
                mv.visitJumpInsn(IFNE, taken);
                mv.visitVarInsn(ILOAD, L_FLAGZ);
                mv.visitJumpInsn(IFEQ, nextInstLabel);
                mv.visitLabel(taken);
                mv.visitFrame(F_SAME, 0, null, 0, null);
            }
            case G -> { // !flagS && !flagZ
                mv.visitVarInsn(ILOAD, L_FLAGS);
                mv.visitJumpInsn(IFNE, nextInstLabel);
                mv.visitVarInsn(ILOAD, L_FLAGZ);
                mv.visitJumpInsn(IFNE, nextInstLabel);
            }
            case GE -> { // !flagS
                mv.visitVarInsn(ILOAD, L_FLAGS);
                mv.visitJumpInsn(IFNE, nextInstLabel);
            }
        }

        if (opCount != 1) {
            emitThrowIllegalArg(mv, "Jump requires target");
            return;
        }

        int mode = BinaryBytecode.extractOpMode(word, 0, ext);
        if (mode == BinaryBytecode.MODE_IMM) {
            int rawTarget = BinaryBytecode.extractOpImm(word, 0, ext);
            int target = Math.max(0, Math.min(rawTarget, codeLen));
            int targetSlot = target < codeLen ? findGroupSlot(groupChunks, target >>> CHUNK_SHIFT) : -1;
            int targetOff = targetSlot >= 0 ? target - chunkStarts[targetSlot] : -1;
            if (targetSlot >= 0 && targetOff >= 0 && targetOff < counts[targetSlot]) {
                mv.visitJumpInsn(GOTO, headerLabels[targetSlot][targetOff]);
            } else {
                pushConst(mv, target);
                mv.visitVarInsn(ISTORE, L_PC);
                mv.visitJumpInsn(GOTO, trampolineReturnPcLocal);
            }
        } else {
            emitReadOperand(mv, word, 0, nextPc, ext);
            mv.visitVarInsn(ISTORE, L_TMP0);
            emitClampToCodeLen(mv, L_TMP0, codeLen);
            mv.visitVarInsn(ISTORE, L_PC);
            mv.visitJumpInsn(GOTO, entryGuardsAndDispatch);
        }
    }

    private static void emitClampToCodeLen(MethodVisitor mv, int valLocal, int codeLen) {
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ILOAD, valLocal);
        pushConst(mv, codeLen);
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(II)I", false);
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(II)I", false);
    }

    private static void emitReadThreeOps(MethodVisitor mv, long word, int i0, int i1, int i2, int nextPc, BinaryBytecode.ExtOperand[] ext) {
        emitReadOperand(mv, word, i0, nextPc, ext);
        mv.visitVarInsn(ISTORE, L_TMP0);
        emitReadOperand(mv, word, i1, nextPc, ext);
        mv.visitVarInsn(ISTORE, L_TMP1);
        emitReadOperand(mv, word, i2, nextPc, ext);
        mv.visitVarInsn(ISTORE, L_TMP2);
    }

    private static void emitCall5IntCpu(MethodVisitor mv, long word, int nextPc, BinaryBytecode.ExtOperand[] ext, String methodName) {
        for (int idx = 0; idx < 5; idx++) {
            emitReadOperand(mv, word, idx, nextPc, ext);
            mv.visitVarInsn(ISTORE, L_TMP0 + idx);
        }
        mv.visitVarInsn(ALOAD, L_CPU);
        for (int idx = 0; idx < 5; idx++) {
            mv.visitVarInsn(ILOAD, L_TMP0 + idx);
        }
        mv.visitMethodInsn(INVOKEVIRTUAL, CPU_INTERNAL, methodName, "(IIIII)V", false);
    }

    private static void emitReadOperand(MethodVisitor mv, long word, int idx, int nextPc, BinaryBytecode.ExtOperand[] ext) {
        int count = BinaryBytecode.extractOpCount(word);
        if (idx >= count) {
            emitThrowIllegalArg(mv, "Missing operand " + idx);
            mv.visitInsn(ICONST_0);
            return;
        }
        int mode = BinaryBytecode.extractOpMode(word, idx, ext);
        int reg = BinaryBytecode.extractOpReg(word, idx, ext);
        int imm = BinaryBytecode.extractOpImm(word, idx, ext);

        switch (mode) {
            case BinaryBytecode.MODE_REG -> emitLoadReg(mv, reg, nextPc);
            case BinaryBytecode.MODE_IMM -> pushConst(mv, imm);
            case BinaryBytecode.MODE_RAM_IMM -> {
                mv.visitVarInsn(ALOAD, L_RAM);
                pushConst(mv, imm);
                mv.visitMethodInsn(INVOKESTATIC, CPU_INTERNAL, "jitReadRam", "([II)I", false);
            }
            case BinaryBytecode.MODE_RAM_REG -> {
                mv.visitVarInsn(ALOAD, L_RAM);
                emitLoadReg(mv, reg, nextPc);
                mv.visitMethodInsn(INVOKESTATIC, CPU_INTERNAL, "jitReadRam", "([II)I", false);
            }
            case BinaryBytecode.MODE_RAM_REG_OFF -> {
                mv.visitVarInsn(ALOAD, L_RAM);
                emitLoadReg(mv, reg, nextPc);
                pushConst(mv, imm);
                mv.visitInsn(IADD);
                mv.visitMethodInsn(INVOKESTATIC, CPU_INTERNAL, "jitReadRam", "([II)I", false);
            }
            default -> {
                emitThrowIllegalArg(mv, "Invalid source operand mode: " + mode);
                mv.visitInsn(ICONST_0);
            }
        }
    }

    private static void emitWriteOperandFromLocal(
            MethodVisitor mv,
            long word,
            int idx,
            int valLocal,
            int nextPc,
            BinaryBytecode.ExtOperand[] ext,
            boolean updateFlags,
            Label trampolineReturnPcLocal
    ) {
        int count = BinaryBytecode.extractOpCount(word);
        if (idx >= count) {
            emitThrowIllegalArg(mv, "Missing destination operand " + idx);
            return;
        }
        int mode = BinaryBytecode.extractOpMode(word, idx, ext);
        int reg = BinaryBytecode.extractOpReg(word, idx, ext);
        int imm = BinaryBytecode.extractOpImm(word, idx, ext);

        switch (mode) {
            case BinaryBytecode.MODE_REG -> {
                switch (reg) {
                    case BinaryBytecode.REG_A -> {
                        mv.visitVarInsn(ILOAD, valLocal);
                        mv.visitVarInsn(ISTORE, L_REGA);
                    }
                    case BinaryBytecode.REG_B -> {
                        mv.visitVarInsn(ILOAD, valLocal);
                        mv.visitVarInsn(ISTORE, L_REGB);
                    }
                    case BinaryBytecode.REG_C -> {
                        mv.visitVarInsn(ILOAD, valLocal);
                        mv.visitVarInsn(ISTORE, L_REGC);
                    }
                    case BinaryBytecode.REG_D -> {
                        mv.visitVarInsn(ILOAD, valLocal);
                        mv.visitVarInsn(ISTORE, L_REGD);
                    }
                    case BinaryBytecode.REG_PC -> {
                        mv.visitVarInsn(ILOAD, valLocal);
                        mv.visitVarInsn(ISTORE, L_PC);
                        if (updateFlags) {
                            emitUpdateFlagsFromLocal(mv, valLocal);
                        }
                        mv.visitJumpInsn(GOTO, trampolineReturnPcLocal);
                        return;
                    }
                    default -> {
                        emitThrowIllegalArg(mv, "Cannot write to register " + reg);
                        return;
                    }
                }
            }
            case BinaryBytecode.MODE_RAM_IMM -> {
                mv.visitVarInsn(ALOAD, L_RAM);
                pushConst(mv, imm);
                mv.visitVarInsn(ILOAD, valLocal);
                mv.visitMethodInsn(INVOKESTATIC, CPU_INTERNAL, "jitWriteRam", "([III)V", false);
            }
            case BinaryBytecode.MODE_RAM_REG -> {
                mv.visitVarInsn(ALOAD, L_RAM);
                emitLoadReg(mv, reg, nextPc);
                mv.visitVarInsn(ILOAD, valLocal);
                mv.visitMethodInsn(INVOKESTATIC, CPU_INTERNAL, "jitWriteRam", "([III)V", false);
            }
            case BinaryBytecode.MODE_RAM_REG_OFF -> {
                mv.visitVarInsn(ALOAD, L_RAM);
                emitLoadReg(mv, reg, nextPc);
                pushConst(mv, imm);
                mv.visitInsn(IADD);
                mv.visitVarInsn(ILOAD, valLocal);
                mv.visitMethodInsn(INVOKESTATIC, CPU_INTERNAL, "jitWriteRam", "([III)V", false);
            }
            default -> {
                emitThrowIllegalArg(mv, "Cannot write to destination");
                return;
            }
        }

        if (updateFlags) {
            emitUpdateFlagsFromLocal(mv, valLocal);
        }
    }

    private static void emitLoadReg(MethodVisitor mv, int reg, int nextPc) {
        switch (reg) {
            case BinaryBytecode.REG_A -> mv.visitVarInsn(ILOAD, L_REGA);
            case BinaryBytecode.REG_B -> mv.visitVarInsn(ILOAD, L_REGB);
            case BinaryBytecode.REG_C -> mv.visitVarInsn(ILOAD, L_REGC);
            case BinaryBytecode.REG_D -> mv.visitVarInsn(ILOAD, L_REGD);
            case BinaryBytecode.REG_PC -> pushConst(mv, nextPc);
            case BinaryBytecode.REG_FLAGS -> {
                mv.visitVarInsn(ILOAD, L_FLAGZ);
                mv.visitVarInsn(ILOAD, L_FLAGS);
                mv.visitInsn(ICONST_1);
                mv.visitInsn(ISHL);
                mv.visitInsn(IOR);
            }
            default -> mv.visitInsn(ICONST_0);
        }
    }

    private static void emitUpdateFlagsFromLocal(MethodVisitor mv, int valLocal) {
        // Branchless flagZ = ((val | -val) >>> 31) ^ 1
        mv.visitVarInsn(ILOAD, valLocal);
        mv.visitVarInsn(ILOAD, valLocal);
        mv.visitInsn(INEG);
        mv.visitInsn(IOR);
        mv.visitIntInsn(BIPUSH, 31);
        mv.visitInsn(IUSHR);
        mv.visitInsn(ICONST_1);
        mv.visitInsn(IXOR);
        mv.visitVarInsn(ISTORE, L_FLAGZ);

        // flagS = (val >>> 31)
        mv.visitVarInsn(ILOAD, valLocal);
        mv.visitIntInsn(BIPUSH, 31);
        mv.visitInsn(IUSHR);
        mv.visitVarInsn(ISTORE, L_FLAGS);
    }

    private static void emitReloadLocals(MethodVisitor mv) {
        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "regA", "I");
        mv.visitVarInsn(ISTORE, L_REGA);

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "regB", "I");
        mv.visitVarInsn(ISTORE, L_REGB);

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "regC", "I");
        mv.visitVarInsn(ISTORE, L_REGC);

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "regD", "I");
        mv.visitVarInsn(ISTORE, L_REGD);

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "flagZ", "Z");
        mv.visitVarInsn(ISTORE, L_FLAGZ);

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitFieldInsn(GETFIELD, CPU_INTERNAL, "flagS", "Z");
        mv.visitVarInsn(ISTORE, L_FLAGS);
    }

    private static void emitSyncRegFlags(MethodVisitor mv) {
        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitVarInsn(ILOAD, L_REGA);
        mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "regA", "I");

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitVarInsn(ILOAD, L_REGB);
        mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "regB", "I");

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitVarInsn(ILOAD, L_REGC);
        mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "regC", "I");

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitVarInsn(ILOAD, L_REGD);
        mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "regD", "I");

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitVarInsn(ILOAD, L_FLAGZ);
        mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "flagZ", "Z");

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitVarInsn(ILOAD, L_FLAGS);
        mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "flagS", "Z");
    }

    private static void emitSyncAll(MethodVisitor mv, int constPc) {
        pushConst(mv, constPc);
        mv.visitVarInsn(ISTORE, L_PC);
        emitSyncAllWithPcLocal(mv);
    }

    private static void emitSyncAllWithPcLocal(MethodVisitor mv) {
        emitSyncRegFlags(mv);

        mv.visitVarInsn(ALOAD, L_CPU);
        mv.visitVarInsn(ILOAD, L_PC);
        mv.visitFieldInsn(PUTFIELD, CPU_INTERNAL, "pc", "I");
    }

    private static void emitReturnPackedConstPc(MethodVisitor mv, int pc) {
        mv.visitVarInsn(ILOAD, L_EXECUTED);
        mv.visitInsn(I2L);
        mv.visitIntInsn(BIPUSH, 32);
        mv.visitInsn(LSHL);
        long low = pc & 0xFFFFFFFFL;
        if (low != 0L) {
            mv.visitLdcInsn(low);
            mv.visitInsn(LOR);
        }
        mv.visitInsn(LRETURN);
    }

    private static void emitReturnPackedLocalPc(MethodVisitor mv) {
        mv.visitVarInsn(ILOAD, L_EXECUTED);
        mv.visitInsn(I2L);
        mv.visitIntInsn(BIPUSH, 32);
        mv.visitInsn(LSHL);
        mv.visitVarInsn(ILOAD, L_PC);
        mv.visitInsn(I2L);
        mv.visitLdcInsn(0xFFFFFFFFL);
        mv.visitInsn(LAND);
        mv.visitInsn(LOR);
        mv.visitInsn(LRETURN);
    }

    private static void emitAdvancePeriodicCheck(MethodVisitor mv, int weight) {
        mv.visitVarInsn(ILOAD, L_NEXT_PERIODIC);
        pushConst(mv, weight);
        mv.visitInsn(ISUB);
        mv.visitVarInsn(ISTORE, L_NEXT_PERIODIC);
    }

    private static void emitThrowIllegalArg(MethodVisitor mv, String msg) {
        mv.visitTypeInsn(NEW, "java/lang/IllegalArgumentException");
        mv.visitInsn(DUP);
        mv.visitLdcInsn(msg);
        mv.visitMethodInsn(INVOKESPECIAL, "java/lang/IllegalArgumentException", "<init>", "(Ljava/lang/String;)V", false);
        mv.visitInsn(ATHROW);
    }

    private static void pushConst(MethodVisitor mv, int val) {
        if (val >= -1 && val <= 5) {
            mv.visitInsn(ICONST_0 + val);
        } else if (val >= Byte.MIN_VALUE && val <= Byte.MAX_VALUE) {
            mv.visitIntInsn(BIPUSH, val);
        } else if (val >= Short.MIN_VALUE && val <= Short.MAX_VALUE) {
            mv.visitIntInsn(SIPUSH, val);
        } else {
            mv.visitLdcInsn(val);
        }
    }

    private static final class SafeClassWriter extends ClassWriter {
        SafeClassWriter(int flags) {
            super(flags);
        }

        @Override
        protected ClassLoader getClassLoader() {
            return CpuJitCompiler.class.getClassLoader();
        }
    }
}
