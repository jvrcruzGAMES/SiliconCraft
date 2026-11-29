package games.jvrcruz.siliconcraft.data;

import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import games.jvrcruz.siliconcraft.compiler.Assembler;
import games.jvrcruz.siliconcraft.compiler.InstructionValidator;
import games.jvrcruz.siliconcraft.vm.VirtualCpu;
import games.jvrcruz.siliconcraft.vm.VirtualGpu;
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
        assertEquals(List.of("FUTURE_GPU_OPCODE"), HardwareInstructionSets.resolve(GpuData.CREATIVE.storedFeatures(), List.of("FUTURE_GPU_OPCODE")));
        assertEquals(InstructionValidator.ALL_INSTRUCTIONS, ChipData.CREATIVE.instructions());
        assertEquals(InstructionValidator.GPU_INSTRUCTIONS, GpuData.CREATIVE.features());
        assertEquals(List.of("MOV"), HardwareInstructionSets.resolve(List.of("MOV"), futureRegistry));
    }

    @Test
    void chipAndGpuCodecsPersistTheMarkerInsteadOfTodaysOpcodeSnapshot() {
        var chipJson = ChipData.CODEC.encodeStart(JsonOps.INSTANCE, ChipData.CREATIVE).getOrThrow().getAsJsonObject();
        var gpuJson = GpuData.CODEC.encodeStart(JsonOps.INSTANCE, GpuData.CREATIVE).getOrThrow().getAsJsonObject();
        assertEquals(JsonParser.parseString("[\"*\"]"), chipJson.get("instructions"));
        assertEquals(JsonParser.parseString("[\"*\"]"), gpuJson.get("features"));
        for (ChipData chip : List.of(persistentRoundTrip(ChipData.CODEC, ChipData.CREATIVE), networkRoundTrip(ChipData.STREAM_CODEC, ChipData.CREATIVE))) {
            assertTrue(chip.hasAllInstructions());
            assertEquals(HardwareInstructionSets.ALL_AVAILABLE, chip.storedInstructions());
            assertEquals(InstructionValidator.ALL_INSTRUCTIONS, chip.instructions());
        }
        for (GpuData gpu : List.of(persistentRoundTrip(GpuData.CODEC, GpuData.CREATIVE), networkRoundTrip(GpuData.STREAM_CODEC, GpuData.CREATIVE))) {
            assertTrue(gpu.hasAllFeatures());
            assertEquals(HardwareInstructionSets.ALL_AVAILABLE, gpu.storedFeatures());
            assertEquals(InstructionValidator.GPU_INSTRUCTIONS, gpu.features());
        }
    }

    @Test
    void socRetainsCreativeCpuAndGpuAcrossPersistentAndNetworkCodecsAndExecutesNewerOpcodes() {
        var program = Assembler.assemble(List.of("GMATH A, 0, 90", "INAXIS B, 0, 0", "HLT"));
        assertTrue(program.success(), program.errors().toString());
        SocData assembled = new SocData(ChipData.CREATIVE.storedInstructions(), 1024, program.bytecode(), false, 0, GpuData.CREATIVE);
        for (SocData soc : List.of(persistentRoundTrip(SocData.CODEC, assembled), networkRoundTrip(SocData.STREAM_CODEC, assembled))) {
            assertTrue(soc.hasAllInstructions());
            assertTrue(soc.gpu().hasAllFeatures());
            assertEquals(HardwareInstructionSets.ALL_AVAILABLE, soc.storedInstructions());
            assertEquals(HardwareInstructionSets.ALL_AVAILABLE, soc.gpu().storedFeatures());
            for (boolean jit : new boolean[]{false, true}) {
                VirtualCpu cpu = new VirtualCpu();
                cpu.setJitEnabled(jit);
                cpu.configure(Set.copyOf(soc.instructions()), soc.ramCapacity(), soc.bios(), false, 0);
                cpu.powerOn();
                cpu.tick(1000);
                assertEquals(VirtualCpu.State.HALTED, cpu.getState(), cpu.getErrorMessage());
                assertEquals(1000, cpu.getRegA());
            }
            VirtualGpu gpu = new VirtualGpu();
            gpu.configure(soc.gpu());
            for (String feature : InstructionValidator.GPU_INSTRUCTIONS) assertTrue(gpu.supportsFeature(feature), feature);
        }
    }

    @Test
    void ordinaryAndLegacyHardwareKeepsItsSelectedInstructionSet() {
        ChipData chip = ChipData.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString("{\"instructions\":[\"MOV\",\"HLT\"]}")).getOrThrow();
        assertFalse(chip.hasAllInstructions());
        assertEquals(List.of("MOV", "HLT"), chip.instructions());
        assertEquals(chip, networkRoundTrip(ChipData.STREAM_CODEC, chip));
        GpuData gpu = new GpuData(true, "Limited", 1024, 1, List.of("GPUCLR"));
        assertFalse(gpu.hasAllFeatures());
        assertEquals(List.of("GPUCLR"), persistentRoundTrip(GpuData.CODEC, gpu).features());
        VirtualGpu device = new VirtualGpu();
        device.configure(gpu);
        assertTrue(device.supportsFeature("GPUCLR"));
        assertFalse(device.supportsFeature("GPUSYNC"));
    }
}
