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

public record ProgramEntry(String id, String name, String archName, byte[] bytecode, List<String> requiredInstructions, byte[] romfs) {
    public ProgramEntry {
        id = id == null ? "" : id;
        name = name == null ? "" : name;
        archName = archName == null ? "" : archName;
        bytecode = bytecode == null ? new byte[0] : bytecode;
        requiredInstructions = requiredInstructions == null ? List.of() : List.copyOf(requiredInstructions);
        romfs = romfs == null ? new byte[0] : romfs;
    }

    public ProgramEntry(String id, String name, String archName, byte[] bytecode, List<String> requiredInstructions) {
        this(id, name, archName, bytecode, requiredInstructions, new byte[0]);
    }

    public int getInstructionCount() {
        return BinaryBytecode.getInstructionCount(bytecode);
    }

    public boolean hasRomfs() {
        return romfs.length > 0;
    }

    public ScPackageFile.RomfsSummary romfsSummary() {
        if (romfs.length == 0) {
            return ScPackageFile.RomfsSummary.EMPTY;
        }
        try {
            return ScPackageFile.inspectRomfs(romfs);
        } catch (RuntimeException e) {
            return ScPackageFile.RomfsSummary.EMPTY;
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ProgramEntry other)) return false;
        return Objects.equals(id, other.id)
                && Objects.equals(name, other.name)
                && Objects.equals(archName, other.archName)
                && Arrays.equals(bytecode, other.bytecode)
                && Objects.equals(requiredInstructions, other.requiredInstructions)
                && Arrays.equals(romfs, other.romfs);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(id, name, archName, requiredInstructions);
        result = 31 * result + Arrays.hashCode(bytecode);
        result = 31 * result + Arrays.hashCode(romfs);
        return result;
    }

    @Override
    public String toString() {
        return "ProgramEntry[id=" + id + ", name=" + name + ", archName=" + archName
                + ", bytes=" + bytecode.length + ", instructions=" + getInstructionCount()
                + ", romfsBytes=" + romfs.length + "]";
    }

    public static final Codec<ProgramEntry> CODEC = RecordCodecBuilder.create(instance ->
        instance.group(
            Codec.STRING.fieldOf("id").forGetter(ProgramEntry::id),
            Codec.STRING.fieldOf("name").forGetter(ProgramEntry::name),
            Codec.STRING.optionalFieldOf("archName", "").forGetter(ProgramEntry::archName),
            RomData.BYTE_ARRAY_CODEC.optionalFieldOf("bytecode", new byte[0]).forGetter(ProgramEntry::bytecode),
            Codec.STRING.listOf().optionalFieldOf("requiredInstructions", List.of()).forGetter(ProgramEntry::requiredInstructions),
            RomData.BYTE_ARRAY_CODEC.optionalFieldOf("romfs", new byte[0]).forGetter(ProgramEntry::romfs)
        ).apply(instance, ProgramEntry::new)
    );

    private static final StreamCodec<ByteBuf, List<String>> REQ_LIST_CODEC =
            ByteBufCodecs.STRING_UTF8.apply(ByteBufCodecs.list());

    public static final StreamCodec<ByteBuf, ProgramEntry> STREAM_CODEC = StreamCodec.of(
        (buf, entry) -> {
            LargePayloadCodec.LARGE_STRING.encode(buf, entry.id());
            LargePayloadCodec.LARGE_STRING.encode(buf, entry.name());
            LargePayloadCodec.LARGE_STRING.encode(buf, entry.archName());
            LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.encode(buf, entry.bytecode());
            REQ_LIST_CODEC.encode(buf, entry.requiredInstructions());
            LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.encode(buf, entry.romfs());
        },
        buf -> new ProgramEntry(
            LargePayloadCodec.LARGE_STRING.decode(buf),
            LargePayloadCodec.LARGE_STRING.decode(buf),
            LargePayloadCodec.LARGE_STRING.decode(buf),
            LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.decode(buf),
            REQ_LIST_CODEC.decode(buf),
            LargePayloadCodec.BYTE_ARRAY_STREAM_CODEC.decode(buf)
        )
    );
}
