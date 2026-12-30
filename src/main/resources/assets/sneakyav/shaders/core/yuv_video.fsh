#version 330
#extension GL_ARB_separate_shader_objects : require

// YUV 4:2:0 (three R8 planes, each texture as wide as the decoder's stride) -> RGBA8 render target.
// One draw per target: the whole picture for a world-quad screen, or one map tile of it (UvRect picks the tile).
uniform sampler2D PlaneY;
uniform sampler2D PlaneU;
uniform sampler2D PlaneV;

layout(std140) uniform VideoParams {
    vec4 UvRect;     // xy = origin, zw = size of this target inside the picture, in picture UV (0..1, v down)
    vec4 PlaneScale; // xy = luma (width/strideY, 1), zw = chroma (chromaWidth/strideUV, 1)
    vec4 ChromaMax;  // x = max chroma u in texture UV (last valid texel centre), y = same for luma
    vec4 RowR;       // rgb = dot(Row, vec4(y, u, v, 1))
    vec4 RowG;
    vec4 RowB;
    vec4 Place;      // xy, zw = corners of the picture's place on this target, in shares of it: see-through outside
};

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    if (any(lessThan(texCoord, Place.xy)) || any(greaterThan(texCoord, Place.zw))) {
        fragColor = vec4(0.0);
        return;
    }
    vec2 uv = UvRect.xy + texCoord * UvRect.zw;
    if (any(lessThan(uv, vec2(0.0))) || any(greaterThan(uv, vec2(1.0)))) { // the bars beside a picture of another shape
        fragColor = vec4(0.0, 0.0, 0.0, 1.0);
        return;
    }
    vec2 uvY = vec2(min(uv.x * PlaneScale.x, ChromaMax.y), uv.y);
    vec2 uvC = vec2(min(uv.x * PlaneScale.z, ChromaMax.x), uv.y);
    vec4 yuv1 = vec4(texture(PlaneY, uvY).r, texture(PlaneU, uvC).r, texture(PlaneV, uvC).r, 1.0);
    fragColor = vec4(clamp(vec3(dot(RowR, yuv1), dot(RowG, yuv1), dot(RowB, yuv1)), 0.0, 1.0), 1.0);
}
