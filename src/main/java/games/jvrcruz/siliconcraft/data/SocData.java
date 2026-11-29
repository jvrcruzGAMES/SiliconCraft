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

public record SocData(List<String> instructions, int ramCapacity, byte[] bios, boolean hasNvme, int storageCapacity, GpuData gpu, byte[] biosRomfs) {
    public static final SocData EMPTY = new SocData(List.of(), 0, new byte[0], false, 0, GpuData.EMPTY, new byte[0]);

    public SocData(List<String> instructions, int ramCapacity, byte[] bios, boolean hasNvme, int storageCapacity) {
        this(instructions, ramCapacity, bios, hasNvme, storageCapacity, GpuData.EMPTY, new byte[0]);
    }

    public SocData(List<String> instructions, int ramCapacity, byte[] bios, boolean hasNvme, int storageCapacity, GpuData gpu) {
        this(instructions, ramCapacity, bios, hasNvme, storageCapacity, gpu, new byte[0]);
    }

    public SocData {
        instructions = instructions == null ? List.of() : List.copyOf(instructions);
        bios = bios == null ? new byte[0] : bios;
        gpu = gpu == null ? GpuData.EMPTY : gpu;
        biosRomfs = biosRomfs == null ? new byte[0] : biosRomfs;
    }

    public int getBiosInstructionCount() {
        return BinaryBytecode.getInstructionCount(bios);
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

    public boolean hasBiosRomfs() {
        return biosRomfs.length > 0;
    }

    public int getBiosRomfsEntryCount() {
        if (!RomFs.isRomFs(biosRomfs)) return 0;
        try {
            return RomFs.decode(biosRomfs).count();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    public boolean hasGpu() {
        return gpu != null && gpu.isPresent();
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
                && Objects.equals(gpu, other.gpu)
                && Arrays.equals(biosRomfs, other.biosRomfs);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(instructions, ramCapacity, hasNvme, storageCapacity, gpu);
        result = 31 * result + Arrays.hashCode(bios);
        result = 31 * result + Arrays.hashCode(biosRomfs);
        return result;
    }

    @Override
    public String toString() {
        return "SocData[instructions=" + instructions().size() + ", ram=" + ramCapacity
                + ", biosBytes=" + bios.length + ", biosRomfsBytes=" + biosRomfs.length
                + ", hasNvme=" + hasNvme + ", storage=" + storageCapacity + ", gpu=" + gpu + "]";
    }

    public static final Codec<SocData> CODEC = RecordCodecBuilder.create(instance ->
        instance.group(
            Codec.STRING.listOf().optionalFieldOf("instructions", List.of()).forGetter(SocData::storedInstructions),
            Codec.INT.optionalFieldOf("ramCapacity", 256).forGetter(SocData::ramCapacity),
            RomData.BYTE_ARRAY_CODEC.optionalFieldOf("bios", new byte[0]).forGetter(SocData::bios),
            Codec.BOOL.optionalFieldOf("hasNvme", false).forGetter(SocData::hasNvme),
            Codec.INT.optionalFieldOf("storageCapacity", 0).forGetter(SocData::storageCapacity),
            GpuData.CODEC.optionalFieldOf("gpu", GpuData.EMPTY).forGetter(SocData::gpu),
            RomData.BYTE_ARRAY_CODEC.optionalFieldOf("biosRomfs", new byte[0]).forGetter(SocData::biosRomfs)
        ).apply(instance, SocData::new)
    );

    private static final StreamCodec<ByteBuf, List<String>> INSTRUCTIONS_CODEC =
            ByteBufCodecs.STRING_UTF8.apply(ByteBufCodecs.list());

    public static final StreamCodec<ByteBuf, SocData> STREAM_CODEC = new StreamCodec<>() {
        @Override
        public SocData decode(ByteBuf buf) {
            List<String> instructions = INSTRUCTIONS_CODEC.decode(buf);
            int ramCapacity = ByteBufCodecs.VAR_INT.decode(buf);
            byte[] bios = LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.decode(buf);
            boolean hasNvme = ByteBufCodecs.BOOL.decode(buf);
            int storageCapacity = ByteBufCodecs.VAR_INT.decode(buf);
            GpuData gpu = GpuData.STREAM_CODEC.decode(buf);
            byte[] biosRomfs = LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.decode(buf);
            return new SocData(instructions, ramCapacity, bios, hasNvme, storageCapacity, gpu, biosRomfs);
        }

        @Override
        public void encode(ByteBuf buf, SocData value) {
            INSTRUCTIONS_CODEC.encode(buf, value.storedInstructions());
            ByteBufCodecs.VAR_INT.encode(buf, value.ramCapacity());
            LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.encode(buf, value.bios());
            ByteBufCodecs.BOOL.encode(buf, value.hasNvme());
            ByteBufCodecs.VAR_INT.encode(buf, value.storageCapacity());
            GpuData.STREAM_CODEC.encode(buf, value.gpu());
            LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.encode(buf, value.biosRomfs());
        }
    };
}
