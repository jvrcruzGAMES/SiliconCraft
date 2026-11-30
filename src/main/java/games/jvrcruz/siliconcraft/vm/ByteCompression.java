package games.jvrcruz.siliconcraft.vm;

import com.github.luben.zstd.ZstdInputStreamNoFinalizer;
import com.github.luben.zstd.ZstdOutputStreamNoFinalizer;
import org.tukaani.xz.LZMA2Options;
import org.tukaani.xz.LZMAInputStream;
import org.tukaani.xz.LZMAOutputStream;

import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.*;

/** Byte codecs shared by native assets and the filesystem-independent Compress library. */
public final class ByteCompression {
    public static final int FIRST_VECTOR = 0x1000;
    public static final int ALGORITHM_COUNT = 5; // Zstd, LZMA-alone, gzip, zlib, raw DEFLATE.
    public static final int MAX_GUEST_BYTES = 16 * 1024 * 1024;
    public static final int INVALID_ARGUMENT = -1;
    public static final int OUTPUT_TOO_SMALL = -2;
    public static final int INVALID_DATA = -3;
    public static final int CANCELLED = -4;
    public static final int BUSY = -5;
    private static final AtomicInteger THREAD_IDS = new AtomicInteger();
    private static ThreadPoolExecutor executor;

    public record Outcome(byte[] bytes, int error) {}
    public record Task(Future<Outcome> future, int destination) {
        public Outcome poll() {
            if (!future.isDone()) return null;
            try { return future.get(); }
            catch (CancellationException e) { return failure(CANCELLED); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return failure(CANCELLED); }
            catch (ExecutionException e) { return failure(INVALID_DATA); }
        }
        public void cancel() { future.cancel(true); }
    }

    private ByteCompression() {}

    public static boolean isService(int vector) {
        return vector >= FIRST_VECTOR && vector < FIRST_VECTOR + ALGORITHM_COUNT * 2;
    }

    private static Outcome failure(int code) { return new Outcome(null, code); }

    /** Called under the CPU execution lock. Only copied bytes cross into service threads. */
    public static Task submit(int vector, int[] ram, int source, int length, int destination, int capacity) {
        if (Thread.currentThread().isInterrupted()) {
            return new Task(CompletableFuture.completedFuture(failure(CANCELLED)), destination);
        }
        if (!isService(vector) || length < 0 || capacity < 0 || length > MAX_GUEST_BYTES || capacity > MAX_GUEST_BYTES
                || source < 0 || destination < 0 || (long) source + length > ram.length
                || (long) destination + capacity > ram.length) {
            return new Task(CompletableFuture.completedFuture(failure(INVALID_ARGUMENT)), destination);
        }
        byte[] input = new byte[length];
        for (int i = 0; i < length; i++) {
            if ((i & 8191) == 0 && Thread.currentThread().isInterrupted()) {
                return new Task(CompletableFuture.completedFuture(failure(CANCELLED)), destination);
            }
            int value = ram[source + i];
            if (value < 0 || value > 255) return new Task(CompletableFuture.completedFuture(failure(INVALID_ARGUMENT)), destination);
            input[i] = (byte) value;
        }
        synchronized (ByteCompression.class) {
            if (executor == null) {
                executor = new ThreadPoolExecutor(2, 2, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8), task -> {
                    Thread thread = new Thread(task, "SiliconCraft-Compress-" + THREAD_IDS.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                });
                executor.allowCoreThreadTimeOut(true);
            }
            try {
                Future<Outcome> future = executor.submit(() -> {
                    try {
                        int service = vector - FIRST_VECTOR;
                        byte[] output = (service & 1) == 0
                                ? compress(service / 2, input, capacity) : decompress(service / 2, input, capacity);
                        return new Outcome(output, 0);
                    } catch (CapacityException e) { return failure(OUTPUT_TOO_SMALL); }
                    catch (InterruptedIOException e) { return failure(CANCELLED); }
                    catch (IOException | RuntimeException e) { return failure(INVALID_DATA); }
                });
                return new Task(future, destination);
            } catch (RejectedExecutionException e) {
                return new Task(CompletableFuture.completedFuture(failure(BUSY)), destination);
            }
        }
    }

    public static synchronized void shutdown() {
        if (executor == null) return;
        for (Runnable task : executor.shutdownNow()) {
            if (task instanceof Future<?> future) future.cancel(false);
        }
        executor = null;
    }

    public static byte[] compress(int algorithm, byte[] input, int capacity) throws IOException {
        LimitedOutput output = new LimitedOutput(capacity);
        Deflater deflater = null;
        try {
            OutputStream codec = switch (algorithm) {
                case 0 -> new ZstdOutputStreamNoFinalizer(output, 3).setChecksum(true);
                case 1 -> new LZMAOutputStream(output, new LZMA2Options(1), (long) input.length);
                case 2 -> new GZIPOutputStream(output);
                case 3, 4 -> {
                    deflater = new Deflater(Deflater.BEST_SPEED, algorithm == 4);
                    yield new DeflaterOutputStream(output, deflater);
                }
                default -> throw new IOException("Unknown compression algorithm");
            };
            try (codec) {
                for (int offset = 0; offset < input.length; offset += 8192) {
                    checkInterrupted();
                    codec.write(input, offset, Math.min(8192, input.length - offset));
                }
            }
            return output.bytes();
        } finally { if (deflater != null) deflater.end(); }
    }

    public static byte[] decompress(int algorithm, byte[] input, int capacity) throws IOException {
        if (input.length == 0) throw new EOFException("Empty compressed stream");
        LimitedOutput output = new LimitedOutput(capacity);
        ByteArrayInputStream source = new ByteArrayInputStream(input);
        Inflater inflater = null;
        try {
            InputStream codec = switch (algorithm) {
                case 0 -> new ZstdInputStreamNoFinalizer(source).setLongMax(26);
                case 1 -> new LZMAInputStream(source, 64 * 1024);
                case 2 -> new GZIPInputStream(source);
                case 3, 4 -> {
                    inflater = new Inflater(algorithm == 4);
                    yield new InflaterInputStream(source, inflater);
                }
                default -> throw new IOException("Unknown compression algorithm");
            };
            try (codec) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = codec.read(buffer)) != -1) {
                    checkInterrupted();
                    output.write(buffer, 0, count);
                }
                if (inflater != null && (!inflater.finished() || inflater.getRemaining() != 0)) {
                    throw new IOException("Incomplete stream or trailing compressed bytes");
                }
            }
            return output.bytes();
        } finally { if (inflater != null) inflater.end(); }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Compression interrupted");
    }

    public static final class CapacityException extends IOException {
        CapacityException() { super("Output capacity exceeded"); }
    }

    private static final class LimitedOutput extends OutputStream {
        private final ByteArrayOutputStream bytes;
        private final int capacity;
        LimitedOutput(int capacity) throws IOException {
            if (capacity < 0 || capacity > 64 * 1024 * 1024) throw new IOException("Invalid output limit");
            this.capacity = capacity;
            this.bytes = new ByteArrayOutputStream(Math.min(capacity, 4096));
        }
        @Override public void write(int value) throws IOException {
            checkInterrupted();
            if (bytes.size() >= capacity) throw new CapacityException();
            bytes.write(value);
        }
        @Override public void write(byte[] input, int offset, int length) throws IOException {
            checkInterrupted();
            if ((long) bytes.size() + length > capacity) throw new CapacityException();
            bytes.write(input, offset, length);
        }
        byte[] bytes() { return bytes.toByteArray(); }
    }
}
