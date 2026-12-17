package com.sneakysoundclient;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HelloTest {

    /** What every SneakySendSound version decodes (Messages.decodeClient type 0): type byte, int protocol, UTF version. */
    @Test
    void helloIsWhatOldAndNewServersDecode() throws IOException {
        byte[] bytes = SneakySoundClient.helloBytes("0.2.0");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            assertEquals(0, in.readUnsignedByte());
            assertEquals(1, in.readInt());
            assertEquals("0.2.0", in.readUTF());
            assertEquals(0, in.available());
        }
    }
}
