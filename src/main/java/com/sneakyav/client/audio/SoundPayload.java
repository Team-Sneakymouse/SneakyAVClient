package com.sneakyav.client.audio;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * One plugin message on sneakysendsound:v1: the raw bytes (type byte + DataOutputStream fields), and for received ones
 * the {@link System#nanoTime()} they arrived at (0 for ones we send).
 */
public record SoundPayload(byte[] data, long receivedNanos) implements CustomPacketPayload {

    public static final Type<SoundPayload> TYPE =
            new Type<>(Identifier.fromNamespaceAndPath("sneakysendsound", "v1"));

    public static final StreamCodec<FriendlyByteBuf, SoundPayload> CODEC = StreamCodec.of(
            (buf, payload) -> buf.writeBytes(payload.data()),
            buf -> {
                // Decoding runs on the network thread as the packet arrives, so this stamps a PONG before it waits for
                // the client thread (a frame or more).
                long now = System.nanoTime();
                byte[] bytes = new byte[buf.readableBytes()];
                buf.readBytes(bytes);
                return new SoundPayload(bytes, now);
            });

    public SoundPayload(byte[] data) {
        this(data, 0L);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
