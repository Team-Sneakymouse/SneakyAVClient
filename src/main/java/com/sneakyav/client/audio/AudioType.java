package com.sneakyav.client.audio;

/** Voice chat's "3D audio type" setting: how it turns a place into sound. Each is as loud here as there. */
public enum AudioType {

    /** OpenAL places the sound. */
    NORMAL,
    /** Voice chat mixes left and right itself, with no front, back or height. A flat sound is louder than in the others. */
    REDUCED,
    /** Distance only, the same in both ears. */
    OFF;

    /** The setting as voice chat writes it. {@link #NORMAL}, its default, for anything else. */
    public static AudioType of(String setting) {
        for (AudioType type : values()) if (type.name().equalsIgnoreCase(setting)) return type;
        return NORMAL;
    }

    /**
     * How much of a sound at a point goes left and right with {@link #REDUCED}, as voice chat's PositionalAudioUtils
     * works it out. {@code pose} is the listener's position, forward and up, three each.
     */
    static float[] sides(float[] pose, double x, double y, double z) {
        // straight up or down, forward has no direction across: the top of the head says where it faces
        float turned = Math.abs(pose[4]) < 0.9999f ? 1 : pose[4] > 0 ? -1 : 1;
        int from = Math.abs(pose[4]) < 0.9999f ? 3 : 6;
        double facing = Math.toDegrees(Math.atan2(-pose[from] * turned, pose[from + 2] * turned));
        double angle = (Math.toDegrees(Math.atan2(-(x - pose[0]), z - pose[2])) - facing) % 360;
        if (angle <= -180) angle += 360;
        else if (angle > 180) angle -= 360;
        double side = angle / 180; // -1 to 1, right above 0; half way round is straight to that side
        if (side < -0.5) side = -1 - side;
        else if (side > 0.5) side = 1 - side;
        side *= 1 - Math.min(Math.abs(pose[1] - y) / 32, 1);
        double far = 1 - Math.abs(side) * 1.4; // the louder ear is 1, the other quieter by this much
        return even(side < 0 ? 1 : far, side < 0 ? far : 1);
    }

    /** Left and right, together as strong as one of them alone at 1. */
    static float[] even(double left, double right) {
        double power = Math.sqrt(left * left + right * right);
        return new float[] {(float) (left / power), (float) (right / power)};
    }
}
