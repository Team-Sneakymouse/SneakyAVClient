package com.sneakyav.client.model;

import com.sneakyav.protocol.ModelFile;
import com.sneakyav.protocol.ModelFile.Loop;
import com.sneakyav.protocol.ModelFile.Track;
import com.sneakyav.protocol.ModelFile.Way;
import com.sneakyav.protocol.Playing;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelTest {
    private static final float NEAR = 1e-4F;

    /** A body one block up with a head one block before it; "nod" turns the head and "big" doubles the body. */
    private static byte[] file(int headsParent) throws IOException {
        return file(headsParent, 1);
    }

    private static byte[] file(int headsParent, float nodsLength) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeInt(ModelFile.MAGIC);
            out.writeInt(1);
            out.write(new byte[32]);
            out.write(new byte[]{1, 1, 0, 0}); // one frame
            out.writeInt(2);
            bone(out, "body", -1, 0, 1, 0);
            out.writeInt(0);
            bone(out, "h_head", headsParent, 0, 0, 1);
            out.writeInt(1);
            out.writeByte(0);
            out.writeBoolean(false);
            floats(out, new float[23]);
            out.writeInt(2);
            out.writeUTF("nod");
            out.writeByte(Loop.LOOP.ordinal());
            out.writeFloat(nodsLength);
            out.writeInt(1);
            track(out, 1, ModelFile.ROTATION, new float[]{0, 1}, 0, 0, 0, (float) Math.PI, 0, 0);
            out.writeUTF("big");
            out.writeByte(Loop.ONCE.ordinal());
            out.writeFloat(1);
            out.writeInt(1);
            track(out, 0, ModelFile.SCALE, new float[]{0}, 2, 2, 2);
        }
        return bytes.toByteArray();
    }

    private static void bone(DataOutputStream out, String name, int parent, float... at) throws IOException {
        out.writeUTF(name);
        out.writeShort(parent);
        floats(out, at);
        floats(out, 0, 0, 0);
    }

    private static void track(DataOutputStream out, int bone, int channel, float[] times, float... values) throws IOException {
        out.writeShort(bone);
        out.writeByte(channel);
        out.writeInt(times.length);
        floats(out, times);
        out.write(new byte[times.length]); // straight
        floats(out, values);
        floats(out, values);
    }

    private static void floats(DataOutputStream out, float... floats) throws IOException {
        for (float f : floats) out.writeFloat(f);
    }

    private static Playing playing(int animation, float time) {
        Playing p = new Playing(animation);
        p.phase = Playing.Phase.PLAY;
        p.time = time;
        p.speed = 1;
        return p;
    }

    private static float[] at(Pose pose, int bone, float x, float y, float z) {
        Vector3f v = pose.bone(bone).transformPosition(new Vector3f(x, y, z));
        return new float[]{v.x, v.y, v.z};
    }

    @Test
    void bonesFollowTheirParentsAndAnimations() throws IOException {
        ModelFile model = ModelFile.read(file(0));
        Pose pose = new Pose(model);
        pose.set(List.of(), 0, 0);
        assertArrayEquals(new float[]{0, 1, 2}, at(pose, 1, 0, 0, 1), NEAR);
        pose.set(List.of(playing(0, 0.5F)), 0, 0); // half of half a turn: what was before it is above or below
        assertArrayEquals(new float[]{0, 2, 1}, at(pose, 1, 0, 0, 1), NEAR);
        pose.set(List.of(playing(1, 0), playing(1, 0)), 0, 0); // scales multiply
        assertArrayEquals(new float[]{0, 1, 8}, at(pose, 1, 0, 0, 1), NEAR);
    }

    @Test
    void anOverrideGivesWayToTheOthersAsItFades() throws IOException {
        Pose pose = new Pose(ModelFile.read(file(0)));
        Playing over = playing(1, 0), other = playing(1, 0);
        over.overrides = true;
        pose.set(List.of(over, other), 0, 0);
        assertArrayEquals(new float[]{0, 1, 4}, at(pose, 1, 0, 0, 1), NEAR); // not twice as big twice
        over.phase = Playing.Phase.OUT;
        over.out = 0.5F;
        pose.set(List.of(over), 0, 0);
        assertArrayEquals(new float[]{0, 1, 3}, at(pose, 1, 0, 0, 1), NEAR);
        pose.set(List.of(over, other), 0, 0);
        assertArrayEquals(new float[]{0, 1, 4}, at(pose, 1, 0, 0, 1), NEAR);
    }

    @Test
    void goesOnTheSameInOneStepOrMany() {
        for (Loop loop : Loop.values()) {
            Playing once = playing(0, 0), often = playing(0, 0);
            for (Playing p : List.of(once, often)) {
                p.phase = Playing.Phase.IN;
                p.inSeconds = 0.2F;
                p.outSeconds = 0.5F;
                p.pauses = true;
            }
            once.advance(1.4F, loop, 1);
            for (int i = 0; i < 28; i++) often.advance(Playing.TICK, loop, 1);
            assertEquals(once.phase, often.phase);
            assertEquals(once.time, often.time, 1e-3F);
            assertEquals(once.weight(), often.weight(), 1e-3F);
        }
    }

    @Test
    void whatTheServerSaysHappensATickLaterHoweverLongTheFrames() throws IOException {
        for (long frame : new long[]{5_000_000, 400_000_000}) {
            Creature creature = new Creature(ModelFile.read(file(0)), new float[3], 0);
            creature.state(List.of(playing(0, 0)));
            creature.state(List.of(playing(1, 0)), 100_000_000);
            for (long now = 0; now <= 400_000_000; now += frame) {
                creature.advance(now);
                if (now == 0) assertEquals(0, creature.playing.getFirst().time);
                if (now == 145_000_000) assertEquals(0.095F, creature.playing.getFirst().time, 1e-3F);
            }
            assertEquals(1, creature.playing.getFirst().animation);
            assertEquals(0.25F, creature.playing.getFirst().time, 1e-3F);
        }
    }

    @Test
    void whatWaitsWhileNothingIsDrawnStaysSmall() throws IOException {
        Creature creature = new Creature(ModelFile.read(file(0)), new float[3], 0);
        for (int i = 1; i <= 10_000; i++) creature.turn(new float[3], i * 50_000_000L);
        assertTrue(creature.waiting() <= Creature.MAX_COMING);
    }

    @Test
    void backwardsEndsAtItsStartAndAStillLoopStays() {
        Playing p = playing(0, 1);
        p.speed = -1;
        p.advance(0.5F, Loop.ONCE, 1);
        assertEquals(0.5F, p.time, 1e-3F);
        p.advance(0.6F, Loop.ONCE, 1);
        assertEquals(Playing.Phase.GONE, p.phase);
        Playing still = playing(0, 0);
        still.advance(5, Loop.LOOP, 0);
        assertEquals(Playing.Phase.PLAY, still.phase);
    }

    @Test
    void aLengthOfMinusZeroIsZero() throws IOException {
        float length = ModelFile.read(file(0, -0F)).animations().get(0).length();
        Playing p = playing(0, 0);
        p.advance(0.05F, Loop.HOLD, length); // would throw
        assertEquals(0, p.time);
    }

    @Test
    void curvesAndStepsBetweenKeys() {
        float[] times = {0, 1, 2}, values = {0, 0, 0, 1, 1, 1, 0, 0, 0}, value = new float[3];
        Way s = Way.STRAIGHT, c = Way.CURVE;
        new Track(times, new Way[]{c, s, s}, values, values).at(0.5F, value);
        assertEquals(0.5625F, value[0], NEAR);
        new Track(times, new Way[]{s, c, s}, values, values).at(1.5F, value); // a curved key bends both sides
        assertEquals(0.5625F, value[0], NEAR);
        new Track(times, new Way[]{Way.STEP, s, s}, values, values).at(0.99F, value);
        assertEquals(0, value[0]);
        new Track(times, new Way[]{Way.STEP, s, s}, values, values).at(1, value);
        assertEquals(1, value[0]);
    }

    @Test
    void theHeadLooksAroundItsOwnJoint() throws IOException {
        Pose pose = new Pose(ModelFile.read(file(0)));
        float quarter = (float) Math.PI / 2;
        pose.set(List.of(), quarter, 0);
        assertArrayEquals(new float[]{-1, 1, 1}, at(pose, 1, 0, 0, 1), NEAR); // to its right
        pose.set(List.of(), 0, quarter);
        assertArrayEquals(new float[]{0, 0, 1}, at(pose, 1, 0, 0, 1), NEAR); // down
        pose.set(List.of(), quarter, 0);
        assertArrayEquals(new float[]{0, 1, 1}, at(pose, 0, 0, 0, 1), NEAR); // not the body
    }

    @Test
    void picturesGoThroughTheirFrames() {
        ModelFile.Texture plain = new ModelFile.Texture("a", 3, 2, false, new byte[0]), ordered = new ModelFile.Texture("a", 3, 2, false, new byte[]{2, 0});
        assertArrayEquals(new int[]{0, 0, 1, 1, 2, 2, 0}, java.util.stream.IntStream.range(0, 7).map(t -> plain.step(t, 3)).toArray());
        assertArrayEquals(new int[]{2, 2, 0, 0, 2}, java.util.stream.IntStream.range(0, 5).map(t -> ordered.step(t, 3)).toArray());
        assertEquals(5, new ModelFile.Texture("a", 3, 2, true, new byte[0]).step(11, 6)); // frames between worked out
        assertEquals(200, new ModelFile.Texture("a", 201, 1, false, new byte[]{(byte) 200}).step(0, 201));
        assertEquals(0x7F404040, ModelLibrary.mix(0, 0xFF808080, 1, 2));
    }

    @Test
    void aBadModelGivesItsMemoryBack() throws IOException {
        AtomicLong room = new AtomicLong(1 << 20);
        assertThrows(IOException.class, () -> unpacked(file(1), room)); // found only after some was taken
        assertEquals(1 << 20, room.get());
        assertThrows(IOException.class, () -> ModelLibrary.unpacked(null, "0".repeat(64), ModelFile.zip(file(0)), room)); // another's name
        assertEquals(1 << 20, room.get());
        long taken = unpacked(file(0), room).bytes();
        assertTrue(taken > 0);
        assertEquals((1 << 20) - taken, room.get());
    }

    private static ModelLibrary.Unpacked unpacked(byte[] file, AtomicLong room) throws IOException {
        return ModelLibrary.unpacked(null, ModelFile.hash(file), ModelFile.zip(file), room);
    }

    @Test
    void writesWhatItReads() throws IOException {
        assertArrayEquals(file(0), ModelFile.read(file(0)).write());
        assertArrayEquals(file(0), ModelFile.unzip(ModelFile.zip(file(0))));
    }

    @Test
    void downloadsOnlyFromTheHostsAllowed() {
        Set<String> mine = Set.of("127.0.0.1");
        for (String good : List.of("https://resourcepack.rawb.tv/models/", "https://resourcepack.rawb.tv/", "http://127.0.0.1:8000/a/b/")) assertNotNull(ModelSource.of(good, mine), good);
        for (String bad : List.of("", "http://resourcepack.rawb.tv/models/", "https://example.com/", "https://resourcepack.rawb.tv.example.com/", "https://resourcepack.rawb.tv:81/",
                "https://a@resourcepack.rawb.tv/", "https://resourcepack.rawb.tv/models", "https://resourcepack.rawb.tv/x?/", "https://resourcepack.rawb.tv/../", "file:///etc/", "ftp://127.0.0.1/", "https:// /"))
            assertNull(ModelSource.of(bad, mine), bad);
        assertNull(ModelSource.of("http://127.0.0.1:8000/", Set.of()));
    }

    @Test
    void theStoreLetsGoOfTheOldest(@TempDir Path folder) throws IOException {
        ModelStore store = new ModelStore(folder);
        for (int i = 0; i < 4; i++) {
            store.write(ModelFile.hash(new byte[]{(byte) i}), new byte[100]);
            Files.setLastModifiedTime(folder.resolve(ModelFile.hash(new byte[]{(byte) i})), FileTime.fromMillis(1000L * (4 - i)));
        }
        Files.writeString(folder.resolve("other"), "not ours");
        ModelStore small = new ModelStore(folder, 250);
        assertNotNull(small.read(ModelFile.hash(new byte[]{0}))); // the newest
        assertNull(small.read(ModelFile.hash(new byte[]{3})));
        assertTrue(Files.exists(folder.resolve("other")));
        for (int i = 10; i < 30; i++) small.write(ModelFile.hash(new byte[]{(byte) i}), new byte[100]); // also while the game runs
        try (var files = Files.list(folder)) {
            assertTrue(files.count() <= 3);
        }
        small.write(ModelFile.hash(new byte[]{9}), new byte[300]); // never fits
        assertNull(small.read(ModelFile.hash(new byte[]{9})));
    }

    @Test
    void aPictureUnpacksToNoMoreThanItsSize() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_ARGB), "png", bytes);
        assertTrue(ModelLibrary.fits(java.nio.ByteBuffer.wrap(bytes.toByteArray()), 64 * (64 * 4 + 1)));
        assertFalse(ModelLibrary.fits(java.nio.ByteBuffer.wrap(bytes.toByteArray()), 64 * 64 * 4));
        byte[] odd = bytes.toByteArray();
        System.arraycopy("CgBI".getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, odd, 12, 4);
        assertFalse(ModelLibrary.fits(java.nio.ByteBuffer.wrap(odd), 1 << 20));
        assertFalse(ModelLibrary.fits(java.nio.ByteBuffer.wrap(Arrays.copyOf(bytes.toByteArray(), bytes.size() - 12)), 1 << 20)); // cut short
    }

    @Test
    void countsWhatSwappedPartsAdd() throws IOException {
        ModelFile model = ModelFile.read(file(0));
        int body = model.bones().get(0).faces().size(), head = model.bones().get(1).faces().size();
        assertNotEquals(body, head);
        assertEquals(body + head, new Creature.Look(0, 0, 0, 0, 1, 0, Map.of()).faces(model));
        assertEquals(2 * head, new Creature.Look(0, 0, 0, 0, 1, 0, Map.of(0, new Creature.Change(0, model, 1))).faces(model));
        assertEquals(body, new Creature.Look(0, 0, 0, 0, 1, 0, Map.of(1, new Creature.Change(0, model, -1))).faces(model));
    }

    @Test
    void aLoopTakesItsPauseAlong() {
        Playing p = playing(0, 0);
        p.pauses = true;
        p.advance(1.05F * 3 + 0.525F, Loop.LOOP, 1); // a second and a tick each time
        assertEquals(0.5F, p.time, 1e-3F);
    }

    @Test
    void refusesWhatIsBroken() throws IOException {
        assertThrows(IOException.class, () -> ModelFile.read(file(1))); // its own parent
        assertThrows(IOException.class, () -> ModelFile.read(new byte[100]));
        byte[] whole = file(0);
        assertThrows(IOException.class, () -> ModelFile.read(Arrays.copyOf(whole, whole.length - 20)));
        assertThrows(IOException.class, () -> ModelFile.read(file(0, -1)));
        assertThrows(IOException.class, () -> ModelFile.read(whole, bytes -> false)); // no memory left
    }
}
