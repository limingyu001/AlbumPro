package com.storyforge.albumpro.render

import android.opengl.GLES30

/**
 * 一个 GL 上下文内的全部着色器程序、uniform 位置与共享四边形 VAO。
 * 环境、照片、牌位/按钮、高亮描边、注视光标、畸变通道各自独立。
 */
class GlResources {
    var envProgram = 0; private set
    var envWorldFromCamLoc = -1; private set
    var envTanLoc = -1; private set
    var envCubeLoc = -1; private set

    var photoProgram = 0; private set
    var photoViewProjLoc = -1; private set
    var photoModelLoc = -1; private set
    var photoTexLoc = -1; private set
    var photoHighlightLoc = -1; private set

    var overlayProgram = 0; private set
    var overlayViewProjLoc = -1; private set
    var overlayModelLoc = -1; private set
    var overlayTexLoc = -1; private set

    var outlineProgram = 0; private set
    var outlineViewProjLoc = -1; private set
    var outlineModelLoc = -1; private set
    var outlineColorLoc = -1; private set

    var cursorProgram = 0; private set
    var cursorViewProjLoc = -1; private set
    var cursorModelLoc = -1; private set
    var cursorProgressLoc = -1; private set
    var cursorActiveLoc = -1; private set

    var distortionProgram = 0; private set
    var distEyeTexLoc = -1; private set
    var distAspectLoc = -1; private set
    var distShiftLoc = -1; private set
    var distTanHalfLoc = -1; private set
    var distSrcTanHalfLoc = -1; private set
    var distK1Loc = -1; private set
    var distK2Loc = -1; private set
    var distChromaLoc = -1; private set

    val quad = QuadVao()

    fun init() {
        envProgram = GlUtil.createProgram(ENV_VS, ENV_FS)
        envWorldFromCamLoc = GLES30.glGetUniformLocation(envProgram, "uWorldFromCam")
        envTanLoc = GLES30.glGetUniformLocation(envProgram, "uTan")
        envCubeLoc = GLES30.glGetUniformLocation(envProgram, "uEnvCube")

        photoProgram = GlUtil.createProgram(QUAD_MODEL_VS, PHOTO_FS)
        photoViewProjLoc = GLES30.glGetUniformLocation(photoProgram, "uViewProj")
        photoModelLoc = GLES30.glGetUniformLocation(photoProgram, "uModel")
        photoTexLoc = GLES30.glGetUniformLocation(photoProgram, "uTex")
        photoHighlightLoc = GLES30.glGetUniformLocation(photoProgram, "uHighlight")

        overlayProgram = GlUtil.createProgram(QUAD_MODEL_VS, OVERLAY_FS)
        overlayViewProjLoc = GLES30.glGetUniformLocation(overlayProgram, "uViewProj")
        overlayModelLoc = GLES30.glGetUniformLocation(overlayProgram, "uModel")
        overlayTexLoc = GLES30.glGetUniformLocation(overlayProgram, "uTex")

        outlineProgram = GlUtil.createProgram(QUAD_MODEL_VS, OUTLINE_FS)
        outlineViewProjLoc = GLES30.glGetUniformLocation(outlineProgram, "uViewProj")
        outlineModelLoc = GLES30.glGetUniformLocation(outlineProgram, "uModel")
        outlineColorLoc = GLES30.glGetUniformLocation(outlineProgram, "uColor")

        cursorProgram = GlUtil.createProgram(CURSOR_VS, CURSOR_FS)
        cursorViewProjLoc = GLES30.glGetUniformLocation(cursorProgram, "uViewProj")
        cursorModelLoc = GLES30.glGetUniformLocation(cursorProgram, "uModel")
        cursorProgressLoc = GLES30.glGetUniformLocation(cursorProgram, "uProgress")
        cursorActiveLoc = GLES30.glGetUniformLocation(cursorProgram, "uActive")

        distortionProgram = GlUtil.createProgram(DISTORTION_VS, DISTORTION_FS)
        distEyeTexLoc = GLES30.glGetUniformLocation(distortionProgram, "uEyeTex")
        distAspectLoc = GLES30.glGetUniformLocation(distortionProgram, "uAspect")
        distShiftLoc = GLES30.glGetUniformLocation(distortionProgram, "uShift")
        distTanHalfLoc = GLES30.glGetUniformLocation(distortionProgram, "uTanHalfY")
        distSrcTanHalfLoc = GLES30.glGetUniformLocation(distortionProgram, "uSrcTanHalfY")
        distK1Loc = GLES30.glGetUniformLocation(distortionProgram, "uK1")
        distK2Loc = GLES30.glGetUniformLocation(distortionProgram, "uK2")
        distChromaLoc = GLES30.glGetUniformLocation(distortionProgram, "uChroma")

        quad.create()
        GlUtil.requireNoError("GlResources.init")
    }

    fun release() {
        val programs = intArrayOf(
            envProgram, photoProgram, overlayProgram, outlineProgram, cursorProgram, distortionProgram
        )
        for (p in programs) if (p != 0) GLES30.glDeleteProgram(p)
        envProgram = 0; photoProgram = 0; overlayProgram = 0
        outlineProgram = 0; cursorProgram = 0; distortionProgram = 0
        quad.release()
    }

    companion object {
        private const val QUAD_MODEL_VS = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uViewProj;
uniform mat4 uModel;
out vec2 vUv;
void main() {
    vUv = aUv;
    gl_Position = uViewProj * uModel * vec4(aPos, 0.0, 1.0);
}
"""

        private const val PHOTO_FS = """#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uTex;
uniform float uHighlight;
out vec4 fragColor;
const float INSET = 0.05;
void main() {
    vec2 uv = (vUv - vec2(INSET)) / (1.0 - 2.0 * INSET);
    vec3 frameCol = mix(vec3(0.965, 0.925, 0.855), vec3(1.0, 0.72, 0.22), uHighlight);
    if (uv.x < 0.0 || uv.x > 1.0 || uv.y < 0.0 || uv.y > 1.0) {
        float edge = min(min(vUv.x, 1.0 - vUv.x), min(vUv.y, 1.0 - vUv.y));
        vec3 f = frameCol * mix(0.80, 1.0, smoothstep(0.0, 0.035, edge));
        fragColor = vec4(f, 1.0);
        return;
    }
    vec3 col = texture(uTex, vec2(uv.x, 1.0 - uv.y)).rgb;
    col = mix(col, col * 1.07 + vec3(0.03, 0.025, 0.0), uHighlight);
    float innerEdge = min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y));
    float shade = smoothstep(0.0, 0.035, innerEdge);
    col *= mix(0.72, 1.0, shade);
    fragColor = vec4(col, 1.0);
}
"""

        private const val OVERLAY_FS = """#version 300 es
precision highp float;
in vec2 vUv;
uniform sampler2D uTex;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(uTex, vec2(vUv.x, 1.0 - vUv.y)).rgb, 1.0);
}
"""

        private const val OUTLINE_FS = """#version 300 es
precision highp float;
in vec2 vUv;
uniform vec4 uColor;
out vec4 fragColor;
void main() {
    float edge = min(min(vUv.x, 1.0 - vUv.x), min(vUv.y, 1.0 - vUv.y));
    float alpha = 1.0 - smoothstep(0.045, 0.085, edge);
    if (alpha <= 0.001) discard;
    fragColor = vec4(uColor.rgb, uColor.a * alpha);
}
"""

        private const val CURSOR_VS = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aPos;
layout(location = 1) in vec2 aUv;
uniform mat4 uViewProj;
uniform mat4 uModel;
out vec2 vUv;
void main() {
    vUv = aUv * 2.0 - 1.0;
    gl_Position = uViewProj * uModel * vec4(aPos, 0.0, 1.0);
}
"""

        private const val CURSOR_FS = """#version 300 es
precision highp float;
in vec2 vUv;
uniform float uProgress;
uniform float uActive;
out vec4 fragColor;
const float PI = 3.14159265;
void main() {
    vec2 p = vUv;
    float r = length(p);
    float aa = max(fwidth(r), 0.0015);
    float shadowDot = 1.0 - smoothstep(0.10, 0.10 + aa, r);
    float shadowRing = smoothstep(0.56 - aa, 0.56, r) * (1.0 - smoothstep(0.74, 0.74 + aa, r));
    float shadow = max(shadowDot, shadowRing);
    float dotm = 1.0 - smoothstep(0.065, 0.065 + aa, r);
    float ring = smoothstep(0.60 - aa, 0.60, r) * (1.0 - smoothstep(0.68, 0.68 + aa, r));
    float angle = atan(p.x, p.y);
    float norm = angle / (2.0 * PI);
    if (norm < 0.0) norm += 1.0;
    float prog = clamp(uProgress, 0.0, 1.0);
    float arcMask;
    if (prog >= 0.999) {
        arcMask = ring;
    } else {
        arcMask = ring * (1.0 - smoothstep(prog - 0.006, prog + 0.006, norm)) * step(0.001, prog);
    }
    float track = ring * 0.40 * step(0.001, prog) * (1.0 - arcMask);

    vec3 col = vec3(0.0);
    float alpha = shadow * 0.45;
    col = mix(col, vec3(1.0), dotm);
    alpha = max(alpha, dotm);
    col = mix(col, vec3(1.0), track);
    alpha = max(alpha, track);
    vec3 arcCol = mix(vec3(1.0), vec3(1.0, 0.76, 0.28), uActive);
    col = mix(col, arcCol, arcMask);
    alpha = max(alpha, arcMask);
    fragColor = vec4(col, alpha);
}
"""

        private const val ENV_VS = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aPos;
out vec2 vNdc;
void main() {
    vNdc = aPos;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        private const val ENV_FS = """#version 300 es
precision highp float;
in vec2 vNdc;
uniform mat3 uWorldFromCam;
uniform vec2 uTan;
uniform samplerCube uEnvCube;
out vec4 fragColor;
void main() {
    vec3 dirCam = normalize(vec3(vNdc.x * uTan.x, vNdc.y * uTan.y, -1.0));
    vec3 dirWorld = uWorldFromCam * dirCam;
    fragColor = vec4(texture(uEnvCube, dirWorld).rgb, 1.0);
}
"""

        private const val DISTORTION_VS = """#version 300 es
precision highp float;
layout(location = 0) in vec2 aPos;
out vec2 vNdc;
void main() {
    vNdc = aPos;
    gl_Position = vec4(aPos, 0.0, 1.0);
}
"""

        private const val DISTORTION_FS = """#version 300 es
precision highp float;
in vec2 vNdc;
uniform sampler2D uEyeTex;
uniform float uAspect;
uniform vec2 uShift;
uniform float uTanHalfY;
uniform float uSrcTanHalfY;
uniform float uK1;
uniform float uK2;
uniform float uChroma;
out vec4 fragColor;
void main() {
    vec2 ndc = vNdc - uShift;
    vec2 p = vec2(ndc.x * uAspect, ndc.y);
    float rCorner = sqrt(uAspect * uAspect + 1.0);
    float r = length(p) / rCorner;
    float r2 = r * r;
    float base = 1.0 + uK1 * r2 + uK2 * r2 * r2;
    float chroma = uChroma * r2;
    vec2 denom = vec2(2.0 * uAspect * uSrcTanHalfY, 2.0 * uSrcTanHalfY);
    vec2 uvG = vec2(0.5) + (p * (base * uTanHalfY)) / denom;
    vec2 uvR = vec2(0.5) + (p * ((base + chroma) * uTanHalfY)) / denom;
    vec2 uvB = vec2(0.5) + (p * ((base - chroma) * uTanHalfY)) / denom;
    float rCh = texture(uEyeTex, clamp(uvR, 0.0, 1.0)).r;
    float gCh = texture(uEyeTex, clamp(uvG, 0.0, 1.0)).g;
    float bCh = texture(uEyeTex, clamp(uvB, 0.0, 1.0)).b;
    fragColor = vec4(rCh, gCh, bCh, 1.0);
}
"""
    }
}
