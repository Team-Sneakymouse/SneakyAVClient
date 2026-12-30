package com.sneakyav.client.model;

import com.sneakyav.protocol.ModelFile;
import com.sneakyav.protocol.ModelFile.Bone;
import com.sneakyav.protocol.ModelFile.Track;
import com.sneakyav.protocol.Playing;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.Arrays;
import java.util.List;

/** Where a creature's bones are while it plays {@code playing}. */
public final class Pose {
    private final ModelFile model;
    private final Matrix4f[] bones;
    /** Those that look where the creature looks; null for others. */
    private final Matrix4f[] heads;
    private final Matrix4f look = new Matrix4f();
    private final Vector3f at = new Vector3f();
    private final Quaternionf turn = new Quaternionf(), start = new Quaternionf();
    private final Vector3f euler = new Vector3f();
    private final float[] none = new float[3], sum = new float[3], one = new float[3];

    public Pose(ModelFile model) {
        this.model = model;
        bones = new Matrix4f[model.bones().size()];
        Arrays.setAll(bones, i -> new Matrix4f());
        heads = new Matrix4f[bones.length];
        Arrays.setAll(heads, i -> model.bones().get(i).head() ? new Matrix4f() : null);
    }

    /** From the bone to the creature's feet, in blocks, before it is turned. */
    public Matrix4f bone(int bone) {
        return heads[bone] == null ? bones[bone] : heads[bone];
    }

    /** The head's turn is relative to the body, in radians: to its right, and down. */
    public void set(List<Playing> playing, float headYaw, float headPitch) {
        List<Bone> all = model.bones();
        for (int i = 0; i < all.size(); i++) {
            Bone bone = all.get(i);
            Matrix4f to = bone.parent() < 0 ? bones[i].identity() : bones[i].set(bones[bone.parent()]);
            // the files look along -z, creatures along +z: x and z are the other way around
            all(playing, i, ModelFile.POSITION);
            at.set(bone.at()[0] - sum[0], bone.at()[1] + sum[1], bone.at()[2] - sum[2]);
            (bone.parent() >= 0 ? bone(bone.parent()) : to).transformPosition(at);
            to.setTranslation(at);
            all(playing, i, ModelFile.ROTATION);
            to.rotateZYX(bone.turned()[2] - sum[2], bone.turned()[1] + sum[1], bone.turned()[0] - sum[0]);
            all(playing, i, ModelFile.SCALE);
            if (bone.head()) {
                // The head turns as seen from the whole creature, whatever its parents do. What hangs on it goes where the head
                // goes but is turned a little differently: measured, and what players see from ModelEngine.
                look.rotationY(-headYaw).rotateX(headPitch);
                to.setTranslation(0, 0, 0);
                look.mul(to, to);
                heads[i].set(to).scale(sum[0], sum[1], sum[2]).setTranslation(at);
                look.mul(to, to);
                to.mul(look.transpose());
            }
            to.scale(sum[0], sum[1], sum[2]).setTranslation(at);
        }
    }

    /**
     * What all animations together do to one bone: they add up, and scales multiply. The first that overrides replaces the
     * others where it moves the same, and gives way to them as it fades.
     */
    private void all(List<Playing> playing, int bone, int channel) {
        boolean scale = channel == ModelFile.SCALE;
        Arrays.fill(sum, scale ? 1 : 0);
        Playing over = null;
        for (int i = 0; i < playing.size(); i++) {
            Playing p = playing.get(i);
            Track track = track(p, bone, channel);
            if (track == null) continue;
            if (p.overrides) {
                if (over == null) over = p;
                continue;
            }
            track.at(p.at(), one);
            float weight = p.weight();
            if (channel == ModelFile.ROTATION && weight < 1) {
                // part of the way as one turn, so whole spins an animation ended with don't unwind
                between(none, one, weight, one);
                weight = 1;
            }
            for (int axis = 0; axis < 3; axis++) {
                if (scale) sum[axis] *= 1 + (one[axis] - 1) * weight;
                else sum[axis] += one[axis] * weight;
            }
        }
        if (over == null) return;
        track(over, bone, channel).at(over.at(), one);
        if (channel == ModelFile.ROTATION && over.weight() < 1) between(sum, one, over.weight(), sum);
        else for (int axis = 0; axis < 3; axis++) sum[axis] += (one[axis] - sum[axis]) * over.weight();
    }

    /** {@code part} of the way from one turn to another, the short way around. */
    private void between(float[] from, float[] to, float part, float[] into) {
        turn.rotationZYX(to[2], to[1], to[0]);
        start.rotationZYX(from[2], from[1], from[0]).slerp(turn, part).getEulerAnglesZYX(euler);
        into[0] = euler.x;
        into[1] = euler.y;
        into[2] = euler.z;
    }

    private Track track(Playing p, int bone, int channel) {
        return model.animations().get(p.animation).tracks()[bone][channel];
    }
}
