package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ReceiveTest {

    private static DataInputStream chunk(int length, int actual) {
        byte[] message = AudioModule.bytes(AudioModule.CHUNK, out -> {
            out.writeUTF("ab".repeat(32));
            out.writeInt(0);
            out.writeInt(1);
            out.writeInt(length);
            out.write(new byte[actual]);
        });
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(message));
        try {
            in.readUnsignedByte();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        return in;
    }

    @Test
    void aChunkLengthIsCheckedBeforeAnythingIsAllocated() throws Exception {
        assertNull(AudioModule.readChunk(chunk(Integer.MAX_VALUE, 10)), "would be 2 GB");
        assertNull(AudioModule.readChunk(chunk(-1, 10)));
        assertNull(AudioModule.readChunk(chunk(100, 10)), "longer than the message");
        assertNull(AudioModule.readChunk(chunk(FileCache.MAX_CHUNK_BYTES + 1, FileCache.MAX_CHUNK_BYTES + 1)));
        AudioModule.Chunk ok = AudioModule.readChunk(chunk(10, 10));
        assertEquals(10, ok.data().length);
        assertArrayEquals(new byte[10], ok.data());
    }
}
