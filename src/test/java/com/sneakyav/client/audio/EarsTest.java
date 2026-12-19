package com.sneakyav.client.audio;

import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EarsTest {

    @Test
    void theHeadFacesWhereThePlayerLooks() {
        is(0, 0, 1, look(0, 0).forward()); // south
        is(-1, 0, 0, look(0, 90).forward()); // west
        is(0, -1, 0, look(90, 0).forward()); // down, with the top of the head to the south
        is(0, 0, 1, look(90, 0).up());
        is(0, 1, 0, look(0, 135).up());
    }

    private static Ears.Pose look(float xRot, float yRot) {
        return Ears.of(null, Vec3.ZERO, xRot, yRot);
    }

    private static void is(float x, float y, float z, Vector3fc v) {
        assertEquals(x, v.x(), 1e-5f);
        assertEquals(y, v.y(), 1e-5f);
        assertEquals(z, v.z(), 1e-5f);
    }
}
