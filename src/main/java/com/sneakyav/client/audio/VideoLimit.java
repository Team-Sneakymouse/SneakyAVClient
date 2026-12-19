package com.sneakyav.client.audio;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.Minecraft;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

import java.util.List;

/**
 * The most video lines the player wants (Settings: "Maximum video quality"), told to the server's SneakyScreens on
 * sneakyav:screens when they join and whenever they change it: one version byte, then the lines as a big-endian int,
 * 0 for Source (no limit). Only sent to a server that announced the channel.
 */
public final class VideoLimit {

    private VideoLimit() {
    }

    /** The choices, in the order the button goes through them; 0 = Source. */
    public static final List<Integer> CHOICES = List.of(0, 1080, 720, 480, 360);

    static final int VERSION = 1;

    public record Payload(byte[] data) implements CustomPacketPayload {
        public static final Type<Payload> TYPE = new Type<>(Identifier.fromNamespaceAndPath("sneakyav", "screens"));
        public static final StreamCodec<FriendlyByteBuf, Payload> CODEC = StreamCodec.of(
                (buf, payload) -> buf.writeBytes(payload.data()),
                buf -> {
                    byte[] bytes = new byte[buf.readableBytes()];
                    buf.readBytes(bytes);
                    return new Payload(bytes);
                });

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** A saved value that isn't one of {@link #CHOICES} counts as Source. */
    static int valid(int lines) {
        return CHOICES.contains(lines) ? lines : 0;
    }

    static String label(int lines) {
        return lines == 0 ? "Source" : lines + "p";
    }

    /** The choice after {@code lines}, back to the first after the last. */
    static int next(int lines) {
        return CHOICES.get((CHOICES.indexOf(valid(lines)) + 1) % CHOICES.size());
    }

    static byte[] bytes(int lines) {
        return new byte[]{VERSION, (byte) (lines >>> 24), (byte) (lines >>> 16), (byte) (lines >>> 8), (byte) lines};
    }

    /** Tells the server the current choice, if we're on one. Client thread. */
    static void send() {
        // Only to a server that announced the channel (SneakyScreens); one that announces it later gets it then
        if (Minecraft.getInstance().getConnection() == null || !ClientPlayNetworking.canSend(Payload.TYPE)) return;
        try {
            ClientPlayNetworking.send(new Payload(bytes(Config.maxVideoLines)));
        } catch (RuntimeException e) {
            AudioModule.LOGGER.debug("Video limit not sent: {}", e.toString());
        }
    }
}
