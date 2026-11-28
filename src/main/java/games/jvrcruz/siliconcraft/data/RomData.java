package games.jvrcruz.siliconcraft.data;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import games.jvrcruz.siliconcraft.network.LargePayloadCodec;
import games.jvrcruz.siliconcraft.vm.BinaryBytecode;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;

import java.nio.ByteBuffer;
import java.util.Arrays;

public record RomData(byte[] bytecode, byte[] romfs) {
    public static final Codec<byte[]> BYTE_ARRAY_CODEC = Codec.BYTE_BUFFER.xmap(
            buf -> {
                ByteBuffer dup = buf.duplicate();
                byte[] bytes = new byte[dup.remaining()];
                dup.get(bytes);
                return bytes;
            },
            ByteBuffer::wrap
    );

    public static final RomData EMPTY = new RomData(new byte[0], new byte[0]);

    public RomData(byte[] bytecode) {
        this(bytecode, new byte[0]);
    }

    public RomData {
        bytecode = bytecode == null ? new byte[0] : bytecode;
        romfs = romfs == null ? new byte[0] : romfs;
    }

    public int getInstructionCount() {
        return BinaryBytecode.getInstructionCount(bytecode);
    }

    public boolean hasRomfs() {
        return romfs.length > 0;
    }

    public int getRomfsEntryCount() {
        if (!RomFs.isRomFs(romfs)) return 0;
        try {
            return RomFs.decode(romfs).count();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RomData other)) return false;
        return Arrays.equals(bytecode, other.bytecode) && Arrays.equals(romfs, other.romfs);
    }

    @Override
    public int hashCode() {
        int result = Arrays.hashCode(bytecode);
        result = 31 * result + Arrays.hashCode(romfs);
        return result;
    }

    @Override
    public String toString() {
        return "RomData[bytes=" + bytecode.length + ", romfsBytes=" + romfs.length + ", instructions=" + getInstructionCount() + "]";
    }

    public static final Codec<RomData> CODEC = RecordCodecBuilder.create(instance ->
        instance.group(
            BYTE_ARRAY_CODEC.optionalFieldOf("bytecode", new byte[0]).forGetter(RomData::bytecode),
            BYTE_ARRAY_CODEC.optionalFieldOf("romfs", new byte[0]).forGetter(RomData::romfs)
        ).apply(instance, RomData::new)
    );

    public static final StreamCodec<ByteBuf, RomData> STREAM_CODEC = StreamCodec.composite(
        LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC,
        RomData::bytecode,
        LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC,
        RomData::romfs,
        RomData::new
    );
}
