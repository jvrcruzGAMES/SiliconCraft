package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.block.ComputerBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class PeripheralTickQueueTest {

    @AfterEach
    void cleanup() {
        PeripheralTickQueue.clear();
    }

    @Test
    void executesAndClearsQueuedOperationsOnTick() {
        AtomicInteger counter = new AtomicInteger();
        PeripheralTickQueue.enqueue(counter::incrementAndGet);
        PeripheralTickQueue.enqueue(() -> counter.addAndGet(4));

        assertEquals(2, PeripheralTickQueue.pendingCount());

        int executed = PeripheralTickQueue.drainAndExecute(64, 5_000_000L);
        assertEquals(2, executed);
        assertEquals(5, counter.get());
        assertEquals(0, PeripheralTickQueue.pendingCount());

        // Subsequent tick does not re-run cleared tasks
        assertEquals(0, PeripheralTickQueue.drainAndExecute(64, 5_000_000L));
        assertEquals(5, counter.get());
    }

    @Test
    void enforcesMaxOpsPerTickAndDefersRemainderToNextTicks() {
        List<Integer> log = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            final int id = i;
            PeripheralTickQueue.enqueue(() -> log.add(id));
        }

        assertEquals(4, PeripheralTickQueue.drainAndExecute(4, 50_000_000L));
        assertEquals(List.of(0, 1, 2, 3), log);
        assertEquals(6, PeripheralTickQueue.pendingCount());

        assertEquals(4, PeripheralTickQueue.drainAndExecute(4, 50_000_000L));
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7), log);
        assertEquals(2, PeripheralTickQueue.pendingCount());

        assertEquals(2, PeripheralTickQueue.drainAndExecute(4, 50_000_000L));
        assertEquals(List.of(0, 1, 2, 3, 4, 5, 6, 7, 8, 9), log);
        assertEquals(0, PeripheralTickQueue.pendingCount());
    }

    @Test
    void enforcesWallTimeCapWithoutDroppingUnfinishedBatchItems() {
        List<Integer> log = new ArrayList<>();
        PeripheralTickQueue.enqueue(() -> {
            log.add(1);
            try {
                Thread.sleep(3);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        PeripheralTickQueue.enqueue(() -> log.add(2));
        PeripheralTickQueue.enqueue(() -> log.add(3));

        // 1ms wall budget should stop after item 1, preserving items 2 and 3 in queue
        int executed = PeripheralTickQueue.drainAndExecute(10, 1_000_000L);
        assertEquals(1, executed);
        assertEquals(List.of(1), log);
        assertEquals(2, PeripheralTickQueue.pendingCount());

        // Remaining items run cleanly on the next tick
        int nextExecuted = PeripheralTickQueue.drainAndExecute(10, 50_000_000L);
        assertEquals(2, nextExecuted);
        assertEquals(List.of(1, 2, 3), log);
        assertEquals(0, PeripheralTickQueue.pendingCount());
    }

    @Test
    void multiTickContinuationReEnqueuedDuringDrainRunsNextTickNotSameTick() {
        AtomicInteger runs = new AtomicInteger();
        Runnable continuation = new Runnable() {
            @Override
            public void run() {
                if (runs.incrementAndGet() < 3) {
                    PeripheralTickQueue.enqueue(this);
                }
            }
        };

        PeripheralTickQueue.enqueue(continuation);

        // First tick must run once even though continuation re-enqueued itself
        assertEquals(1, PeripheralTickQueue.drainAndExecute(64, 5_000_000L));
        assertEquals(1, runs.get());
        assertEquals(1, PeripheralTickQueue.pendingCount());

        assertEquals(1, PeripheralTickQueue.drainAndExecute(64, 5_000_000L));
        assertEquals(2, runs.get());
        assertEquals(1, PeripheralTickQueue.pendingCount());

        assertEquals(1, PeripheralTickQueue.drainAndExecute(64, 5_000_000L));
        assertEquals(3, runs.get());
        assertEquals(0, PeripheralTickQueue.pendingCount());
    }

    @Test
    void exceptionInQueuedOpDoesNotAbortSubsequentOps() {
        AtomicInteger ranAfterFailure = new AtomicInteger();
        PeripheralTickQueue.enqueue(() -> {
            throw new IllegalStateException("simulated peripheral error");
        });
        PeripheralTickQueue.enqueue(ranAfterFailure::incrementAndGet);

        int executed = PeripheralTickQueue.drainAndExecute(64, 0L);
        assertEquals(2, executed);
        assertEquals(1, ranAfterFailure.get());
        assertEquals(0, PeripheralTickQueue.pendingCount());
    }

    @Test
    void computerBlockDoesNotRegisterServerOrClientBlockTicker() throws Exception {
        byte[] classBytes;
        try (var in = ComputerBlock.class.getResourceAsStream("ComputerBlock.class")) {
            assertNotNull(in, "ComputerBlock.class must be present on classpath");
            classBytes = in.readAllBytes();
        }
        var seenGetTicker = new java.util.concurrent.atomic.AtomicBoolean(false);
        var returnsOnlyNull = new java.util.concurrent.atomic.AtomicBoolean(false);
        new org.objectweb.asm.ClassReader(classBytes).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                if (!"getTicker".equals(name)) {
                    return null;
                }
                seenGetTicker.set(true);
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    private int lastOpcode = -1;
                    private int realInsns = 0;

                    @Override
                    public void visitInsn(int opcode) {
                        realInsns++;
                        if (opcode == org.objectweb.asm.Opcodes.ARETURN && lastOpcode == org.objectweb.asm.Opcodes.ACONST_NULL && realInsns == 2) {
                            returnsOnlyNull.set(true);
                        }
                        lastOpcode = opcode;
                    }
                };
            }
        }, org.objectweb.asm.ClassReader.SKIP_DEBUG | org.objectweb.asm.ClassReader.SKIP_FRAMES);

        assertTrue(seenGetTicker.get(), "ComputerBlock must override getTicker");
        assertTrue(returnsOnlyNull.get(), "ComputerBlock.getTicker must unconditionally return null");
    }

    @Test
    void peripheralBusNotifiesSubmitListenerOutsideLock() {
        PeripheralBus bus = new PeripheralBus();
        AtomicInteger notifications = new AtomicInteger();
        bus.setOnSubmitListener(() -> {
            // Re-entrant read verifies bus lock is not held during listener callback
            assertNotNull(bus.pendingRequest());
            notifications.incrementAndGet();
        });

        boolean submitted = bus.submit(PeripheralBus.Operation.CALL, 1, 0x42D, 0, 0, "");
        assertTrue(submitted);
        assertEquals(PeripheralBus.PENDING, bus.status());
        assertEquals(1, notifications.get());
    }
}
