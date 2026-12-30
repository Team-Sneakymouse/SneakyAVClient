package com.sneakyav.client.video.gpu;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * The std140 uniform block of yuv_video.fsh (7 x vec4 = 112 bytes): which part of the picture a target shows, how
 * the stride-wide plane textures map to picture UV, and the YUV->RGB matrix rows (offsets folded in). No Minecraft
 * classes, so it is unit tested.
 */
public final class VideoParams {
    public static final int SIZE = 112;

    /** BT.709, limited range: what the packager encodes (tools/package_vod.py). */
    private static final double KR = 0.2126, KB = 0.0722;

    /** rows[3][4]: rgb = row . (y, u, v, 1), inputs normalised 0..1 as sampled from R8 textures. */
    public static float[][] rows() {
        double kg = 1 - KR - KB;
        double ys = 255.0 / 219, yo = 16.0 / 255;
        double cs = 255.0 / 224, co = 128.0 / 255;
        double rv = 2 * (1 - KR), bu = 2 * (1 - KB);
        double gu = -2 * KB * (1 - KB) / kg, gv = -2 * KR * (1 - KR) / kg;
        double[][] k = {{0, rv}, {gu, gv}, {bu, 0}};
        float[][] r = new float[3][4];
        for (int i = 0; i < 3; i++) {
            double a = k[i][0] * cs, b = k[i][1] * cs;
            r[i][0] = (float) ys;
            r[i][1] = (float) a;
            r[i][2] = (float) b;
            r[i][3] = (float) (-ys * yo - a * co - b * co);
        }
        return r;
    }

    /** A target showing tx, ty, tw, th of the picture, in its pixels (all of it for a full target). */
    public static ByteBuffer pack(ByteBuffer out, int picW, int picH, int strideY, int strideUV,
                                  int tx, int ty, int tw, int th) {
        return pack(out, picW, picH, strideY, strideUV,
                MapPicture.Part.inside((float) tx / picW, (float) ty / picH, (float) tw / picW, (float) th / picH));
    }

    public static ByteBuffer pack(ByteBuffer out, int picW, int picH, int strideY, int strideUV, MapPicture.Part part) {
        out.order(ByteOrder.nativeOrder());
        int cw = (picW + 1) / 2;
        out.putFloat(part.u()).putFloat(part.v()).putFloat(part.w()).putFloat(part.h());
        out.putFloat((float) picW / strideY).putFloat(1f).putFloat((float) cw / strideUV).putFloat(1f);
        out.putFloat((cw - 0.5f) / strideUV).putFloat((picW - 0.5f) / strideY).putFloat(0f).putFloat(0f);
        for (float[] row : rows()) for (float f : row) out.putFloat(f);
        out.putFloat(part.left()).putFloat(part.top()).putFloat(part.right()).putFloat(part.bottom());
        return out;
    }
}
