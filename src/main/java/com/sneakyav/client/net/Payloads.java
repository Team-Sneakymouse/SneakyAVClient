package com.sneakyav.client.net;

import com.sneakyav.protocol.AvProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/**
 * One opaque payload type per channel; the protocol lives inside the bytes (com.sneakyav.protocol), so this file
 * is the only networking surface a Minecraft drop can break.
 */
public final class Payloads {
    private Payloads() { }

    /**
     * {@code receivedNanos} is stamped when the codec reads the payload, on the network thread, before the client
     * thread gets to it: the clock sync uses it so a slow frame doesn't count as network delay.
     */
    public record Core(byte[] data, long receivedNanos) implements CustomPacketPayload {
        public static final Type<Core> TYPE = new Type<>(Identifier.fromNamespaceAndPath(AvProtocol.NAMESPACE, "core"));
        public static final StreamCodec<FriendlyByteBuf, Core> CODEC = StreamCodec.of(
                (buf, p) -> buf.writeBytes(p.data()),
                buf -> new Core(read(buf, AvProtocol.MAX_SERVER_PAYLOAD), System.nanoTime()));

        public Core(byte[] data) {
            this(data, 0);
        }

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record Video(byte[] data) implements CustomPacketPayload {
        public static final Type<Video> TYPE = new Type<>(Identifier.fromNamespaceAndPath(AvProtocol.NAMESPACE, "video"));
        public static final StreamCodec<FriendlyByteBuf, Video> CODEC = StreamCodec.of(
                (buf, p) -> buf.writeBytes(p.data()),
                buf -> new Video(read(buf, AvProtocol.MAX_SERVER_PAYLOAD)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record Voice(byte[] data) implements CustomPacketPayload {
        public static final Type<Voice> TYPE = new Type<>(Identifier.fromNamespaceAndPath(AvProtocol.NAMESPACE, "voice"));
        public static final StreamCodec<FriendlyByteBuf, Voice> CODEC = StreamCodec.of(
                (buf, p) -> buf.writeBytes(p.data()),
                buf -> new Voice(read(buf, AvProtocol.MAX_SERVER_PAYLOAD)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public record Models(byte[] data) implements CustomPacketPayload {
        public static final Type<Models> TYPE = new Type<>(Identifier.fromNamespaceAndPath(AvProtocol.NAMESPACE, "models"));
        public static final StreamCodec<FriendlyByteBuf, Models> CODEC = StreamCodec.of(
                (buf, p) -> buf.writeBytes(p.data()),
                buf -> new Models(read(buf, AvProtocol.MAX_SERVER_PAYLOAD)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** The payload's bytes, or none (a message both sides drop) if it is over {@code max}: checked before copying. */
    private static byte[] read(FriendlyByteBuf buf, int max) {
        int n = buf.readableBytes();
        if (n > max) {
            buf.skipBytes(n);
            return new byte[0];
        }
        byte[] b = new byte[n];
        buf.readBytes(b);
        return b;
    }
}
