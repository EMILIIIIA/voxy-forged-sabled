#version 450 core

layout(binding = 0) uniform sampler2D sceneDepthTex;
layout(location = 1) uniform ivec4 sourceViewport;
layout(location = 2) uniform mat4 sceneToLod;

in vec2 UV;

void main() {
    ivec2 lastPixel = textureSize(sceneDepthTex, 0) - 1;
    ivec2 pixel = sourceViewport.xy + ivec2(UV * vec2(sourceViewport.zw));
    float depth = texelFetch(sceneDepthTex, clamp(pixel, ivec2(0), lastPixel), 0).r;
    if (depth >= 1.0) discard;

    // Bias away from the camera before converting depth (different near planes).
    // This is only a conservative early reject. quads.frag still checks the exact
    // scene depth, including the source viewport offset and shader-pack scaling.
    float farBound = min(1.0, depth + 2e-6);
    vec4 clip = sceneToLod * vec4(UV * 2.0 - 1.0, farBound * 2.0 - 1.0, 1.0);
    gl_FragDepth = clip.w > 0.0 ? clamp(clip.z / clip.w * 0.5 + 0.5, 0.0, 1.0) : 1.0;
}
