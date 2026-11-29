package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.compiler.Assembler;
import games.jvrcruz.siliconcraft.compiler.InstructionValidator;
import games.jvrcruz.siliconcraft.compiler.n2.N2Compiler;
import games.jvrcruz.siliconcraft.data.RomFs;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class NativeGameAssetsTest {
    private static byte[] fixture(String name) throws Exception {
        return Files.readAllBytes(Path.of("engine/game/formatmaster/tests/fixtures", name));
    }

    private static byte[] setInt(byte[] original, int offset, int value) {
        byte[] result = original.clone();
        ByteBuffer.wrap(result).order(ByteOrder.LITTLE_ENDIAN).putInt(offset, value);
        return result;
    }

    @Test
    void nativeAssetExampleCompilesAndRunsInBothExecutionModes() throws Exception {
        Path project = Path.of("engine/game/examples/native-assets");
        var compiled = N2Compiler.compile(Files.readString(project.resolve("main.n2")));
        assertTrue(compiled.success(), compiled.errors().toString());
        var asm = Assembler.assemble(compiled.assembly());
        assertTrue(asm.success(), asm.errors().toString());
        byte[] romfs = RomFs.encode(Map.of(
                "assets/hero.sctex", Files.readAllBytes(project.resolve("assets/hero.sctex")),
                "assets/crate.scmesh", Files.readAllBytes(project.resolve("assets/crate.scmesh"))));
        for (boolean jit : new boolean[]{false, true}) {
            VirtualCpu cpu = new VirtualCpu();
            cpu.setJitEnabled(jit);
            cpu.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 65536, asm.bytecode(), false, 0);
            cpu.loadBinaryImage(asm.bytecode(), romfs);
            cpu.powerOn();
            AtomicLong clock = new AtomicLong();
            cpu.setFrameTimeSupplier(clock::get);
            for (int i = 0; i < 512 && cpu.getState() == VirtualCpu.State.RUNNING; i++) {
                clock.addAndGet(20_000_000L);
                cpu.tick(100_000, 100_000_000L);
            }
            assertEquals(VirtualCpu.State.HALTED, cpu.getState(), "JIT=" + jit + " " + cpu.getErrorMessage());
            assertEquals(List.of("1", "1", "[EXECUTION HALTED]"), cpu.getTerminalOutput());
            int[] pixels = new int[VirtualGpu.FB_PIXELS];
            cpu.snapshotActiveDisplay(pixels);
            assertEquals(0xffff33cc, pixels[40 * VirtualCpu.FB_WIDTH + 40]);
        }
    }

    @Test
    void rustConverterTextureLoadsFrameMetadataAndPixelsWithoutImageDecoding() throws Exception {
        byte[] raw = fixture("hero.sctex");
        var texture = GameAssetFormats.decodeTexture(raw);
        assertNotNull(texture);
        assertEquals(32, texture.width());
        assertEquals(16, texture.height());
        assertEquals(16, texture.frameWidth());
        assertEquals(16, texture.frameHeight());
        assertEquals(0xff00ccff, texture.pixels()[0]);
        assertEquals(0xffff33cc, texture.pixels()[31]);
        VirtualGameEngine engine = new VirtualGameEngine();
        int id = engine.loadSpriteFromBytes(raw);
        assertTrue(id > 0);
        assertEquals(2, engine.querySprite(id, 3), "Sprite-sheet grid must be applied automatically");
        engine.clear(0xff000000);
        engine.drawSprite(id, 0, 0, 1, 1000, 1000, 0, -1, 0);
        assertEquals(0xffff33cc, engine.getCanvas()[0]);
        assertEquals(0xff000000, engine.getCanvas()[16]);
    }

    @Test
    void rustConverterMeshLoadsSoaGeometryAndRejectsInvalidScaling() throws Exception {
        byte[] raw = fixture("crate.scmesh");
        var mesh = GameAssetFormats.decodeMesh(raw);
        assertNotNull(mesh);
        assertEquals(8, mesh.x().length);
        assertEquals(12, mesh.i0().length);
        assertEquals(-0.5f, mesh.x()[0]);
        assertEquals(0.5f, mesh.z()[0]);
        VirtualGameEngine engine = new VirtualGameEngine();
        assertTrue(engine.loadNativeMesh(raw, 1000, 0xffabcdef) > 0);
        assertTrue(engine.render3D(0xff123456) > 0);
        byte[] huge = setInt(raw, 32, Float.floatToIntBits(Float.MAX_VALUE));
        assertEquals(-1, engine.loadNativeMesh(huge, Integer.MAX_VALUE, -1));
    }

    @Test
    void textureHeaderAndPayloadValidationRejectsMalformedDataBeforeRegistration() throws Exception {
        byte[] valid = fixture("hero.sctex");
        for (int offset : new int[]{0, 4, 6, 8, 12, 16, 20, 24, 28}) {
            byte[] bad = setInt(valid, offset, -1);
            assertNull(GameAssetFormats.decodeTexture(bad), "offset=" + offset);
            assertEquals(-1, new VirtualGameEngine().loadSpriteFromBytes(bad));
        }
        assertNull(GameAssetFormats.decodeTexture(setInt(valid, 16, 3)));
        assertNull(GameAssetFormats.decodeTexture(Arrays.copyOf(valid, valid.length - 1)));
        assertNull(GameAssetFormats.decodeTexture(Arrays.copyOf(valid, valid.length + 4)));
        assertNull(GameAssetFormats.decodeTexture(new byte[0]));
        assertNull(GameAssetFormats.decodeTexture(null));
    }

    @Test
    void meshValidationRejectsOverflowCountsNonFiniteCoordinatesAndBadIndices() throws Exception {
        byte[] valid = fixture("crate.scmesh");
        for (int offset : new int[]{0, 4, 6, 8, 12, 16, 20, 24, 28}) {
            assertNull(GameAssetFormats.decodeMesh(setInt(valid, offset, -1)), "offset=" + offset);
        }
        for (float bad : new float[]{Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY}) {
            assertNull(GameAssetFormats.decodeMesh(setInt(valid, 32, Float.floatToIntBits(bad))));
        }
        int firstIndex = 32 + 8 * 12;
        assertNull(GameAssetFormats.decodeMesh(setInt(valid, firstIndex, 8)));
        assertNull(GameAssetFormats.decodeMesh(setInt(valid, firstIndex, -1)));
        assertNull(GameAssetFormats.decodeMesh(Arrays.copyOf(valid, valid.length - 1)));
        assertNull(GameAssetFormats.decodeMesh(Arrays.copyOf(valid, valid.length + 4)));
        assertNull(GameAssetFormats.decodeMesh(fixture("crate.obj")));
        assertNull(GameAssetFormats.decodeMesh(null));
    }
}
