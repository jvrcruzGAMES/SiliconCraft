package games.jvrcruz.siliconcraft.network;

import games.jvrcruz.siliconcraft.Siliconcraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.ArrayList;
import java.util.List;

public record SyncFramebufferPacket(
        BlockPos pos,
        int mode,
        int kind,
        long baseSeq,
        long seq,
        int offset,
        byte[] compressedPayload
) implements CustomPacketPayload {
    public static final int KIND_FULL_STRIP = 0;
    public static final int KIND_DELTA = 1;

    public static final Type<SyncFramebufferPacket> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(Siliconcraft.MODID, "sync_framebuffer"));

    public static final StreamCodec<RegistryFriendlyByteBuf, SyncFramebufferPacket> STREAM_CODEC =
            StreamCodec.of(SyncFramebufferPacket::encode, SyncFramebufferPacket::decode);

    private static void encode(RegistryFriendlyByteBuf buf, SyncFramebufferPacket packet) {
        BlockPos.STREAM_CODEC.encode(buf, packet.pos());
        ByteBufCodecs.VAR_INT.encode(buf, packet.mode());
        ByteBufCodecs.VAR_INT.encode(buf, packet.kind());
        ByteBufCodecs.VAR_LONG.encode(buf, packet.baseSeq());
        ByteBufCodecs.VAR_LONG.encode(buf, packet.seq());
        ByteBufCodecs.VAR_INT.encode(buf, packet.offset());
        ByteBufCodecs.byteArray(FramebufferCodec.PACKET_BYTES).encode(buf, packet.compressedPayload());
    }

    private static SyncFramebufferPacket decode(RegistryFriendlyByteBuf buf) {
        BlockPos pos = BlockPos.STREAM_CODEC.decode(buf);
        int mode = ByteBufCodecs.VAR_INT.decode(buf);
        int kind = ByteBufCodecs.VAR_INT.decode(buf);
        long baseSeq = ByteBufCodecs.VAR_LONG.decode(buf);
        long seq = ByteBufCodecs.VAR_LONG.decode(buf);
        int offset = ByteBufCodecs.VAR_INT.decode(buf);
        byte[] payload = ByteBufCodecs.byteArray(FramebufferCodec.PACKET_BYTES).decode(buf);
        return new SyncFramebufferPacket(pos, mode, kind, baseSeq, seq, offset, payload);
    }

    public static List<SyncFramebufferPacket> fullFrame(BlockPos pos, int mode, long seq, int[] pixels) {
        if (mode != 1) {
            return List.of(new SyncFramebufferPacket(pos, mode, KIND_FULL_STRIP, 0L, seq, 0, new byte[0]));
        }
        List<SyncFramebufferPacket> strips = new ArrayList<>();
        for (int offset = 0; offset < pixels.length; offset += FramebufferCodec.PACKET_PIXELS) {
            int count = Math.min(FramebufferCodec.PACKET_PIXELS, pixels.length - offset);
            strips.add(new SyncFramebufferPacket(
                    pos,
                    mode,
                    KIND_FULL_STRIP,
                    0L,
                    seq,
                    offset,
                    FramebufferCodec.compress(pixels, offset, count)
            ));
        }
        return strips;
    }

    public static SyncFramebufferPacket delta(BlockPos pos, int mode, long baseSeq, long seq, byte[] compressedDelta) {
        return new SyncFramebufferPacket(pos, mode, KIND_DELTA, baseSeq, seq, 0, compressedDelta);
    }

    public static List<SyncFramebufferPacket> frame(BlockPos pos, int mode, int[] pixels) {
        return fullFrame(pos, mode, 0L, pixels);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
