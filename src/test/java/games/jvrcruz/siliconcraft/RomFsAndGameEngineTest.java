package games.jvrcruz.siliconcraft;

import games.jvrcruz.siliconcraft.compiler.Assembler;
import games.jvrcruz.siliconcraft.compiler.InstructionValidator;
import games.jvrcruz.siliconcraft.compiler.n2.N2Compiler;
import games.jvrcruz.siliconcraft.data.RomFs;
import games.jvrcruz.siliconcraft.data.ScProjectFile;
import games.jvrcruz.siliconcraft.vm.VirtualCpu;
import games.jvrcruz.siliconcraft.vm.VirtualGameEngine;
import games.jvrcruz.siliconcraft.vm.GameAssetFormats;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RomFsAndGameEngineTest {

    @Test
    void romfsEncodeDecodeNormalizationAndValidation() {
        Map<String, byte[]> files = new LinkedHashMap<>();
        files.put("z\\sub\\data.bin", new byte[]{0x10, 0x20, 0x30, 0x40});
        files.put("/assets//hero.txt", "HERO!".getBytes(StandardCharsets.UTF_8));

        byte[] encoded = RomFs.encode(files);
        assertTrue(RomFs.isRomFs(encoded));

        RomFs decoded = RomFs.decode(encoded);
        assertEquals(2, decoded.count());
        // Sorted lexicographically: "assets/hero.txt" < "z/sub/data.bin"
        assertEquals("assets/hero.txt", decoded.name(0));
        assertEquals("z/sub/data.bin", decoded.name(1));

        int hHero = decoded.open("assets/hero.txt");
        int hBin = decoded.open("z/sub/data.bin");
        assertTrue(hHero >= 1);
        assertTrue(hBin >= 1);
        assertNotEquals(hHero, hBin);
        assertEquals(5, decoded.size(hHero));
        assertEquals(4, decoded.size(hBin));
        assertEquals(-1, decoded.open("missing.txt"));
        assertArrayEquals("HERO!".getBytes(StandardCharsets.UTF_8), decoded.getByHandle(hHero).data());

        assertThrows(IllegalArgumentException.class, () -> RomFs.normalizePath("../escape.txt"));
        assertThrows(IllegalArgumentException.class, () -> RomFs.normalizePath(""));
        assertThrows(IllegalArgumentException.class, () -> RomFs.normalizePath("/"));
        assertThrows(IllegalArgumentException.class, () -> RomFs.decode(new byte[]{'B', 'A', 'D', '!', 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0}));
    }

    @Test
    void scProjectFileWithRomfsRoundtrip() {
        var assembled = Assembler.assemble(List.of("RFSCOUNT A", "OUT A", "HLT"));
        assertTrue(assembled.success(), assembled.errors().toString());

        byte[] romfs = RomFs.encode(Map.of(
                "assets/info.txt", "hello romfs".getBytes(StandardCharsets.UTF_8),
                "assets/raw.bin", new byte[]{1, 2, 3, 4}
        ));

        byte[] scBytes = ScProjectFile.buildBytes(
                "romfs_pkg",
                "N2",
                "n2",
                assembled.bytecode(),
                List.copyOf(assembled.requiredInstructions()),
                true,
                romfs
        );

        ScProjectFile.Manifest manifest = ScProjectFile.parseManifest(scBytes);
        assertEquals(4, manifest.sections().size());
        assertEquals(ScProjectFile.SECTION_MANIFEST, manifest.sections().get(0).id());
        assertEquals(ScProjectFile.SECTION_METADATA, manifest.sections().get(1).id());
        assertEquals(ScProjectFile.SECTION_PROGRAM, manifest.sections().get(2).id());
        assertEquals(ScProjectFile.SECTION_ROMFS, manifest.sections().get(3).id());
        assertNotEquals(0, manifest.flags() & ScProjectFile.FLAG_HAS_ROMFS);

        ScProjectFile.ParsedProject parsed = ScProjectFile.parseBytes(scBytes, null);
        assertTrue(parsed.hasRomfs());
        assertArrayEquals(romfs, parsed.romfs());
        assertArrayEquals(romfs, parsed.toProgramEntry().romfs());

        // Without metadata section: 3 sections (manifest, program, romfs)
        byte[] stripped = ScProjectFile.buildBytes(
                "stripped_romfs",
                "ASM",
                "asm",
                assembled.bytecode(),
                List.copyOf(assembled.requiredInstructions()),
                false,
                romfs
        );
        ScProjectFile.Manifest strippedManifest = ScProjectFile.parseManifest(stripped);
        assertEquals(3, strippedManifest.sections().size());
        assertEquals(ScProjectFile.SECTION_ROMFS, strippedManifest.sections().get(2).id());
        assertArrayEquals(romfs, ScProjectFile.parseBytes(stripped, "x.sc").romfs());
    }

    @Test
    void cpuRomfsOpcodesAndSexecSwitching() {
        byte[] biosRomfs = RomFs.encode(Map.of(
                "boot/banner.txt", "BIOS!".getBytes(StandardCharsets.UTF_8),
                "boot/bytes.bin", new byte[]{0x11, 0x22, 0x33, (byte) 0x84, 0x55}
        ));

        var childAsm = Assembler.assemble(List.of(
                "RFSCOUNT A",
                "OUT A",
                "RFSNAME B, 600, 0, 32",
                "RFSOPEN C, 600",
                "RFSSIZE D, C",
                "OUT D",
                "HLT"
        ));
        assertTrue(childAsm.success(), childAsm.errors().toString());

        byte[] childRomfs = RomFs.encode(Map.of("game/level.dat", new byte[19]));
        byte[] childSc = ScProjectFile.buildBytes(
                "child_game",
                "ASM",
                "asm",
                childAsm.bytecode(),
                List.copyOf(childAsm.requiredInstructions()),
                true,
                childRomfs
        );

        var biosAsm = Assembler.assemble(List.of(
                "RFSCOUNT A",
                "MOV [100], A",
                "RFSNAME B, 0, 0, 0",
                "MOV [101], B",
                "RFSNAME B, 200, 0, 32",
                "MOV [102], B",
                "RFSOPEN C, 200",
                "MOV [103], C",
                "RFSSIZE D, C",
                "MOV [104], D",
                "RFSREAD A, 300, C, 0, 16, 0",
                "MOV [105], A",
                // Probe second file packed (4 LE bytes per word)
                "RFSNAME B, 240, 1, 32",
                "RFSOPEN C, 240",
                "RFSREAD A, 400, C, 0, 5, 1",
                "MOV [106], A",
                // Missing file
                "RFSOPEN A, 900",
                "MOV [107], A",
                // Chainload child package from drive 1
                "SEXEC 1",
                "HLT"
        ));
        assertTrue(biosAsm.success(), biosAsm.errors().toString());

        VirtualCpu cpu = new VirtualCpu();
        cpu.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 2048, biosAsm.bytecode(), false, 0);
        cpu.loadBinaryImage(biosAsm.bytecode(), biosRomfs);
        cpu.setDriveCapacity(1, 64 * 1024);
        cpu.setStorageDrive(1, childSc);
        cpu.powerOn();
        cpu.tick(200);

        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        int[] ram = cpu.getRam();
        assertEquals(2, ram[100]); // RFSCOUNT
        assertEquals("boot/banner.txt".length(), ram[101]); // capacity == 0 query
        assertEquals("boot/banner.txt".length(), ram[102]);
        assertEquals(1, ram[103]); // handle 1
        assertEquals(5, ram[104]); // size 5
        assertEquals(5, ram[105]); // unpacked bytes read
        assertEquals('B', ram[300]);
        assertEquals('!', ram[304]);

        assertEquals(5, ram[106]); // packed read
        assertEquals(0x84332211, ram[400]);
        assertEquals(0x55, ram[401]);
        assertEquals(-1, ram[107]); // missing file

        // SEXEC 1 switched active romfs to childRomfs (1 entry, 19 bytes)
        assertEquals(List.of("1", "19", "[EXECUTION HALTED]"), cpu.getTerminalOutput());

        // Reset preserves activeRomfs for the chainloaded program; reloading BIOS image restores BIOS romfs
        cpu.reset();
        assertEquals(1, RomFs.decode(cpu.getActiveRomfs()).count());
        cpu.loadBinaryImage(biosAsm.bytecode(), biosRomfs);
        assertEquals(2, RomFs.decode(cpu.getActiveRomfs()).count());
    }

    @Test
    void gameEngineSprites2DPhysics3DRenderAndGpuPresentation() throws Exception {
        byte[] textureBytes = createNativeSpriteSheet32x16();
        byte[] rawTextureBytes = createNativeSprite4x4(0xFFFF4422);
        byte[] meshBytes = java.nio.file.Files.readAllBytes(formatFixtures().resolve("crate.scmesh"));

        VirtualGameEngine engine = new VirtualGameEngine();
        int textureId = engine.loadSpriteFromBytes(textureBytes);
        assertTrue(textureId > 0);
        assertEquals(2, engine.sliceSprite(textureId, 16, 16));
        assertEquals(32, engine.querySprite(textureId, 1));
        assertEquals(16, engine.querySprite(textureId, 2));
        assertEquals(2, engine.querySprite(textureId, 3));
        assertEquals(16, engine.querySprite(textureId, 4));
        assertEquals(16, engine.querySprite(textureId, 5));

        int rawTextureId = engine.loadSpriteFromBytes(rawTextureBytes);
        assertTrue(rawTextureId > 0);
        assertEquals(4, engine.querySprite(rawTextureId, 1));

        // 2D physics: falling player lands on solid ground
        int ground = engine.spawn2DRect(0, 400, 960, 40, 0xFF226633, "solid");
        engine.set2DBody(ground, 1, 0, 0, 0);
        int hero = engine.spawn2DSprite(100, 340, textureId, 32, 32, "hero");
        engine.set2DBody(hero, 1, 1000, 0, 0);
        engine.set2DGravity(1200);
        for (int i = 0; i < 30; i++) {
            engine.step2D(16);
        }
        assertEquals(1, engine.get2DProp(hero, 7)); // grounded
        assertEquals(368, engine.get2DProp(hero, 2)); // 400 - 32

        // 3D render + transparent 2D overlay + opaque white clear check
        int cube = engine.loadNativeMesh(meshBytes, 1500, 0xFF33AAFF);
        assertTrue(cube > 0);
        engine.set3DRot(cube, 20, 35, 0);
        int tris = engine.render3D(0xFF102030);
        assertTrue(tris > 0);
        int backdropIdx = 10 * VirtualGameEngine.WIDTH + 10;
        int centerIdx = (VirtualGameEngine.HEIGHT / 2) * VirtualGameEngine.WIDTH + (VirtualGameEngine.WIDTH / 2);
        assertEquals(0xFF102030, engine.getCanvas()[backdropIdx]);
        assertNotEquals(0xFF102030, engine.getCanvas()[centerIdx]); // 3D cube shaded center pixel

        // Passing 0 (COLOR_TRANSPARENT) to draw2D preserves 3D canvas
        engine.draw2D(0);
        assertEquals(0xFF102030, engine.getCanvas()[backdropIdx]);
        // Passing 0xFFFFFFFF (COLOR_WHITE) clears background to white
        engine.draw2D(0xFFFFFFFF);
        assertEquals(0xFFFFFFFF, engine.getCanvas()[backdropIdx]);

        // GPU presentation via GFRAME FLIP when VirtualGpu is installed
        var gpuAsm = Assembler.assemble(List.of(
                "GFRAME A, 1, 0xFF224466",
                "GFRAME A, 2, 20, 20, 40, 40, 0xFFFF0000",
                "GFRAME A, 6",
                "HLT"
        ));
        assertTrue(gpuAsm.success(), gpuAsm.errors().toString());
        VirtualCpu cpu = new VirtualCpu();
        cpu.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 512, gpuAsm.bytecode(), false, 0);
        cpu.configureGpu(true, "GPU", 64 * 1024, 2);
        cpu.powerOn();
        for (int i = 0; i < 64 && cpu.getState() == VirtualCpu.State.RUNNING; i++) cpu.tick(100);
        assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
        assertEquals(1, cpu.getDisplayMode());
        int[] gpuFront = cpu.getGpu().getFrontBuffer();
        assertEquals(0xFF224466, gpuFront[0]);
        assertEquals(0xFFFF0000, gpuFront[25 * VirtualCpu.FB_WIDTH + 25]);
    }

    @Test
    void n2GameLibraryCompilesAndExecutesInInterpreterAndJit() throws Exception {
        byte[] textureBytes = createNativeSpriteSheet32x16();
        byte[] meshBytes = java.nio.file.Files.readAllBytes(formatFixtures().resolve("crate.scmesh"));

        byte[] romfs = RomFs.encode(Map.of(
                "assets/hero.sctex", textureBytes,
                "assets/crate.scmesh", meshBytes,
                "assets/level.txt", "LEVEL 1".getBytes(StandardCharsets.UTF_8)
        ));

        String n2Source = """
                import <std>
                import <Game>

                func main()
                    local cnt = romfs_count()
                    println(cnt)
                    local h = romfs_open("assets/level.txt")
                    println(romfs_size(h))
                    println(romfs_read_text(h, 0, 16))

                    local sid = sprite_load("assets/hero.sctex")
                    local frames = sprite_slice(sid, 16, 16)
                    println(frames)
                    println(sprite_width(sid))

                    g3d_cam_pos(0, 1000, 4000)
                    g3d_cam_look(0, 0, 0)
                    local obj = g3d_load_model("assets/crate.scmesh", 1400, 0xFF33AAFF)
                    g3d_rot(obj, 20, 35, 0)

                    k2d_gravity(1000)
                    local floor = k2d_rect(0, 480, GAME_WIDTH, 60, 0xFF224422, "solid")
                    k2d_body(floor, 1, 0, 0, 0)
                    local p = k2d_sprite(40, 420, sid, 32, 32, "player")
                    k2d_body(p, 1, 1000, 0, 0)

                    local i = 0
                    while i < 15 do
                        local dt = game_begin(60)
                        if dt < 1 then
                            println(0)
                        end
                        k2d_step(32)
                        i = i + 1
                    end
                    println(k2d_grounded(p))
                    println(game_sin(90))
                    println(game_atan2(1, 0))

                    g3d_render(0xFF101828)
                    k2d_draw(COLOR_TRANSPARENT)
                    game_text(20, 20, "OK", COLOR_WHITE, 2)
                    game_flip()
                end
                """;

        var compiled = N2Compiler.compile(n2Source);
        assertTrue(compiled.success(), compiled.errors().toString());
        var assembled = Assembler.assemble(compiled.assembly());
        assertTrue(assembled.success(), assembled.errors().toString());

        for (boolean jit : List.of(false, true)) {
            VirtualCpu cpu = new VirtualCpu();
            cpu.setJitEnabled(jit);
            cpu.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 65536, assembled.bytecode(), false, 0);
            cpu.loadBinaryImage(assembled.bytecode(), romfs);
            cpu.powerOn();
            var frameClock = new java.util.concurrent.atomic.AtomicLong();
            cpu.setFrameTimeSupplier(frameClock::get);
            for (int t = 0; t < 20 && cpu.getState() == VirtualCpu.State.RUNNING; t++) {
                frameClock.addAndGet(20_000_000L);
                cpu.tick(10_000);
            }

            assertEquals(VirtualCpu.State.HALTED, cpu.getState(), "JIT=" + jit + " err=" + cpu.getErrorMessage());
            assertEquals(List.of("3", "7", "LEVEL 1", "2", "32", "1", "1000", "90", "[EXECUTION HALTED]"), cpu.getTerminalOutput());
            assertEquals(1, cpu.getDisplayMode());
            int[] fb = new int[VirtualCpu.FB_WIDTH * VirtualCpu.FB_HEIGHT];
            cpu.snapshotActiveDisplay(fb);
            assertEquals(0xFF101828, fb[0]); // 3D background preserved by k2d_draw(COLOR_TRANSPARENT)
            // Text "OK" drawn at (20, 20) in white
            assertEquals(0xFFFFFFFF, fb[20 * VirtualCpu.FB_WIDTH + 22]);
        }

        // Verify Assembly doc example romfs-game.asm executes cleanly against bundled romfs
        var docAsm = Assembler.assemble(java.nio.file.Files.readAllLines(
                DocumentationChapterExamplesTest.latestDocsDir().resolve("assembly/examples/romfs-game.asm")));
        assertTrue(docAsm.success(), docAsm.errors().toString());
        VirtualCpu asmCpu = new VirtualCpu();
        asmCpu.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 65536, docAsm.bytecode(), false, 0);
        asmCpu.loadBinaryImage(docAsm.bytecode(), RomFs.encode(Map.of(
                "assets/hero.png", textureBytes, "assets/crate.obj", meshBytes,
                "assets/level.txt", "LEVEL 1".getBytes(StandardCharsets.UTF_8))));
        asmCpu.powerOn();
        var asmClock = new java.util.concurrent.atomic.AtomicLong();
        asmCpu.setFrameTimeSupplier(asmClock::get);
        for (int i = 0; i < 64 && asmCpu.getState() == VirtualCpu.State.RUNNING; i++) {
            asmClock.addAndGet(20_000_000L);
            asmCpu.tick(500);
        }
        assertEquals(VirtualCpu.State.HALTED, asmCpu.getState(), asmCpu.getErrorMessage());
        assertEquals(1, asmCpu.getDisplayMode());
    }

    @Test
    void gameRuntimeRejectsExternalImagesObjAndLegacySpriteContainers() throws Exception {
        VirtualGameEngine engine = new VirtualGameEngine();
        assertEquals(-1, engine.loadSpriteFromBytes(java.nio.file.Files.readAllBytes(formatFixtures().resolve("hero.png"))));
        assertEquals(-1, engine.loadNativeMesh(java.nio.file.Files.readAllBytes(formatFixtures().resolve("crate.obj")), 1000, 0xffffffff));
        assertEquals(-1, engine.loadSpriteFromBytes(new byte[]{'S', 'C', 'S', 'P', 1, 0, 0, 0}));
    }

    private static java.nio.file.Path formatFixtures() {
        return java.nio.file.Path.of("engine/game/formatmaster/tests/fixtures");
    }

    private static byte[] createNativeSpriteSheet32x16() throws Exception {
        return java.nio.file.Files.readAllBytes(formatFixtures().resolve("hero.sctex"));
    }

    private static byte[] createNativeSprite4x4(int color) {
        ByteBuffer bb = ByteBuffer.allocate(32 + 16 * 4).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(GameAssetFormats.TEXTURE_MAGIC);
        bb.putShort((short) 1);
        bb.putShort((short) 32);
        bb.putInt(4);
        bb.putInt(4);
        bb.putInt(4);
        bb.putInt(4);
        bb.putInt(1);
        bb.putInt(0);
        for (int i = 0; i < 16; i++) {
            bb.putInt(color);
        }
        return bb.array();
    }
}
