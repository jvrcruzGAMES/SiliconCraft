package games.jvrcruz.siliconcraft.vm;

import games.jvrcruz.siliconcraft.compiler.Assembler;
import games.jvrcruz.siliconcraft.compiler.InstructionValidator;
import games.jvrcruz.siliconcraft.compiler.n2.N2Compiler;
import games.jvrcruz.siliconcraft.data.RomFs;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class SpriteSheetTest {
    private static byte[] fixture() throws Exception { return Files.readAllBytes(Path.of("engine/game/formatmaster/tests/fixtures/hero.scsht")); }
    private static ByteBuffer buffer(byte[] raw) { return ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN); }

    @Test void timedSheetExampleCompiles() throws Exception {
        var compiled = N2Compiler.compile(Files.readString(Path.of("engine/game/examples/compressed-sprites/main.n2")));
        assertTrue(compiled.success(), compiled.errors().toString());
        assertTrue(Assembler.assemble(compiled.assembly()).success());
    }

    @Test void rustSheetLoadsIndependentVariableSizedFramesWithTimingAndTransforms() throws Exception {
        byte[] raw = fixture();
        var sheet = GameAssetFormats.decodeSheet(raw); assertNotNull(sheet);
        assertEquals(3, sheet.frames().size()); assertEquals(List.of(80, 80, 160), sheet.durations());
        assertEquals(16, sheet.frames().getFirst().width()); assertEquals(3, sheet.frames().get(2).width());
        VirtualGameEngine engine = new VirtualGameEngine();
        int sprite = engine.loadSpriteFromBytes(raw); assertTrue(sprite > 0);
        assertEquals(3, engine.querySprite(sprite, 3)); assertEquals(3, engine.querySpriteFrame(sprite, 2, 0));
        assertEquals(2, engine.querySpriteFrame(sprite, 2, 1)); assertEquals(160, engine.querySpriteFrame(sprite, -1, 2));
        assertEquals(-1, engine.sliceSprite(sprite, 1, 1), "Independent frames must never be reinterpreted as an atlas");
        engine.clear(0xff000000); engine.drawSprite(sprite, 10, 10, 1, 1000, 1000, 0, -1, 0);
        assertEquals(0xffff33cc, engine.getCanvas()[10 * 960 + 10]);
        engine.clear(0xff000000); engine.drawSprite(sprite, 10, 10, 2, 1000, 1000, 0, -1, 0);
        assertEquals(0xff800000, engine.getCanvas()[10 * 960 + 10]);
        assertEquals(0xff000000, engine.getCanvas()[10 * 960 + 13]);
        assertEquals(1, engine.drawSprite(sprite, 30, 30, 2, 2000, 2000, 45, -1, VirtualGameEngine.FLAG_FLIP_X));
        assertTrue(engine.spawn2DSprite(20, 20, sprite, 0, 0, "sheet") > 0);
        engine.draw2D(0);
        assertEquals(1, engine.freeSprite(sprite)); assertEquals(-1, engine.querySpriteFrame(sprite, 0, 0));
    }

    @Test void manifestValidationRejectsTruncationCorruptionBadOffsetsAndExpansionClaims() throws Exception {
        byte[] valid = fixture();
        for (int offset : new int[]{0, 4, 6, 8, 12, 16, 20, 24, 28}) {
            byte[] raw = valid.clone(); buffer(raw).putInt(offset, -1); assertNull(GameAssetFormats.decodeSheet(raw), "offset=" + offset);
        }
        assertNull(GameAssetFormats.decodeSheet(Arrays.copyOf(valid, valid.length - 1)));
        byte[] corrupt = valid.clone(); corrupt[corrupt.length - 1] ^= 42;
        assertNull(GameAssetFormats.decodeSheet(corrupt));
        int stored = buffer(valid).getInt(12), decoded = buffer(valid).getInt(16);
        byte[] manifest = ByteCompression.decompress(0, Arrays.copyOfRange(valid, 32, 32 + stored), decoded);
        // Alter a frame's offset, then recompress the valid envelope to exercise directory validation.
        buffer(manifest).putInt(20, 1);
        byte[] compressed = ByteCompression.compress(0, manifest, 65536);
        byte[] malformed = new byte[valid.length - stored + compressed.length];
        System.arraycopy(valid, 0, malformed, 0, 32);
        buffer(malformed).putInt(12, compressed.length).putInt(24, malformed.length);
        System.arraycopy(compressed, 0, malformed, 32, compressed.length);
        System.arraycopy(valid, 32 + stored, malformed, 32 + compressed.length, valid.length - 32 - stored);
        assertNull(GameAssetFormats.decodeSheet(malformed));
    }

    @Test void n2SheetQueriesAndDrawingExecuteInBothModesWithoutNewOpcodes() throws Exception {
        var result = N2Compiler.compile("""
                import <std>
                import <Game>
                func main()
                    local sprite = sprite_load("hero.scsht")
                    println(sprite_frames(sprite))
                    println(sprite_frame_width(sprite, 2))
                    println(sprite_frame_height(sprite, 2))
                    println(sprite_frame_duration(sprite, 2))
                    game_clear(COLOR_BLACK)
                    sprite_draw(sprite, 10, 10, 1)
                    game_flip()
                end
                """);
        assertTrue(result.success(), result.errors().toString());
        var asm = Assembler.assemble(result.assembly()); assertTrue(asm.success(), asm.errors().toString());
        for (boolean jit : new boolean[]{false, true}) {
            VirtualCpu cpu = new VirtualCpu(); cpu.setJitEnabled(jit);
            cpu.configure(InstructionValidator.ALL_INSTRUCTIONS_SET, 65536, asm.bytecode(), false, 0);
            cpu.loadBinaryImage(asm.bytecode(), RomFs.encode(Map.of("hero.scsht", fixture()))); cpu.powerOn();
            for (int i = 0; i < 64 && cpu.getState() == VirtualCpu.State.RUNNING; i++) cpu.tick(100_000);
            assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
            assertEquals(List.of("3", "3", "2", "160", "[EXECUTION HALTED]"), cpu.getTerminalOutput());
        }
    }
}
