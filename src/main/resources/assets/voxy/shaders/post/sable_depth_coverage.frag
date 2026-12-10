#version 450 core

layout(binding = 0) uniform sampler2D sceneDepthTex;
layout(location = 1) uniform ivec4 sourceViewport;

in vec2 UV;

void main() {
    ivec2 lastPixel = textureSize(sceneDepthTex, 0) - 1;
    ivec2 pixel = sourceViewport.xy + ivec2(UV * vec2(sourceViewport.zw));
    if (texelFetch(sceneDepthTex, clamp(pixel, ivec2(0), lastPixel), 0).r >= 1.0) discard;
}
