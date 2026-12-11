package games.jvrcruz.siliconcraft;

import games.jvrcruz.siliconcraft.vm.BinaryBytecode;
import games.jvrcruz.siliconcraft.vm.VirtualCpu;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test harness invoking the standalone external Rust compiler ({@code compiler/target/release/scc})
 * to assemble or compile test programs after removing the mod's built-in compiler tools.
 */
public final class TestScc {
    private TestScc() {}

    public record CompileResult(
            boolean success,
            byte[] bytecode,
            byte[] scPackage,
            Set<String> requiredInstructions,
            List<String> assembly,
            List<String> errors
    ) {}

    private static final Map<String, CompileResult> ASM_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, CompileResult> N2_CACHE = new ConcurrentHashMap<>();

    public static Path findSccBinary() {
        Path compilerDir = Path.of("compiler").toAbsolutePath().normalize();
        Path win = compilerDir.resolve("target/release/scc.exe");
        if (Files.isExecutable(win)) {
            return win;
        }
        Path unix = compilerDir.resolve("target/release/scc");
        if (Files.isExecutable(unix)) {
            return unix;
        }
        throw new IllegalStateException(
                "Expected release scc binary under " + compilerDir.resolve("target/release")
                        + " (run `cargo build --release --manifest-path compiler/Cargo.toml`)"
        );
    }

    public static CompileResult assemble(List<String> lines) {
        return assemble(String.join("\n", lines));
    }

    public static CompileResult assemble(String source) {
        return ASM_CACHE.computeIfAbsent(source, key -> assembleUncached(key, null));
    }

    public static CompileResult assembleFile(Path file) throws IOException {
        Path abs = file.toAbsolutePath().normalize();
        return assembleUncached(Files.readString(abs, StandardCharsets.UTF_8), abs.getParent());
    }

    public static CompileResult compileN2(String source) {
        return N2_CACHE.computeIfAbsent(source, key -> compileN2Uncached(key, null));
    }

    public static CompileResult compileN2File(Path file) throws IOException {
        Path abs = file.toAbsolutePath().normalize();
        return compileN2Uncached(Files.readString(abs, StandardCharsets.UTF_8), abs.getParent());
    }

    public static CompileResult compileN2Project(Path projectDir, String entrypoint) {
        return runScc(null, projectDir.toAbsolutePath().normalize(), entrypoint);
    }

    public static CompileResult compileN2Project(Map<String, List<String>> files, String entrypoint) {
        try {
            Path tmpDir = Files.createTempDirectory("sc-test-n2proj-");
            try {
                for (var entry : files.entrySet()) {
                    Path target = tmpDir.resolve(entry.getKey()).normalize();
                    Files.createDirectories(target.getParent());
                    Files.writeString(target, String.join("\n", entry.getValue()) + "\n", StandardCharsets.UTF_8);
                }
                return runScc(null, tmpDir, entrypoint);
            } finally {
                deleteRecursively(tmpDir);
            }
        } catch (IOException e) {
            return new CompileResult(false, new byte[0], new byte[0], Set.of(), List.of(), List.of(e.getMessage()));
        }
    }

    public static void configureCpu(
            VirtualCpu cpu,
            Set<String> instructions,
            int ramSize,
            List<String> assemblyLines,
            boolean hasNvme,
            int storageSize
    ) {
        CompileResult res = assemble(assemblyLines);
        assertTrue(res.success(), () -> "scc assemble failed: " + res.errors());
        cpu.configure(instructions, ramSize, res.bytecode(), hasNvme, storageSize);
    }

    public static void setDriveProgram(VirtualCpu cpu, int drive, List<String> assemblyLines) {
        CompileResult res = assemble(assemblyLines);
        assertTrue(res.success(), () -> "scc assemble failed: " + res.errors());
        cpu.setDriveBinary(drive, res.bytecode());
    }

    private static CompileResult assembleUncached(String source, Path includeDir) {
        try {
            Path tmpDir = Files.createTempDirectory("sc-test-asm-");
            try {
                Path srcFile = tmpDir.resolve("input.asm");
                Files.writeString(srcFile, source + "\n", StandardCharsets.UTF_8);
                return runScc("asm", srcFile, includeDir, null);
            } finally {
                deleteRecursively(tmpDir);
            }
        } catch (IOException e) {
            return new CompileResult(false, new byte[0], new byte[0], Set.of(), List.of(), List.of(e.getMessage()));
        }
    }

    private static CompileResult compileN2Uncached(String source, Path includeDir) {
        try {
            Path tmpDir = Files.createTempDirectory("sc-test-n2-");
            try {
                Path srcFile = tmpDir.resolve("input.n2");
                Files.writeString(srcFile, source + "\n", StandardCharsets.UTF_8);
                return runScc("n2", srcFile, includeDir, null);
            } finally {
                deleteRecursively(tmpDir);
            }
        } catch (IOException e) {
            return new CompileResult(false, new byte[0], new byte[0], Set.of(), List.of(), List.of(e.getMessage()));
        }
    }

    private static CompileResult runScc(String mode, Path inputPath, String entrypoint) {
        return runScc(mode, inputPath, null, entrypoint);
    }

    private static CompileResult runScc(String mode, Path inputPath, Path includeDir, String entrypoint) {
        try {
            Path outDir = Files.createTempDirectory("sc-test-out-");
            try {
                Path asmOut = outDir.resolve("out.asm");
                Path bcOut = outDir.resolve("out.o");
                Path scOut = outDir.resolve("out.sc");

                List<String> cmd = new ArrayList<>();
                cmd.add(findSccBinary().toString());
                if ("asm".equals(mode)) {
                    cmd.add("asm");
                }
                cmd.add(inputPath.toString());
                if (entrypoint != null && !entrypoint.isBlank()) {
                    cmd.add("--entry");
                    cmd.add(entrypoint);
                }
                if (includeDir != null) {
                    cmd.add("-I");
                    cmd.add(includeDir.toString());
                }
                cmd.add("--emit-asm");
                cmd.add(asmOut.toString());
                cmd.add("--emit-bytecode");
                cmd.add(bcOut.toString());
                cmd.add("-o");
                cmd.add(scOut.toString());
                cmd.add("-q");

                Process proc = new ProcessBuilder(cmd)
                        .directory(includeDir != null ? includeDir.toFile() : null)
                        .redirectErrorStream(true)
                        .start();
                String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                int exit = proc.waitFor();
                if (exit != 0) {
                    List<String> errors = output.isBlank()
                            ? List.of("scc exited with code " + exit)
                            : Arrays.stream(output.split("\\R"))
                                    .map(String::trim)
                                    .filter(s -> !s.isEmpty())
                                    .toList();
                    return new CompileResult(false, new byte[0], new byte[0], Set.of(), List.of(), errors);
                }

                byte[] bytecode = Files.exists(bcOut) ? Files.readAllBytes(bcOut) : new byte[0];
                byte[] scBytes = Files.exists(scOut) ? Files.readAllBytes(scOut) : new byte[0];
                List<String> asm = Files.exists(asmOut) ? Files.readAllLines(asmOut, StandardCharsets.UTF_8) : List.of();
                Set<String> required = bytecode.length > 0 ? BinaryBytecode.getRequiredInstructions(bytecode) : Set.of();
                return new CompileResult(true, bytecode, scBytes, required, asm, List.of());
            } finally {
                deleteRecursively(outDir);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CompileResult(false, new byte[0], new byte[0], Set.of(), List.of(), List.of(e.getMessage()));
        } catch (IOException e) {
            return new CompileResult(false, new byte[0], new byte[0], Set.of(), List.of(), List.of(e.getMessage()));
        }
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }
}
