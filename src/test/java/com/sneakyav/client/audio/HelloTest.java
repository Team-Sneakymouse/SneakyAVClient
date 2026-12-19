package com.sneakyav.client.audio;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HelloTest {

    /**
     * What every SneakySendSound version decodes (Messages.decodeClient type 0): type byte, int protocol, UTF version;
     * then the feature bits, which servers before them don't read.
     */
    @Test
    void helloIsWhatOldAndNewServersDecode() throws IOException {
        byte[] bytes = AudioModule.helloBytes("0.2.0");
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
            assertEquals(0, in.readUnsignedByte());
            assertEquals(1, in.readInt());
            assertEquals("0.2.0", in.readUTF());
            assertEquals(AudioModule.RESTARTS_DOWNLOADS | AudioModule.HAVE_AFTER_DOWNLOAD | AudioModule.PLAY_REPORTS
                    | AudioModule.PLAYS_VOICES | AudioModule.SHOWS_NAMES, in.readInt());
            assertEquals(0, in.available());
        }
    }
}
