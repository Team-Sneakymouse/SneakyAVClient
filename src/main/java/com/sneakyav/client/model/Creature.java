package com.sneakyav.client.model;

import com.mojang.blaze3d.vertex.PoseStack;
import com.sneakyav.protocol.ModelFile;
import com.sneakyav.protocol.ModelFile.Face;
import com.sneakyav.protocol.Playing;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.joml.Vector3f;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** One creature the mod draws, where the server's invisible entity for it is. */
final class Creature {
    /** It turns to a new direction in this time, as the parts would. */
    private static final float TURN_SECONDS = 0.1F;
    /** The server's entities take a tick to get where it says, so this does too: riders, names and held items are such entities. */
    static final long BEHIND = 50_000_000;
    /** What came in one go, after a hitch; more than this can't wait for its time. */
    static final int MAX_COMING = 16;
    /** Drawn while this far around it is in view. */
    private static final double REACH = 6;

    final ModelFile file;
    private final Pose pose;
    List<Playing> playing = new ArrayList<>();
    private Look look;
    long faces;
    private List<Layer> layers = List.of();
    /** Body, head to the side, head down. */
    private final float[] angles, from = new float[3], to = new float[3];
    private float turned = 1;
    private long last;
    /** What it does from a little later on. */
    private final ArrayDeque<Coming> coming = new ArrayDeque<>();

    private record Coming(long at, Runnable what) {
    }

    /**
     * {@code anchor}: the entity it is drawn at, an empty one of the server's that rides whatever the parts would, so it
     * is where they would be. {@code x, y, z}: its feet from there. {@code changes}: the bones that don't look as in the file.
     */
    record Look(int anchor, float x, float y, float z, float scale, int tint, Map<Integer, Change> changes) {

        Change change(ModelFile file, int bone) {
            Change change = changes.get(bone);
            return change == null ? new Change(tint, file, bone) : change;
        }

        /** How many faces a creature of {@code file} then has: one large part can be shown on many bones. */
        long faces(ModelFile file) {
            long faces = 0;
            for (int i = 0; i < file.bones().size(); i++) {
                Change change = change(file, i);
                if (change.like >= 0) faces += change.from.bones().get(change.like).faces().size();
            }
            return faces;
        }
    }

    /** {@code like}: the bone of {@code from} it is shown as; -1 for none. */
    record Change(int tint, ModelFile from, int like) {
    }

    /** What is drawn together. */
    private record Layer(ModelFile.Texture texture, boolean translucent, List<Part> parts) {
    }

    private record Part(int bone, int color, List<Face> faces) {
    }

    Creature(ModelFile file, float[] angles, long now) {
        this.file = file;
        this.angles = angles;
        System.arraycopy(angles, 0, from, 0, 3);
        System.arraycopy(angles, 0, to, 0, 3);
        last = now + BEHIND;
        pose = new Pose(file);
    }

    /** Before it is first drawn. */
    void state(List<Playing> playing) {
        this.playing = new ArrayList<>(playing);
    }

    void state(List<Playing> playing, long now) {
        later(now, () -> state(playing));
    }

    void look(Look look) {
        this.look = look;
        faces = look.faces(file);
        Map<String, Layer> all = new LinkedHashMap<>();
        for (int i = 0; i < file.bones().size(); i++) {
            Change change = look.change(file, i);
            if (change.like < 0) continue;
            for (Face face : change.from.bones().get(change.like).faces()) {
                ModelFile.Texture texture = change.from.textures().get(face.texture());
                List<Part> parts = all.computeIfAbsent(texture.key() + face.translucent(), k -> new Layer(texture, face.translucent(), new ArrayList<>())).parts;
                if (parts.isEmpty() || parts.getLast().bone != i) parts.add(new Part(i, 0xFF000000 | change.tint, new ArrayList<>()));
                parts.getLast().faces.add(face);
            }
        }
        layers = all.values().stream().sorted(Comparator.comparing(Layer::translucent)).toList();
    }

    /** The models it is drawn from. */
    void files(Set<ModelFile> into) {
        into.add(file);
        look.changes.values().forEach(change -> into.add(change.from));
    }

    void turn(float[] to, long now) {
        later(now, () -> {
            System.arraycopy(angles, 0, from, 0, 3);
            System.arraycopy(to, 0, this.to, 0, 3);
            turned = 0;
        });
    }

    private void later(long now, Runnable what) {
        if (coming.size() >= MAX_COMING) advance(coming.peek().at);
        coming.add(new Coming(now + BEHIND, what));
    }

    int waiting() {
        return coming.size();
    }

    void advance(long now) {
        while (!coming.isEmpty() && coming.peek().at <= now) {
            Coming next = coming.poll();
            step(next.at);
            next.what.run();
        }
        step(now);
    }

    private void step(long now) {
        if (now <= last) return;
        float seconds = Math.min(5, (now - last) / 1e9F);
        last = now;
        for (Playing p : playing) p.advance(seconds, file.animations().get(p.animation).loop(), file.animations().get(p.animation).length());
        playing.removeIf(p -> p.phase == Playing.Phase.GONE);
        turned = Math.min(1, turned + seconds / TURN_SECONDS);
        for (int i = 0; i < 3; i++) angles[i] = from[i] + (float) Math.IEEEremainder(to[i] - from[i], 2 * Math.PI) * turned;
    }

    void submit(long now, SubmitNodeCollector collector, PoseStack stack, Vec3 camera, Frustum frustum, Map<String, ModelLibrary.Picture> pictures) {
        advance(now);
        Minecraft minecraft = Minecraft.getInstance();
        Entity entity = minecraft.level == null ? null : minecraft.level.getEntity(look.anchor);
        if (entity == null) return;
        float partial = minecraft.getDeltaTracker().getGameTimeDeltaPartialTick(!minecraft.level.tickRateManager().isEntityFrozen(entity));
        Vec3 at = entity.getPosition(partial).add(look.x, look.y, look.z);
        if (frustum != null && !frustum.isVisible(new AABB(at, at).inflate(REACH * look.scale))) return;
        int light = minecraft.getEntityRenderDispatcher().getPackedLightCoords(entity, partial);
        pose.set(playing, angles[1], angles[2]);
        // drawn later in the frame, when this may have moved on
        Matrix4f[] bones = new Matrix4f[file.bones().size()];
        for (int i = 0; i < bones.length; i++) bones[i] = new Matrix4f(pose.bone(i));
        stack.pushPose();
        stack.translate(at.x - camera.x, at.y - camera.y, at.z - camera.z);
        stack.last().pose().rotateY(-angles[0]).scale(look.scale);
        for (Layer layer : layers) {
            ModelLibrary.Picture picture = pictures.get(layer.texture.key());
            if (picture == null) continue;
            float high = 1F / picture.steps(), top = layer.texture.step(now / 50_000_000, picture.steps()) * high;
            RenderType type = layer.translucent ? RenderTypes.itemTranslucent(picture.id()) : RenderTypes.itemCutout(picture.id());
            collector.submitCustomGeometry(stack, type, (p, buffer) -> {
                Matrix4f full = new Matrix4f();
                Matrix3f normals = new Matrix3f();
                Vector3f v = new Vector3f(), n = new Vector3f();
                for (Part part : layer.parts) {
                    p.pose().mul(bones[part.bone], full);
                    if (Math.abs(full.determinant3x3()) < 1e-9F) continue; // animations hide parts by making them tiny
                    full.normal(normals);
                    for (Face face : part.faces) {
                        normals.transform(n.set(face.normal())).normalize();
                        float[] c = face.corners();
                        for (int j = 0; j < 20; j += 5) {
                            full.transformPosition(v.set(c[j], c[j + 1], c[j + 2]));
                            buffer.addVertex(v.x, v.y, v.z, part.color, c[j + 3], top + c[j + 4] * high, OverlayTexture.NO_OVERLAY, light, n.x, n.y, n.z);
                        }
                    }
                }
            });
        }
        stack.popPose();
    }
}
