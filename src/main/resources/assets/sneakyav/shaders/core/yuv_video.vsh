#version 330
#extension GL_ARB_separate_shader_objects : require

// Full-screen triangle into the video target (same as minecraft:core/screentriangle, kept here so the mod does not
// depend on a vanilla shader name that may move).
layout(location = 0) out vec2 texCoord;

void main() {
    vec2 position = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2) * 2.0 - 1.0;
    #ifdef RENDERPEARL_DEPTH_IS_ZERO_TO_ONE
    float z = 0.0;
    #else
    float z = -1.0;
    #endif
    gl_Position = vec4(position, z, 1.0);
    texCoord = position * 0.5 + 0.5;
}
