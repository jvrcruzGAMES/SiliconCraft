package games.jvrcruz.siliconcraft.data;

import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import games.jvrcruz.siliconcraft.compiler.Assembler;
import games.jvrcruz.siliconcraft.compiler.InstructionValidator;
import games.jvrcruz.siliconcraft.vm.VirtualCpu;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.network.codec.StreamCodec;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CreativeHardwareDataTest {
    private static <T> T persistentRoundTrip(Codec<T> codec, T value) {
        return codec.parse(JsonOps.INSTANCE, codec.encodeStart(JsonOps.INSTANCE, value).getOrThrow()).getOrThrow();
    }

    private static <T> T networkRoundTrip(StreamCodec<ByteBuf, T> codec, T value) {
        ByteBuf buffer = Unpooled.buffer();
        try {
            codec.encode(buffer, value);
            T result = codec.decode(buffer);
            assertEquals(0, buffer.readableBytes());
            return result;
        } finally {
            buffer.release();
        }
    }

    @Test
    void markerResolvesNewRegistryEntriesWithoutUpdatingSavedHardware() {
        List<String> futureRegistry = new ArrayList<>(InstructionValidator.ALL_INSTRUCTIONS);
        futureRegistry.add("FUTURE_CPU_OPCODE");
        assertEquals(futureRegistry, HardwareInstructionSets.resolve(ChipData.CREATIVE.storedInstructions(), futureRegistry));
        assertEquals(InstructionValidator.ALL_INSTRUCTIONS, ChipData.CREATIVE.instructions());
        assertEquals(List.of("MOV"), HardwareInstructionSets.resolve(List.of("MOV"), futureRegistry));
    }

    @Test
    void chipCodecPersistsTheMarkerInsteadOfTodaysOpcodeSnapshot() {
        var chipJson = ChipData.CODEC.encodeStart(JsonOps.INSTANCE, ChipData.CREATIVE).getOrThrow().getAsJsonObject();
        assertEquals(JsonParser.parseString("[\"*\"]"), chipJson.get("instructions"));
        for (ChipData chip : List.of(
                persistentRoundTrip(ChipData.CODEC, ChipData.CREATIVE),
                networkRoundTrip(ChipData.STREAM_CODEC, ChipData.CREATIVE)
        )) {
            assertTrue(chip.hasAllInstructions());
            assertEquals(HardwareInstructionSets.ALL_AVAILABLE, chip.storedInstructions());
            assertEquals(InstructionValidator.ALL_INSTRUCTIONS, chip.instructions());
        }
    }

    @Test
    void socRetainsCreativeCpuAcrossPersistentAndNetworkCodecsAndExecutesNewerOpcodes() {
        var program = Assembler.assemble(List.of("MOV A, 1000", "INAXIS B, 0, 0", "HLT"));
        assertTrue(program.success(), program.errors().toString());
        SocData assembled = new SocData(ChipData.CREATIVE.storedInstructions(), 1024, program.bytecode(), false, 0);
        for (SocData soc : List.of(
                persistentRoundTrip(SocData.CODEC, assembled),
                networkRoundTrip(SocData.STREAM_CODEC, assembled)
        )) {
            assertTrue(soc.hasAllInstructions());
            assertEquals(HardwareInstructionSets.ALL_AVAILABLE, soc.storedInstructions());
            assertEquals(InstructionValidator.ALL_INSTRUCTIONS, soc.instructions());
            for (boolean jit : new boolean[]{false, true}) {
                VirtualCpu cpu = new VirtualCpu();
                cpu.setJitEnabled(jit);
                cpu.configure(Set.copyOf(soc.instructions()), soc.ramCapacity(), soc.bios(), false, 0);
                cpu.powerOn();
                cpu.tick(1000);
                assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
                assertEquals(1000, cpu.getRegA());
            }
        }
    }

    @Test
    void ordinaryAndLegacyHardwareKeepsItsSelectedInstructionSet() {
        ChipData chip = ChipData.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString("{\"instructions\":[\"MOV\",\"HLT\"]}")).getOrThrow();
        assertFalse(chip.hasAllInstructions());
        assertEquals(List.of("MOV", "HLT"), chip.storedInstructions());
        assertEquals(List.of("MOV", "HLT"), chip.instructions());
        assertEquals(chip, networkRoundTrip(ChipData.STREAM_CODEC, chip));
    }
}
