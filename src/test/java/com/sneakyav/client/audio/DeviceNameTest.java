package com.sneakyav.client.audio;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class DeviceNameTest {
    @Test
    void openAlsPrefixIsLeftOut() {
        assertEquals("Speakers (ZOOM H and F Series Audio)", AudioScreen.deviceName("OpenAL Soft on Speakers (ZOOM H and F Series Audio)"));
        assertEquals("Headset", AudioScreen.deviceName("Headset"));
        assertEquals("System default", AudioScreen.deviceName(""));
    }
}
