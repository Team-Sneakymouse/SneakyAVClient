package com.sneakysoundclient;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** One plugin message on sneakysendsound:v1: the raw bytes (type byte + DataOutputStream fields). */
public record SoundPayload(byte[] data) implements CustomPacketPayload {

    public static final Type<SoundPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("sneakysendsound", "v1"));

    public static final StreamCodec<FriendlyByteBuf, SoundPayload> CODEC = StreamCodec.of(
            (buf, payload) -> buf.writeBytes(payload.data()),
            buf -> {
                byte[] bytes = new byte[buf.readableBytes()];
                buf.readBytes(bytes);
                return new SoundPayload(bytes);
            });

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
