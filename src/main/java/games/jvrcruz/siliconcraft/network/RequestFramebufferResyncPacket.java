package games.jvrcruz.siliconcraft.network;

import games.jvrcruz.siliconcraft.Siliconcraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record RequestFramebufferResyncPacket(BlockPos pos, long expectedSeq) implements CustomPacketPayload {
    public static final Type<RequestFramebufferResyncPacket> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(Siliconcraft.MODID, "request_framebuffer_resync"));

    public static final StreamCodec<RegistryFriendlyByteBuf, RequestFramebufferResyncPacket> STREAM_CODEC =
            StreamCodec.composite(
                    BlockPos.STREAM_CODEC,
                    RequestFramebufferResyncPacket::pos,
                    ByteBufCodecs.VAR_LONG,
                    RequestFramebufferResyncPacket::expectedSeq,
                    RequestFramebufferResyncPacket::new
            );

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
