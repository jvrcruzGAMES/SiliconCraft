package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.vm.network.NetworkPort;
import games.jvrcruz.siliconcraft.data.ScPackageFile;
import games.jvrcruz.siliconcraft.data.ScProjectFile;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReferenceArray;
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
    private int cycles = 0;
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
    private byte[] biosRomfs = new byte[0];
    private byte[] activeRomfs = new byte[0];
    private final Map<Integer, byte[]> driveRomfs = new HashMap<>();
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
    private final Random random = new Random();
    int[] ram = new int[256];
    private boolean hasNvme = false;
    private int storageSize = 0;

    volatile CpuJitCompiler.CompiledCpuProgram jitProgram = null;
    private volatile boolean jitEnabled = true;
    private volatile int jitCompileCount = 0;
    public boolean jitSliceYielded = false;

    public static final int MAX_DRIVES = 4;
    private final DriveStorage[] storageDrives = new DriveStorage[MAX_DRIVES];
    private final byte[] storageBuffer = new byte[4096];
    private final long[] driveCapacities = new long[MAX_DRIVES];
    private int selectedDrive = 0;
    private BiConsumer<Integer, byte[]> driveWriteListener;

    public static final int FB_WIDTH = 960;
    public static final int FB_HEIGHT = 540;
    private volatile int displayMode = 0; // 0 = text mode, 1 = framebuffer mode
    private final int[] framebuffer = new int[FB_WIDTH * FB_HEIGHT];
    private final Object fbLock = new Object();
    private volatile boolean fbDirty = false;
    private int clipX0 = 0;
    private int clipY0 = 0;
    private int clipX1 = FB_WIDTH;
    private int clipY1 = FB_HEIGHT;
    private boolean fbFullDirty = false;
    private boolean fbHasScroll = false;
    private int scrollX, scrollY, scrollW, scrollH, scrollDx, scrollDy, scrollFillColor;
    private final List<DirtyRect> fbDirtyRects = new ArrayList<>();
    private static final int MAX_DIRTY_RECTS = 8;
    private static final long FULL_FRAME_AREA_THRESHOLD = (long) (FB_WIDTH * FB_HEIGHT) / 2L;

    public record DirtyRect(int x, int y, int w, int h) {
        public int x2() { return x + w; }
        public int y2() { return y + h; }
        public long area() { return (long) w * h; }
    }

    public record ScrollCommand(int x, int y, int w, int h, int dx, int dy, int fillColor) {}

    public record DisplaySnapshot(
            int mode,
            boolean fullFrame,
            ScrollCommand scroll,
            List<DirtyRect> dirtyRects,
            int[] fullPixels,
            List<int[]> dirtyRectPixels
    ) {}

    private volatile long activeSliceBudgetNanos = 10_000_000L;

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

    public void configure(Set<String> instructions, int ramSize, byte[] bytecode, boolean hasNvme, int storageSize) {
        configure(instructions, ramSize, bytecode, hasNvme, storageSize, new byte[0]);
    }

    public void configure(Set<String> instructions, int ramSize, byte[] bytecode, boolean hasNvme, int storageSize, byte[] romfs) {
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
        this.biosRomfs = sanitizeRomfs(romfs);
        this.activeRomfs = this.biosRomfs;
        applyBinaryImage(bytecode);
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
            this.jitSliceYielded = false;
            this.sleepDeadlineActive = false;
            this.nextSleepTickNanos = 0L;
            this.timerHz = 0;
            clearPadStates();
            this.keyBuffer.clear();
            loadStaticData();
            this.activeRomfs = this.biosRomfs;
            synchronized (fbLock) {
                this.displayMode = 0;
                this.clipX0 = 0;
                this.clipY0 = 0;
                this.clipX1 = FB_WIDTH;
                this.clipY1 = FB_HEIGHT;
                Arrays.fill(this.framebuffer, 0xFF051009);
                markFullDirtyLocked();
            }
            clearAudioQueue();
            this.terminalOutput.clear();
            synchronized (this.lineBuffer) {
                this.lineBuffer.setLength(0);
                this.utf8ByteBuf.reset();
            }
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
            }
            queueResetInterrupt();
        }
    }

    public Object getExecutionLock() {
        return executionLock;
    }

    public boolean hasPendingAudio() {
        return audioTriggered || audioCount >= 512;
    }

    private void markFbDirty() {
        synchronized (fbLock) {
            markFullDirtyLocked();
        }
    }

    public void powerOn() {
        synchronized (executionLock) {
            reset();
            this.state = State.RUNNING;
        }
    }

    public void powerOff() {
        synchronized (executionLock) {
            flushLineBuffer();
            this.state = State.OFF;
            clearPadStates();
            networkPort.reset();
            peripheralBus.reset();
            this.terminalOutput.add("[POWER OFF]");
            clearAudioQueue();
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
            jitSliceYielded = false;
            executeNextInstruction();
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
                            return;
                        }
                    } else {
                        sleepTicksRemaining--;
                        sleepDeadlineActive = false;
                        nextSleepTickNanos = 0L;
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
                    cycles += executed;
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
            return;
        }

        int currentPc = pc;
        long word = binaryCode[pc++];
        cycles++;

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
                case BinaryBytecode.OP_FBSCROLL -> execFbScroll(word);
                case BinaryBytecode.OP_FBCOPY_RECT -> execFbCopyRect(word);
                case BinaryBytecode.OP_FBCLIP -> execFbClip(word);
                case BinaryBytecode.OP_FBLITX -> execFbLitEx(word);
                case BinaryBytecode.OP_FBSWAP -> jitFbSwap();
                case BinaryBytecode.OP_FBWIDTH -> {
                    requireOperands(word, 1, "FBWIDTH requires dest");
                    writeOperand(word, 0, FB_WIDTH);
                }
                case BinaryBytecode.OP_FBHEIGHT -> {
                    requireOperands(word, 1, "FBHEIGHT requires dest");
                    writeOperand(word, 0, FB_HEIGHT);
                }
                case BinaryBytecode.OP_APUSH -> execAPush(word);
                case BinaryBytecode.OP_ABUFW -> execABufw(word);
                case BinaryBytecode.OP_ACLR -> execAClr();
                case BinaryBytecode.OP_ASTAT -> {
                    requireOperands(word, 1, "ASTAT requires dest");
                    writeOperand(word, 0, audioCount);
                }
                case BinaryBytecode.OP_ATONE -> execATone(word);
                case BinaryBytecode.OP_APLAY -> audioTriggered = true;
                case BinaryBytecode.OP_RSIZE -> execRSize(word);
                case BinaryBytecode.OP_RREAD -> execRRead(word);
                case BinaryBytecode.OP_RBLKR -> execRBlkr(word);
                case BinaryBytecode.OP_HLT -> {
                    state = State.HALTED;
                    flushLineBuffer();
                    terminalOutput.add("[EXECUTION HALTED]");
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
            default -> {
                String summary = BinaryBytecode.formatInstructionSummary(word);
                triggerException(VEC_ILLEGAL_OPCODE, "Unknown opcode: " + summary, currentPc, summary);
            }
        }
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
        } else {
            triggerException(vec, "Software interrupt " + vec, currentPc, BinaryBytecode.formatInstructionSummary(word));
        }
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
            if (bytes != null && ScPackageFile.isScpPackage(bytes)) {
                try {
                    ScPackageFile.ParsedPackage parsed = ScPackageFile.parseBytes(bytes, "drive" + drive + ".scp");
                    targetBinary = parsed.bytecode();
                    targetRomfs = parsed.romfs();
                } catch (IllegalArgumentException e) {
                    triggerException(VEC_GENERAL_EXCEPTION, "Invalid drive .scp package: " + e.getMessage(), currentPc, summary);
                    return;
                }
            } else if (bytes != null && ((bytes.length >= 4
                    && bytes[0] == ScProjectFile.MAGIC[0]
                    && bytes[1] == ScProjectFile.MAGIC[1]
                    && bytes[2] == ScProjectFile.MAGIC[2]
                    && bytes[3] == ScProjectFile.MAGIC[3]) || ScProjectFile.isGzip(bytes))) {
                try {
                    ScProjectFile.ParsedProject parsed = ScProjectFile.parseBytes(bytes, "drive" + drive + ".sc");
                    targetBinary = parsed.bytecode();
                } catch (IllegalArgumentException e) {
                    triggerException(VEC_GENERAL_EXCEPTION, "Invalid drive .sc package: " + e.getMessage(), currentPc, summary);
                    return;
                }
            } else if (BinaryBytecode.isScbc(bytes)) {
                targetBinary = bytes;
            }
        }

        if (targetBinary != null && ScPackageFile.isScpPackage(targetBinary)) {
            try {
                ScPackageFile.ParsedPackage parsed = ScPackageFile.parseBytes(targetBinary, "drive" + drive + ".scp");
                targetBinary = parsed.bytecode();
                if (targetRomfs == null || targetRomfs.length == 0) {
                    targetRomfs = parsed.romfs();
                }
            } catch (IllegalArgumentException e) {
                triggerException(VEC_GENERAL_EXCEPTION, "Invalid drive .scp package: " + e.getMessage(), currentPc, summary);
                return;
            }
        }

        if (targetBinary == null || targetBinary.length == 0) {
            triggerException(VEC_GENERAL_EXCEPTION, "No executable program on storage drive " + drive, currentPc, summary);
            return;
        }

        Set<String> req = BinaryBytecode.getRequiredInstructions(targetBinary);
        List<String> missing = InstructionSet.getMissingInstructions(req, supportedInstructions);
        if (!missing.isEmpty()) {
            triggerException(VEC_ILLEGAL_OPCODE, "Target drive program uses unsupported instructions: " + missing, currentPc, summary);
            return;
        }

        networkPort.reset();
        peripheralBus.reset();
        applyBinaryImage(targetBinary);
        loadStaticData();
        this.activeRomfs = sanitizeRomfs(targetRomfs);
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
        jitFbMode(readOperand(word, 0));
    }

    private void execFbSet(long word) {
        requireOperands(word, 3, "FBSET requires x, y, color");
        jitFbSet(readOperand(word, 0), readOperand(word, 1), readOperand(word, 2));
    }

    private void execFbGet(long word) {
        requireOperands(word, 3, "FBGET requires dest, x, y");
        writeOperand(word, 0, jitFbGet(readOperand(word, 1), readOperand(word, 2)));
    }

    private void execFbClr(long word) {
        requireOperands(word, 1, "FBCLR requires color");
        jitFbClr(readOperand(word, 0));
    }

    private void execFbRect(long word) {
        requireOperands(word, 5, "FBRECT requires x, y, w, h, color");
        jitFbRect(
                readOperand(word, 0),
                readOperand(word, 1),
                readOperand(word, 2),
                readOperand(word, 3),
                readOperand(word, 4)
        );
    }

    private void execFbLine(long word) {
        requireOperands(word, 5, "FBLINE requires x1, y1, x2, y2, color");
        jitFbLine(
                readOperand(word, 0),
                readOperand(word, 1),
                readOperand(word, 2),
                readOperand(word, 3),
                readOperand(word, 4)
        );
    }

    private void execFbLit(long word) {
        requireOperands(word, 5, "FBLIT requires x, y, ram_src, w, h");
        jitFbLit(
                readOperand(word, 0),
                readOperand(word, 1),
                readOperand(word, 2),
                readOperand(word, 3),
                readOperand(word, 4)
        );
    }

    private void execFbScroll(long word) {
        int count = opCount(word);
        if (count != 6 && count != 7) {
            throw new IllegalArgumentException("FBSCROLL requires x, y, w, h, dx, dy[, fill_color]");
        }
        int x = readOperand(word, 0);
        int y = readOperand(word, 1);
        int w = readOperand(word, 2);
        int h = readOperand(word, 3);
        int dx = readOperand(word, 4);
        int dy = readOperand(word, 5);
        if (count == 7) {
            jitFbScroll(x, y, w, h, dx, dy, readOperand(word, 6));
        } else {
            jitFbScrollDefault(x, y, w, h, dx, dy);
        }
    }

    private void execFbCopyRect(long word) {
        requireOperands(word, 6, "FBCOPY_RECT requires src_x, src_y, w, h, dst_x, dst_y");
        jitFbCopyRect(
                readOperand(word, 0),
                readOperand(word, 1),
                readOperand(word, 2),
                readOperand(word, 3),
                readOperand(word, 4),
                readOperand(word, 5)
        );
    }

    private void execFbClip(long word) {
        int count = opCount(word);
        if (count == 0) {
            jitFbResetClip();
        } else if (count == 4) {
            jitFbClip(
                    readOperand(word, 0),
                    readOperand(word, 1),
                    readOperand(word, 2),
                    readOperand(word, 3)
            );
        } else {
            throw new IllegalArgumentException("FBCLIP requires 0 operands or x, y, w, h");
        }
    }

    private void execFbLitEx(long word) {
        requireOperands(word, 11, "FBLITX requires dst_x, dst_y, dst_w, dst_h, ram_src, src_stride, src_x, src_y, src_w, src_h, flags");
        jitFbLitEx(
                readOperand(word, 0),
                readOperand(word, 1),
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
        synchronized (fbLock) {
            if (dirty) {
                markFullDirtyLocked();
            } else {
                clearPendingDisplayDeltaLocked();
            }
        }
    }

    public int getDisplayMode() { return displayMode; }

    public void setDisplayMode(int mode) {
        synchronized (fbLock) {
            if (this.displayMode != mode) {
                this.displayMode = mode;
                markFullDirtyLocked();
            }
        }
    }

    public void applyClientFullFramebuffer(int mode, int[] pixels) {
        synchronized (fbLock) {
            this.displayMode = mode;
            if (mode == 1 && pixels != null && pixels.length == framebuffer.length) {
                System.arraycopy(pixels, 0, framebuffer, 0, framebuffer.length);
            }
            markFullDirtyLocked();
        }
    }

    public void applyClientDisplayDelta(
            int mode,
            ScrollCommand scroll,
            List<DirtyRect> rects,
            List<int[]> rectPixels
    ) {
        synchronized (fbLock) {
            this.displayMode = mode;
            if (scroll != null) {
                applyScrollToBuffer(
                        framebuffer,
                        scroll.x(), scroll.y(), scroll.w(), scroll.h(),
                        scroll.dx(), scroll.dy(), scroll.fillColor()
                );
            }
            if (rects != null && rectPixels != null) {
                int count = Math.min(rects.size(), rectPixels.size());
                for (int i = 0; i < count; i++) {
                    DirtyRect r = rects.get(i);
                    int[] block = rectPixels.get(i);
                    if (r.x() < 0 || r.y() < 0 || r.w() <= 0 || r.h() <= 0
                            || r.x() + r.w() > FB_WIDTH || r.y() + r.h() > FB_HEIGHT
                            || block == null || block.length < r.w() * r.h()) {
                        continue;
                    }
                    for (int row = 0; row < r.h(); row++) {
                        System.arraycopy(block, row * r.w(), framebuffer, (r.y() + row) * FB_WIDTH + r.x(), r.w());
                    }
                }
            }
            this.fbDirty = true;
        }
    }

    public int[] snapshotActiveFramebufferForSave() {
        synchronized (fbLock) {
            return framebuffer.clone();
        }
    }

    public void clearPendingDisplayDelta() {
        synchronized (fbLock) {
            this.fbDirty = false;
            this.fbFullDirty = false;
            this.fbHasScroll = false;
            this.fbDirtyRects.clear();
        }
    }

    public DisplaySnapshot consumeDisplayDelta(boolean includeFullPixels) {
        synchronized (fbLock) {
            if (!fbDirty && !fbFullDirty && !fbHasScroll && fbDirtyRects.isEmpty()) {
                return null;
            }
            int mode = this.displayMode;
            if (mode != 1) {
                clearPendingDisplayDeltaLocked();
                return new DisplaySnapshot(mode, true, null, List.of(), new int[0], List.of());
            }
            if (fbFullDirty) {
                int[] full = framebuffer.clone();
                clearPendingDisplayDeltaLocked();
                return new DisplaySnapshot(mode, true, null, List.of(), full, List.of());
            }
            ScrollCommand scroll = fbHasScroll
                    ? new ScrollCommand(scrollX, scrollY, scrollW, scrollH, scrollDx, scrollDy, scrollFillColor)
                    : null;
            List<DirtyRect> rects = List.copyOf(fbDirtyRects);
            List<int[]> rectPixels = new ArrayList<>(rects.size());
            for (DirtyRect r : rects) {
                int[] block = new int[r.w() * r.h()];
                for (int row = 0; row < r.h(); row++) {
                    System.arraycopy(framebuffer, (r.y() + row) * FB_WIDTH + r.x(), block, row * r.w(), r.w());
                }
                rectPixels.add(block);
            }
            int[] full = includeFullPixels ? framebuffer.clone() : null;
            clearPendingDisplayDeltaLocked();
            return new DisplaySnapshot(mode, false, scroll, rects, full, rectPixels);
        }
    }

    private void clearPendingDisplayDeltaLocked() {
        this.fbDirty = false;
        this.fbFullDirty = false;
        this.fbHasScroll = false;
        this.fbDirtyRects.clear();
    }

    private void markFullDirtyLocked() {
        this.fbDirty = true;
        this.fbFullDirty = true;
        this.fbHasScroll = false;
        this.fbDirtyRects.clear();
    }

    public static void applyScrollToBuffer(int[] buffer, int vx0, int vy0, int vw, int vh, int dx, int dy, int fillColor) {
        int cx0 = Math.max(0, vx0);
        int cy0 = Math.max(0, vy0);
        int cx1 = (int) Math.min(FB_WIDTH, (long) vx0 + vw);
        int cy1 = (int) Math.min(FB_HEIGHT, (long) vy0 + vh);
        int cw = cx1 - cx0;
        int ch = cy1 - cy0;
        if (cw <= 0 || ch <= 0 || (dx == 0 && dy == 0)) {
            return;
        }
        if ((fillColor & 0xFF000000) == 0) {
            fillColor |= 0xFF000000;
        }
        if (Math.abs((long) dx) >= cw || Math.abs((long) dy) >= ch) {
            for (int y = cy0; y < cy1; y++) {
                int rowOff = y * FB_WIDTH;
                Arrays.fill(buffer, rowOff + cx0, rowOff + cx1, fillColor);
            }
            return;
        }

        int dstX0 = cx0 + Math.max(0, dx);
        int dstX1 = cx1 + Math.min(0, dx);
        int dstY0 = cy0 + Math.max(0, dy);
        int dstY1 = cy1 + Math.min(0, dy);
        int copyW = dstX1 - dstX0;
        int srcX0 = dstX0 - dx;

        if (dy > 0) {
            for (int ty = dstY1 - 1; ty >= dstY0; ty--) {
                int sy = ty - dy;
                System.arraycopy(buffer, sy * FB_WIDTH + srcX0, buffer, ty * FB_WIDTH + dstX0, copyW);
            }
        } else {
            for (int ty = dstY0; ty < dstY1; ty++) {
                int sy = ty - dy;
                System.arraycopy(buffer, sy * FB_WIDTH + srcX0, buffer, ty * FB_WIDTH + dstX0, copyW);
            }
        }

        if (dy > 0) {
            for (int y = cy0; y < dstY0; y++) {
                int rowOff = y * FB_WIDTH;
                Arrays.fill(buffer, rowOff + cx0, rowOff + cx1, fillColor);
            }
        } else if (dy < 0) {
            for (int y = dstY1; y < cy1; y++) {
                int rowOff = y * FB_WIDTH;
                Arrays.fill(buffer, rowOff + cx0, rowOff + cx1, fillColor);
            }
        }

        if (dx > 0) {
            for (int y = dstY0; y < dstY1; y++) {
                int rowOff = y * FB_WIDTH;
                Arrays.fill(buffer, rowOff + cx0, rowOff + dstX0, fillColor);
            }
        } else if (dx < 0) {
            for (int y = dstY0; y < dstY1; y++) {
                int rowOff = y * FB_WIDTH;
                Arrays.fill(buffer, rowOff + dstX1, rowOff + cx1, fillColor);
            }
        }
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
        synchronized (lineBuffer) {
            flushUtf8();
            if (lineBuffer.length() > 0) {
                String content = lineBuffer.toString();
                lineBuffer.setLength(0);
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
    public int getCycles() { return cycles; }
    public void setCycles(int cycles) { this.cycles = cycles; }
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

    private static byte[] sanitizeRomfs(byte[] romfs) {
        return romfs == null || romfs.length == 0 ? new byte[0] : Arrays.copyOf(romfs, romfs.length);
    }

    public void setBiosRomfs(byte[] romfs) {
        this.biosRomfs = sanitizeRomfs(romfs);
    }

    public byte[] getBiosRomfs() {
        return biosRomfs;
    }

    public byte[] getActiveRomfs() {
        return activeRomfs;
    }

    public void setActiveRomfs(byte[] romfs) {
        this.activeRomfs = sanitizeRomfs(romfs);
    }

    public void setDriveRomfs(int drive, byte[] romfs) {
        if (romfs != null && romfs.length > 0) {
            this.driveRomfs.put(drive, Arrays.copyOf(romfs, romfs.length));
        } else {
            this.driveRomfs.remove(drive);
        }
    }

    public byte[] getDriveRomfs(int drive) {
        return this.driveRomfs.getOrDefault(drive, new byte[0]);
    }

    public Map<Integer, byte[]> getAllDriveRomfs() {
        return Collections.unmodifiableMap(driveRomfs);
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
    }

    void jitExecHlt() {
        state = State.HALTED;
        flushLineBuffer();
        terminalOutput.add("[EXECUTION HALTED]");
        trimTerminalOutput();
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
        synchronized (fbLock) {
            if (this.displayMode != mode) {
                this.displayMode = mode;
                markFullDirtyLocked();
            } else {
                this.fbDirty = true;
            }
        }
    }

    void jitFbSet(int x, int y, int color) {
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;
        synchronized (fbLock) {
            if (x >= clipX0 && x < clipX1 && y >= clipY0 && y < clipY1) {
                framebuffer[y * FB_WIDTH + x] = color;
                recordDirtyRectLocked(x, y, 1, 1);
            }
        }
    }

    int jitFbGet(int x, int y) {
        if (x >= 0 && x < FB_WIDTH && y >= 0 && y < FB_HEIGHT) {
            return framebuffer[y * FB_WIDTH + x];
        }
        return 0;
    }

    void jitFbClr(int color) {
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;
        synchronized (fbLock) {
            Arrays.fill(framebuffer, color);
            markFullDirtyLocked();
        }
    }

    void jitFbRect(int rx, int ry, int rw, int rh, int color) {
        if (rw <= 0 || rh <= 0) return;
        if ((color & 0xFF000000) == 0) color |= 0xFF000000;

        synchronized (fbLock) {
            int xStart = Math.max(clipX0, rx);
            int xEnd = (int) Math.min(clipX1, (long) rx + rw);
            int yStart = Math.max(clipY0, ry);
            int yEnd = (int) Math.min(clipY1, (long) ry + rh);
            if (xEnd > xStart && yEnd > yStart) {
                for (int y = yStart; y < yEnd; y++) {
                    int rowOffset = y * FB_WIDTH;
                    Arrays.fill(framebuffer, rowOffset + xStart, rowOffset + xEnd, color);
                }
                recordDirtyRectLocked(xStart, yStart, xEnd - xStart, yEnd - yStart);
            }
        }
    }

    void jitFbLine(int x0, int y0, int x1, int y1, int color) {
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
            int minX = FB_WIDTH;
            int minY = FB_HEIGHT;
            int maxX = -1;
            int maxY = -1;
            for (long step = firstStep; step <= lastStep; step++) {
                long minorStep = majorLength == 0 ? 0
                        : Long.divideUnsigned(step * minorLength + (majorLength - 1) / 2, majorLength);
                long major = majorStart + step * majorDirection;
                long minor = minorStart + minorStep * minorDirection;
                long x = xMajor ? major : minor;
                long y = xMajor ? minor : major;
                if (x >= clipX0 && x < clipX1 && y >= clipY0 && y < clipY1) {
                    int ix = (int) x;
                    int iy = (int) y;
                    framebuffer[iy * FB_WIDTH + ix] = color;
                    if (ix < minX) minX = ix;
                    if (ix > maxX) maxX = ix;
                    if (iy < minY) minY = iy;
                    if (iy > maxY) maxY = iy;
                }
            }
            if (maxX >= minX && maxY >= minY) {
                recordDirtyRectLocked(minX, minY, maxX - minX + 1, maxY - minY + 1);
            }
        }
    }

    void jitFbLit(int dx, int dy, int ramSrc, int bw, int bh) {
        if (bw <= 0 || bh <= 0) return;
        synchronized (fbLock) {
            int x0 = Math.max(clipX0, dx);
            int x1 = (int) Math.min(clipX1, (long) dx + bw);
            int y0 = Math.max(clipY0, dy);
            int y1 = (int) Math.min(clipY1, (long) dy + bh);
            if (x1 <= x0 || y1 <= y0) return;
            int[] ramRef = this.ram;
            int ramLen = ramRef.length;
            for (int targetY = y0; targetY < y1; targetY++) {
                int py = targetY - dy;
                long rowBase = (long) ramSrc + (long) py * bw - dx;
                int fbRow = targetY * FB_WIDTH;
                for (int targetX = x0; targetX < x1; targetX++) {
                    long ramIndex = rowBase + targetX;
                    if (ramIndex >= 0 && ramIndex < ramLen) {
                        int c = ramRef[(int) ramIndex];
                        if ((c & 0xFF000000) == 0) c |= 0xFF000000;
                        framebuffer[fbRow + targetX] = c;
                    }
                }
            }
            recordDirtyRectLocked(x0, y0, x1 - x0, y1 - y0);
        }
    }

    void jitFbResetClip() {
        synchronized (fbLock) {
            this.clipX0 = 0;
            this.clipY0 = 0;
            this.clipX1 = FB_WIDTH;
            this.clipY1 = FB_HEIGHT;
        }
    }

    void jitFbClip(int x, int y, int w, int h) {
        synchronized (fbLock) {
            if (w <= 0 || h <= 0) {
                this.clipX0 = 0;
                this.clipY0 = 0;
                this.clipX1 = 0;
                this.clipY1 = 0;
                return;
            }
            int x0 = Math.max(0, Math.min(FB_WIDTH, x));
            int y0 = Math.max(0, Math.min(FB_HEIGHT, y));
            int x1 = (int) Math.max(x0, Math.min(FB_WIDTH, (long) x + w));
            int y1 = (int) Math.max(y0, Math.min(FB_HEIGHT, (long) y + h));
            this.clipX0 = x0;
            this.clipY0 = y0;
            this.clipX1 = x1;
            this.clipY1 = y1;
        }
    }

    void jitFbScrollDefault(int x, int y, int w, int h, int dx, int dy) {
        jitFbScroll(x, y, w, h, dx, dy, 0xFF000000);
    }

    void jitFbScroll(int rx, int ry, int rw, int rh, int dx, int dy, int fillColor) {
        if (rw <= 0 || rh <= 0 || (dx == 0 && dy == 0)) return;
        if ((fillColor & 0xFF000000) == 0) fillColor |= 0xFF000000;

        synchronized (fbLock) {
            int vx0 = Math.max(clipX0, rx);
            int vy0 = Math.max(clipY0, ry);
            int vx1 = (int) Math.min(clipX1, (long) rx + rw);
            int vy1 = (int) Math.min(clipY1, (long) ry + rh);
            int vw = vx1 - vx0;
            int vh = vy1 - vy0;
            if (vw <= 0 || vh <= 0) return;

            applyScrollToBuffer(framebuffer, vx0, vy0, vw, vh, dx, dy, fillColor);
            recordScrollLocked(vx0, vy0, vw, vh, dx, dy, fillColor);
        }
    }

    void jitFbCopyRect(int srcX, int srcY, int w, int h, int dstX, int dstY) {
        if (w <= 0 || h <= 0) return;
        synchronized (fbLock) {
            long offX = (long) srcX - dstX;
            long offY = (long) srcY - dstY;
            long txStart = Math.max(clipX0, Math.max(dstX, -offX));
            long txEnd = Math.min(clipX1, Math.min((long) dstX + w, (long) FB_WIDTH - offX));
            long tyStart = Math.max(clipY0, Math.max(dstY, -offY));
            long tyEnd = Math.min(clipY1, Math.min((long) dstY + h, (long) FB_HEIGHT - offY));
            if (txEnd <= txStart || tyEnd <= tyStart) return;

            int x0 = (int) txStart;
            int x1 = (int) txEnd;
            int y0 = (int) tyStart;
            int y1 = (int) tyEnd;
            int cw = x1 - x0;
            int ch = y1 - y0;
            int ox = (int) offX;
            int oy = (int) offY;

            if (oy < 0) {
                for (int ty = y1 - 1; ty >= y0; ty--) {
                    System.arraycopy(framebuffer, (ty + oy) * FB_WIDTH + x0 + ox, framebuffer, ty * FB_WIDTH + x0, cw);
                }
            } else {
                for (int ty = y0; ty < y1; ty++) {
                    System.arraycopy(framebuffer, (ty + oy) * FB_WIDTH + x0 + ox, framebuffer, ty * FB_WIDTH + x0, cw);
                }
            }
            recordDirtyRectLocked(x0, y0, cw, ch);
        }
    }

    void jitFbLitEx(int dstX, int dstY, int dstW, int dstH, int ramSrc, int srcStride, int srcX, int srcY, int srcW, int srcH, int flags) {
        if (dstW <= 0 || dstH <= 0 || srcW <= 0 || srcH <= 0 || srcStride <= 0) return;
        boolean flipX = (flags & 1) != 0;
        boolean flipY = (flags & 2) != 0;
        boolean opaque = (flags & 4) != 0;

        synchronized (fbLock) {
            int drawX0 = Math.max(clipX0, dstX);
            int drawX1 = (int) Math.min(clipX1, (long) dstX + dstW);
            int drawY0 = Math.max(clipY0, dstY);
            int drawY1 = (int) Math.min(clipY1, (long) dstY + dstH);
            if (drawX1 <= drawX0 || drawY1 <= drawY0) return;

            int[] ramRef = this.ram;
            int ramLen = ramRef.length;
            for (int ty = drawY0; ty < drawY1; ty++) {
                int relY = ty - dstY;
                int syOff = (int) (((long) relY * srcH) / dstH);
                if (flipY) syOff = srcH - 1 - syOff;
                long sy = (long) srcY + syOff;
                if (sy < 0) continue;
                long rowAddr = (long) ramSrc + sy * srcStride;
                int fbRow = ty * FB_WIDTH;

                for (int tx = drawX0; tx < drawX1; tx++) {
                    int relX = tx - dstX;
                    int sxOff = (int) (((long) relX * srcW) / dstW);
                    if (flipX) sxOff = srcW - 1 - sxOff;
                    long sx = (long) srcX + sxOff;
                    if (sx < 0 || sx >= srcStride) continue;
                    long ramIdx = rowAddr + sx;
                    if (ramIdx >= 0 && ramIdx < ramLen) {
                        int c = ramRef[(int) ramIdx];
                        if (opaque) {
                            if ((c & 0xFF000000) == 0) c |= 0xFF000000;
                            framebuffer[fbRow + tx] = c;
                        } else {
                            int alpha = (c >>> 24) & 0xFF;
                            if (alpha == 0) continue;
                            if (alpha == 255) {
                                framebuffer[fbRow + tx] = c;
                            } else {
                                framebuffer[fbRow + tx] = blendArgb(c, framebuffer[fbRow + tx], alpha);
                            }
                        }
                    }
                }
            }
            recordDirtyRectLocked(drawX0, drawY0, drawX1 - drawX0, drawY1 - drawY0);
        }
    }

    private static int blendArgb(int src, int dst, int a) {
        int invA = 255 - a;
        int sr = (src >>> 16) & 0xFF;
        int sg = (src >>> 8) & 0xFF;
        int sb = src & 0xFF;
        int dr = (dst >>> 16) & 0xFF;
        int dg = (dst >>> 8) & 0xFF;
        int db = dst & 0xFF;
        int r = (sr * a + dr * invA + 127) / 255;
        int g = (sg * a + dg * invA + 127) / 255;
        int b = (sb * a + db * invA + 127) / 255;
        return 0xFF000000 | (r << 16) | (g << 8) | b;
    }

    private void recordDirtyRectLocked(int rx, int ry, int rw, int rh) {
        int x0 = Math.max(0, rx);
        int y0 = Math.max(0, ry);
        int x1 = (int) Math.min(FB_WIDTH, (long) rx + rw);
        int y1 = (int) Math.min(FB_HEIGHT, (long) ry + rh);
        if (x1 <= x0 || y1 <= y0) return;

        fbDirty = true;
        if (fbFullDirty) return;

        int nx = x0;
        int ny = y0;
        int nw = x1 - x0;
        int nh = y1 - y0;
        boolean merged;
        do {
            merged = false;
            for (int i = 0; i < fbDirtyRects.size(); i++) {
                DirtyRect r = fbDirtyRects.get(i);
                int ux0 = Math.min(nx, r.x());
                int uy0 = Math.min(ny, r.y());
                int ux1 = Math.max(nx + nw, r.x2());
                int uy1 = Math.max(ny + nh, r.y2());
                long uArea = (long) (ux1 - ux0) * (uy1 - uy0);
                long sumArea = (long) nw * nh + r.area();
                boolean touches = nx <= r.x2() && nx + nw >= r.x() && ny <= r.y2() && ny + nh >= r.y();
                if ((touches && uArea <= sumArea + 256L) || uArea <= sumArea) {
                    fbDirtyRects.remove(i);
                    nx = ux0;
                    ny = uy0;
                    nw = ux1 - ux0;
                    nh = uy1 - uy0;
                    merged = true;
                    break;
                }
            }
        } while (merged);

        fbDirtyRects.add(new DirtyRect(nx, ny, nw, nh));
        while (fbDirtyRects.size() > MAX_DIRTY_RECTS) {
            int bestI = 0;
            int bestJ = 1;
            long bestWaste = Long.MAX_VALUE;
            for (int i = 0; i < fbDirtyRects.size(); i++) {
                DirtyRect a = fbDirtyRects.get(i);
                for (int j = i + 1; j < fbDirtyRects.size(); j++) {
                    DirtyRect b = fbDirtyRects.get(j);
                    int ux0 = Math.min(a.x(), b.x());
                    int uy0 = Math.min(a.y(), b.y());
                    int ux1 = Math.max(a.x2(), b.x2());
                    int uy1 = Math.max(a.y2(), b.y2());
                    long waste = (long) (ux1 - ux0) * (uy1 - uy0) - (a.area() + b.area());
                    if (waste < bestWaste) {
                        bestWaste = waste;
                        bestI = i;
                        bestJ = j;
                    }
                }
            }
            DirtyRect a = fbDirtyRects.get(bestI);
            DirtyRect b = fbDirtyRects.get(bestJ);
            fbDirtyRects.remove(bestJ);
            fbDirtyRects.remove(bestI);
            int ux0 = Math.min(a.x(), b.x());
            int uy0 = Math.min(a.y(), b.y());
            int ux1 = Math.max(a.x2(), b.x2());
            int uy1 = Math.max(a.y2(), b.y2());
            fbDirtyRects.add(new DirtyRect(ux0, uy0, ux1 - ux0, uy1 - uy0));
        }

        long totalArea = 0;
        for (DirtyRect r : fbDirtyRects) {
            totalArea += r.area();
        }
        if (totalArea >= FULL_FRAME_AREA_THRESHOLD) {
            markFullDirtyLocked();
        }
    }

    private void recordScrollLocked(int vx0, int vy0, int vw, int vh, int dx, int dy, int fillColor) {
        fbDirty = true;
        if (fbFullDirty) return;

        int vx1 = vx0 + vw;
        int vy1 = vy0 + vh;

        if (fbHasScroll) {
            if (scrollX != vx0 || scrollY != vy0 || scrollW != vw || scrollH != vh) {
                markFullDirtyLocked();
                return;
            }
            long newDx = (long) scrollDx + dx;
            long newDy = (long) scrollDy + dy;
            if (Math.abs(newDx) >= vw || Math.abs(newDy) >= vh) {
                fbHasScroll = false;
                fbDirtyRects.clear();
                recordDirtyRectLocked(vx0, vy0, vw, vh);
                return;
            }
            if (scrollFillColor != fillColor) {
                if (scrollDx > 0) {
                    recordDirtyRectLocked(vx0, vy0, Math.min(vw, scrollDx), vh);
                } else if (scrollDx < 0) {
                    int sx = Math.max(vx0, vx1 + scrollDx);
                    recordDirtyRectLocked(sx, vy0, vx1 - sx, vh);
                }
                if (scrollDy > 0) {
                    recordDirtyRectLocked(vx0, vy0, vw, Math.min(vh, scrollDy));
                } else if (scrollDy < 0) {
                    int sy = Math.max(vy0, vy1 + scrollDy);
                    recordDirtyRectLocked(vx0, sy, vw, vy1 - sy);
                }
                scrollFillColor = fillColor;
                if (fbFullDirty) return;
            }
            shiftDirtyRectsForScrollLocked(vx0, vy0, vx1, vy1, dx, dy);
            scrollDx = (int) newDx;
            scrollDy = (int) newDy;
        } else {
            shiftDirtyRectsForScrollLocked(vx0, vy0, vx1, vy1, dx, dy);
            fbHasScroll = true;
            scrollX = vx0;
            scrollY = vy0;
            scrollW = vw;
            scrollH = vh;
            scrollDx = dx;
            scrollDy = dy;
            scrollFillColor = fillColor;
        }
    }

    private void shiftDirtyRectsForScrollLocked(int vx0, int vy0, int vx1, int vy1, int dx, int dy) {
        if (fbDirtyRects.isEmpty()) return;
        List<DirtyRect> prev = new ArrayList<>(fbDirtyRects);
        fbDirtyRects.clear();
        for (DirtyRect r : prev) {
            int rx0 = r.x();
            int ry0 = r.y();
            int rx1 = r.x2();
            int ry1 = r.y2();
            int ix0 = Math.max(rx0, vx0);
            int iy0 = Math.max(ry0, vy0);
            int ix1 = Math.min(rx1, vx1);
            int iy1 = Math.min(ry1, vy1);
            if (ix1 <= ix0 || iy1 <= iy0) {
                recordDirtyRectLocked(rx0, ry0, r.w(), r.h());
                continue;
            }
            int sx0 = Math.max(vx0, ix0 + dx);
            int sy0 = Math.max(vy0, iy0 + dy);
            int sx1 = Math.min(vx1, ix1 + dx);
            int sy1 = Math.min(vy1, iy1 + dy);
            if (sx1 > sx0 && sy1 > sy0) {
                recordDirtyRectLocked(sx0, sy0, sx1 - sx0, sy1 - sy0);
            }
            if (ry0 < vy0) recordDirtyRectLocked(rx0, ry0, rx1 - rx0, vy0 - ry0);
            if (ry1 > vy1) recordDirtyRectLocked(rx0, vy1, rx1 - rx0, ry1 - vy1);
            if (rx0 < vx0) recordDirtyRectLocked(rx0, iy0, vx0 - rx0, iy1 - iy0);
            if (rx1 > vx1) recordDirtyRectLocked(vx1, iy0, rx1 - vx1, iy1 - iy0);
        }
    }

    void jitFbSwap() {
        synchronized (fbLock) {
            if (this.displayMode != 1) {
                this.displayMode = 1;
                markFullDirtyLocked();
            } else {
                this.fbDirty = true;
            }
        }
    }

    synchronized void jitAPushVal(int rawSample) {
        enqueueAudioSample((byte) (rawSample & 0xFF));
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
        }
    }

    synchronized void jitAPlay() {
        audioTriggered = true;
    }

    private void execRSize(long word) {
        requireOperands(word, 1, "RSIZE requires dest");
        int size = jitRSizeVal();
        writeOperand(word, 0, size);
    }

    private void execRRead(long word) {
        requireOperands(word, 2, "RREAD requires dest, offset");
        int val = jitRReadVal(readOperand(word, 1));
        writeOperand(word, 0, val);
    }

    private void execRBlkr(long word) {
        requireOperands(word, 3, "RBLKR requires ram_dest, offset, count");
        jitRBlkrVal(readOperand(word, 0), readOperand(word, 1), readOperand(word, 2));
    }

    int jitRSizeVal() {
        int sz = activeRomfs != null ? activeRomfs.length : 0;
        flagZ = (sz == 0);
        flagS = false;
        return sz;
    }

    int jitRReadVal(int offset) {
        byte[] romfs = activeRomfs;
        if (romfs != null && offset >= 0 && offset < romfs.length) {
            int val = Byte.toUnsignedInt(romfs[offset]);
            flagZ = (val == 0);
            flagS = false;
            return val;
        }
        flagZ = true;
        flagS = true;
        return 0;
    }

    void jitRBlkrVal(int ramAddress, int romfsOffset, int count) {
        byte[] romfs = activeRomfs;
        int cap = romfs != null ? romfs.length : 0;
        int[] ramRef = this.ram;
        long startOff = Math.max(0L, Math.max(-(long) romfsOffset, -(long) ramAddress));
        long endOff = Math.min((long) count, Math.min((long) cap - romfsOffset, (long) ramRef.length - ramAddress));
        if (startOff >= endOff || cap == 0 || romfs == null) {
            flagZ = true;
            flagS = count < 0 || (count > 0 && (cap == 0 || romfsOffset < 0 || romfsOffset >= cap || ramAddress < 0 || ramAddress >= ramRef.length));
            return;
        }
        int n = (int) (endOff - startOff);
        int rBase = (int) (ramAddress + startOff);
        int fBase = (int) (romfsOffset + startOff);
        for (int i = 0; i < n; i++) {
            ramRef[rBase + i] = Byte.toUnsignedInt(romfs[fBase + i]);
        }
        flagZ = false;
        flagS = false;
    }

    void jitExecComplex(long word, int currentPc) {
        execTier3(BinaryBytecode.extractOpcode(word), word, currentPc);
        trimTerminalOutput();
    }
}
