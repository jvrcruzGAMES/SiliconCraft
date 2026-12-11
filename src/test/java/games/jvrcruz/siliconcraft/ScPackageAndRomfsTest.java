package games.jvrcruz.siliconcraft;

import games.jvrcruz.siliconcraft.data.ScPackageFile;
import games.jvrcruz.siliconcraft.data.ScProjectFile;
import games.jvrcruz.siliconcraft.vm.InstructionSet;
import games.jvrcruz.siliconcraft.vm.VirtualCpu;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

public class ScPackageAndRomfsTest {

    private static byte[] gzipRaw(byte[] data) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
            gzip.write(data);
        }
        return baos.toByteArray();
    }

    @Test
    void scPackageContainerAndRomfsRoundtripAndValidation() throws Exception {
        var mainRes = TestScc.compileN2("""
                import <std>
                func main()
                    print("hello-exefs")
                end
                """);
        assertTrue(mainRes.success(), mainRes.errors().toString());

        byte[] mainSc = ScProjectFile.buildBytes(
                "main.sc",
                "N2",
                "n2",
                mainRes.bytecode(),
                List.copyOf(mainRes.requiredInstructions())
        );

        Map<String, byte[]> romfsMap = new LinkedHashMap<>();
        romfsMap.put("z.txt", "last".getBytes(StandardCharsets.UTF_8));
        romfsMap.put("/dir\\a.txt", "first".getBytes(StandardCharsets.UTF_8));
        byte[] pkgBytes = ScPackageFile.buildBytes(
                "my_bundle",
                "Bundle Title",
                "0.2.0",
                "SiliconDev",
                mainSc,
                romfsMap
        );

        assertTrue(ScPackageFile.isScpPackage(pkgBytes));
        byte[] compressed = gzipRaw(pkgBytes);
        assertTrue(ScPackageFile.isScpPackage(compressed));

        ScPackageFile.ParsedPackage parsed = ScPackageFile.parseBytes(compressed, "override.scp");
        assertEquals("override.scp", parsed.name());
        assertEquals("Bundle Title", parsed.metadata().title());
        assertEquals("0.2.0", parsed.metadata().appVersion());
        assertEquals("SiliconDev", parsed.metadata().author());
        assertEquals("N2", parsed.archName());
        assertArrayEquals(mainRes.bytecode(), parsed.bytecode());
        assertEquals(2, parsed.romfsSummary().fileCount());
        // Unsigned UTF-8 lexicographical sort places "dir/a.txt" before "z.txt"
        assertEquals("dir/a.txt", parsed.romfsSummary().entries().get(0).path());
        assertEquals("z.txt", parsed.romfsSummary().entries().get(1).path());

        assertThrows(IllegalArgumentException.class, () -> ScPackageFile.normalizeFsPath("../secret.txt"));
        assertThrows(IllegalArgumentException.class, () -> ScPackageFile.buildRomfs(Map.of(
                "a/b.txt", new byte[]{1},
                "/a\\b.txt", new byte[]{2}
        )));
    }

    @Test
    void pureN2RomfsLibraryExecutesOnBothInterpreterAndJit() {
        String n2Src = """
                import <std>
                import <RomFS>

                func main()
                    write("count=")
                    print(romfs_count())
                    write("has_hello=")
                    print(romfs_exists("/hello.txt"))
                    write("has_dir=")
                    print(romfs_exists("/assets\\\\sub/../lines.txt"))
                    write("has_missing=")
                    print(romfs_exists("missing.txt"))
                    write("first=")
                    print(romfs_name(0))
                    write("hello_sz=")
                    print(romfs_file_size("hello.txt"))

                    local full_txt = romfs_read_all_text("hello.txt")
                    print(full_txt)

                    local blob = romfs_read_all_bytes("data/blob.bin")
                    write("blob=")
                    write(blob.len())
                    write(":")
                    write(blob[0])
                    write(",")
                    write(blob[1])
                    write(",")
                    print(blob[2])

                    local f = romfs_open("assets/lines.txt")
                    write("open=")
                    print(f != 0)
                    write("sz=")
                    print(romfs_size(f))
                    write("l1=")
                    print(romfs_read_line(f))
                    write("l2=")
                    print(romfs_read_line(f))
                    write("eof=")
                    print(romfs_eof(f))

                    romfs_seek(f, 0, ROMFS_SEEK_SET)
                    write("b0=")
                    print(romfs_read_byte(f))
                    romfs_seek(f, 2, ROMFS_SEEK_CUR)
                    write("tell=")
                    print(romfs_tell(f))
                    romfs_seek(f, -2, ROMFS_SEEK_END)
                    write("tail=")
                    print(romfs_read_text(f))

                    romfs_seek(f, 0, ROMFS_SEEK_SET)
                    local nread = romfs_read_bytes(f, 50000, 3)
                    write("rb=")
                    print(nread)

                    romfs_seek(f, 0, ROMFS_SEEK_SET)
                    local lst = romfs_read_list(f, 2)
                    write("rl=")
                    write(lst.len())
                    write(":")
                    write(lst[0])
                    write(",")
                    print(lst[1])

                    write("close=")
                    print(romfs_close(f))
                    write("after_close=")
                    print(romfs_size(f))
                end
                """;

        var compiled = TestScc.compileN2(n2Src);
        assertTrue(compiled.success(), compiled.errors().toString());

        assertTrue(compiled.requiredInstructions().contains("RSIZE"));
        assertTrue(compiled.requiredInstructions().contains("RREAD"));
        assertTrue(compiled.requiredInstructions().contains("RBLKR"));

        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("hello.txt", "HiRom!".getBytes(StandardCharsets.UTF_8));
        files.put("assets/lines.txt", "AB\r\nCD".getBytes(StandardCharsets.UTF_8));
        files.put("data/blob.bin", new byte[]{10, 20, (byte) 200});
        byte[] romfs = ScPackageFile.buildRomfs(files);

        List<String> expectedOutput = List.of(
                "count=3",
                "has_hello=1",
                "has_dir=1",
                "has_missing=0",
                "first=assets/lines.txt",
                "hello_sz=6",
                "HiRom!",
                "blob=3:10,20,200",
                "open=1",
                "sz=6",
                "l1=AB",
                "l2=CD",
                "eof=1",
                "b0=65",
                "tell=3",
                "tail=CD",
                "rb=3",
                "rl=2:65,66",
                "close=1",
                "after_close=-1",
                "[EXECUTION HALTED]"
        );

        for (boolean jit : new boolean[]{false, true}) {
            VirtualCpu cpu = new VirtualCpu();
            cpu.setJitEnabled(jit);
            cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 131072, compiled.bytecode(), false, 0, romfs);
            cpu.powerOn();
            cpu.tick(200_000, 2_000_000_000L);
            assertEquals(VirtualCpu.State.HALTED, cpu.getState(),
                    "jit=" + jit + " error=" + cpu.getErrorMessage());
            assertEquals(expectedOutput, cpu.getTerminalOutput(), "jit=" + jit);
            assertEquals(65, cpu.getRam()[50000]);
            assertEquals(66, cpu.getRam()[50001]);
            assertEquals(13, cpu.getRam()[50002]);
        }
    }

    @Test
    void sexecLoadsScpPackageRomfsAndResetRestoresBiosRomfs() {
        var childRes = TestScc.compileN2("""
                import <std>
                import <RomFS>
                func main()
                    print(romfs_read_all_text("msg.txt"))
                end
                """);
        assertTrue(childRes.success(), childRes.errors().toString());
        byte[] childSc = ScProjectFile.buildBytes(
                "child.sc",
                "N2",
                "n2",
                childRes.bytecode(),
                List.copyOf(childRes.requiredInstructions())
        );
        byte[] childScp = ScPackageFile.buildBytes(
                "child.scp",
                "Child App",
                "1.0",
                "Test",
                childSc,
                Map.of("msg.txt", "from-drive-scp".getBytes(StandardCharsets.UTF_8))
        );

        var bootAsm = TestScc.assemble(List.of(
                "RSIZE A",
                "OUT A",
                "SEXEC 0",
                "HLT"
        ));
        assertTrue(bootAsm.success(), bootAsm.errors().toString());

        byte[] biosRomfs = ScPackageFile.buildRomfs(Map.of("bios.txt", "abc".getBytes(StandardCharsets.UTF_8)));

        VirtualCpu cpu = new VirtualCpu();
        cpu.configure(InstructionSet.ALL_INSTRUCTIONS_SET, 65536, bootAsm.bytecode(), false, 65536, biosRomfs);
        cpu.setDriveBinary(0, childScp);
        cpu.powerOn();
        cpu.tick(100_000, 2_000_000_000L);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        assertEquals(
                List.of(String.valueOf(biosRomfs.length), "from-drive-scp", "[EXECUTION HALTED]"),
                cpu.getTerminalOutput()
        );
        assertNotEquals(biosRomfs.length, cpu.getActiveRomfs().length);

        cpu.reset();
        assertArrayEquals(biosRomfs, cpu.getActiveRomfs());
    }

    @Test
    void rustScpackBuildsValidScpExecutedInJavaInterpreterAndJit(@TempDir Path tmp) throws Exception {
        Path packagerDir = Path.of("packager").toAbsolutePath().normalize();
        Path releaseBin = Files.isExecutable(packagerDir.resolve("target/release/scpack.exe"))
                ? packagerDir.resolve("target/release/scpack.exe")
                : packagerDir.resolve("target/release/scpack");
        assertTrue(Files.isExecutable(releaseBin),
                "Expected release scpack binary at " + releaseBin + " (run cargo build --release --manifest-path packager/Cargo.toml)");

        Path projDir = tmp.resolve("bundled_app");
        Files.createDirectories(projDir.resolve("src"));
        Files.createDirectories(projDir.resolve("romfs/sub"));

        Files.writeString(projDir.resolve("package.toml"), """
                [package]
                name = "bundled_app.scp"
                title = "Packager Parity"
                version = "0.2.0"
                author = "SiliconCraft"

                [exefs]
                source = "src"
                entry = "main.n2"

                [romfs]
                root = "romfs"
                """);
        Files.writeString(projDir.resolve("src/main.n2"), """
                import <std>
                import <RomFS>
                func main()
                    print(romfs_read_all_text("greeting.txt"))
                    local vals = romfs_read_all_bytes("sub/values.bin")
                    print(vals[0] + vals[1])
                end
                """);
        Files.writeString(projDir.resolve("romfs/greeting.txt"), "Packaged in Rust!");
        Files.write(projDir.resolve("romfs/sub/values.bin"), new byte[]{19, 23});

        Path outScp = tmp.resolve("bundled_app.scp");
        Process proc = new ProcessBuilder(
                releaseBin.toString(),
                projDir.resolve("package.toml").toString(),
                "-o", outScp.toString(),
                "-q"
        ).redirectErrorStream(true).start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, proc.waitFor(), "scpack failed: " + output);

        byte[] scpBytes = Files.readAllBytes(outScp);
        ScPackageFile.ParsedPackage parsed = ScPackageFile.parseBytes(scpBytes, null);
        assertEquals("bundled_app.scp", parsed.name());
        assertEquals("Packager Parity", parsed.metadata().title());
        assertEquals("0.2.0", parsed.metadata().appVersion());
        assertEquals("SiliconCraft", parsed.metadata().author());
        assertEquals("N2", parsed.archName());
        assertEquals(2, parsed.romfsSummary().fileCount());
        assertTrue(parsed.requiredInstructions().contains("RSIZE"));
        assertTrue(parsed.requiredInstructions().contains("RREAD"));
        assertTrue(parsed.requiredInstructions().contains("RBLKR"));

        for (boolean jit : new boolean[]{false, true}) {
            VirtualCpu cpu = new VirtualCpu();
            cpu.setJitEnabled(jit);
            cpu.configure(
                    InstructionSet.ALL_INSTRUCTIONS_SET,
                    65536,
                    parsed.bytecode(),
                    false,
                    0,
                    parsed.romfs()
            );
            cpu.powerOn();
            cpu.tick(100_000, 2_000_000_000L);
            assertEquals(VirtualCpu.State.HALTED, cpu.getState(), "jit=" + jit + " err=" + cpu.getErrorMessage());
            assertEquals(List.of("Packaged in Rust!", "42", "[EXECUTION HALTED]"), cpu.getTerminalOutput());
        }
    }
}
