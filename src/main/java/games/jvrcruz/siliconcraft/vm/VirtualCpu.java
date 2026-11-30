package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.vm.network.NetworkPort;
import games.jvrcruz.siliconcraft.compiler.Assembler;
import games.jvrcruz.siliconcraft.compiler.InstructionValidator;
import games.jvrcruz.siliconcraft.data.GpuData;
import games.jvrcruz.siliconcraft.data.RomFs;
import games.jvrcruz.siliconcraft.data.ScProjectFile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BiConsumer;
import java.util.function.LongSupplier;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;

public class VirtualCpu {
    public enum State {
        OFF,
        RUNNING,
        PAUSED,
        HALTED,
        ERROR
    }

    volatile State state = State.OFF;
    int pc = 0;
    int regA = 0;
    int regB = 0;
    int regC = 0;
    int regD = 0;
    boolean flagZ = false;
    boolean flagS = false;
    private String errorMessage = "";

    private final Object executionLock = new Object();

    private final Set<String> supportedInstructions = new HashSet<>();
    private final boolean[] supportedOpcodeIds = new boolean[BinaryBytecode.MAX_OPCODE_ID + 1];
    private byte[] binaryImage = new byte[0];
    long[] binaryCode = new long[0];
    private String[] binaryRodata = new String[0];
    BinaryBytecode.ExtOperand[] binaryExt = new BinaryBytecode.ExtOperand[0];
    private List<BinaryBytecode.DataSegment> staticDataSegments = List.of();
    String pendingAssemblyError = null;
    private final Map<Integer, byte[]> driveBinaries = new HashMap<>();
    private final Map<Integer, byte[]> driveRomfs = new HashMap<>();
    private byte[] biosRomfs = new byte[0];
    private byte[] activeRomfsBytes = new byte[0];
    private RomFs activeRomfs = RomFs.EMPTY;
    private final VirtualGameEngine gameEngine = new VirtualGameEngine();
    private final List<String> terminalOutput = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final StringBuilder lineBuffer = new StringBuilder();
    private final ByteArrayOutputStream utf8ByteBuf = new ByteArrayOutputStream();
    private final Deque<Integer> callStack = new ArrayDeque<>();
    private final Deque<Integer> dataStack = new ArrayDeque<>();
    private int[] callStackArr = new int[64];
    private int callSp = 0;
    private int[] dataStackArr = new int[64];
    private int dataSp = 0;
    public static final long NANOS_PER_SLEEP_TICK = 1_000_000L; // 1 ms/tick (1,000 Hz async sleep cadence)

    int sleepTicksRemaining = 0;
    private boolean sleepDeadlineActive = false;
    private long nextSleepTickNanos = 0L;
    private volatile LongSupplier timeSupplier = System::currentTimeMillis;
    private LongSupplier frameTimeSupplier = System::nanoTime;
    private final Random random = new Random();
    int[] ram = new int[256];
    private boolean hasNvme = false;
    private int storageSize = 0;

    volatile CpuJitCompiler.CompiledCpuProgram jitProgram = null;
    private volatile boolean jitEnabled = true;
    private volatile int jitCompileCount = 0;
    public boolean jitSliceYielded = false;
    private long pendingGpuFence = -1L;
    private ByteCompression.Task pendingCompression;
    private int pendingCompressionResumePc;

    public static final int MAX_DRIVES = 4;
    private final DriveStorage[] storageDrives = new DriveStorage[MAX_DRIVES];
    private final byte[] storageBuffer = new byte[4096];
    private final long[] driveCapacities = new long[MAX_DRIVES];
    private int selectedDrive = 0;
    private BiConsumer<Integer, byte[]> driveWriteListener;

    public enum GraphicsHandler {
        AUTO,
        CPU,
        GPU
    }

    public static final int FB_WIDTH = 960;
    public static final int FB_HEIGHT = 540;
    private volatile int displayMode = 0; // 0 = text mode, 1 = framebuffer mode
    private final int[] framebuffer = new int[FB_WIDTH * FB_HEIGHT];
    private final Object fbLock = new Object();
    private volatile boolean fbDirty = false;
    private volatile long activeSliceBudgetNanos = 10_000_000L;
    private final VirtualGpu gpu = new VirtualGpu();
    private volatile GraphicsHandler graphicsHandler = GraphicsHandler.AUTO;
    private volatile Thread syncWorkerThread = null;
    private final AtomicLong terminalVersion = new AtomicLong(1L);

    private static final int MAX_STACK_DEPTH = 65_536;
    private static final int MAX_INTERRUPT_STACK_DEPTH = 1024;
    private static final int MAX_AUDIO_QUEUE = 262_144;
    private static final int MAX_LINE_BUFFER = 4096;

    // Bare-bones audio buffer (8000 Hz, 8-bit unsigned PCM samples)
    private byte[] audioQueue = new byte[65536];
    private int audioHead = 0;
    private int audioTail = 0;
    private volatile int audioCount = 0;
    private volatile boolean audioTriggered = false;

    long getActiveSliceBudgetNanos() {
        return activeSliceBudgetNanos;
    }

    // Interrupt & Exception Vectors
    public static final int VEC_DIV_ZERO = 0;
    public static final int VEC_ILLEGAL_OPCODE = 1;
    public static final int VEC_OUT_OF_BOUNDS = 2;
    public static final int VEC_STACK_FAULT = 3;
    public static final int VEC_GENERAL_EXCEPTION = 4;

    public static final int VEC_KEYBOARD = 10;
    public static final int VEC_MOUSE_MOVE = 11;
    public static final int VEC_MOUSE_CLICK = 12;
    public static final int VEC_TIMER = 13;
    public static final int VEC_VBLANK = 13;
    public static final int VEC_RESET = 14;

    // Gamepad / Held controller state (bitmask)
    public static final int PAD_RIGHT  = 1 << 0;  // 0x0001
    public static final int PAD_LEFT   = 1 << 1;  // 0x0002
    public static final int PAD_DOWN   = 1 << 2;  // 0x0004
    public static final int PAD_UP     = 1 << 3;  // 0x0008
    public static final int PAD_START  = 1 << 4;  // 0x0010
    public static final int PAD_SELECT = 1 << 5;  // 0x0020
    public static final int PAD_B      = 1 << 6;  // 0x0040 (Jump)
    public static final int PAD_A      = 1 << 7;  // 0x0080 (Spin Jump)
    public static final int PAD_Y      = 1 << 8;  // 0x0100 (Run / Dash)
    public static final int PAD_X      = 1 << 9;  // 0x0200 (Action)
    public static final int PAD_L      = 1 << 10; // 0x0400 (Shoulder L)
    public static final int PAD_R      = 1 << 11; // 0x0800 (Shoulder R)

    public static final int PAD_LEFT_TRIGGER = GamepadState.LEFT_TRIGGER_BUTTON;
    public static final int PAD_RIGHT_TRIGGER = GamepadState.RIGHT_TRIGGER_BUTTON;
    public static final int PAD_LEFT_STICK = GamepadState.LEFT_STICK_BUTTON;
    public static final int PAD_RIGHT_STICK = GamepadState.RIGHT_STICK_BUTTON;
    private final AtomicReferenceArray<GamepadState> padStates = new AtomicReferenceArray<>(4);
    private final ConcurrentLinkedQueue<Integer> keyBuffer = new ConcurrentLinkedQueue<>();

    // Hardware frame / periodic timer
    private int timerHz = 0;
    private long lastTimerNanos = 0;

    // Assembler Directives
    public static final Set<String> DIRECTIVES = InstructionValidator.ASSEMBLER_DIRECTIVES;

    public record CpuContext(int pc, int regA, int regB, int regC, int regD, boolean flagZ, boolean flagS, boolean restoreRegs) {}
    public record InterruptEvent(int vector, int regA, int regB, int regC) {}

    private final Map<Integer, Integer> ivt = new HashMap<>();
    private final Deque<InterruptEvent> interruptQueue = new ArrayDeque<>();
    private final Deque<CpuContext> interruptStack = new ArrayDeque<>();
    volatile boolean interruptsEnabled = true;
    volatile boolean inInterruptHandler = false;
    volatile boolean interruptQueueNonEmpty = false;

    private final NetworkPort networkPort = new NetworkPort();

    public NetworkPort getNetworkPort() {
        return networkPort;
    }

    private final PeripheralBus peripheralBus = new PeripheralBus();

    public PeripheralBus getPeripheralBus() {
        return peripheralBus;
    }

    private int getReg(int reg) {
        return switch (reg) {
            case BinaryBytecode.REG_A -> regA;
            case BinaryBytecode.REG_B -> regB;
            case BinaryBytecode.REG_C -> regC;
            case BinaryBytecode.REG_D -> regD;
            case BinaryBytecode.REG_PC -> pc;
            case BinaryBytecode.REG_FLAGS -> (flagZ ? 1 : 0) | (flagS ? 2 : 0);
            default -> 0;
        };
    }

    private void setReg(int reg, int val) {
        switch (reg) {
            case BinaryBytecode.REG_A -> regA = val;
            case BinaryBytecode.REG_B -> regB = val;
            case BinaryBytecode.REG_C -> regC = val;
            case BinaryBytecode.REG_D -> regD = val;
            case BinaryBytecode.REG_PC -> pc = val;
            default -> throw new IllegalArgumentException("Cannot write to register " + reg);
        }
    }

    public VirtualCpu() {
        Arrays.fill(framebuffer, 0xFF051009);
    }

    public void configure(Set<String> instructions, int ramSize, List<String> assemblyLines, boolean hasNvme, int storageSize) {
        if (assemblyLines == null || assemblyLines.isEmpty()) {
            configure(instructions, ramSize, new byte[0], hasNvme, storageSize);
            return;
        }
        var assembled = games.jvrcruz.siliconcraft.compiler.Assembler.assemble(assemblyLines);
        if (!assembled.success()) {
            configure(instructions, ramSize, new byte[0], hasNvme, storageSize);
            this.pendingAssemblyError = String.join("; ", assembled.errors());
            return;
        }
        configure(instructions, ramSize, assembled.bytecode(), hasNvme, storageSize);
    }

    public void configure(Set<String> instructions, int ramSize, byte[] bytecode, boolean hasNvme, int storageSize) {
        this.supportedInstructions.clear();
        if (instructions != null) {
            for (String instr : instructions) {
                this.supportedInstructions.add(instr.toUpperCase(Locale.ROOT).trim());
            }
        }
        rebuildSupportedOpcodeIds();
        this.hasNvme = hasNvme;
        this.storageSize = storageSize;
        long targetStorageBytes = (long) Math.max(0, storageSize) * 1024L;
        this.driveCapacities[0] = Math.min(1L << 31, targetStorageBytes);
        int effectiveRam = Math.max(0, Math.min(ramSize, 64 * 1024 * 1024));
        this.ram = new int[effectiveRam];
        this.ivt.clear();
        applyBinaryImage(bytecode);
        setActiveRomfs(this.biosRomfs);
        reset();
    }

    private void rebuildSupportedOpcodeIds() {
        Arrays.fill(this.supportedOpcodeIds, false);
        for (int id = 1; id <= BinaryBytecode.MAX_OPCODE_ID; id++) {
            String name = BinaryBytecode.getOpcodeName(id);
            if (name != null && this.supportedInstructions.contains(name)) {
                this.supportedOpcodeIds[id] = true;
            }
        }
        this.jitProgram = null;
    }

    private void applyBinaryImage(byte[] bytecode) {
        this.pendingAssemblyError = null;
        this.jitProgram = null;
        if (bytecode == null || bytecode.length == 0) {
            this.binaryImage = new byte[0];
            this.binaryCode = new long[0];
            this.binaryRodata = new String[0];
            this.binaryExt = new BinaryBytecode.ExtOperand[0];
            this.staticDataSegments = List.of();
            return;
        }
        try {
            BinaryBytecode.ProgramImage decoded = BinaryBytecode.decodeScbc(bytecode);
            this.binaryImage = Arrays.copyOf(bytecode, bytecode.length);
            this.binaryCode = decoded.code();
            this.binaryRodata = decoded.rodata();
            this.binaryExt = decoded.ext();
            this.staticDataSegments = decoded.dataSegments();
        } catch (RuntimeException e) {
            this.binaryImage = new byte[0];
            this.binaryCode = new long[0];
            this.binaryRodata = new String[0];
            this.binaryExt = new BinaryBytecode.ExtOperand[0];
            this.staticDataSegments = List.of();
            this.pendingAssemblyError = e.getMessage();
        }
    }

    public void updateHardware(int totalRam, boolean hasNvme, int storageSize) {
        this.hasNvme = hasNvme;
        this.storageSize = storageSize;
        long targetStorageBytes = (long) Math.max(0, storageSize) * 1024L;
        if (this.driveCapacities[0] == 0 && targetStorageBytes > 0) {
            this.driveCapacities[0] = Math.min(1L << 31, targetStorageBytes);
        }
        int effectiveRam = Math.max(0, Math.min(totalRam, 64 * 1024 * 1024));
        if (this.ram.length != effectiveRam) {
            int[] newRam = new int[effectiveRam];
            System.arraycopy(this.ram, 0, newRam, 0, Math.min(this.ram.length, effectiveRam));
            this.ram = newRam;
        }
    }

    private void loadStaticData() {
        if (staticDataSegments == null || staticDataSegments.isEmpty()) {
            return;
        }
        for (BinaryBytecode.DataSegment segment : staticDataSegments) {
            int addr = segment.ramStart();
            byte[] bytes = segment.bytes();
            if (bytes.length == 0 || addr < 0) {
                continue;
            }
            ensureRamCapacity(Math.min(65535, addr + bytes.length - 1));
            for (int i = 0; i < bytes.length; i++) {
                int target = addr + i;
                if (target >= 0 && target < ram.length) {
                    ram[target] = Byte.toUnsignedInt(bytes[i]);
                }
            }
        }
    }

    private void ensureRamCapacity(int targetAddr) {
        if (targetAddr >= ram.length && targetAddr < 65536) {
            int newCap = Math.min(65536, Math.max(targetAddr + 1024, ram.length * 2));
            int[] newRam = new int[newCap];
            System.arraycopy(ram, 0, newRam, 0, ram.length);
            ram = newRam;
        }
    }

    public void setTimeSupplier(LongSupplier supplier) {
        this.timeSupplier = supplier != null ? supplier : System::currentTimeMillis;
    }

    /** Monotonic clock for Game frame pacing; also allows deterministic headless simulation. */
    public void setFrameTimeSupplier(LongSupplier supplier) {
        synchronized (executionLock) {
            this.frameTimeSupplier = supplier != null ? supplier : System::nanoTime;
        }
    }

    public int getSleepTicksRemaining() {
        return sleepTicksRemaining;
    }

    public void setSleepTicksRemaining(int ticks) {
        this.sleepTicksRemaining = ticks;
        this.sleepDeadlineActive = false;
        this.nextSleepTickNanos = 0L;
    }

    public void reset() {
        synchronized (executionLock) {
            cancelCompression();
            networkPort.reset();
            peripheralBus.reset();
            this.pc = 0;
            this.regA = 0;
            this.regB = 0;
            this.regC = 0;
            this.regD = 0;
            this.flagZ = false;
            this.flagS = false;
            this.errorMessage = "";
            this.callStack.clear();
            this.callSp = 0;
            this.dataStack.clear();
            this.dataSp = 0;
            this.sleepTicksRemaining = 0;
            this.pendingGpuFence = -1L;
            this.jitSliceYielded = false;
            this.sleepDeadlineActive = false;
            this.nextSleepTickNanos = 0L;
            this.timerHz = 0;
            clearPadStates();
            this.keyBuffer.clear();
            loadStaticData();
            this.displayMode = 0;
            Arrays.fill(this.framebuffer, 0xFF051009);
            this.gpu.reset();
            this.gameEngine.reset();
            clearAudioQueue();
            this.terminalOutput.clear();
            synchronized (this.lineBuffer) {
                this.lineBuffer.setLength(0);
                this.utf8ByteBuf.reset();
            }
            markFbDirty();
            markTerminalDirty();
            this.selectedDrive = 0;
            for (int i = 0; i < MAX_DRIVES; i++) {
                if (getDriveCapacity(i) > 0) {
                    this.selectedDrive = i;
                    break;
                }
            }
            synchronized (this.interruptQueue) {
                this.interruptQueue.clear();
                this.interruptQueueNonEmpty = false;
            }
            this.interruptStack.clear();
            this.interruptsEnabled = true;
            this.inInterruptHandler = false;
            if (state != State.OFF) {
                this.state = State.RUNNING;
                if (this.gpu.isInstalled()) {
                    this.gpu.powerOn();
                }
            }
            queueResetInterrupt();
        }
    }

    public Object getExecutionLock() {
        return executionLock;
    }

    public void attachSyncWorker(Thread worker) {
        this.syncWorkerThread = worker;
        this.gpu.attachSyncWorker(worker);
    }

    public void detachSyncWorker(Thread worker) {
        if (this.syncWorkerThread == worker) {
            this.syncWorkerThread = null;
        }
        this.gpu.detachSyncWorker(worker);
    }

    public void wakeSyncWorker() {
        Thread worker = this.syncWorkerThread;
        if (worker != null) {
            LockSupport.unpark(worker);
        }
    }

    public long getTerminalVersion() {
        return terminalVersion.get();
    }

    public boolean hasPendingAudio() {
        return audioTriggered || audioCount >= 512;
    }

    private void markFbDirty() {
        boolean wasDirty = this.fbDirty;
        this.fbDirty = true;
        if (!wasDirty) {
            wakeSyncWorker();
        }
    }

    private void markTerminalDirty() {
        this.terminalVersion.incrementAndGet();
        wakeSyncWorker();
    }

    public void powerOn() {
        synchronized (executionLock) {
            reset();
            this.state = State.RUNNING;
            if (this.gpu.isInstalled()) {
                this.gpu.powerOn();
            }
        }
        wakeSyncWorker();
    }

    public void powerOff() {
        synchronized (executionLock) {
            cancelCompression();
            flushLineBuffer();
            this.state = State.OFF;
            this.pendingGpuFence = -1L;
            this.gpu.powerOff();
            this.gameEngine.reset();
            clearPadStates();
            networkPort.reset();
            peripheralBus.reset();
            this.terminalOutput.add("[POWER OFF]");
            clearAudioQueue();
            markTerminalDirty();
        }
    }

    public synchronized void clearAudioQueue() {
        this.audioHead = 0;
        this.audioTail = 0;
        this.audioCount = 0;
        this.audioTriggered = false;
    }

    public void togglePower() {
        synchronized (executionLock) {
            if (state == State.OFF) {
                powerOn();
            } else {
                powerOff();
            }
        }
    }

    public boolean isJitEnabled() {
        return jitEnabled;
    }

    public void setJitEnabled(boolean jitEnabled) {
        this.jitEnabled = jitEnabled;
    }

    public boolean isJitCompiled() {
        return jitProgram != null;
    }

    public int getJitCompileCount() {
        return jitCompileCount;
    }

    public void step() {
        synchronized (executionLock) {
            if (state != State.RUNNING && state != State.PAUSED) {
                return;
            }
            if (!pollCompression() || !pollGpuFence() || !pollGameFrame()) return;
            jitSliceYielded = false;
            executeNextInstruction();
            if (pendingGpuFence < 0L && gpu.isInstalled() && !gpu.hasActiveWorker()) {
                gpu.tryTick(gpu.getBatchBudget());
            }
        }
    }

    public void tick(int maxCycles) {
        tick(maxCycles, 10_000_000L);
    }

    public void tick(int maxCycles, long maxWallNanos) {
        tickInternal(maxCycles, maxWallNanos, false);
    }

    public void tickAsync(int maxCycles, long maxWallNanos) {
        tickInternal(maxCycles, maxWallNanos, true);
    }

    private void tickInternal(int maxCycles, long maxWallNanos, boolean wallClockSleep) {
        synchronized (executionLock) {
            if (state != State.RUNNING || maxCycles <= 0) {
                return;
            }
            this.activeSliceBudgetNanos = maxWallNanos > 0 ? maxWallNanos : 10_000_000L;
            this.jitSliceYielded = false;
            if (!pollCompression() || !pollGpuFence() || !pollGameFrame()) return;
            if (pendingAssemblyError != null) {
                jitHandlePendingAssemblyError();
                return;
            }
            checkTimerTrigger();
            if (sleepTicksRemaining > 0) {
                checkAndDispatchInterrupt();
                if (sleepTicksRemaining > 0) {
                    if (wallClockSleep) {
                        long now = System.nanoTime();
                        if (!sleepDeadlineActive) {
                            nextSleepTickNanos = now + NANOS_PER_SLEEP_TICK;
                            sleepDeadlineActive = true;
                        } else {
                            long elapsedNanos = now - nextSleepTickNanos;
                            if (elapsedNanos >= 0L) {
                                int ticksElapsed = (int) Math.min(
                                        sleepTicksRemaining,
                                        1L + (elapsedNanos / NANOS_PER_SLEEP_TICK)
                                );
                                sleepTicksRemaining -= ticksElapsed;
                                if (sleepTicksRemaining > 0) {
                                    nextSleepTickNanos += (long) ticksElapsed * NANOS_PER_SLEEP_TICK;
                                } else {
                                    sleepDeadlineActive = false;
                                    nextSleepTickNanos = 0L;
                                }
                            }
                        }
                        if (sleepTicksRemaining > 0) {
                            if (gpu.isInstalled() && !gpu.hasActiveWorker()) {
                                gpu.tryTick(gpu.getBatchBudget());
                            }
                            return;
                        }
                    } else {
                        sleepTicksRemaining--;
                        sleepDeadlineActive = false;
                        nextSleepTickNanos = 0L;
                        if (gpu.isInstalled() && !gpu.hasActiveWorker()) {
                            gpu.tryTick(gpu.getBatchBudget());
                        }
                        return;
                    }
                }
            }

            sleepDeadlineActive = false;
            nextSleepTickNanos = 0L;

            if (jitEnabled) {
                if (this.jitProgram == null) {
                    this.jitProgram = CpuJitCompiler.compile(this.binaryCode, this.binaryExt, this.supportedOpcodeIds);
                    this.jitCompileCount++;
                }
                long startNanos = System.nanoTime();
                int remaining = maxCycles;
                while (state == State.RUNNING
                        && remaining > 0
                        && sleepTicksRemaining == 0
                        && !jitSliceYielded
                        && !Thread.currentThread().isInterrupted()) {
                    CpuJitCompiler.CompiledCpuProgram prog = this.jitProgram;
                    if (prog == null) {
                        prog = CpuJitCompiler.compile(this.binaryCode, this.binaryExt, this.supportedOpcodeIds);
                        this.jitProgram = prog;
                        this.jitCompileCount++;
                    }
                    int executed = prog.execute(this, remaining, startNanos);
                    remaining -= executed;
                    if (executed == 0 && this.jitProgram == prog) {
                        break;
                    }
                    if (System.nanoTime() - startNanos > this.activeSliceBudgetNanos) {
                        break;
                    }
                }
            } else {
                long startNanos = System.nanoTime();
                int count = 0;
                while (state == State.RUNNING && count < maxCycles && !Thread.currentThread().isInterrupted()) {
                    executeNextInstruction();
                    count++;
                    if ((count & 63) == 0) {
                        checkTimerTrigger();
                        if (System.nanoTime() - startNanos > this.activeSliceBudgetNanos) {
                            break;
                        }
                    }
                    if (sleepTicksRemaining > 0 || jitSliceYielded) {
                        break;
                    }
                }
            }
            if (wallClockSleep && sleepTicksRemaining > 0 && !sleepDeadlineActive) {
                nextSleepTickNanos = System.nanoTime() + NANOS_PER_SLEEP_TICK;
                sleepDeadlineActive = true;
            }
            if (pendingGpuFence < 0L && gpu.isInstalled() && !gpu.hasActiveWorker()) {
                gpu.tryTick(gpu.getBatchBudget());
            }
        }
    }

    private void checkTimerTrigger() {
        if (timerHz <= 0) return;
        long now = System.nanoTime();
        long intervalNanos = 1_000_000_000L / timerHz;
        if (now - lastTimerNanos >= intervalNanos) {
            lastTimerNanos = now;
            queueTimerInterrupt();
        }
    }

    private boolean checkAndDispatchInterrupt() {
        if (!interruptsEnabled || inInterruptHandler || !interruptQueueNonEmpty) {
            return false;
        }
        InterruptEvent event = null;
        synchronized (interruptQueue) {
            while (!interruptQueue.isEmpty()) {
                InterruptEvent candidate = interruptQueue.poll();
                if (candidate != null && ivt.containsKey(candidate.vector)) {
                    event = candidate;
                    break;
                }
            }
            interruptQueueNonEmpty = !interruptQueue.isEmpty();
        }
        if (event != null) {
            if (interruptStack.size() >= MAX_INTERRUPT_STACK_DEPTH) {
                haltWithException("Interrupt stack overflow", pc, "");
                return false;
            }
            int handlerPc = ivt.get(event.vector);
            interruptStack.push(new CpuContext(pc, regA, regB, regC, regD, flagZ, flagS, true));
            inInterruptHandler = true;
            regA = event.regA;
            regB = event.regB;
            regC = event.regC;
            pc = handlerPc;
            sleepTicksRemaining = 0;
            sleepDeadlineActive = false;
            nextSleepTickNanos = 0L;
            return true;
        }
        return false;
    }

    private int opCount(long word) {
        return BinaryBytecode.extractOpCount(word);
    }

    private int opMode(long word, int idx) {
        return BinaryBytecode.extractOpMode(word, idx, binaryExt);
    }

    private int opReg(long word, int idx) {
        return BinaryBytecode.extractOpReg(word, idx, binaryExt);
    }

    private int opImm(long word, int idx) {
        return BinaryBytecode.extractOpImm(word, idx, binaryExt);
    }

    private int readRam(int addr) {
        if (addr >= 0 && addr < ram.length) {
            return ram[addr];
        }
        throw new IndexOutOfBoundsException("RAM address " + addr + " out of bounds");
    }

    private void writeRam(int addr, int val) {
        if (addr >= 0 && addr < ram.length) {
            ram[addr] = val;
            return;
        }
        throw new IndexOutOfBoundsException("RAM write to address " + addr + " out of bounds");
    }

    private int readOperand(long word, int idx) {
        if (idx >= opCount(word)) {
            throw new IllegalArgumentException("Missing operand " + idx);
        }
        int mode = opMode(word, idx);
        int reg = opReg(word, idx);
        int imm = opImm(word, idx);
        return switch (mode) {
            case BinaryBytecode.MODE_REG -> getReg(reg);
            case BinaryBytecode.MODE_IMM -> imm;
            case BinaryBytecode.MODE_RAM_IMM -> readRam(imm);
            case BinaryBytecode.MODE_RAM_REG -> readRam(getReg(reg));
            case BinaryBytecode.MODE_RAM_REG_OFF -> readRam(getReg(reg) + imm);
            default -> throw new IllegalArgumentException("Invalid source operand mode: " + mode);
        };
    }

    private void writeOperand(long word, int idx, int value) {
        if (idx >= opCount(word)) {
            throw new IllegalArgumentException("Missing destination operand " + idx);
        }
        int mode = opMode(word, idx);
        int reg = opReg(word, idx);
        int imm = opImm(word, idx);
        switch (mode) {
            case BinaryBytecode.MODE_REG -> setReg(reg, value);
            case BinaryBytecode.MODE_RAM_IMM -> writeRam(imm, value);
            case BinaryBytecode.MODE_RAM_REG -> writeRam(getReg(reg), value);
            case BinaryBytecode.MODE_RAM_REG_OFF -> writeRam(getReg(reg) + imm, value);
            default -> throw new IllegalArgumentException("Cannot write to destination");
        }
    }

    private void requireOperands(long word, int expected, String message) {
        if (opCount(word) != expected) {
            throw new IllegalArgumentException(message);
        }
    }

    void executeNextInstruction() {
        checkAndDispatchInterrupt();

        if (pendingAssemblyError != null) {
            String err = pendingAssemblyError;
            pendingAssemblyError = null;
            haltWithException(err, 0, "");
            return;
        }

        if (binaryCode == null || pc < 0 || pc >= binaryCode.length) {
            state = State.HALTED;
            flushLineBuffer();
            terminalOutput.add("[PROGRAM TERMINATED: END OF FILE]");
            markTerminalDirty();
            return;
        }

        int currentPc = pc;
        long word = binaryCode[pc++];

        int opcodeId = BinaryBytecode.extractOpcode(word);
        if (opcodeId == BinaryBytecode.OP_NOP) {
            return;
        }

        if (opcodeId <= 0 || opcodeId >= supportedOpcodeIds.length || !supportedOpcodeIds[opcodeId]) {
            String summary = BinaryBytecode.formatInstructionSummary(word);
            triggerException(VEC_ILLEGAL_OPCODE, "Illegal instruction: " + summary, currentPc, summary);
            return;
        }

        try {
            switch (opcodeId) {
                case BinaryBytecode.OP_MOV -> {
                    requireOperands(word, 2, "MOV requires dest, src");
                    writeOperand(word, 0, readOperand(word, 1));
                }
                case BinaryBytecode.OP_ADD -> {
                    requireOperands(word, 2, "ADD requires dest, src");
                    int res = readOperand(word, 0) + readOperand(word, 1);
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_SUB -> {
                    requireOperands(word, 2, "SUB requires dest, src");
                    int res = readOperand(word, 0) - readOperand(word, 1);
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_MUL -> {
                    requireOperands(word, 2, "MUL requires dest, src");
                    int res = readOperand(word, 0) * readOperand(word, 1);
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_DIV -> {
                    requireOperands(word, 2, "DIV requires dest, src");
                    int divisor = readOperand(word, 1);
                    if (divisor == 0) throw new ArithmeticException("Division by zero");
                    int res = readOperand(word, 0) / divisor;
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_MOD -> {
                    requireOperands(word, 2, "MOD requires dest, src");
                    int divisor = readOperand(word, 1);
                    if (divisor == 0) throw new ArithmeticException("Modulo by zero");
                    int res = readOperand(word, 0) % divisor;
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_INC -> {
                    requireOperands(word, 1, "INC requires dest");
                    int res = readOperand(word, 0) + 1;
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_DEC -> {
                    requireOperands(word, 1, "DEC requires dest");
                    int res = readOperand(word, 0) - 1;
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_CMP -> {
                    requireOperands(word, 2, "CMP requires reg, val");
                    updateFlags(readOperand(word, 0) - readOperand(word, 1));
                }
                case BinaryBytecode.OP_AND -> {
                    requireOperands(word, 2, "AND requires dest, src");
                    int res = readOperand(word, 0) & readOperand(word, 1);
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_OR -> {
                    requireOperands(word, 2, "OR requires dest, src");
                    int res = readOperand(word, 0) | readOperand(word, 1);
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_XOR -> {
                    requireOperands(word, 2, "XOR requires dest, src");
                    int res = readOperand(word, 0) ^ readOperand(word, 1);
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_NOT -> {
                    requireOperands(word, 1, "NOT requires dest");
                    int res = ~readOperand(word, 0);
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_SHL -> {
                    requireOperands(word, 2, "SHL requires dest, count");
                    int res = readOperand(word, 0) << readOperand(word, 1);
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_SHR -> {
                    requireOperands(word, 2, "SHR requires dest, count");
                    int res = readOperand(word, 0) >> readOperand(word, 1);
                    writeOperand(word, 0, res);
                    updateFlags(res);
                }
                case BinaryBytecode.OP_JMP -> jumpIf(word, true);
                case BinaryBytecode.OP_JZ -> jumpIf(word, flagZ);
                case BinaryBytecode.OP_JNZ -> jumpIf(word, !flagZ);
                case BinaryBytecode.OP_JS -> jumpIf(word, flagS);
                case BinaryBytecode.OP_JNS -> jumpIf(word, !flagS);
                case BinaryBytecode.OP_JL -> jumpIf(word, flagS && !flagZ);
                case BinaryBytecode.OP_JLE -> jumpIf(word, flagS || flagZ);
                case BinaryBytecode.OP_JG -> jumpIf(word, !flagS && !flagZ);
                case BinaryBytecode.OP_JGE -> jumpIf(word, !flagS);
                case BinaryBytecode.OP_CALL -> {
                    requireOperands(word, 1, "CALL requires target");
                    int destPc = readOperand(word, 0);
                    jitPushCall(pc);
                    pc = Math.max(0, Math.min(destPc, binaryCode.length));
                }
                case BinaryBytecode.OP_RET -> execRet();
                case BinaryBytecode.OP_PUSH -> {
                    requireOperands(word, 1, "PUSH requires value");
                    jitPushData(readOperand(word, 0));
                }
                case BinaryBytecode.OP_POP -> {
                    requireOperands(word, 1, "POP requires dest");
                    writeOperand(word, 0, jitPopData());
                }
                case BinaryBytecode.OP_IVEC -> {
                    requireOperands(word, 2, "IVEC requires vector, handler");
                    ivt.put(readOperand(word, 0), readOperand(word, 1));
                }
                case BinaryBytecode.OP_IRET -> execIret();
                case BinaryBytecode.OP_CLI -> interruptsEnabled = false;
                case BinaryBytecode.OP_STI -> interruptsEnabled = true;
                case BinaryBytecode.OP_SLEEP -> {
                    requireOperands(word, 1, "SLEEP requires ticks");
                    int ticks = readOperand(word, 0);
                    if (ticks > 0) this.sleepTicksRemaining = ticks;
                }
                case BinaryBytecode.OP_TIME -> {
                    requireOperands(word, 1, "TIME requires dest");
                    writeOperand(word, 0, jitReadTime());
                }
                case BinaryBytecode.OP_RAND -> {
                    requireOperands(word, 2, "RAND requires dest, max");
                    writeOperand(word, 0, jitNextRand(readOperand(word, 1)));
                }
                case BinaryBytecode.OP_INPAD -> execInpad(word);
                case BinaryBytecode.OP_INAXIS -> execInaxis(word);
                case BinaryBytecode.OP_FBMODE -> execFbMode(word);
                case BinaryBytecode.OP_FBSET -> execFbSet(word);
                case BinaryBytecode.OP_FBGET -> execFbGet(word);
                case BinaryBytecode.OP_FBCLR -> execFbClr(word);
                case BinaryBytecode.OP_FBRECT -> execFbRect(word);
                case BinaryBytecode.OP_FBLINE -> execFbLine(word);
                case BinaryBytecode.OP_FBLIT -> execFbLit(word);
                case BinaryBytecode.OP_FBSWAP -> jitFbSwap();
                case BinaryBytecode.OP_FBWIDTH -> {
                    requireOperands(word, 1, "FBWIDTH requires dest");
                    writeOperand(word, 0, FB_WIDTH);
                }
                case BinaryBytecode.OP_FBHEIGHT -> {
                    requireOperands(word, 1, "FBHEIGHT requires dest");
                    writeOperand(word, 0, FB_HEIGHT);
                }
                case BinaryBytecode.OP_GFXSEL -> execGfxSel(word);
                case BinaryBytecode.OP_GFXSTAT -> execGfxStat(word);
                case BinaryBytecode.OP_GPUCLR -> execGpuClr(word);
                case BinaryBytecode.OP_GPURECT -> execGpuRect(word);
                case BinaryBytecode.OP_GPULINE -> execGpuLine(word);
                case BinaryBytecode.OP_GPUCIRC -> execGpuCirc(word);
                case BinaryBytecode.OP_GPUTRI -> execGpuTri(word);
                case BinaryBytecode.OP_GPUVRAM -> execGpuVram(word);
                case BinaryBytecode.OP_GPUBLIT -> execGpuBlit(word);
                case BinaryBytecode.OP_GPUSWAP -> execGpuSwap();
                case BinaryBytecode.OP_GPUSYNC -> execGpuSync();
                case BinaryBytecode.OP_APUSH -> execAPush(word);
                case BinaryBytecode.OP_ABUFW -> execABufw(word);
                case BinaryBytecode.OP_ACLR -> execAClr();
                case BinaryBytecode.OP_ASTAT -> {
                    requireOperands(word, 1, "ASTAT requires dest");
                    writeOperand(word, 0, audioCount);
                }
                case BinaryBytecode.OP_ATONE -> execATone(word);
                case BinaryBytecode.OP_APLAY -> {
                    audioTriggered = true;
                    wakeSyncWorker();
                }
                case BinaryBytecode.OP_HLT -> {
                    state = State.HALTED;
                    flushLineBuffer();
                    terminalOutput.add("[EXECUTION HALTED]");
                    markTerminalDirty();
                }
                default -> execTier3(opcodeId, word, currentPc);
            }
        } catch (Exception e) {
            jitHandleException(e, currentPc);
        }

        trimTerminalOutput();
    }

    private void execTier3(int opcodeId, long word, int currentPc) {
        switch (opcodeId) {
            case BinaryBytecode.OP_INT -> execInt(word, currentPc);
            case BinaryBytecode.OP_OUT -> execOut(word);
            case BinaryBytecode.OP_OUTH -> execOuth(word);
            case BinaryBytecode.OP_OUTC -> execOutc(word);
            case BinaryBytecode.OP_CLS -> execCls();
            case BinaryBytecode.OP_TIMER -> {
                requireOperands(word, 1, "TIMER requires hz");
                setTimerHz(readOperand(word, 0));
            }
            case BinaryBytecode.OP_VBLANK -> execVblank(word);
            case BinaryBytecode.OP_SSIZE -> execSSize(word);
            case BinaryBytecode.OP_SREAD -> execSRead(word);
            case BinaryBytecode.OP_SWRITE -> execSWrite(word);
            case BinaryBytecode.OP_SBLKR -> execSBlkr(word);
            case BinaryBytecode.OP_SBLKW -> execSBlkw(word);
            case BinaryBytecode.OP_SCOUNT -> execSCount(word);
            case BinaryBytecode.OP_SSEL -> execSSel(word);
            case BinaryBytecode.OP_SDRV -> execSDrv(word);
            case BinaryBytecode.OP_SEXEC -> execSExec(word, currentPc);
            case BinaryBytecode.OP_PINFO -> submitPeripheralRequest(word, PeripheralBus.Operation.INFO);
            case BinaryBytecode.OP_PWRAP -> submitPeripheralRequest(word, PeripheralBus.Operation.WRAP);
            case BinaryBytecode.OP_PCALL -> submitPeripheralRequest(word, PeripheralBus.Operation.CALL);
            case BinaryBytecode.OP_PCALLS -> submitPeripheralRequest(word, PeripheralBus.Operation.CALL_STRING);
            case BinaryBytecode.OP_PSTATUS -> {
                requireOperands(word, 1, "PSTATUS requires dest");
                writeOperand(word, 0, peripheralBus.status());
            }
            case BinaryBytecode.OP_PSCAN -> submitPeripheralRequest(word, PeripheralBus.Operation.SCAN);
            case BinaryBytecode.OP_PRESULT -> {
                requireOperands(word, 1, "PRESULT requires dest");
                writeOperand(word, 0, peripheralBus.consumeResult());
            }
            case BinaryBytecode.OP_PLEN -> {
                requireOperands(word, 1, "PLEN requires dest");
                writeOperand(word, 0, peripheralBus.textLength());
            }
            case BinaryBytecode.OP_PRESULTS -> readPeripheralText(word);
            case BinaryBytecode.OP_NOPEN -> submitNetwork(word, NetworkPort.Operation.OPEN);
            case BinaryBytecode.OP_NSEND -> submitNetwork(word, NetworkPort.Operation.SEND);
            case BinaryBytecode.OP_NRECV -> submitNetwork(word, NetworkPort.Operation.RECEIVE);
            case BinaryBytecode.OP_NCLOSE -> submitNetwork(word, NetworkPort.Operation.CLOSE);
            case BinaryBytecode.OP_NHTTP -> submitNetwork(word, NetworkPort.Operation.HTTP);
            case BinaryBytecode.OP_NWSOPEN -> submitNetwork(word, NetworkPort.Operation.WEBSOCKET);
            case BinaryBytecode.OP_NWSTEXT -> submitNetwork(word, NetworkPort.Operation.SEND_TEXT);
            case BinaryBytecode.OP_NTLS -> submitNetwork(word, NetworkPort.Operation.TLS);
            case BinaryBytecode.OP_NHTTP3 -> submitNetwork(word, NetworkPort.Operation.HTTP3);
            case BinaryBytecode.OP_NRESPOND -> submitNetwork(word, NetworkPort.Operation.RESPOND);
            case BinaryBytecode.OP_NRESPONDT -> submitNetwork(word, NetworkPort.Operation.RESPOND_TEXT);
            case BinaryBytecode.OP_NACCEPT -> submitNetwork(word, NetworkPort.Operation.ACCEPT);
            case BinaryBytecode.OP_NLISTEN -> submitNetwork(word, NetworkPort.Operation.LISTEN);
            case BinaryBytecode.OP_NSTATUS -> {
                requireOperands(word, 1, "NSTATUS requires dest");
                writeOperand(word, 0, networkPort.status());
            }
            case BinaryBytecode.OP_NLEN -> {
                requireOperands(word, 1, "NLEN requires dest");
                writeOperand(word, 0, networkPort.resultLength());
            }
            case BinaryBytecode.OP_NRESULT -> readNetworkResult(word);
            case BinaryBytecode.OP_NREADY -> {
                requireOperands(word, 1, "NREADY requires dest");
                writeOperand(word, 0, networkPort.ready() ? 1 : 0);
            }
            case BinaryBytecode.OP_NUTF8 -> transcodeNetworkText(word);
            case BinaryBytecode.OP_GALLOC -> {
                if (opCount(word) != 2
                        || (opMode(word, 0) != BinaryBytecode.MODE_REG && opMode(word, 0) != BinaryBytecode.MODE_IMM)
                        || opMode(word, 1) != BinaryBytecode.MODE_IMM) {
                    throw new IllegalArgumentException("GALLOC requires a size and an immediate heap base");
                }
                int size = readOperand(word, 0);
                int base = opImm(word, 1);
                try {
                    if (size == 0) {
                        GuestHeap.initialize(ram, base);
                        regA = 0;
                    } else {
                        int address = GuestHeap.allocate(ram, base, size,
                                regA, regB, regC, regD, getDataStack(), interruptStack);
                        if (address == 0) pc = currentPc; // Retry after an interrupted collection.
                        else regA = address;
                    }
                } catch (IndexOutOfBoundsException e) {
                    // The generated program cannot resume with a missing allocation.
                    haltWithException(e.getMessage(), currentPc, BinaryBytecode.formatInstructionSummary(word));
                }
            }
            case BinaryBytecode.OP_RFSCOUNT -> execRfsCount(word);
            case BinaryBytecode.OP_RFSOPEN -> execRfsOpen(word);
            case BinaryBytecode.OP_RFSSIZE -> execRfsSize(word);
            case BinaryBytecode.OP_RFSNAME -> execRfsName(word);
            case BinaryBytecode.OP_RFSREAD -> execRfsRead(word);
            case BinaryBytecode.OP_GSPRITE -> execGSprite(word);
            case BinaryBytecode.OP_G2D -> execG2D(word);
            case BinaryBytecode.OP_G3D -> execG3D(word);
            case BinaryBytecode.OP_GMATH -> execGMath(word);
            case BinaryBytecode.OP_GFRAME -> execGFrame(word, currentPc);
            default -> {
                String summary = BinaryBytecode.formatInstructionSummary(word);
                triggerException(VEC_ILLEGAL_OPCODE, "Unknown opcode: " + summary, currentPc, summary);
            }
        }
    }

    // --- RomFS Instructions (113..117) ---

    private void execRfsCount(long word) {
        requireOperands(word, 1, "RFSCOUNT requires dest");
        int count = activeRomfs.count();
        writeOperand(word, 0, count);
        flagZ = (count == 0);
        flagS = false;
    }

    private void execRfsOpen(long word) {
        requireOperands(word, 2, "RFSOPEN requires dest, path_ptr");
        String path = readGuestString(readOperand(word, 1), 1024);
        int handle = activeRomfs.open(path);
        writeOperand(word, 0, handle);
        flagZ = (handle < 0);
        flagS = (handle < 0);
    }

    private void execRfsSize(long word) {
        requireOperands(word, 2, "RFSSIZE requires dest, handle");
        int sz = activeRomfs.size(readOperand(word, 1));
        writeOperand(word, 0, sz);
        flagZ = (sz <= 0);
        flagS = (sz < 0);
    }

    private void execRfsName(long word) {
        requireOperands(word, 4, "RFSNAME requires dest, dst_ptr, index, capacity");
        int dstPtr = readOperand(word, 1);
        int index = readOperand(word, 2);
        int capacity = readOperand(word, 3);
        String name = activeRomfs.name(index);
        if (name == null) {
            if (capacity > 0) {
                verifyRamBuffer(dstPtr, capacity);
                ram[dstPtr] = 0;
            }
            writeOperand(word, 0, -1);
            flagZ = true;
            flagS = true;
            return;
        }
        if (capacity == 0) {
            writeOperand(word, 0, name.length());
            flagZ = name.isEmpty();
            flagS = false;
            return;
        }
        verifyRamBuffer(dstPtr, capacity);
        int count = Math.min(name.length(), capacity - 1);
        for (int i = 0; i < count; i++) {
            ram[dstPtr + i] = name.charAt(i);
        }
        ram[dstPtr + count] = 0;
        writeOperand(word, 0, count);
        flagZ = (count == 0);
        flagS = false;
    }

    private void execRfsRead(long word) {
        int argc = opCount(word);
        if (argc < 5 || argc > 6) {
            throw new IllegalArgumentException("RFSREAD requires dest, dst_ptr, handle, offset, max_len [, packed]");
        }
        int dstPtr = readOperand(word, 1);
        int handle = readOperand(word, 2);
        int offset = readOperand(word, 3);
        int maxLen = readOperand(word, 4);
        int packed = argc == 6 ? readOperand(word, 5) : 0;

        RomFs.Entry entry = activeRomfs.getByHandle(handle);
        if (entry == null || offset < 0 || maxLen < 0) {
            writeOperand(word, 0, -1);
            flagZ = true;
            flagS = true;
            return;
        }
        byte[] data = entry.data();
        if (offset >= data.length || maxLen == 0) {
            writeOperand(word, 0, 0);
            flagZ = true;
            flagS = false;
            return;
        }
        int count = Math.min(maxLen, data.length - offset);
        if (packed == 0) {
            verifyRamBuffer(dstPtr, count);
            for (int i = 0; i < count; i++) {
                ram[dstPtr + i] = Byte.toUnsignedInt(data[offset + i]);
            }
        } else {
            int words = (count + 3) / 4;
            verifyRamBuffer(dstPtr, words);
            for (int w = 0; w < words; w++) {
                int base = offset + w * 4;
                int b0 = Byte.toUnsignedInt(data[base]);
                int b1 = base + 1 < offset + count ? Byte.toUnsignedInt(data[base + 1]) : 0;
                int b2 = base + 2 < offset + count ? Byte.toUnsignedInt(data[base + 2]) : 0;
                int b3 = base + 3 < offset + count ? Byte.toUnsignedInt(data[base + 3]) : 0;
                ram[dstPtr + w] = b0 | (b1 << 8) | (b2 << 16) | (b3 << 24);
            }
        }
        writeOperand(word, 0, count);
        flagZ = (count == 0);
        flagS = false;
    }

    // --- Game Engine Instructions (118..122) ---

    private void execGSprite(long word) {
        if (opCount(word) < 2) {
            throw new IllegalArgumentException("GSPRITE requires dest, subop [, args...]");
        }
        int subOp = readOperand(word, 1);
        int res = switch (subOp) {
            case 0 -> {
                requireOperands(word, 3, "GSPRITE LOAD_ROMFS requires dest, 0, handle");
                RomFs.Entry entry = activeRomfs.getByHandle(readOperand(word, 2));
                yield entry == null ? -1 : gameEngine.loadSpriteFromBytes(entry.data());
            }
            case 7, 8, 9 -> {
                requireOperands(word, 4, "GSPRITE frame query requires dest, subop, id, frame");
                yield gameEngine.querySpriteFrame(readOperand(word, 2), readOperand(word, 3), subOp - 7);
            }
            case 1 -> {
                requireOperands(word, 5, "GSPRITE LOAD_RAM requires dest, 1, ptr, w, h");
                yield gameEngine.loadSpriteFromRam(ram, readOperand(word, 2), readOperand(word, 3), readOperand(word, 4));
            }
            case 2 -> {
                requireOperands(word, 5, "GSPRITE SLICE requires dest, 2, id, fw, fh");
                yield gameEngine.sliceSprite(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4));
            }
            case 3 -> {
                requireOperands(word, 11, "GSPRITE DRAW requires dest, 3, id, x, y, frame, sxM, syM, rotDeg, tint, flags");
                yield gameEngine.drawSprite(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        readOperand(word, 4),
                        readOperand(word, 5),
                        readOperand(word, 6),
                        readOperand(word, 7),
                        readOperand(word, 8),
                        readOperand(word, 9),
                        readOperand(word, 10)
                );
            }
            case 4 -> {
                requireOperands(word, 4, "GSPRITE QUERY requires dest, 4, id, prop");
                yield gameEngine.querySprite(readOperand(word, 2), readOperand(word, 3));
            }
            case 5 -> {
                requireOperands(word, 3, "GSPRITE FREE requires dest, 5, id");
                yield gameEngine.freeSprite(readOperand(word, 2));
            }
            case 6 -> {
                requireOperands(word, 2, "GSPRITE CLEAR requires dest, 6");
                yield gameEngine.clearSprites();
            }
            default -> -1;
        };
        writeOperand(word, 0, res);
        updateFlags(res);
    }

    private void execG2D(long word) {
        if (opCount(word) < 2) {
            throw new IllegalArgumentException("G2D requires dest, subop [, args...]");
        }
        int subOp = readOperand(word, 1);
        int res = switch (subOp) {
            case 0 -> {
                requireOperands(word, 8, "G2D SPAWN_RECT requires dest, 0, x, y, w, h, color, tag_ptr");
                int tagPtr = readOperand(word, 7);
                String tag = tagPtr == 0 ? "" : readGuestString(tagPtr, 256);
                yield gameEngine.spawn2DRect(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        readOperand(word, 4),
                        readOperand(word, 5),
                        readOperand(word, 6),
                        tag
                );
            }
            case 1 -> {
                requireOperands(word, 8, "G2D SPAWN_SPRITE requires dest, 1, x, y, sprite_id, w, h, tag_ptr");
                int tagPtr = readOperand(word, 7);
                String tag = tagPtr == 0 ? "" : readGuestString(tagPtr, 256);
                yield gameEngine.spawn2DSprite(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        readOperand(word, 4),
                        readOperand(word, 5),
                        readOperand(word, 6),
                        tag
                );
            }
            case 2 -> {
                requireOperands(word, 3, "G2D DESTROY requires dest, 2, id");
                yield gameEngine.destroy2D(readOperand(word, 2));
            }
            case 3 -> {
                requireOperands(word, 5, "G2D SET_POS requires dest, 3, id, x, y");
                yield gameEngine.set2DPos(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4));
            }
            case 4 -> {
                requireOperands(word, 5, "G2D SET_VEL requires dest, 4, id, vx, vy");
                yield gameEngine.set2DVel(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4));
            }
            case 5 -> {
                requireOperands(word, 7, "G2D SET_BODY requires dest, 5, id, solid, grav_milli, bounce_milli, drag_milli");
                yield gameEngine.set2DBody(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        readOperand(word, 4),
                        readOperand(word, 5),
                        readOperand(word, 6)
                );
            }
            case 6 -> {
                requireOperands(word, 8, "G2D SET_VISUAL requires dest, 6, id, sprite_id, frame, color, flags, layer");
                yield gameEngine.set2DVisual(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        readOperand(word, 4),
                        readOperand(word, 5),
                        readOperand(word, 6),
                        readOperand(word, 7)
                );
            }
            case 7 -> {
                requireOperands(word, 4, "G2D SET_TAG requires dest, 7, id, tag_ptr");
                int tagPtr = readOperand(word, 3);
                String tag = tagPtr == 0 ? "" : readGuestString(tagPtr, 256);
                yield gameEngine.set2DTag(readOperand(word, 2), tag);
            }
            case 8 -> {
                requireOperands(word, 4, "G2D GET requires dest, 8, id, prop");
                yield gameEngine.get2DProp(readOperand(word, 2), readOperand(word, 3));
            }
            case 9 -> {
                requireOperands(word, 3, "G2D SET_GRAVITY requires dest, 9, gravity");
                gameEngine.set2DGravity(readOperand(word, 2));
                yield 1;
            }
            case 10 -> {
                requireOperands(word, 3, "G2D STEP requires dest, 10, dt_ms");
                yield gameEngine.step2D(readOperand(word, 2));
            }
            case 11 -> {
                requireOperands(word, 4, "G2D COLLIDES requires dest, 11, id_a, id_b");
                yield gameEngine.collides2D(readOperand(word, 2), readOperand(word, 3));
            }
            case 12 -> {
                requireOperands(word, 4, "G2D COLLIDES_TAG requires dest, 12, id, tag_ptr");
                int tagPtr = readOperand(word, 3);
                String tag = tagPtr == 0 ? "" : readGuestString(tagPtr, 256);
                yield gameEngine.collidesTag2D(readOperand(word, 2), tag);
            }
            case 13 -> {
                requireOperands(word, 6, "G2D CAM requires dest, 13, cam_op, a0, a1, a2");
                gameEngine.set2DCam(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4), readOperand(word, 5));
                yield 1;
            }
            case 14 -> {
                requireOperands(word, 3, "G2D DRAW requires dest, 14, bg_color");
                yield gameEngine.draw2D(readOperand(word, 2));
            }
            case 15 -> {
                requireOperands(word, 2, "G2D CLEAR requires dest, 15");
                gameEngine.reset2D();
                yield 1;
            }
            case 16 -> {
                requireOperands(word, 4, "G2D FIND_TAG requires dest, 16, tag_ptr, nth");
                int tagPtr = readOperand(word, 2);
                String tag = tagPtr == 0 ? "" : readGuestString(tagPtr, 256);
                yield gameEngine.findTag2D(tag, readOperand(word, 3));
            }
            default -> -1;
        };
        writeOperand(word, 0, res);
        updateFlags(res);
    }

    private void execG3D(long word) {
        if (opCount(word) < 2) {
            throw new IllegalArgumentException("G3D requires dest, subop [, args...]");
        }
        int subOp = readOperand(word, 1);
        int res = switch (subOp) {
            case 0 -> {
                requireOperands(word, 7, "G3D ADD_MESH requires dest, 0, type, a0, a1, a2, color");
                yield gameEngine.add3DMesh(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        readOperand(word, 4),
                        readOperand(word, 5),
                        readOperand(word, 6)
                );
            }
            case 1 -> {
                requireOperands(word, 5, "G3D LOAD_MODEL requires dest, 1, romfs_handle, scale_milli, color");
                RomFs.Entry entry = activeRomfs.getByHandle(readOperand(word, 2));
                yield entry == null ? -1 : gameEngine.loadNativeMesh(entry.data(), readOperand(word, 3), readOperand(word, 4));
            }
            case 2 -> {
                requireOperands(word, 6, "G3D SET_POS requires dest, 2, id, x_milli, y_milli, z_milli");
                yield gameEngine.set3DPos(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4), readOperand(word, 5));
            }
            case 3 -> {
                requireOperands(word, 6, "G3D SET_ROT requires dest, 3, id, rx_deg, ry_deg, rz_deg");
                yield gameEngine.set3DRot(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4), readOperand(word, 5));
            }
            case 4 -> {
                requireOperands(word, 6, "G3D SET_SCALE requires dest, 4, id, sx_milli, sy_milli, sz_milli");
                yield gameEngine.set3DScale(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4), readOperand(word, 5));
            }
            case 5 -> {
                requireOperands(word, 5, "G3D SET_MAT requires dest, 5, id, color, flags");
                yield gameEngine.set3DMaterial(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4));
            }
            case 6 -> {
                requireOperands(word, 3, "G3D REMOVE requires dest, 6, id");
                yield gameEngine.remove3D(readOperand(word, 2));
            }
            case 7 -> {
                requireOperands(word, 5, "G3D CAM_POS requires dest, 7, x_milli, y_milli, z_milli");
                gameEngine.set3DCamPos(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4));
                yield 1;
            }
            case 8 -> {
                requireOperands(word, 5, "G3D CAM_LOOKAT requires dest, 8, tx_milli, ty_milli, tz_milli");
                gameEngine.set3DCamLookAt(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4));
                yield 1;
            }
            case 9 -> {
                requireOperands(word, 5, "G3D CAM_PROJ requires dest, 9, fov_deg, near_milli, far_milli");
                gameEngine.set3DCamProj(readOperand(word, 2), readOperand(word, 3), readOperand(word, 4));
                yield 1;
            }
            case 10 -> {
                requireOperands(word, 4, "G3D AMBIENT_LIGHT requires dest, 10, color, intensity_milli");
                gameEngine.set3DAmbientLight(readOperand(word, 2), readOperand(word, 3));
                yield 1;
            }
            case 11 -> {
                requireOperands(word, 7, "G3D DIR_LIGHT requires dest, 11, dx_milli, dy_milli, dz_milli, color, intensity_milli");
                gameEngine.set3DDirLight(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        readOperand(word, 4),
                        readOperand(word, 5),
                        readOperand(word, 6)
                );
                yield 1;
            }
            case 12 -> {
                requireOperands(word, 3, "G3D RENDER requires dest, 12, bg_color");
                yield gameEngine.render3D(readOperand(word, 2));
            }
            case 13 -> {
                requireOperands(word, 4, "G3D GET requires dest, 13, id, prop");
                yield gameEngine.get3DProp(readOperand(word, 2), readOperand(word, 3));
            }
            case 14 -> {
                requireOperands(word, 2, "G3D CLEAR requires dest, 14");
                gameEngine.reset3D();
                yield 1;
            }
            default -> -1;
        };
        writeOperand(word, 0, res);
        updateFlags(res);
    }

    private void execGMath(long word) {
        if (opCount(word) < 3) {
            throw new IllegalArgumentException("GMATH requires dest, subop, args...");
        }
        int subOp = readOperand(word, 1);
        int res = switch (subOp) {
            case 0, 1, 6 -> {
                requireOperands(word, 3, "GMATH SIN/COS/SQRT requires dest, subop, value");
                yield VirtualGameEngine.mathOp(subOp, readOperand(word, 2), 0, 0, 0);
            }
            case 2 -> {
                requireOperands(word, 4, "GMATH ATAN2 requires dest, 2, dy, dx");
                yield VirtualGameEngine.mathOp(2, readOperand(word, 2), readOperand(word, 3), 0, 0);
            }
            case 3 -> {
                requireOperands(word, 6, "GMATH DIST requires dest, 3, x1, y1, x2, y2");
                yield VirtualGameEngine.mathOp(3, readOperand(word, 2), readOperand(word, 3), readOperand(word, 4), readOperand(word, 5));
            }
            case 4, 5 -> {
                requireOperands(word, 5, "GMATH LERP/CLAMP requires dest, subop, a, b, c");
                yield VirtualGameEngine.mathOp(subOp, readOperand(word, 2), readOperand(word, 3), readOperand(word, 4), 0);
            }
            default -> 0;
        };
        writeOperand(word, 0, res);
        updateFlags(res);
    }

    private void execGFrame(long word, int currentPc) {
        if (opCount(word) < 2) {
            throw new IllegalArgumentException("GFRAME requires dest, subop [, args...]");
        }
        int subOp = readOperand(word, 1);
        if (subOp == 6) {
            requireOperands(word, 2, "GFRAME FLIP requires dest, 6");
            if (isUsingGpu() && !gpu.trySubmitPresentFrame(gameEngine.getCanvas())) {
                // Retry without publishing a result or advancing the frame counter. Waiting
                // on the existing work also keeps the headless fallback bounded per slice.
                pc = currentPc;
                pendingGpuFence = gpu.captureCompletionFence();
                jitSliceYielded = true;
                gpu.wakeWorker();
                return;
            }
        }
        int res = switch (subOp) {
            case 0 -> {
                requireOperands(word, 3, "GFRAME BEGIN requires dest, 0, target_fps");
                long now = frameTimeSupplier.getAsLong();
                yield gameEngine.beginFrame(now / 1_000_000L, readOperand(word, 2), now);
            }
            case 1 -> {
                requireOperands(word, 3, "GFRAME CLEAR requires dest, 1, color");
                gameEngine.clear(readOperand(word, 2));
                yield 1;
            }
            case 2 -> {
                requireOperands(word, 7, "GFRAME RECT requires dest, 2, x, y, w, h, color");
                gameEngine.fillRect(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        readOperand(word, 4),
                        readOperand(word, 5),
                        readOperand(word, 6)
                );
                yield 1;
            }
            case 3 -> {
                requireOperands(word, 7, "GFRAME LINE requires dest, 3, x0, y0, x1, y1, color");
                gameEngine.drawLine(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        readOperand(word, 4),
                        readOperand(word, 5),
                        readOperand(word, 6)
                );
                yield 1;
            }
            case 4 -> {
                requireOperands(word, 7, "GFRAME CIRCLE requires dest, 4, cx, cy, r, color, filled");
                gameEngine.drawCircle(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        readOperand(word, 4),
                        readOperand(word, 5),
                        readOperand(word, 6) != 0
                );
                yield 1;
            }
            case 5 -> {
                requireOperands(word, 7, "GFRAME TEXT requires dest, 5, x, y, text_ptr, color, scale");
                int textPtr = readOperand(word, 4);
                String text = textPtr == 0 ? "" : readGuestString(textPtr, 512);
                yield gameEngine.drawText(
                        readOperand(word, 2),
                        readOperand(word, 3),
                        text,
                        readOperand(word, 5),
                        readOperand(word, 6)
                );
            }
            case 6 -> {
                requireOperands(word, 2, "GFRAME FLIP requires dest, 6");
                displayMode = 1;
                gpu.setDisplayMode(1);
                int[] canvas = gameEngine.getCanvas();
                if (isUsingGpu()) {
                    pendingGpuFence = gpu.captureCompletionFence();
                } else {
                    synchronized (fbLock) {
                        System.arraycopy(canvas, 0, framebuffer, 0, framebuffer.length);
                    }
                }
                markFbDirty();
                gameEngine.finishFrame();
                if (!pollGpuFence() || gameEngine.isFramePacingPending(frameTimeSupplier.getAsLong())) {
                    jitSliceYielded = true;
                }
                yield gameEngine.incrementFrameCount();
            }
            case 7 -> {
                requireOperands(word, 2, "GFRAME FPS requires dest, 7");
                yield gameEngine.getFps();
            }
            case 8 -> {
                requireOperands(word, 2, "GFRAME DT requires dest, 8");
                yield gameEngine.getLastDtMs();
            }
            default -> 0;
        };
        writeOperand(word, 0, res);
        updateFlags(res);
    }

    private void trimTerminalOutput() {
        while (terminalOutput.size() > 60) {
            terminalOutput.remove(0);
        }
    }

    private void jumpIf(long word, boolean condition) {
        if (!condition) return;
        requireOperands(word, 1, "Jump requires target");
        int destPc = readOperand(word, 0);
        pc = Math.max(0, Math.min(destPc, binaryCode.length));
    }

    private void submitPeripheralRequest(long word, PeripheralBus.Operation operation) {
        boolean stringCall = operation == PeripheralBus.Operation.CALL_STRING;
        boolean call = stringCall || operation == PeripheralBus.Operation.CALL;
        if (opCount(word) != (call ? 5 : 2)) {
            throw new IllegalArgumentException(operation + " requires a destination and side" +
                    (call ? ", method, and two arguments" : ""));
        }
        int side = readOperand(word, 1);
        int method = call ? readOperand(word, 2) : 0;
        int arg0 = call ? readOperand(word, 3) : 0;
        int arg1 = call ? readOperand(word, 4) : 0;
        if (peripheralBus.status() != PeripheralBus.IDLE) {
            writeOperand(word, 0, 0);
            return;
        }
        String text = stringCall ? readGuestString(arg0, 256) : null;
        boolean accepted = peripheralBus.submit(operation, side, method, arg0, arg1, text);
        writeOperand(word, 0, accepted ? 1 : 0);
    }

    private void readPeripheralText(long word) {
        requireOperands(word, 3, "PRESULTS requires dst, address, capacity");
        int address = readOperand(word, 1);
        int capacity = readOperand(word, 2);
        verifyRamBuffer(address, capacity);
        String text = peripheralBus.consumeText();
        int count = Math.min(text.length(), Math.max(0, capacity - 1));
        for (int i = 0; i < count; i++) ram[address + i] = text.charAt(i);
        if (capacity > 0) ram[address + count] = 0;
        writeOperand(word, 0, count);
    }

    private String readGuestString(int address, int limit) {
        StringBuilder text = new StringBuilder();
        for (int i = 0; i <= limit; i++) {
            if (address < 0 || address >= ram.length) {
                throw new IndexOutOfBoundsException("Guest string extends outside RAM");
            }
            int value = ram[address++];
            if (value == 0) return text.toString();
            if (value < 0 || value > Character.MAX_VALUE) {
                throw new IllegalArgumentException("Invalid character in guest string");
            }
            text.append((char) value);
        }
        throw new IllegalArgumentException("Guest string exceeds " + limit + " characters");
    }

    private void submitNetwork(long word, NetworkPort.Operation operation) {
        int count = opCount(word);
        int expected = switch (operation) {
            case OPEN, SEND, SEND_TEXT -> 4;
            case RECEIVE, LISTEN -> 3;
            case CLOSE, WEBSOCKET, TLS, ACCEPT -> 2;
            case HTTP, HTTP3, RESPOND, RESPOND_TEXT -> 5;
        };
        boolean withTextFlag = (operation == NetworkPort.Operation.HTTP || operation == NetworkPort.Operation.HTTP3)
                && count == expected + 1;
        if (count != expected && !withTextFlag) {
            throw new IllegalArgumentException(operation + " has an invalid operand count");
        }
        if (networkPort.status() != NetworkPort.IDLE) {
            writeOperand(word, 0, 0);
            return;
        }

        int arg0 = operation == NetworkPort.Operation.WEBSOCKET ? 0 : readOperand(word, 1);
        int arg1 = 0;
        String text = null;
        byte[] data = null;
        switch (operation) {
            case OPEN -> {
                text = readGuestString(readOperand(word, 2), NetworkPort.MAX_TEXT);
                arg1 = readOperand(word, 3);
            }
            case HTTP, HTTP3 -> {
                text = readGuestString(readOperand(word, 2), NetworkPort.MAX_TEXT);
                if (withTextFlag) arg1 = readOperand(word, 5);
                data = copyNetworkBytes(readOperand(word, 3), readOperand(word, 4));
            }
            case WEBSOCKET -> text = readGuestString(readOperand(word, 1), NetworkPort.MAX_TEXT);
            case SEND, SEND_TEXT -> data = copyNetworkBytes(readOperand(word, 2), readOperand(word, 3));
            case RESPOND, RESPOND_TEXT -> {
                arg1 = readOperand(word, 2);
                data = copyNetworkBytes(readOperand(word, 3), readOperand(word, 4));
            }
            case RECEIVE, LISTEN -> arg1 = readOperand(word, 2);
            case CLOSE, TLS, ACCEPT -> {}
        }
        writeOperand(word, 0, networkPort.submit(new NetworkPort.Request(operation, arg0, arg1, text, data)) ? 1 : 0);
    }

    private byte[] copyNetworkBytes(int address, int length) {
        verifyRamBuffer(address, length);
        if (length > networkPort.transferLimit()) throw new IllegalArgumentException("Network payload exceeds transfer limit");
        byte[] bytes = new byte[length];
        for (int i = 0; i < length; i++) bytes[i] = (byte) ram[address + i];
        return bytes;
    }

    private void readNetworkResult(long word) {
        requireOperands(word, 3, "NRESULT requires dest, ram_dest, length");
        int address = readOperand(word, 1);
        int length = readOperand(word, 2);
        verifyRamBuffer(address, length);
        NetworkPort.Result result = networkPort.takeResult();
        if (result != null) {
            int count = Math.min(length, result.data().length);
            for (int i = 0; i < count; i++) ram[address + i] = Byte.toUnsignedInt(result.data()[i]);
        }
        writeOperand(word, 0, result == null ? 0 : result.value());
    }

    private void transcodeNetworkText(long word) {
        requireOperands(word, 5, "NUTF8 requires dst, source, count, target, capacity");
        int source = readOperand(word, 1);
        int count = readOperand(word, 2);
        int target = readOperand(word, 3);
        int capacity = readOperand(word, 4);
        verifyRamBuffer(target, capacity);
        int limit = networkPort.transferLimit();
        if (count == -1) {
            byte[] bytes;
            try {
                bytes = readGuestString(source, limit).getBytes(StandardCharsets.UTF_8);
            } catch (IllegalArgumentException invalid) {
                writeOperand(word, 0, NetworkPort.LIMIT);
                return;
            }
            if (bytes.length > limit || (capacity != 0 && bytes.length > capacity)) {
                writeOperand(word, 0, NetworkPort.LIMIT);
                return;
            }
            if (capacity != 0) {
                for (int i = 0; i < bytes.length; i++) ram[target + i] = Byte.toUnsignedInt(bytes[i]);
            }
            writeOperand(word, 0, bytes.length);
        } else {
            if (count < 0 || count > limit) {
                writeOperand(word, 0, NetworkPort.LIMIT);
                return;
            }
            String text = new String(copyNetworkBytes(source, count), StandardCharsets.UTF_8);
            if (capacity != 0 && text.length() >= capacity) {
                writeOperand(word, 0, NetworkPort.LIMIT);
                return;
            }
            if (capacity != 0) {
                for (int i = 0; i < text.length(); i++) ram[target + i] = text.charAt(i);
                ram[target + text.length()] = 0;
            }
            writeOperand(word, 0, text.length());
        }
    }

    private void verifyRamBuffer(int address, int length) {
        if (address < 0 || length < 0 || (long) address + length > ram.length) {
            throw new IndexOutOfBoundsException("Buffer extends outside RAM");
        }
    }

    private void execRet() {
        pc = jitExecRet();
    }

    private void execIret() {
        if (interruptStack.isEmpty()) {
            throw new IllegalStateException("IRET with empty interrupt stack: Stack underflow");
        }
        CpuContext ctx = interruptStack.pop();
        this.pc = ctx.pc();
        if (ctx.restoreRegs()) {
            this.regA = ctx.regA();
            this.regB = ctx.regB();
            this.regC = ctx.regC();
            this.regD = ctx.regD();
        }
        this.flagZ = ctx.flagZ();
        this.flagS = ctx.flagS();
        this.inInterruptHandler = !interruptStack.isEmpty();
        if (!inInterruptHandler && gameEngine.isFramePacingPending(frameTimeSupplier.getAsLong())) {
            jitSliceYielded = true;
        }
    }

    private void execInt(long word, int currentPc) {
        requireOperands(word, 1, "INT requires vector");
        int vec = readOperand(word, 0);
        if (ivt.containsKey(vec)) {
            if (interruptStack.size() >= MAX_INTERRUPT_STACK_DEPTH) {
                haltWithException("Interrupt stack overflow", currentPc, BinaryBytecode.formatInstructionSummary(word));
                return;
            }
            interruptStack.push(new CpuContext(pc, regA, regB, regC, regD, flagZ, flagS, false));
            inInterruptHandler = true;
            regA = vec;
            pc = ivt.get(vec);
        } else if (ByteCompression.isService(vec)) {
            pendingCompression = ByteCompression.submit(vec, ram, regA, regB, regC, regD);
            pendingCompressionResumePc = pc;
            // A world snapshot can safely replay this pure byte operation after reload:
            // input registers/RAM remain intact until completion is committed under executionLock.
            pc = currentPc;
            if (!pollCompression()) jitSliceYielded = true;
        } else {
            triggerException(vec, "Software interrupt " + vec, currentPc, BinaryBytecode.formatInstructionSummary(word));
        }
    }

    private boolean pollCompression() {
        if (pendingCompression == null) return true;
        ByteCompression.Outcome result = pendingCompression.poll();
        if (result == null) return false;
        if (result.error() != 0) {
            regA = result.error();
        } else {
            byte[] bytes = result.bytes();
            int destination = pendingCompression.destination();
            for (int i = 0; i < bytes.length; i++) ram[destination + i] = Byte.toUnsignedInt(bytes[i]);
            regA = bytes.length;
        }
        pendingCompression = null;
        pc = pendingCompressionResumePc;
        pendingCompressionResumePc = 0;
        updateFlags(regA);
        return true;
    }

    private void cancelCompression() {
        if (pendingCompression != null) pendingCompression.cancel();
        pendingCompression = null;
        pendingCompressionResumePc = 0;
    }

    public void triggerException(int vector, String description, int lineNum, String lineCode) {
        if (ivt.containsKey(vector)) {
            if (interruptStack.size() >= MAX_INTERRUPT_STACK_DEPTH) {
                haltWithException("Interrupt stack overflow: " + description, lineNum, lineCode);
                return;
            }
            int resumePc = lineNum >= 0 ? lineNum + 1 : pc;
            interruptStack.push(new CpuContext(resumePc, regA, regB, regC, regD, flagZ, flagS, false));
            inInterruptHandler = true;
            regA = vector;
            pc = ivt.get(vector);
            return;
        }

        haltWithException(description, lineNum, lineCode);
    }

    private void haltWithException(String description, int lineNum, String lineCode) {
        state = State.ERROR;
        errorMessage = "Exception not handled: " + description + (lineNum >= 0 ? " at line " + lineNum + ": '" + lineCode + "'" : "");
        flushLineBuffer();
        terminalOutput.add("[CPU EXCEPTION] " + errorMessage);
        markTerminalDirty();
    }

    public void queueResetInterrupt() {
        synchronized (interruptQueue) {
            for (InterruptEvent e : interruptQueue) {
                if (e.vector == VEC_RESET) {
                    return;
                }
            }
            if (interruptQueue.size() < 64) {
                interruptQueue.addFirst(new InterruptEvent(VEC_RESET, 0, 0, 0));
                interruptQueueNonEmpty = true;
            }
        }
    }

    public void queueTimerInterrupt() {
        synchronized (interruptQueue) {
            for (InterruptEvent e : interruptQueue) {
                if (e.vector == VEC_TIMER) {
                    return;
                }
            }
            if (interruptQueue.size() < 64) {
                interruptQueue.add(new InterruptEvent(VEC_TIMER, 0, 0, 0));
                interruptQueueNonEmpty = true;
            }
        }
    }

    public void queueKeyboardInterrupt(int keyChar) {
        if (keyBuffer.size() < 64) {
            keyBuffer.offer(keyChar);
        }
        synchronized (interruptQueue) {
            if (interruptQueue.size() < 64) {
                interruptQueue.add(new InterruptEvent(VEC_KEYBOARD, keyChar, 0, 0));
                interruptQueueNonEmpty = true;
            }
        }
    }

    public void queueMouseMoveInterrupt(int x, int y) {
        synchronized (interruptQueue) {
            InterruptEvent last = interruptQueue.peekLast();
            if (last != null && last.vector() == VEC_MOUSE_MOVE) {
                interruptQueue.pollLast();
            }
            if (interruptQueue.size() < 64) {
                interruptQueue.add(new InterruptEvent(VEC_MOUSE_MOVE, x, y, 0));
            }
            interruptQueueNonEmpty = !interruptQueue.isEmpty();
        }
    }

    public void queueMouseClickInterrupt(int x, int y, int button) {
        synchronized (interruptQueue) {
            if (interruptQueue.size() < 64) {
                interruptQueue.add(new InterruptEvent(VEC_MOUSE_CLICK, x, y, button));
                interruptQueueNonEmpty = true;
            }
        }
    }

    public Map<Integer, Integer> getIvt() {
        return Collections.unmodifiableMap(ivt);
    }

    public boolean isInterruptsEnabled() {
        return interruptsEnabled;
    }

    public boolean isInInterruptHandler() {
        return inInterruptHandler;
    }

    public int getInterruptStackDepth() {
        return interruptStack.size();
    }

    public int getInterruptQueueSize() {
        return interruptQueue.size();
    }

    private void execCls() {
        terminalOutput.clear();
        synchronized (lineBuffer) {
            lineBuffer.setLength(0);
            utf8ByteBuf.reset();
        }
        markTerminalDirty();
    }

    private void execInpad(long word) {
        int count = opCount(word);
        if (count < 1 || count > 2) {
            throw new IllegalArgumentException("INPAD requires dest [, pad]");
        }
        int padId = count == 2 ? readOperand(word, 1) : 0;
        int padMask = getPadState(padId);
        writeOperand(word, 0, padMask);
    }

    public void setPadState(int padId, int bitmask) {
        setGamepadState(padId, GamepadState.NEUTRAL.withButtons(bitmask));
    }

    public void setGamepadState(int padId, GamepadState input) {
        if (padId >= 0 && padId < padStates.length()) {
            padStates.set(padId, Objects.requireNonNull(input));
        }
    }

    private void clearPadStates() {
        for (int pad = 0; pad < padStates.length(); pad++) padStates.set(pad, GamepadState.NEUTRAL);
    }

    public int getPadAxis(int padId, int axis) {
        if (padId < 0 || padId >= padStates.length()) return 0;
        GamepadState input = padStates.get(padId);
        return input == null ? 0 : input.axis(axis);
    }

    private void execInaxis(long word) {
        requireOperands(word, 3, "INAXIS requires destination, pad, axis");
        int pad = readOperand(word, 1);
        int axis = readOperand(word, 2);
        writeOperand(word, 0, getPadAxis(pad, axis));
    }

    public int getPadState(int padId) {
        if (padId == -1) {
            Integer k = keyBuffer.poll();
            return k != null ? k : -1;
        }
        if (padId == -2) {
            Integer k = keyBuffer.peek();
            return k != null ? k : -1;
        }
        if (padId >= 0 && padId < padStates.length()) {
            GamepadState input = padStates.get(padId);
            return input == null ? 0 : input.buttons();
        }
        return 0;
    }

    private void execVblank(long word) {
        if (opCount(word) == 0) {
            setTimerHz(60);
            return;
        }
        int val = readOperand(word, 0);
        setTimerHz(val > 0 ? 60 : 0);
    }

    public void setTimerHz(int hz) {
        this.timerHz = Math.max(0, hz);
        this.lastTimerNanos = System.nanoTime();
    }

    public int getTimerHz() {
        return timerHz;
    }

    private void execSSize(long word) {
        int count = opCount(word);
        if (count < 1 || count > 2) {
            throw new IllegalArgumentException("SSIZE requires dest [, drive]");
        }
        int d = count == 2 ? readOperand(word, 1) : selectedDrive;
        long sz = getDriveCapacity(d);
        writeOperand(word, 0, (int) sz);
        flagZ = (sz == 0);
        flagS = false;
    }

    private void execSRead(long word) {
        int count = opCount(word);
        int d = selectedDrive;
        int addr;
        if (count == 3) {
            d = readOperand(word, 1);
            addr = readOperand(word, 2);
        } else if (count == 2) {
            addr = readOperand(word, 1);
        } else {
            throw new IllegalArgumentException("SREAD requires dest, [drive,] addr");
        }
        long cap = getDriveCapacity(d);
        if (addr >= 0 && addr < cap) {
            DriveStorage drive = storageDrives[d];
            if (drive != null) drive.read(addr, storageBuffer, 1);
            int val = drive == null ? 0 : Byte.toUnsignedInt(storageBuffer[0]);
            writeOperand(word, 0, val);
            flagZ = (val == 0);
            flagS = false;
        } else {
            writeOperand(word, 0, 0);
            flagZ = true;
            flagS = true;
        }
    }

    private void execSWrite(long word) {
        int count = opCount(word);
        int d = selectedDrive;
        int addr;
        int val;
        if (count == 3) {
            d = readOperand(word, 0);
            addr = readOperand(word, 1);
            val = readOperand(word, 2);
        } else if (count == 2) {
            addr = readOperand(word, 0);
            val = readOperand(word, 1);
        } else {
            throw new IllegalArgumentException("SWRITE requires [drive,] addr, val");
        }
        long cap = getDriveCapacity(d);
        if (addr >= 0 && addr < cap) {
            storageBuffer[0] = (byte) val;
            writableDrive(d).write(addr, storageBuffer, 1);
            flagZ = false;
            flagS = false;
            notifyDriveWrite(d);
        } else {
            flagZ = true;
            flagS = true;
        }
    }

    private void execSBlkr(long word) {
        int count = opCount(word);
        int rAddr;
        int d = selectedDrive;
        int sAddr;
        int len;
        if (count == 4) {
            rAddr = readOperand(word, 0);
            d = readOperand(word, 1);
            sAddr = readOperand(word, 2);
            len = readOperand(word, 3);
        } else if (count == 3) {
            rAddr = readOperand(word, 0);
            sAddr = readOperand(word, 1);
            len = readOperand(word, 2);
        } else {
            throw new IllegalArgumentException("SBLKR requires ram_dest, [drive,] storage_addr, count");
        }
        transferStorage(d, sAddr, rAddr, len, false);
    }

    private void execSBlkw(long word) {
        int count = opCount(word);
        int d = selectedDrive;
        int sAddr;
        int rAddr;
        int len;
        if (count == 4) {
            d = readOperand(word, 0);
            sAddr = readOperand(word, 1);
            rAddr = readOperand(word, 2);
            len = readOperand(word, 3);
        } else if (count == 3) {
            sAddr = readOperand(word, 0);
            rAddr = readOperand(word, 1);
            len = readOperand(word, 2);
        } else {
            throw new IllegalArgumentException("SBLKW requires [drive,] storage_addr, ram_src, count");
        }
        transferStorage(d, sAddr, rAddr, len, true);
    }

    private void transferStorage(int drive, int storageAddress, int ramAddress, int count, boolean write) {
        long cap = getDriveCapacity(drive);
        long offset = Math.max(0, Math.max(-(long) storageAddress, -(long) ramAddress));
        long end = Math.min(count, Math.min(cap - storageAddress, (long) ram.length - ramAddress));
        flagZ = offset >= end || cap == 0;
        if (flagZ) return;
        DriveStorage backing = write ? writableDrive(drive) : storageDrives[drive];

        while (offset < end && !Thread.currentThread().isInterrupted()) {
            int size = (int) Math.min(storageBuffer.length, end - offset);
            int disk = (int) (storageAddress + offset);
            int memory = (int) (ramAddress + offset);
            if (write) {
                for (int i = 0; i < size; i++) storageBuffer[i] = (byte) ram[memory + i];
                backing.write(disk, storageBuffer, size);
            } else if (backing != null) {
                backing.read(disk, storageBuffer, size);
                for (int i = 0; i < size; i++) ram[memory + i] = Byte.toUnsignedInt(storageBuffer[i]);
            } else {
                Arrays.fill(ram, memory, memory + size, 0);
            }
            offset += size;
        }
        if (write) notifyDriveWrite(drive);
    }

    private DriveStorage writableDrive(int drive) {
        if (storageDrives[drive] == null) storageDrives[drive] = DriveStorage.inMemory(null);
        return storageDrives[drive];
    }

    private void notifyDriveWrite(int drive) {
        if (driveWriteListener != null) driveWriteListener.accept(drive, getStorageDrive(drive));
    }

    private void execSCount(long word) {
        requireOperands(word, 1, "SCOUNT requires dest");
        int count = getStorageDriveCount();
        writeOperand(word, 0, count);
        flagZ = (count == 0);
        flagS = false;
    }

    private void execSSel(long word) {
        requireOperands(word, 1, "SSEL requires drive");
        int d = readOperand(word, 0);
        if (d >= 0 && d < MAX_DRIVES) {
            selectedDrive = d;
            long cap = getDriveCapacity(d);
            flagZ = (cap == 0);
            flagS = false;
        } else {
            flagZ = true;
            flagS = true;
        }
    }

    private void execSDrv(long word) {
        requireOperands(word, 1, "SDRV requires dest");
        writeOperand(word, 0, selectedDrive);
        flagZ = (selectedDrive == 0);
        flagS = false;
    }

    private void execSExec(long word, int currentPc) {
        requireOperands(word, 1, "SEXEC requires drive");
        int drive = readOperand(word, 0);
        String summary = BinaryBytecode.formatInstructionSummary(word);
        if (drive < 0 || drive >= MAX_DRIVES) {
            triggerException(VEC_OUT_OF_BOUNDS, "Drive index " + drive + " out of bounds", currentPc, summary);
            return;
        }

        byte[] targetBinary = driveBinaries.get(drive);
        byte[] targetRomfs = driveRomfs.getOrDefault(drive, new byte[0]);
        if (targetBinary == null || targetBinary.length == 0) {
            byte[] bytes = readDrivePrefix(drive, 16 * 1024 * 1024);
            if (bytes != null && ((bytes.length >= 4
                    && bytes[0] == ScProjectFile.MAGIC[0]
                    && bytes[1] == ScProjectFile.MAGIC[1]
                    && bytes[2] == ScProjectFile.MAGIC[2]
                    && bytes[3] == ScProjectFile.MAGIC[3]) || ScProjectFile.isGzip(bytes))) {
                try {
                    ScProjectFile.ParsedProject parsed = ScProjectFile.parseBytes(bytes, "drive" + drive + ".sc");
                    targetBinary = parsed.bytecode();
                    targetRomfs = parsed.romfs();
                } catch (IllegalArgumentException e) {
                    triggerException(VEC_GENERAL_EXCEPTION, "Invalid drive .sc package: " + e.getMessage(), currentPc, summary);
                    return;
                }
            } else if (BinaryBytecode.isScbc(bytes)) {
                targetBinary = bytes;
            } else if (bytes != null && bytes.length > 0) {
                int len = 0;
                while (len < bytes.length && bytes[len] != 0) {
                    len++;
                }
                if (len > 0) {
                    String src = new String(bytes, 0, len, StandardCharsets.UTF_8).trim();
                    if (!src.isEmpty()) {
                        Assembler.AssemblerResult assembled = Assembler.assemble(Arrays.asList(src.split("\\r?\\n")));
                        if (!assembled.success()) {
                            triggerException(VEC_GENERAL_EXCEPTION, "Drive assembly failed: " + String.join("; ", assembled.errors()), currentPc, summary);
                            return;
                        }
                        targetBinary = assembled.bytecode();
                    }
                }
            }
        }

        if (targetBinary == null || targetBinary.length == 0) {
            triggerException(VEC_GENERAL_EXCEPTION, "No executable program on storage drive " + drive, currentPc, summary);
            return;
        }

        Set<String> req = BinaryBytecode.getRequiredInstructions(targetBinary);
        List<String> missing = InstructionValidator.getMissingInstructions(req, new ArrayList<>(supportedInstructions));
        if (!missing.isEmpty()) {
            triggerException(VEC_ILLEGAL_OPCODE, "Target drive program uses unsupported instructions: " + missing, currentPc, summary);
            return;
        }

        networkPort.reset();
        peripheralBus.reset();
        applyBinaryImage(targetBinary);
        setActiveRomfs(targetRomfs);
        this.gameEngine.reset();
        loadStaticData();
        this.callStack.clear();
        this.callSp = 0;
        this.pc = 0;
        this.selectedDrive = drive;
        this.flagZ = false;
        this.flagS = false;
        flushLineBuffer();
    }

    // --- Framebuffer Instructions ---
    private void execFbMode(long word) {
        requireOperands(word, 1, "FBMODE requires mode");
        int mode = readOperand(word, 0);
        displayMode = mode;
        gpu.setDisplayMode(mode);
        markFbDirty();
    }

    private void execFbSet(long word) {
        requireOperands(word, 3, "FBSET requires x, y, color");
        int x = readOperand(word, 0);
        int y = readOperand(word, 1);
        int color = readOperand(word, 2);
        if (isUsingGpu()) {
            gpu.submitSetPixel(x, y, color);
            return;
        }
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;
        if (x >= 0 && x < FB_WIDTH && y >= 0 && y < FB_HEIGHT) {
            framebuffer[y * FB_WIDTH + x] = color;
            markFbDirty();
        }
    }

    private void execFbGet(long word) {
        requireOperands(word, 3, "FBGET requires dest, x, y");
        int x = readOperand(word, 1);
        int y = readOperand(word, 2);
        int color = 0;
        if (isUsingGpu()) {
            color = gpu.getBackPixel(x, y);
        } else if (x >= 0 && x < FB_WIDTH && y >= 0 && y < FB_HEIGHT) {
            color = framebuffer[y * FB_WIDTH + x];
        }
        writeOperand(word, 0, color);
    }

    private void execFbClr(long word) {
        requireOperands(word, 1, "FBCLR requires color");
        int color = readOperand(word, 0);
        if (isUsingGpu()) {
            gpu.submitClear(color);
            return;
        }
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;
        synchronized (fbLock) {
            Arrays.fill(framebuffer, color);
        }
        markFbDirty();
    }

    private void execFbRect(long word) {
        requireOperands(word, 5, "FBRECT requires x, y, w, h, color");
        int rx = readOperand(word, 0);
        int ry = readOperand(word, 1);
        int rw = readOperand(word, 2);
        int rh = readOperand(word, 3);
        int color = readOperand(word, 4);
        if (isUsingGpu()) {
            gpu.submitFillRect(rx, ry, rw, rh, color);
            return;
        }
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;

        int xStart = Math.max(0, rx);
        int xEnd = Math.min(FB_WIDTH, rx + rw);
        int yStart = Math.max(0, ry);
        int yEnd = Math.min(FB_HEIGHT, ry + rh);

        if (xEnd > xStart && yEnd > yStart) {
            synchronized (fbLock) {
                for (int y = yStart; y < yEnd; y++) {
                    int rowOffset = y * FB_WIDTH;
                    Arrays.fill(framebuffer, rowOffset + xStart, rowOffset + xEnd, color);
                }
            }
            markFbDirty();
        }
    }

    private void execFbLine(long word) {
        requireOperands(word, 5, "FBLINE requires x1, y1, x2, y2, color");
        int x0 = readOperand(word, 0);
        int y0 = readOperand(word, 1);
        int x1 = readOperand(word, 2);
        int y1 = readOperand(word, 3);
        int color = readOperand(word, 4);
        if (isUsingGpu()) {
            gpu.submitDrawLine(x0, y0, x1, y1, color);
            return;
        }
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;

        long dx = Math.abs((long) x1 - x0);
        long dy = Math.abs((long) y1 - y0);
        boolean xMajor = dx >= dy;
        long majorLength = xMajor ? dx : dy;
        long minorLength = xMajor ? dy : dx;
        long majorStart = xMajor ? x0 : y0;
        long minorStart = xMajor ? y0 : x0;
        int majorDirection = (xMajor ? x0 <= x1 : y0 <= y1) ? 1 : -1;
        int minorDirection = (xMajor ? y0 <= y1 : x0 <= x1) ? 1 : -1;
        int majorLimit = (xMajor ? FB_WIDTH : FB_HEIGHT) - 1;

        long firstStep = Math.max(0, majorDirection > 0 ? -majorStart : majorStart - majorLimit);
        long lastStep = Math.min(majorLength, majorDirection > 0 ? majorLimit - majorStart : majorStart);
        synchronized (fbLock) {
            for (long step = firstStep; step <= lastStep; step++) {
                long minorStep = majorLength == 0 ? 0
                        : Long.divideUnsigned(step * minorLength + (majorLength - 1) / 2, majorLength);
                long major = majorStart + step * majorDirection;
                long minor = minorStart + minorStep * minorDirection;
                long x = xMajor ? major : minor;
                long y = xMajor ? minor : major;
                if (x >= 0 && x < FB_WIDTH && y >= 0 && y < FB_HEIGHT) {
                    framebuffer[(int) y * FB_WIDTH + (int) x] = color;
                }
            }
        }
        markFbDirty();
    }

    private void execFbLit(long word) {
        requireOperands(word, 5, "FBLIT requires x, y, ram_src, w, h");
        int dx = readOperand(word, 0);
        int dy = readOperand(word, 1);
        int ramSrc = readOperand(word, 2);
        int bw = readOperand(word, 3);
        int bh = readOperand(word, 4);
        if (isUsingGpu()) {
            gpu.submitBlitFromRam(dx, dy, ram, ramSrc, bw, bh, false);
            return;
        }

        synchronized (fbLock) {
            for (int py = 0; py < bh; py++) {
                int targetY = dy + py;
                if (targetY < 0 || targetY >= FB_HEIGHT) continue;
                for (int px = 0; px < bw; px++) {
                    int targetX = dx + px;
                    if (targetX < 0 || targetX >= FB_WIDTH) continue;
                    int ramIndex = ramSrc + py * bw + px;
                    if (ramIndex >= 0 && ramIndex < ram.length) {
                        int c = ram[ramIndex];
                        if ((c & 0xFF000000) == 0) c |= 0xFF000000;
                        framebuffer[targetY * FB_WIDTH + targetX] = c;
                    }
                }
            }
        }
        markFbDirty();
    }

    // --- GPU & Graphics Handler Instructions ---
    private void requireGpuInstalled() {
        if (!gpu.isInstalled()) {
            throw new IllegalStateException("GPU hardware instruction requires an installed GPU");
        }
    }

    private void requireGpuFeature(String feature) {
        requireGpuInstalled();
        if (!gpu.supportsFeature(feature)) {
            throw new IllegalStateException("GPU feature not supported by hardware: " + feature);
        }
    }

    private void execGfxSel(long word) {
        requireOperands(word, 1, "GFXSEL requires mode");
        int mode = readOperand(word, 0);
        GraphicsHandler target = switch (mode) {
            case 1 -> GraphicsHandler.CPU;
            case 2 -> GraphicsHandler.GPU;
            default -> GraphicsHandler.AUTO;
        };
        setGraphicsHandler(target);
        flagZ = !isUsingGpu();
        flagS = false;
    }

    private void execGfxStat(long word) {
        int count = opCount(word);
        if (count < 1 || count > 2) {
            throw new IllegalArgumentException("GFXSTAT requires dest [, query]");
        }
        int query = count == 2 ? readOperand(word, 1) : 0;
        int result = switch (query) {
            case 0 -> gpu.isInstalled() ? 1 : 0;
            case 1 -> isUsingGpu() ? 1 : 0;
            case 2 -> graphicsHandler.ordinal();
            case 3 -> gpu.getVramCapacityBytes();
            case 4 -> gpu.getVramCapacityBytes() / 1024;
            case 5 -> (int) gpu.getCommandsExecuted();
            case 6 -> gpu.getComputeUnits();
            case 7 -> gpu.isBusy() ? 1 : 0;
            case 8 -> gpu.getFramesPresented();
            default -> 0;
        };
        writeOperand(word, 0, result);
        flagZ = (result == 0);
        flagS = (result < 0);
    }

    private void execGpuClr(long word) {
        requireGpuFeature("GPUCLR");
        requireOperands(word, 1, "GPUCLR requires color");
        int color = readOperand(word, 0);
        gpu.submitClear(color);
    }

    private void execGpuRect(long word) {
        requireGpuFeature("GPURECT");
        requireOperands(word, 5, "GPURECT requires x, y, w, h, color");
        gpu.submitFillRect(
                readOperand(word, 0),
                readOperand(word, 1),
                readOperand(word, 2),
                readOperand(word, 3),
                readOperand(word, 4)
        );
    }

    private void execGpuLine(long word) {
        requireGpuFeature("GPULINE");
        requireOperands(word, 5, "GPULINE requires x1, y1, x2, y2, color");
        gpu.submitDrawLine(
                readOperand(word, 0),
                readOperand(word, 1),
                readOperand(word, 2),
                readOperand(word, 3),
                readOperand(word, 4)
        );
    }

    private void execGpuCirc(long word) {
        requireGpuFeature("GPUCIRC");
        int count = opCount(word);
        if (count < 4 || count > 5) {
            throw new IllegalArgumentException("GPUCIRC requires cx, cy, r, color [, filled]");
        }
        int cx = readOperand(word, 0);
        int cy = readOperand(word, 1);
        int r = readOperand(word, 2);
        int color = readOperand(word, 3);
        boolean filled = count < 5 || readOperand(word, 4) != 0;
        gpu.submitDrawCircle(cx, cy, r, color, filled);
    }

    private void execGpuTri(long word) {
        requireGpuFeature("GPUTRI");
        requireOperands(word, 1, "GPUTRI requires addr");
        int addr = readOperand(word, 0);
        verifyRamBuffer(addr, 7);
        gpu.submitFillTriangle(
                ram[addr],
                ram[addr + 1],
                ram[addr + 2],
                ram[addr + 3],
                ram[addr + 4],
                ram[addr + 5],
                ram[addr + 6]
        );
    }

    private void execGpuVram(long word) {
        requireGpuFeature("GPUVRAM");
        requireOperands(word, 3, "GPUVRAM requires vram_offset, ram_src, count");
        int vramOffset = readOperand(word, 0);
        int ramSrc = readOperand(word, 1);
        int count = readOperand(word, 2);
        gpu.uploadVram(vramOffset, ram, ramSrc, count);
    }

    private void execGpuBlit(long word) {
        requireGpuFeature("GPUBLIT");
        requireOperands(word, 5, "GPUBLIT requires x, y, vram_offset, w, h");
        gpu.submitBlitFromVram(
                readOperand(word, 0),
                readOperand(word, 1),
                readOperand(word, 2),
                readOperand(word, 3),
                readOperand(word, 4),
                true
        );
    }

    private void execGpuSwap() {
        requireGpuFeature("GPUSWAP");
        displayMode = 1;
        gpu.setDisplayMode(1);
        gpu.submitSwap();
        markFbDirty();
    }

    private void execGpuSync() {
        jitGpuSync();
    }

    // --- Audio Instructions ---
    private void ensureAudioQueueCapacity(int minCapacity) {
        int clamped = Math.min(minCapacity, MAX_AUDIO_QUEUE);
        if (clamped > audioQueue.length) {
            int newCap = Math.min(MAX_AUDIO_QUEUE, Math.max(audioQueue.length * 2, clamped));
            byte[] newQueue = new byte[newCap];
            for (int i = 0; i < audioCount; i++) {
                newQueue[i] = audioQueue[(audioHead + i) % audioQueue.length];
            }
            audioQueue = newQueue;
            audioHead = 0;
            audioTail = audioCount;
        }
    }

    private void enqueueAudioSample(byte sample) {
        if (audioCount >= MAX_AUDIO_QUEUE) {
            audioQueue[audioHead] = sample;
            audioHead = (audioHead + 1) % audioQueue.length;
            audioTail = audioHead;
            return;
        }
        ensureAudioQueueCapacity(audioCount + 1);
        audioQueue[audioTail] = sample;
        audioTail = (audioTail + 1) % audioQueue.length;
        audioCount++;
    }

    private synchronized void execAPush(long word) {
        requireOperands(word, 1, "APUSH requires sample");
        jitAPushVal(readOperand(word, 0));
    }

    private synchronized void execABufw(long word) {
        requireOperands(word, 2, "ABUFW requires ram_src, count");
        jitABufwVal(readOperand(word, 0), readOperand(word, 1));
    }

    private synchronized void execAClr() {
        clearAudioQueue();
    }

    private synchronized void execATone(long word) {
        requireOperands(word, 2, "ATONE requires freq, duration_ms");
        jitAToneVal(readOperand(word, 0), readOperand(word, 1));
    }

    public synchronized byte[] pollAudioSamples() {
        if (!audioTriggered && audioCount < 512) {
            return null;
        }
        if (audioCount == 0) {
            audioTriggered = false;
            return null;
        }
        byte[] chunk = new byte[audioCount];
        for (int i = 0; i < audioCount; i++) {
            chunk[i] = audioQueue[audioHead];
            audioHead = (audioHead + 1) % audioQueue.length;
        }
        audioCount = 0;
        audioTriggered = false;
        return chunk;
    }

    public int[] getFramebuffer() { return framebuffer; }
    public boolean isFbDirty() { return fbDirty; }
    public void setFbDirty(boolean dirty) {
        this.fbDirty = dirty;
        if (dirty) {
            wakeSyncWorker();
        }
    }
    public int getDisplayMode() { return displayMode; }
    public void setDisplayMode(int mode) {
        if (this.displayMode != mode) {
            this.displayMode = mode;
            markFbDirty();
        }
        this.gpu.setDisplayMode(mode);
    }

    public VirtualGpu getGpu() { return gpu; }

    public void configureGpu(GpuData gpuData) {
        if (gpu.isSameConfig(gpuData)) {
            if (state == State.RUNNING && gpu.isInstalled() && gpu.getState() == VirtualGpu.State.OFF) {
                gpu.powerOn();
            } else if (!gpu.isInstalled() && gpu.getState() != VirtualGpu.State.OFF) {
                gpu.powerOff();
            }
            return;
        }
        gpu.configure(gpuData);
        if (state == State.RUNNING && gpu.isInstalled()) {
            gpu.powerOn();
        } else if (!gpu.isInstalled()) {
            gpu.powerOff();
        }
        markFbDirty();
    }

    public void configureGpu(boolean present, String archName, int vramBytes, int computeUnits) {
        if (gpu.isSameConfigHardware(present, archName, vramBytes, computeUnits)) {
            if (state == State.RUNNING && gpu.isInstalled() && gpu.getState() == VirtualGpu.State.OFF) {
                gpu.powerOn();
            }
            return;
        }
        gpu.configureHardware(present, archName, vramBytes, computeUnits);
        if (state == State.RUNNING && gpu.isInstalled()) {
            gpu.powerOn();
        } else if (!gpu.isInstalled()) {
            gpu.powerOff();
        }
        markFbDirty();
    }

    public GraphicsHandler getGraphicsHandler() { return graphicsHandler; }

    public void setGraphicsHandler(GraphicsHandler handler) {
        this.graphicsHandler = (handler == null) ? GraphicsHandler.AUTO : handler;
        markFbDirty();
        this.gpu.setFbDirty(true);
    }

    public void cycleGraphicsHandler() {
        GraphicsHandler next = switch (graphicsHandler) {
            case AUTO -> GraphicsHandler.CPU;
            case CPU -> gpu.isInstalled() ? GraphicsHandler.GPU : GraphicsHandler.AUTO;
            case GPU -> GraphicsHandler.AUTO;
        };
        setGraphicsHandler(next);
    }

    public boolean isUsingGpu() {
        if (!gpu.isInstalled()) return false;
        return graphicsHandler == GraphicsHandler.AUTO || graphicsHandler == GraphicsHandler.GPU;
    }

    public int[] getActiveFramebuffer() {
        if (isUsingGpu()) {
            gpu.flush();
            return gpu.getFrontBuffer();
        }
        return framebuffer;
    }

    public int[] snapshotActiveFramebuffer() {
        if (isUsingGpu()) {
            return gpu.snapshotFrontBuffer();
        }
        return framebuffer.clone();
    }

    public int[] snapshotActiveFramebufferForSave() {
        if (isUsingGpu()) {
            return gpu.snapshotFrontBuffer();
        }
        synchronized (fbLock) {
            return framebuffer.clone();
        }
    }

    public int snapshotActiveDisplay(int[] dest) {
        if (isUsingGpu()) {
            this.fbDirty = false;
            return gpu.consumeFrontBuffer(dest);
        }
        synchronized (fbLock) {
            int mode = this.displayMode;
            if (mode == 1 && dest != null && dest.length >= framebuffer.length) {
                System.arraycopy(framebuffer, 0, dest, 0, framebuffer.length);
            }
            this.fbDirty = false;
            return mode;
        }
    }

    public boolean isAnyFbDirty() {
        return fbDirty || (isUsingGpu() && gpu.isFbDirty());
    }

    public void clearAllFbDirty() {
        fbDirty = false;
        gpu.setFbDirty(false);
    }

    private boolean isNewlineFlag(long word) {
        int fmt = BinaryBytecode.extractFormat(word);
        return switch (fmt) {
            case BinaryBytecode.FMT_2 -> (BinaryBytecode.extractFlags(word) & 1) != 0;
            case BinaryBytecode.FMT_0 -> (BinaryBytecode.extractFmt0Aux(word) & 1) != 0;
            case BinaryBytecode.FMT_3 -> (BinaryBytecode.extractFmt3Aux(word) & 1) != 0;
            default -> false;
        };
    }

    private String readRodata(int idx) {
        if (idx < 0 || idx >= binaryRodata.length) {
            throw new IllegalArgumentException("Invalid .rodata index: " + idx);
        }
        return binaryRodata[idx];
    }

    private void execOut(long word) {
        boolean shouldFlush = isNewlineFlag(word);
        synchronized (lineBuffer) {
            if (BinaryBytecode.extractFormat(word) == BinaryBytecode.FMT_2) {
                lineBuffer.append(readRodata(BinaryBytecode.extractImm32(word)));
            } else if (opCount(word) > 0) {
                lineBuffer.append(readOperand(word, 0));
            }
            if (!shouldFlush && lineBuffer.length() >= MAX_LINE_BUFFER) {
                shouldFlush = true;
            }
        }
        if (shouldFlush) {
            flushLineBuffer();
        } else {
            markTerminalDirty();
        }
    }

    private void execOuth(long word) {
        boolean shouldFlush = isNewlineFlag(word);
        synchronized (lineBuffer) {
            if (BinaryBytecode.extractFormat(word) == BinaryBytecode.FMT_2) {
                lineBuffer.append(readRodata(BinaryBytecode.extractImm32(word)));
            } else if (opCount(word) > 0) {
                int val = readOperand(word, 0);
                lineBuffer.append("0x").append(Integer.toHexString(val).toUpperCase(Locale.ROOT));
            }
            if (!shouldFlush && lineBuffer.length() >= MAX_LINE_BUFFER) {
                shouldFlush = true;
            }
        }
        if (shouldFlush) {
            flushLineBuffer();
        } else {
            markTerminalDirty();
        }
    }

    private void execOutc(long word) {
        if (BinaryBytecode.extractFormat(word) == BinaryBytecode.FMT_2) {
            String s = readRodata(BinaryBytecode.extractImm32(word));
            for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
                emitCharByte(b & 0xFF);
            }
            return;
        }
        requireOperands(word, 1, "OUTC requires character");
        emitCharByte(readOperand(word, 0));
    }

    private void emitCharByte(int val) {
        if (val == 10) { // '\n'
            synchronized (lineBuffer) {
                flushUtf8();
                if (lineBuffer.length() == 0) {
                    terminalOutput.add("");
                    if (terminalOutput.size() > 60) {
                        terminalOutput.remove(0);
                    }
                    markTerminalDirty();
                } else {
                    flushLineBuffer();
                }
            }
            return;
        }
        if (val == 13) { // '\r'
            return;
        }

        boolean needsFlush;
        synchronized (lineBuffer) {
            if (val >= 0 && val <= 127) {
                // ASCII Character
                flushUtf8();
                lineBuffer.append((char) val);
            } else if (val > 255) {
                // Full Unicode Code Point
                flushUtf8();
                if (Character.isValidCodePoint(val)) {
                    lineBuffer.appendCodePoint(val);
                } else {
                    lineBuffer.append('?');
                }
            } else if (val > 127) {
                // UTF-8 stream byte (128..255)
                utf8ByteBuf.write((byte) val);
                byte[] bytes = utf8ByteBuf.toByteArray();
                try {
                    CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
                    CharBuffer charBuf = decoder.decode(ByteBuffer.wrap(bytes));
                    lineBuffer.append(charBuf.toString());
                    utf8ByteBuf.reset();
                } catch (CharacterCodingException e) {
                    // Continuation bytes needed; flush if buffer exceeds 4 bytes
                    if (utf8ByteBuf.size() >= 4) {
                        lineBuffer.append('?');
                        utf8ByteBuf.reset();
                    }
                }
            }
            needsFlush = lineBuffer.length() >= 42;
        }

        if (needsFlush) {
            flushLineBuffer();
        } else {
            markTerminalDirty();
        }
    }

    private void flushUtf8() {
        if (utf8ByteBuf.size() > 0) {
            try {
                String decoded = StandardCharsets.UTF_8.newDecoder()
                        .decode(ByteBuffer.wrap(utf8ByteBuf.toByteArray())).toString();
                lineBuffer.append(decoded);
            } catch (Exception e) {
                lineBuffer.append('?');
            }
            utf8ByteBuf.reset();
        }
    }

    private void flushLineBuffer() {
        boolean changed = false;
        synchronized (lineBuffer) {
            flushUtf8();
            if (lineBuffer.length() > 0) {
                String content = lineBuffer.toString();
                lineBuffer.setLength(0);
                changed = true;
                if (content.contains("\n")) {
                    String[] split = content.split("\n", -1);
                    for (int i = 0; i < split.length - 1; i++) {
                        terminalOutput.add(split[i]);
                        if (terminalOutput.size() > 60) {
                            terminalOutput.remove(0);
                        }
                    }
                    if (!split[split.length - 1].isEmpty()) {
                        lineBuffer.append(split[split.length - 1]);
                    }
                } else {
                    terminalOutput.add(content);
                    if (terminalOutput.size() > 60) {
                        terminalOutput.remove(0);
                    }
                }
            }
        }
        if (changed) {
            markTerminalDirty();
        }
    }

    public static int parseCharLiteral(String s) {
        if (s == null || s.isEmpty()) return 0;
        if (s.startsWith("\\") && s.length() >= 2) {
            char esc = s.charAt(1);
            return switch (esc) {
                case 'n' -> 10;
                case 't' -> 9;
                case 'r' -> 13;
                case '0' -> 0;
                case '\\' -> 92;
                case '\'' -> 39;
                case '\"' -> 34;
                case 'x', 'X' -> {
                    if (s.length() >= 4) {
                        try {
                            yield Integer.parseInt(s.substring(2, 4), 16);
                        } catch (NumberFormatException ignored) {}
                    }
                    yield s.charAt(1);
                }
                case 'u', 'U' -> {
                    if (s.length() >= 6) {
                        try {
                            yield Integer.parseInt(s.substring(2, 6), 16);
                        } catch (NumberFormatException ignored) {}
                    }
                    yield s.charAt(1);
                }
                default -> esc;
            };
        }
        return s.codePointAt(0);
    }

    public static boolean isMatchingOuterParentheses(String s) {
        if (!s.startsWith("(") || !s.endsWith(")")) return false;
        int depth = 0;
        for (int i = 0; i < s.length() - 1; i++) {
            char c = s.charAt(i);
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) return false;
            }
        }
        return depth == 1;
    }

    public static String[] splitArgs(String args, int limit) {
        if (args == null) return new String[0];
        List<String> list = new ArrayList<>();
        int parenDepth = 0;
        int bracketDepth = 0;
        boolean inQuotes = false;
        char quoteChar = 0;
        int start = 0;
        for (int i = 0; i < args.length(); i++) {
            char c = args.charAt(i);
            if ((c == '\"' || c == '\'') && (i == 0 || args.charAt(i - 1) != '\\')) {
                if (inQuotes && c == quoteChar) inQuotes = false;
                else if (!inQuotes) { inQuotes = true; quoteChar = c; }
            }
            if (inQuotes) continue;
            if (c == '(') parenDepth++;
            else if (c == ')') parenDepth--;
            else if (c == '[') bracketDepth++;
            else if (c == ']') bracketDepth--;
            else if (c == ',' && parenDepth == 0 && bracketDepth == 0) {
                if (limit > 0 && list.size() == limit - 1) {
                    break;
                }
                list.add(args.substring(start, i));
                start = i + 1;
            }
        }
        list.add(args.substring(start));
        return list.toArray(new String[0]);
    }

    private void updateFlags(int val) {
        flagZ = (val == 0);
        flagS = (val < 0);
    }

    // Getters
    public State getState() { return state; }
    public void setState(State state) { this.state = state; }
    public int getPc() { return pc; }
    public void setPc(int pc) { this.pc = pc; }
    public int getRegA() { return regA; }
    public void setRegA(int regA) { this.regA = regA; }
    public int getRegB() { return regB; }
    public void setRegB(int regB) { this.regB = regB; }
    public int getRegC() { return regC; }
    public void setRegC(int regC) { this.regC = regC; }
    public int getRegD() { return regD; }
    public void setRegD(int regD) { this.regD = regD; }
    public boolean isFlagZ() { return flagZ; }
    public void setFlagZ(boolean flagZ) { this.flagZ = flagZ; }
    public boolean isFlagS() { return flagS; }
    public void setFlagS(boolean flagS) { this.flagS = flagS; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }

    public Deque<Integer> getCallStack() {
        callStack.clear();
        for (int i = callSp - 1; i >= 0; i--) {
            callStack.addLast(callStackArr[i]);
        }
        return callStack;
    }

    public void setCallStack(Collection<Integer> stack) {
        this.callStack.clear();
        this.callSp = 0;
        if (stack != null && !stack.isEmpty()) {
            int n = stack.size();
            if (n > callStackArr.length) {
                callStackArr = new int[Math.max(64, n)];
            }
            int idx = n;
            for (Integer v : stack) {
                callStackArr[--idx] = v != null ? v : 0;
            }
            this.callSp = n;
            this.callStack.addAll(stack);
        }
    }

    public Deque<Integer> getDataStack() {
        dataStack.clear();
        for (int i = dataSp - 1; i >= 0; i--) {
            dataStack.addLast(dataStackArr[i]);
        }
        return dataStack;
    }

    public void setDataStack(Collection<Integer> stack) {
        this.dataStack.clear();
        this.dataSp = 0;
        if (stack != null && !stack.isEmpty()) {
            int n = stack.size();
            if (n > dataStackArr.length) {
                dataStackArr = new int[Math.max(64, n)];
            }
            int idx = n;
            for (Integer v : stack) {
                dataStackArr[--idx] = v != null ? v : 0;
            }
            this.dataSp = n;
            this.dataStack.addAll(stack);
        }
    }

    public Deque<CpuContext> getInterruptStack() { return interruptStack; }
    public void setInterruptStack(Collection<CpuContext> stack) {
        this.interruptStack.clear();
        if (stack != null) this.interruptStack.addAll(stack);
    }

    public void setIvt(Map<Integer, Integer> table) {
        this.ivt.clear();
        if (table != null) this.ivt.putAll(table);
    }

    public void setInterruptsEnabled(boolean enabled) { this.interruptsEnabled = enabled; }

    public void setInInterruptHandler(boolean inHandler) { this.inInterruptHandler = inHandler; }

    public void setSupportedInstructions(Collection<String> instructions) {
        this.supportedInstructions.clear();
        if (instructions != null) {
            for (String instr : instructions) {
                this.supportedInstructions.add(instr.toUpperCase(Locale.ROOT).trim());
            }
        }
        rebuildSupportedOpcodeIds();
    }

    public void loadBinaryImage(byte[] scbcBytes) {
        networkPort.reset();
        peripheralBus.reset();
        applyBinaryImage(scbcBytes);
    }

    public void loadBinaryImage(byte[] scbcBytes, byte[] romfs) {
        setBiosRomfs(romfs);
        setActiveRomfs(romfs);
        loadBinaryImage(scbcBytes);
    }

    public void loadProgramImage(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            loadBinaryImage(new byte[0]);
            return;
        }
        var assembled = games.jvrcruz.siliconcraft.compiler.Assembler.assemble(lines);
        if (!assembled.success()) {
            loadBinaryImage(new byte[0]);
            this.pendingAssemblyError = String.join("; ", assembled.errors());
            return;
        }
        loadBinaryImage(assembled.bytecode());
    }

    private static final int SPARSE_RAM_MAGIC = -1; // 0xFFFFFFFF distinguishes sparse format from legacy positive length
    private static final int SPARSE_ZERO_GAP_THRESHOLD = 16;

    public byte[] getCompressedRam() {
        if (ram == null || ram.length == 0) return new byte[0];

        // Count non-zero runs separated by at least SPARSE_ZERO_GAP_THRESHOLD zero words
        int chunkCount = 0;
        int i = 0;
        final int len = ram.length;
        while (i < len) {
            while (i < len && ram[i] == 0) i++;
            if (i >= len) break;
            chunkCount++;
            while (i < len) {
                if (ram[i] != 0) {
                    i++;
                } else {
                    int zeroStart = i;
                    while (i < len && ram[i] == 0 && (i - zeroStart) < SPARSE_ZERO_GAP_THRESHOLD) {
                        i++;
                    }
                    if (i - zeroStart >= SPARSE_ZERO_GAP_THRESHOLD || i >= len) {
                        break;
                    }
                }
            }
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(65536, 32 + chunkCount * 64));
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try (DeflaterOutputStream dos = new DeflaterOutputStream(baos, deflater, 32 * 1024)) {
            byte[] buf = new byte[32 * 1024];
            ByteBuffer bb = ByteBuffer.wrap(buf);

            // Header: [SPARSE_RAM_MAGIC (-1), totalRamLength, chunkCount]
            bb.putInt(SPARSE_RAM_MAGIC);
            bb.putInt(len);
            bb.putInt(chunkCount);

            i = 0;
            while (i < len) {
                while (i < len && ram[i] == 0) i++;
                if (i >= len) break;
                int runStart = i;
                int lastNonZero = i;
                while (i < len) {
                    if (ram[i] != 0) {
                        lastNonZero = i;
                        i++;
                    } else {
                        int zeroStart = i;
                        while (i < len && ram[i] == 0 && (i - zeroStart) < SPARSE_ZERO_GAP_THRESHOLD) {
                            i++;
                        }
                        if (i - zeroStart >= SPARSE_ZERO_GAP_THRESHOLD || i >= len) {
                            break;
                        }
                    }
                }
                int runLen = lastNonZero - runStart + 1;

                // Ensure space in buffer for chunk header (8 bytes)
                if (bb.remaining() < 8) {
                    dos.write(buf, 0, bb.position());
                    bb.clear();
                }
                bb.putInt(runStart);
                bb.putInt(runLen);

                int offset = runStart;
                int remaining = runLen;
                while (remaining > 0) {
                    if (bb.remaining() < 4) {
                        dos.write(buf, 0, bb.position());
                        bb.clear();
                    }
                    int batch = Math.min(remaining, bb.remaining() >> 2);
                    bb.asIntBuffer().put(ram, offset, batch);
                    bb.position(bb.position() + (batch << 2));
                    offset += batch;
                    remaining -= batch;
                }
            }

            if (bb.position() > 0) {
                dos.write(buf, 0, bb.position());
            }
        } catch (IOException e) {
            return new byte[0];
        } finally {
            deflater.end();
        }
        return baos.toByteArray();
    }

    public void loadCompressedRam(byte[] data) {
        if (data == null || data.length == 0) return;
        try (DataInputStream dis = new DataInputStream(
                new BufferedInputStream(new InflaterInputStream(new ByteArrayInputStream(data)), 32 * 1024))) {
            int firstWord = dis.readInt();
            if (firstWord == SPARSE_RAM_MAGIC) {
                int len = dis.readInt();
                int chunkCount = dis.readInt();
                if (len > 0 && len <= 64 * 1024 * 1024 && chunkCount >= 0) {
                    int targetLen = Math.max(this.ram.length, len);
                    if (this.ram.length != targetLen) {
                        this.ram = new int[targetLen];
                    } else {
                        Arrays.fill(this.ram, 0);
                    }
                    byte[] buf = new byte[32 * 1024];
                    ByteBuffer bb = ByteBuffer.wrap(buf);
                    for (int c = 0; c < chunkCount; c++) {
                        int start = dis.readInt();
                        int runLen = dis.readInt();
                        if (start < 0 || runLen < 0 || (long) start + runLen > this.ram.length) {
                            break;
                        }
                        int offset = start;
                        int remaining = runLen;
                        while (remaining > 0) {
                            int batch = Math.min(remaining, buf.length >> 2);
                            dis.readFully(buf, 0, batch << 2);
                            bb.position(0).limit(batch << 2);
                            bb.asIntBuffer().get(this.ram, offset, batch);
                            offset += batch;
                            remaining -= batch;
                        }
                    }
                }
            } else {
                // Legacy dense format backward compatibility: firstWord is ram.length
                int len = firstWord;
                if (len > 0 && len <= 64 * 1024 * 1024) {
                    int targetLen = Math.max(this.ram.length, len);
                    if (this.ram.length != targetLen) {
                        this.ram = new int[targetLen];
                    } else {
                        Arrays.fill(this.ram, 0);
                    }
                    for (int i = 0; i < len; i++) {
                        this.ram[i] = dis.readInt();
                    }
                }
            }
        } catch (IOException ignored) {}
    }

    public List<String> getTerminalOutput() {
        String partial;
        synchronized (lineBuffer) {
            partial = lineBuffer.length() > 0 ? lineBuffer.toString() : null;
        }
        if (partial != null) {
            List<String> combined = new ArrayList<>(terminalOutput);
            combined.add(partial);
            return combined;
        }
        return new ArrayList<>(terminalOutput);
    }

    public void setTerminalOutput(List<String> lines) {
        this.terminalOutput.clear();
        if (lines != null) {
            this.terminalOutput.addAll(lines);
        }
        synchronized (lineBuffer) {
            this.lineBuffer.setLength(0);
            this.utf8ByteBuf.reset();
        }
        markTerminalDirty();
    }

    public Set<String> getSupportedInstructions() { return supportedInstructions; }
    public byte[] getBinaryImage() { return binaryImage; }
    public int getProgramInstructionCount() { return binaryCode.length; }
    public boolean hasProgram() { return binaryImage.length > 0; }
    public int[] getRam() { return ram; }
    public boolean hasNvme() { return hasNvme; }
    public int getStorageSize() { return storageSize; }
    public byte[] getStorage() {
        if (selectedDrive >= 0 && selectedDrive < MAX_DRIVES && storageDrives[selectedDrive] != null
                && storageDrives[selectedDrive].length() > 0) {
            return getStorageDrive(selectedDrive);
        }
        for (int i = 0; i < MAX_DRIVES; i++) {
            if (storageDrives[i] != null && storageDrives[i].length() > 0) return getStorageDrive(i);
        }
        return new byte[0];
    }

    public void setStorage(byte[] data) {
        int targetDrive = selectedDrive >= 0 && selectedDrive < MAX_DRIVES ? selectedDrive : 0;
        setStorageDrive(targetDrive, data);
        notifyDriveWrite(targetDrive);
    }

    public void setDriveCapacity(int drive, long capacityBytes) {
        if (drive >= 0 && drive < MAX_DRIVES) {
            driveCapacities[drive] = Math.clamp(capacityBytes, 0L, 1L << 31);
        }
    }

    public long getDriveCapacity(int drive) {
        if (drive < 0 || drive >= MAX_DRIVES) return 0;
        if (driveCapacities[drive] > 0) return driveCapacities[drive];
        return storageDrives[drive] == null ? 0 : storageDrives[drive].length();
    }

    public void setStorageDrive(int drive, byte[] data) {
        if (drive < 0 || drive >= MAX_DRIVES) return;
        storageDrives[drive] = data == null || data.length == 0 ? null : DriveStorage.inMemory(data);
        if (data != null) driveCapacities[drive] = Math.max(driveCapacities[drive], data.length);
    }

    public void attachDrive(int drive, DriveStorage backing, long capacityBytes) {
        storageDrives[drive] = backing;
        setDriveCapacity(drive, capacityBytes);
    }

    public byte[] getStorageDrive(int drive) {
        return readDrivePrefix(drive, 16 * 1024 * 1024);
    }

    private byte[] readDrivePrefix(int drive, int limit) {
        if (drive < 0 || drive >= MAX_DRIVES || storageDrives[drive] == null) return new byte[0];
        DriveStorage backing = storageDrives[drive];
        byte[] bytes = new byte[(int) Math.min(backing.length(), limit)];
        backing.read(0, bytes, bytes.length);
        return bytes;
    }

    public int getStorageDriveCount() {
        int count = 0;
        for (int i = 0; i < MAX_DRIVES; i++) {
            if (getDriveCapacity(i) > 0) {
                count++;
            }
        }
        return count;
    }

    public int getSelectedDrive() {
        return selectedDrive;
    }

    public void setSelectedDrive(int drive) {
        if (drive >= 0 && drive < MAX_DRIVES) {
            this.selectedDrive = drive;
        }
    }

    public void setDriveWriteListener(BiConsumer<Integer, byte[]> listener) {
        this.driveWriteListener = listener;
    }

    public void setDriveBinary(int drive, byte[] bytecode) {
        if (bytecode != null && bytecode.length > 0) {
            this.driveBinaries.put(drive, Arrays.copyOf(bytecode, bytecode.length));
        } else {
            this.driveBinaries.remove(drive);
        }
    }

    public byte[] getDriveBinary(int drive) {
        return this.driveBinaries.getOrDefault(drive, new byte[0]);
    }

    public void setDriveProgram(int drive, List<String> lines) {
        if (lines != null && !lines.isEmpty()) {
            var assembled = games.jvrcruz.siliconcraft.compiler.Assembler.assemble(lines);
            if (assembled.success() && assembled.bytecode().length > 0) {
                this.driveBinaries.put(drive, assembled.bytecode());
            } else {
                this.driveBinaries.remove(drive);
            }
        } else {
            this.driveBinaries.remove(drive);
        }
    }

    public void setBiosRomfs(byte[] romfs) {
        this.biosRomfs = (romfs == null || romfs.length == 0)
                ? new byte[0]
                : Arrays.copyOf(romfs, romfs.length);
    }

    public byte[] getBiosRomfs() {
        return Arrays.copyOf(this.biosRomfs, this.biosRomfs.length);
    }

    public void setActiveRomfs(byte[] romfs) {
        if (romfs == null || romfs.length == 0) {
            this.activeRomfsBytes = new byte[0];
            this.activeRomfs = RomFs.EMPTY;
            return;
        }
        byte[] copy = Arrays.copyOf(romfs, romfs.length);
        try {
            this.activeRomfs = RomFs.decode(copy);
            this.activeRomfsBytes = copy;
        } catch (IllegalArgumentException ignored) {
            this.activeRomfs = RomFs.EMPTY;
            this.activeRomfsBytes = new byte[0];
        }
    }

    public byte[] getActiveRomfs() {
        return Arrays.copyOf(this.activeRomfsBytes, this.activeRomfsBytes.length);
    }

    public void setDriveRomfs(int drive, byte[] romfs) {
        if (romfs != null && romfs.length > 0) {
            this.driveRomfs.put(drive, Arrays.copyOf(romfs, romfs.length));
        } else {
            this.driveRomfs.remove(drive);
        }
    }

    public byte[] getDriveRomfs(int drive) {
        byte[] data = this.driveRomfs.get(drive);
        return data == null ? new byte[0] : Arrays.copyOf(data, data.length);
    }

    public VirtualGameEngine getGameEngine() {
        return gameEngine;
    }

    // --- JIT Runtime Helpers (invoked by ASM-generated CpuJitCompiler classes) ---

    static int jitReadRam(int[] ram, int addr) {
        if (addr >= 0 && addr < ram.length) {
            return ram[addr];
        }
        throw new IndexOutOfBoundsException("RAM address " + addr + " out of bounds");
    }

    static void jitWriteRam(int[] ram, int addr, int val) {
        if (addr >= 0 && addr < ram.length) {
            ram[addr] = val;
            return;
        }
        throw new IndexOutOfBoundsException("RAM write to address " + addr + " out of bounds");
    }

    static void jitThrowDivZero() {
        throw new ArithmeticException("Division by zero");
    }

    static void jitThrowModZero() {
        throw new ArithmeticException("Modulo by zero");
    }

    void jitHandlePendingAssemblyError() {
        String err = pendingAssemblyError;
        pendingAssemblyError = null;
        if (err != null) {
            haltWithException(err, 0, "");
            trimTerminalOutput();
        }
    }

    void jitTerminateEof() {
        state = State.HALTED;
        flushLineBuffer();
        terminalOutput.add("[PROGRAM TERMINATED: END OF FILE]");
        trimTerminalOutput();
        markTerminalDirty();
    }

    void jitExecHlt() {
        state = State.HALTED;
        flushLineBuffer();
        terminalOutput.add("[EXECUTION HALTED]");
        trimTerminalOutput();
        markTerminalDirty();
    }

    boolean jitPeriodicCheck(long startNanos) {
        long now = System.nanoTime();
        if (timerHz > 0) {
            long intervalNanos = 1_000_000_000L / timerHz;
            if (now - lastTimerNanos >= intervalNanos) {
                lastTimerNanos = now;
                queueTimerInterrupt();
            }
        }
        boolean yield = Thread.currentThread().isInterrupted()
                || (now - startNanos > this.activeSliceBudgetNanos);
        this.jitSliceYielded = yield;
        return yield;
    }

    boolean jitCheckAndDispatchInterrupt() {
        return checkAndDispatchInterrupt();
    }

    void jitTriggerIllegalOpcode(int currentPc, long word) {
        String summary = BinaryBytecode.formatInstructionSummary(word);
        triggerException(VEC_ILLEGAL_OPCODE, "Illegal instruction: " + summary, currentPc, summary);
        trimTerminalOutput();
    }

    void jitHandleException(Exception e, int currentPc) {
        int vec = VEC_GENERAL_EXCEPTION;
        String desc = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
        if (e instanceof ArithmeticException) {
            vec = VEC_DIV_ZERO;
        } else if (e instanceof IndexOutOfBoundsException) {
            vec = VEC_OUT_OF_BOUNDS;
        } else if (e instanceof IllegalStateException && desc.toLowerCase(Locale.ROOT).contains("stack")) {
            vec = VEC_STACK_FAULT;
        }
        long word = (binaryCode != null && currentPc >= 0 && currentPc < binaryCode.length)
                ? binaryCode[currentPc]
                : 0L;
        triggerException(vec, desc, currentPc, BinaryBytecode.formatInstructionSummary(word));
        trimTerminalOutput();
    }

    void jitPushCall(int returnPc) {
        if (callSp == callStackArr.length) {
            if (callStackArr.length >= MAX_STACK_DEPTH) {
                throw new IllegalStateException("Call stack overflow");
            }
            callStackArr = Arrays.copyOf(callStackArr, Math.min(MAX_STACK_DEPTH, callStackArr.length * 2));
        }
        callStackArr[callSp++] = returnPc;
    }

    int jitExecRet() {
        if (callSp == 0) {
            throw new IllegalStateException("RET without CALL: Call stack underflow");
        }
        int retPc = callStackArr[--callSp];
        if (inInterruptHandler && !interruptStack.isEmpty() && !interruptStack.peek().restoreRegs()) {
            interruptStack.pop();
            inInterruptHandler = !interruptStack.isEmpty();
        }
        return retPc;
    }

    void jitPushData(int value) {
        if (dataSp == dataStackArr.length) {
            if (dataStackArr.length >= MAX_STACK_DEPTH) {
                throw new IllegalStateException("Data stack overflow");
            }
            dataStackArr = Arrays.copyOf(dataStackArr, Math.min(MAX_STACK_DEPTH, dataStackArr.length * 2));
        }
        dataStackArr[dataSp++] = value;
    }

    int jitPopData() {
        if (dataSp == 0) {
            throw new IllegalStateException("POP on empty stack: Data stack underflow");
        }
        return dataStackArr[--dataSp];
    }

    void jitExecIvec(int vector, int handler) {
        ivt.put(vector, handler);
    }

    int jitExecIret() {
        execIret();
        return this.pc;
    }

    int jitReadTime() {
        long t = timeSupplier != null ? timeSupplier.getAsLong() : 0L;
        return (int) (t & 0x7FFFFFFF);
    }

    int jitNextRand(int max) {
        return max > 0 ? random.nextInt(max) : 0;
    }

    void jitFbMode(int mode) {
        displayMode = mode;
        gpu.setDisplayMode(mode);
        markFbDirty();
    }

    void jitFbSet(int x, int y, int color) {
        if (isUsingGpu()) {
            gpu.submitSetPixel(x, y, color);
            return;
        }
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;
        if (x >= 0 && x < FB_WIDTH && y >= 0 && y < FB_HEIGHT) {
            framebuffer[y * FB_WIDTH + x] = color;
            markFbDirty();
        }
    }

    int jitFbGet(int x, int y) {
        if (isUsingGpu()) {
            return gpu.getBackPixel(x, y);
        } else if (x >= 0 && x < FB_WIDTH && y >= 0 && y < FB_HEIGHT) {
            return framebuffer[y * FB_WIDTH + x];
        }
        return 0;
    }

    void jitFbClr(int color) {
        if (isUsingGpu()) {
            gpu.submitClear(color);
            return;
        }
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;
        synchronized (fbLock) {
            Arrays.fill(framebuffer, color);
        }
        markFbDirty();
    }

    void jitFbRect(int rx, int ry, int rw, int rh, int color) {
        if (isUsingGpu()) {
            gpu.submitFillRect(rx, ry, rw, rh, color);
            return;
        }
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;

        int xStart = Math.max(0, rx);
        int xEnd = Math.min(FB_WIDTH, rx + rw);
        int yStart = Math.max(0, ry);
        int yEnd = Math.min(FB_HEIGHT, ry + rh);

        if (xEnd > xStart && yEnd > yStart) {
            synchronized (fbLock) {
                for (int y = yStart; y < yEnd; y++) {
                    int rowOffset = y * FB_WIDTH;
                    Arrays.fill(framebuffer, rowOffset + xStart, rowOffset + xEnd, color);
                }
            }
            markFbDirty();
        }
    }

    void jitFbLine(int x0, int y0, int x1, int y1, int color) {
        if (isUsingGpu()) {
            gpu.submitDrawLine(x0, y0, x1, y1, color);
            return;
        }
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;

        long dx = Math.abs((long) x1 - x0);
        long dy = Math.abs((long) y1 - y0);
        boolean xMajor = dx >= dy;
        long majorLength = xMajor ? dx : dy;
        long minorLength = xMajor ? dy : dx;
        long majorStart = xMajor ? x0 : y0;
        long minorStart = xMajor ? y0 : x0;
        int majorDirection = (xMajor ? x0 <= x1 : y0 <= y1) ? 1 : -1;
        int minorDirection = (xMajor ? y0 <= y1 : x0 <= x1) ? 1 : -1;
        int majorLimit = (xMajor ? FB_WIDTH : FB_HEIGHT) - 1;

        long firstStep = Math.max(0, majorDirection > 0 ? -majorStart : majorStart - majorLimit);
        long lastStep = Math.min(majorLength, majorDirection > 0 ? majorLimit - majorStart : majorStart);
        synchronized (fbLock) {
            for (long step = firstStep; step <= lastStep; step++) {
                long minorStep = majorLength == 0 ? 0
                        : Long.divideUnsigned(step * minorLength + (majorLength - 1) / 2, majorLength);
                long major = majorStart + step * majorDirection;
                long minor = minorStart + minorStep * minorDirection;
                long x = xMajor ? major : minor;
                long y = xMajor ? minor : major;
                if (x >= 0 && x < FB_WIDTH && y >= 0 && y < FB_HEIGHT) {
                    framebuffer[(int) y * FB_WIDTH + (int) x] = color;
                }
            }
        }
        markFbDirty();
    }

    void jitFbLit(int dx, int dy, int ramSrc, int bw, int bh) {
        if (isUsingGpu()) {
            gpu.submitBlitFromRam(dx, dy, ram, ramSrc, bw, bh, false);
            return;
        }

        synchronized (fbLock) {
            for (int py = 0; py < bh; py++) {
                int targetY = dy + py;
                if (targetY < 0 || targetY >= FB_HEIGHT) continue;
                for (int px = 0; px < bw; px++) {
                    int targetX = dx + px;
                    if (targetX < 0 || targetX >= FB_WIDTH) continue;
                    int ramIndex = ramSrc + py * bw + px;
                    if (ramIndex >= 0 && ramIndex < ram.length) {
                        int c = ram[ramIndex];
                        if ((c & 0xFF000000) == 0) c |= 0xFF000000;
                        framebuffer[targetY * FB_WIDTH + targetX] = c;
                    }
                }
            }
        }
        markFbDirty();
    }

    void jitFbSwap() {
        displayMode = 1;
        gpu.setDisplayMode(1);
        if (isUsingGpu()) {
            gpu.submitSwap();
        }
        markFbDirty();
    }

    boolean jitGfxSel(int mode) {
        GraphicsHandler target = switch (mode) {
            case 1 -> GraphicsHandler.CPU;
            case 2 -> GraphicsHandler.GPU;
            default -> GraphicsHandler.AUTO;
        };
        setGraphicsHandler(target);
        flagZ = !isUsingGpu();
        flagS = false;
        return flagZ;
    }

    int jitGfxStat(int query) {
        return switch (query) {
            case 0 -> gpu.isInstalled() ? 1 : 0;
            case 1 -> isUsingGpu() ? 1 : 0;
            case 2 -> graphicsHandler.ordinal();
            case 3 -> gpu.getVramCapacityBytes();
            case 4 -> gpu.getVramCapacityBytes() / 1024;
            case 5 -> (int) gpu.getCommandsExecuted();
            case 6 -> gpu.getComputeUnits();
            case 7 -> gpu.isBusy() ? 1 : 0;
            case 8 -> gpu.getFramesPresented();
            default -> 0;
        };
    }

    void jitGpuClr(int color) {
        requireGpuFeature("GPUCLR");
        gpu.submitClear(color);
    }

    void jitGpuRect(int x, int y, int w, int h, int color) {
        requireGpuFeature("GPURECT");
        gpu.submitFillRect(x, y, w, h, color);
    }

    void jitGpuLine(int x0, int y0, int x1, int y1, int color) {
        requireGpuFeature("GPULINE");
        gpu.submitDrawLine(x0, y0, x1, y1, color);
    }

    void jitGpuCirc(int cx, int cy, int r, int color, int filled) {
        requireGpuFeature("GPUCIRC");
        gpu.submitDrawCircle(cx, cy, r, color, filled != 0);
    }

    void jitGpuTri(int addr) {
        requireGpuFeature("GPUTRI");
        verifyRamBuffer(addr, 7);
        gpu.submitFillTriangle(
                ram[addr],
                ram[addr + 1],
                ram[addr + 2],
                ram[addr + 3],
                ram[addr + 4],
                ram[addr + 5],
                ram[addr + 6]
        );
    }

    void jitGpuVram(int vramOffset, int ramSrc, int count) {
        requireGpuFeature("GPUVRAM");
        gpu.uploadVram(vramOffset, ram, ramSrc, count);
    }

    void jitGpuBlit(int x, int y, int vramOffset, int w, int h) {
        requireGpuFeature("GPUBLIT");
        gpu.submitBlitFromVram(x, y, vramOffset, w, h, true);
    }

    void jitGpuSwap() {
        requireGpuFeature("GPUSWAP");
        displayMode = 1;
        gpu.setDisplayMode(1);
        gpu.submitSwap();
        markFbDirty();
    }

    void jitGpuSync() {
        requireGpuFeature("GPUSYNC");
        pendingGpuFence = gpu.captureCompletionFence();
        if (!pollGpuFence()) jitSliceYielded = true;
    }

    /** Stalls guest execution without holding a GPU lock or blocking a shared CPU worker. */
    private boolean pollGpuFence() {
        if (pendingGpuFence < 0L) return true;
        if (!gpu.isFenceComplete(pendingGpuFence)) {
            if (gpu.hasActiveWorker()) {
                gpu.wakeWorker();
            } else {
                // Direct/headless callers still make progress. Check the budget after each
                // primitive rather than allowing a whole batch of expensive clears to overrun it.
                long startNanos = System.nanoTime();
                long budgetNanos = Math.min(activeSliceBudgetNanos, 1_000_000L);
                for (int i = 0; i < 256 && !gpu.isFenceComplete(pendingGpuFence); i++) {
                    if (gpu.tryTick(1) == 0 || System.nanoTime() - startNanos >= budgetNanos) break;
                }
            }
        }
        if (!gpu.isFenceComplete(pendingGpuFence)) return false;
        pendingGpuFence = -1L;
        return true;
    }

    private boolean pollGameFrame() {
        if (!gameEngine.isFramePacingPending(frameTimeSupplier.getAsLong())) return true;
        // Keyboard/mouse/timer handlers can run while the next frame waits for its deadline.
        checkTimerTrigger();
        checkAndDispatchInterrupt();
        return inInterruptHandler;
    }

    synchronized void jitAPushVal(int rawSample) {
        enqueueAudioSample((byte) (rawSample & 0xFF));
        if (audioCount >= 512) {
            wakeSyncWorker();
        }
    }

    synchronized void jitABufwVal(int ramSrc, int count) {
        if (count <= 0) {
            return;
        }
        int start = Math.max(0, ramSrc);
        long rawEnd = (long) ramSrc + count;
        int end = (int) Math.min(ram.length, rawEnd);
        if (end <= start) {
            return;
        }
        if (end - start > MAX_AUDIO_QUEUE) {
            start = end - MAX_AUDIO_QUEUE;
        }
        int copyCount = end - start;
        ensureAudioQueueCapacity(audioCount + copyCount);
        for (int rAddr = start; rAddr < end; rAddr++) {
            enqueueAudioSample((byte) (ram[rAddr] & 0xFF));
        }
        if (audioCount >= 512) {
            wakeSyncWorker();
        }
    }

    synchronized void jitAClr() {
        clearAudioQueue();
    }

    synchronized int jitAStat() {
        return audioCount;
    }

    synchronized void jitAToneVal(int freq, int ms) {
        if (ms > 0) {
            long rawSamples = (8000L * ms) / 1000L;
            int numSamples = (int) Math.min(MAX_AUDIO_QUEUE, Math.max(0L, rawSamples));
            ensureAudioQueueCapacity(audioCount + numSamples);
            if (freq <= 0) {
                for (int i = 0; i < numSamples; i++) {
                    enqueueAudioSample((byte) 128);
                }
            } else {
                int period = Math.max(1, 8000 / freq);
                int half = Math.max(1, period / 2);
                for (int i = 0; i < numSamples; i++) {
                    byte s = (byte) ((i % period < half) ? 200 : 50);
                    enqueueAudioSample(s);
                }
            }
            audioTriggered = true;
            wakeSyncWorker();
        }
    }

    synchronized void jitAPlay() {
        audioTriggered = true;
        wakeSyncWorker();
    }

    void jitExecComplex(long word, int currentPc) {
        execTier3(BinaryBytecode.extractOpcode(word), word, currentPc);
        trimTerminalOutput();
    }
}
