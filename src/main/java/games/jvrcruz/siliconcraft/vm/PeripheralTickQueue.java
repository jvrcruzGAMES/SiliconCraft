package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.Siliconcraft;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Bounded per-tick execution queue for operations that require the Minecraft server tick
 * (such as {@code Level}/block/world peripheral operations).
 *
 * <p>Operations are polled up-front per tick (so excess work and multi-tick continuations
 * re-enqueued during execution wait cleanly for the next server tick) and bounded by both
 * operation count and wall-clock time budget so server TPS is never stalled.</p>
 */
public final class PeripheralTickQueue {
    public static final int DEFAULT_MAX_OPS_PER_TICK = 64;
    public static final long DEFAULT_MAX_TICK_NANOS = 5_000_000L;

    private static final ConcurrentLinkedQueue<Runnable> QUEUE = new ConcurrentLinkedQueue<>();

    private PeripheralTickQueue() {}

    /**
     * Enqueues a server-tick operation to be executed and cleared on the next server tick.
     */
    public static void enqueue(Runnable operation) {
        if (operation != null) {
            QUEUE.offer(operation);
        }
    }

    /**
     * Drains and executes queued operations for this server tick using the default caps.
     *
     * @return Number of operations executed during this tick.
     */
    public static int drainAndExecute() {
        return drainAndExecute(DEFAULT_MAX_OPS_PER_TICK, DEFAULT_MAX_TICK_NANOS);
    }

    /**
     * Polls up to {@code maxOpsPerTick} operations from the queue, executes them within
     * {@code maxTickNanos}, and re-queues any remaining polled items if the time budget expires.
     *
     * @param maxOpsPerTick Maximum number of operations to run in a single server tick.
     * @param maxTickNanos  Wall-clock time budget in nanoseconds (<= 0 disables the time cap).
     * @return Number of operations executed during this tick.
     */
    public static int drainAndExecute(int maxOpsPerTick, long maxTickNanos) {
        if (QUEUE.isEmpty()) {
            return 0;
        }

        int cap = Math.max(1, maxOpsPerTick);
        List<Runnable> batch = new ArrayList<>(Math.min(cap, 64));
        for (int i = 0; i < cap; i++) {
            Runnable op = QUEUE.poll();
            if (op == null) {
                break;
            }
            batch.add(op);
        }

        if (batch.isEmpty()) {
            return 0;
        }

        long startNanos = maxTickNanos > 0L ? System.nanoTime() : 0L;
        int executed = 0;
        for (int i = 0; i < batch.size(); i++) {
            if (maxTickNanos > 0L && i > 0 && (System.nanoTime() - startNanos) >= maxTickNanos) {
                for (int j = i; j < batch.size(); j++) {
                    QUEUE.offer(batch.get(j));
                }
                break;
            }
            Runnable op = batch.get(i);
            try {
                op.run();
            } catch (Throwable t) {
                Siliconcraft.LOGGER.error("Unhandled exception in PeripheralTickQueue operation", t);
            }
            executed++;
        }
        return executed;
    }

    /**
     * Clears all pending operations (used on server stop or shutdown).
     */
    public static void clear() {
        QUEUE.clear();
    }

    /**
     * @return Approximate number of operations currently waiting in the queue.
     */
    public static int pendingCount() {
        return QUEUE.size();
    }
}
