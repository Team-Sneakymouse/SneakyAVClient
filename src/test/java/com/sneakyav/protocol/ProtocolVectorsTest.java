package com.sneakyav.protocol;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The wire format against fixed bytes. This file and protocol-vectors.txt are identical in SneakyAV and
 * SneakyAVClient: if either side changes an encoding, its own copy of this test fails until both are updated.
 */
class ProtocolVectorsTest {
    static final VideoMessage.Manifest MANIFEST = new VideoMessage.Manifest("demo", VideoMessage.CODEC_AV1, 30, 1, 30, 5, true, false,
            List.of(new VideoMessage.Rendition("s360", 640, 360, 400), new VideoMessage.Rendition("s720", 1280, 720, 1200)));

    static Map<String, byte[]> samples() {
        Map<String, byte[]> m = new LinkedHashMap<>();
        m.put("hello", new CoreMessage.Hello(1, "0.1.0", List.of(new CoreMessage.Module("video", VideoMessage.VERSION, 31, List.of(3840, 2160, 16)))).encode());
        m.put("welcome", new CoreMessage.Welcome(1, "2026.12.17-abc", List.of(new CoreMessage.Module("video", VideoMessage.VERSION, 0, List.of()))).encode());
        m.put("ping", new CoreMessage.Ping(123456789L).encode());
        m.put("pong", new CoreMessage.Pong(123456789L, -42L).encode());
        m.put("status", new CoreMessage.Status("video", 7, "join_ms", 431).encode());
        m.put("screen", new VideoMessage.Screen(7, VideoMessage.KIND_MAPS, 10.5, 64, -3.25, 4f, 0f, 0f, 0f, 2f, 0f, 4, 2,
                List.of(1, 2, 3, 4, 5, 6, 7, 8)).encode());
        m.put("play", new VideoMessage.Play(7, MANIFEST, VideoMessage.TRANSPORT_HTTP, "", 25843, "/v/demo", "abc.123.x_y",
                987654321L, "", 0x0A0B0C0D).encode());
        m.put("stop", new VideoMessage.Stop(7).encode());
        m.put("segment", new VideoMessage.Segment(7, "s360", 12, 32768, -1, 0x1112131415161718L, new byte[]{1, 2, 3}).encode());
        m.put("frame", new VideoMessage.Frame(7, "s360", 360, new byte[]{9}).encode());
        m.put("want", new VideoMessage.Want(7, "").encode());
        m.put("token", new VideoMessage.Token(7, "abc.456.z").encode());
        m.put("reset", new CoreMessage.Reset().encode());
        m.put("mark", new VideoMessage.Mark(0x0102030405060708L).encode());
        m.put("ack", new VideoMessage.Ack(0x0102030405060708L, 65536, 0x1112131415161718L).encode());
        m.put("transport_failed", new VideoMessage.TransportFailed(7, VideoMessage.TRANSPORT_HTTP, "HTTP 403", 0x0A0B0C0D).encode());
        return m;
    }

    static Map<String, String> vectors() throws IOException {
        Map<String, String> v = new LinkedHashMap<>();
        try (InputStream in = ProtocolVectorsTest.class.getResourceAsStream("/protocol-vectors.txt")) {
            assertNotNull(in, "protocol-vectors.txt");
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (line.isBlank() || line.startsWith("#") || line.startsWith("!")) continue;
                String[] parts = line.trim().split("\\s+");
                v.put(parts[0], parts[1]);
            }
        }
        return v;
    }

    /** To regenerate after a deliberate format change: ./gradlew test -PwriteVectors=$PWD/src/test/resources/protocol-vectors.txt */
    @Test
    void writeVectorsWhenAsked() throws IOException {
        String path = System.getProperty("sneakyav.writeVectors");
        if (path == null) return;
        StringBuilder out = new StringBuilder("# name hex: shared wire-format vectors, identical in SneakyAV and SneakyAVClient\n");
        samples().forEach((name, bytes) -> out.append(name).append(' ').append(HexFormat.of().formatHex(bytes)).append('\n'));
        out.append("# !name hex: malformed messages both sides refuse\n");
        byte[] seg = samples().get("segment"); // its 3-byte chunk cut to 2: the block is shorter than it says
        out.append("!segment_truncated_block ").append(HexFormat.of().formatHex(java.util.Arrays.copyOf(seg, seg.length - 1))).append('\n');
        // lengths within their limits but longer than what follows: refused before anything is allocated for them
        byte[] frame = samples().get("frame");
        java.nio.ByteBuffer f = java.nio.ByteBuffer.wrap(java.util.Arrays.copyOf(frame, frame.length - 1)); // its data byte gone
        f.putInt(frame.length - 5, AvProtocol.MAX_SERVER_PAYLOAD);
        out.append("!frame_block_longer_than_message ").append(HexFormat.of().formatHex(f.array())).append('\n');
        out.append("!want_string_longer_than_message ").append(HexFormat.of().formatHex(new byte[]{5, 0, 0, 0, 1, (byte) 0xEA, 0x60, 'a'})).append('\n');
        VideoMessage.Screen screen = (VideoMessage.Screen) VideoMessage.decode(samples().get("screen"));
        byte[] sc = samples().get("screen");
        byte[] cut = java.util.Arrays.copyOf(sc, sc.length - 4 * screen.mapIds().size());
        cut[cut.length - 2] = 0x03; // 1000 map ids, none there
        cut[cut.length - 1] = (byte) 0xE8;
        out.append("!screen_list_longer_than_message ").append(HexFormat.of().formatHex(cut)).append('\n');
        byte[] ack = samples().get("ack");
        out.append("!ack_truncated ").append(HexFormat.of().formatHex(java.util.Arrays.copyOf(ack, ack.length - 1))).append('\n');
        byte[] long_ = java.util.Arrays.copyOf(ack, ack.length + 1);
        out.append("!ack_trailing_byte ").append(HexFormat.of().formatHex(long_)).append('\n');
        java.nio.file.Files.writeString(java.nio.file.Path.of(path), out);
    }

    @Test
    void encodingsMatchTheSharedVectors() throws IOException {
        Map<String, String> vectors = vectors();
        Map<String, byte[]> samples = samples();
        assertEquals(vectors.keySet(), samples.keySet());
        samples.forEach((name, bytes) -> assertEquals(vectors.get(name), HexFormat.of().formatHex(bytes), name));
    }

    @Test
    void everyMessageDecodesToItself() throws IOException {
        for (Map.Entry<String, byte[]> e : samples().entrySet()) {
            byte[] bytes = e.getValue();
            boolean core = List.of("hello", "welcome", "ping", "pong", "status", "reset").contains(e.getKey());
            Object decoded = core ? CoreMessage.decode(bytes) : VideoMessage.decode(bytes);
            assertNotNull(decoded, e.getKey());
            byte[] again = core ? ((CoreMessage) decoded).encode() : ((VideoMessage) decoded).encode();
            assertArrayEquals(bytes, again, e.getKey());
        }
        VideoMessage.Play play = (VideoMessage.Play) VideoMessage.decode(samples().get("play"));
        assertEquals(MANIFEST, play.manifest());
        assertEquals(25843, play.port());
    }

    /** Lines "!name hex" in the vectors file: video messages both sides must refuse. */
    @Test
    void malformedVectorsAreRefused() throws IOException {
        int n = 0;
        try (InputStream in = ProtocolVectorsTest.class.getResourceAsStream("/protocol-vectors.txt")) {
            for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
                if (!line.startsWith("!")) continue;
                String[] parts = line.trim().split("\\s+");
                byte[] bytes = HexFormat.of().parseHex(parts[1]);
                assertThrows(IOException.class, () -> VideoMessage.decode(bytes), parts[0]);
                n++;
            }
        }
        assertEquals(6, n);
    }

    @Test
    void unknownTypesAreIgnored() throws IOException {
        assertNull(CoreMessage.decode(new byte[]{(byte) 200, 1, 2}));
        assertNull(VideoMessage.decode(new byte[]{(byte) 200}));
    }

    @Test
    void malformedInputThrows() {
        byte[] stop = new VideoMessage.Stop(1).encode();
        byte[] trailing = java.util.Arrays.copyOf(stop, stop.length + 1);
        assertThrows(IOException.class, () -> VideoMessage.decode(trailing));
        assertThrows(IOException.class, () -> VideoMessage.decode(java.util.Arrays.copyOf(stop, 3)));
        // a SEGMENT claiming a chunk larger than MAX_CHUNK
        byte[] seg = new VideoMessage.Segment(1, "a", 0, 0, -1, 0, new byte[0]).encode();
        java.nio.ByteBuffer.wrap(seg).putInt(seg.length - 4, VideoMessage.MAX_CHUNK + 1);
        assertThrows(IOException.class, () -> VideoMessage.decode(seg));
        // manifests out of bounds: patch a valid PLAY (type, screen, feed "x", codec "AV01", then fpsNum at 14, segments at 24)
        VideoMessage.Manifest ok = new VideoMessage.Manifest("x", "AV01", 30, 1, 30, 1, false, false,
                List.of(new VideoMessage.Rendition("s", 640, 360, 1)));
        byte[] good = new VideoMessage.Play(1, ok, 0, "", 1, "/v/x", "", 0, "", 1).encode();
        assertNotNull(assertDoesNotThrow(() -> VideoMessage.decode(good)));
        for (int[] patch : new int[][]{{14, 0}, {14, VideoMessage.MAX_FPS_NUM + 1}, {14, 61}, {18, 0}, {24, 0}, {24, -1}}) {
            byte[] bad = good.clone();
            java.nio.ByteBuffer.wrap(bad).putInt(patch[0], patch[1]);
            assertThrows(IOException.class, () -> VideoMessage.decode(bad), "offset " + patch[0] + " = " + patch[1]);
        }
        assertThrows(IllegalArgumentException.class, () -> new VideoMessage.Manifest("x", "AV01", 30, 1, 30, 0, false, false,
                List.of(new VideoMessage.Rendition("s", 640, 360, 1)))); // a finite feed with no segments
        assertDoesNotThrow(() -> new VideoMessage.Manifest("x", "AV01", 30, 1, 30, 0, false, true,
                List.of(new VideoMessage.Rendition("s", 640, 360, 1)))); // live may have none yet
        assertDoesNotThrow(() -> new VideoMessage.Manifest("x", "AV01", 60_000, 1001, 30, 1, false, false,
                List.of(new VideoMessage.Rendition("s", 640, 360, 1)))); // 59.94
        assertThrows(IllegalArgumentException.class, () -> new VideoMessage.Manifest("x", "AV01", 60_001, 1000, 30, 1, false, false,
                List.of(new VideoMessage.Rendition("s", 640, 360, 1)))); // over 60 fps
    }
}
