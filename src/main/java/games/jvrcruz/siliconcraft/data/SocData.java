package games.jvrcruz.siliconcraft.data;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import games.jvrcruz.siliconcraft.network.LargePayloadCodec;
import games.jvrcruz.siliconcraft.vm.BinaryBytecode;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

public record SocData(List<String> instructions, int ramCapacity, byte[] bios, boolean hasNvme, int storageCapacity, byte[] romfs) {
    public static final SocData EMPTY = new SocData(List.of(), 0, new byte[0], false, 0, new byte[0]);

    public SocData {
        instructions = instructions == null ? List.of() : List.copyOf(instructions);
        bios = bios == null ? new byte[0] : bios;
        romfs = romfs == null ? new byte[0] : romfs;
    }

    public SocData(List<String> instructions, int ramCapacity, byte[] bios, boolean hasNvme, int storageCapacity) {
        this(instructions, ramCapacity, bios, hasNvme, storageCapacity, new byte[0]);
    }

    public int getBiosInstructionCount() {
        return BinaryBytecode.getInstructionCount(bios);
    }

    public boolean hasRomfs() {
        return romfs.length > 0;
    }

    @Override
    public List<String> instructions() {
        return HardwareInstructionSets.cpu(instructions);
    }

    public List<String> storedInstructions() {
        return instructions;
    }

    public boolean hasAllInstructions() {
        return HardwareInstructionSets.isAllAvailable(instructions);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SocData other)) return false;
        return ramCapacity == other.ramCapacity
                && hasNvme == other.hasNvme
                && storageCapacity == other.storageCapacity
                && Objects.equals(instructions, other.instructions)
                && Arrays.equals(bios, other.bios)
                && Arrays.equals(romfs, other.romfs);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(instructions, ramCapacity, hasNvme, storageCapacity);
        result = 31 * result + Arrays.hashCode(bios);
        result = 31 * result + Arrays.hashCode(romfs);
        return result;
    }

    @Override
    public String toString() {
        return "SocData[instructions=" + instructions().size() + ", ram=" + ramCapacity
                + ", biosBytes=" + bios.length + ", hasNvme=" + hasNvme
                + ", storage=" + storageCapacity + ", romfsBytes=" + romfs.length + "]";
    }

    public static final Codec<SocData> CODEC = RecordCodecBuilder.create(instance ->
        instance.group(
            Codec.STRING.listOf().optionalFieldOf("instructions", List.of()).forGetter(SocData::storedInstructions),
            Codec.INT.optionalFieldOf("ramCapacity", 256).forGetter(SocData::ramCapacity),
            RomData.BYTE_ARRAY_CODEC.optionalFieldOf("bios", new byte[0]).forGetter(SocData::bios),
            Codec.BOOL.optionalFieldOf("hasNvme", false).forGetter(SocData::hasNvme),
            Codec.INT.optionalFieldOf("storageCapacity", 0).forGetter(SocData::storageCapacity),
            RomData.BYTE_ARRAY_CODEC.optionalFieldOf("romfs", new byte[0]).forGetter(SocData::romfs)
        ).apply(instance, SocData::new)
    );

    private static final StreamCodec<ByteBuf, List<String>> INSTR_LIST_CODEC =
            ByteBufCodecs.STRING_UTF8.apply(ByteBufCodecs.list());

    public static final StreamCodec<ByteBuf, SocData> STREAM_CODEC = StreamCodec.of(
        (buf, soc) -> {
            INSTR_LIST_CODEC.encode(buf, soc.storedInstructions());
            ByteBufCodecs.VAR_INT.encode(buf, soc.ramCapacity());
            LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.encode(buf, soc.bios());
            ByteBufCodecs.BOOL.encode(buf, soc.hasNvme());
            ByteBufCodecs.VAR_INT.encode(buf, soc.storageCapacity());
            LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.encode(buf, soc.romfs());
        },
        buf -> new SocData(
            INSTR_LIST_CODEC.decode(buf),
            ByteBufCodecs.VAR_INT.decode(buf),
            LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.decode(buf),
            ByteBufCodecs.BOOL.decode(buf),
            ByteBufCodecs.VAR_INT.decode(buf),
            LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.decode(buf)
        )
    );
}
