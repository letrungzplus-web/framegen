package com.example.framegen

import android.graphics.SurfaceTexture
import android.opengl.*
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface

/**
 * Pipeline mỗi khung thật mới (curr):
 *   OES texture -> copy vào texCurr (FBO)
 *   compute: block matching (prev, curr) -> mvTex (16x16 px / block)
 *   draw: khung nội suy (giữa prev và curr) -> present
 *   chờ nửa chu kỳ -> present khung thật curr
 * Kết quả: FPS đầu ra = 2x FPS game.
 */
class FrameGenRenderer(
    private val outSurface: Surface,
    private val w: Int,
    private val h: Int
) {
    private val thread = HandlerThread("framegen-gl").apply { start() }
    private val handler = Handler(thread.looper)

    private var dpy = EGL14.EGL_NO_DISPLAY
    private var ctx = EGL14.EGL_NO_CONTEXT
    private var eglSurf = EGL14.EGL_NO_SURFACE

    private var oesTex = 0
    private lateinit var st: SurfaceTexture
    private lateinit var inputSurface: Surface

    // [0] = prev, [1] = curr (đổi chỗ mỗi khung)
    private val tex = IntArray(2)
    private val fbo = IntArray(2)
    private var mvTex = 0
    private var hasPrev = false
    private var cur = 0

    private var progCopy = 0
    private var progMotion = 0
    private var progInterp = 0
    private var progBlit = 0

    private val texMatrix = FloatArray(16)
    private var lastFrameNs = 0L
    private var intervalNs = 16_666_666L // EMA, khởi tạo 60 FPS

    private val BLOCK = 16

    fun start(onReady: (Surface) -> Unit) {
        handler.post {
            initGl()
            onReady(inputSurface)
        }
    }

    fun stop() {
        handler.post {
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(dpy, eglSurf)
                EGL14.eglDestroyContext(dpy, ctx)
                EGL14.eglTerminate(dpy)
            }
            st.release(); inputSurface.release()
            thread.quitSafely()
        }
    }

    // ---------------------------------------------------------------- init
    private fun initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(dpy, v, 0, v, 1)
        val cfgAttr = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_NONE
        )
        val cfg = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfg, 0, 1, n, 0)
        ctx = EGL14.eglCreateContext(
            dpy, cfg[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        eglSurf = EGL14.eglCreateWindowSurface(dpy, cfg[0], outSurface, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, eglSurf, eglSurf, ctx)
        EGL14.eglSwapInterval(dpy, 0)

        // OES input
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0); oesTex = t[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        st = SurfaceTexture(oesTex).apply {
            setDefaultBufferSize(w, h)
            setOnFrameAvailableListener({ onFrame() }, handler)
        }
        inputSurface = Surface(st)

        // 2 texture RGBA8 + FBO
        for (i in 0..1) {
            tex[i] = makeTex(GLES30.GL_RGBA8, w, h, GLES30.GL_LINEAR)
            val f = IntArray(1); GLES30.glGenFramebuffers(1, f, 0); fbo[i] = f[0]
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[i])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex[i], 0
            )
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        // vector chuyển động: 1 texel / block, RGBA16F, lấy mẫu NEAREST
        mvTex = makeTex(GLES30.GL_RGBA16F, (w + BLOCK - 1) / BLOCK, (h + BLOCK - 1) / BLOCK, GLES30.GL_NEAREST)

        progCopy = program(VS, FS_COPY)
        progInterp = program(VS, FS_INTERP)
        progBlit = program(VS, FS_BLIT)
        progMotion = computeProgram(CS_MOTION)
    }

    private fun makeTex(fmt: Int, tw: Int, th: Int, filter: Int): Int {
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, fmt, tw, th)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    // ---------------------------------------------------------------- per frame
    private fun onFrame() {
        val now = SystemClock.elapsedRealtimeNanos()
        if (lastFrameNs != 0L) {
            val dt = now - lastFrameNs
            if (dt in 4_000_000L..100_000_000L) intervalNs = (intervalNs * 0.9 + dt * 0.1).toLong()
        }
        lastFrameNs = now

        st.updateTexImage()
        st.getTransformMatrix(texMatrix)

        // 1) copy OES -> tex[next] ; next trở thành curr
        val prev = cur
        cur = 1 - cur
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo[cur])
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(progCopy)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progCopy, "uOes"), 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(progCopy, "uMat"), 1, false, texMatrix, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)

        if (hasPrev) {
            motionEstimate(prev, cur)
            drawInterp(prev, cur)
            swap()
            // chờ nửa chu kỳ để khung thật rơi vào đúng nhịp
            val waitMs = (intervalNs / 2_000_000L)
            if (waitMs > 0) Thread.sleep(waitMs)
        }
        blit(cur)
        swap()
        hasPrev = true
    }

    private fun motionEstimate(prev: Int, curr: Int) {
        GLES30.glUseProgram(progMotion)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[prev])
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[curr])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progMotion, "prevT"), 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(progMotion, "currT"), 1)
        GLES31.glBindImageTexture(0, mvTex, 0, false, 0, GLES31.GL_WRITE_ONLY, GLES30.GL_RGBA16F)
        val bx = (w + BLOCK - 1) / BLOCK
        val by = (h + BLOCK - 1) / BLOCK
        GLES31.glDispatchCompute((bx + 7) / 8, (by + 7) / 8, 1)
        GLES31.glMemoryBarrier(GLES31.GL_TEXTURE_FETCH_BARRIER_BIT)
    }

    private fun drawInterp(prev: Int, curr: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(progInterp)
        bindTex(0, tex[prev], progInterp, "prevT")
        bindTex(1, tex[curr], progInterp, "currT")
        bindTex(2, mvTex, progInterp, "mvT")
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    private fun blit(i: Int) {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(progBlit)
        bindTex(0, tex[i], progBlit, "src")
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
    }

    private fun bindTex(unit: Int, id: Int, prog: Int, name: String) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, id)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(prog, name), unit)
    }

    private fun swap() { EGL14.eglSwapBuffers(dpy, eglSurf) }

    // ---------------------------------------------------------------- shader utils
    private fun compile(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src); GLES30.glCompileShader(s)
        val ok = IntArray(1); GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { GLES30.glGetShaderInfoLog(s) }
        return s
    }

    private fun program(vs: String, fs: String): Int {
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p); return p
    }

    private fun computeProgram(cs: String): Int {
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, compile(GLES31.GL_COMPUTE_SHADER, cs))
        GLES30.glLinkProgram(p); return p
    }

    companion object {
        // Tam giác phủ toàn màn hình, không cần VBO
        private const val VS = """#version 300 es
out vec2 uv;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    uv = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}"""

        private const val FS_COPY = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES uOes;
uniform mat4 uMat;
in vec2 uv; out vec4 o;
void main() { o = texture(uOes, (uMat * vec4(uv, 0.0, 1.0)).xy); }"""

        private const val FS_BLIT = """#version 300 es
precision highp float;
uniform sampler2D src;
in vec2 uv; out vec4 o;
void main() { o = texture(src, uv); }"""

        // Block matching 16x16, tìm ±8 px (bước 2), lấy mẫu thưa để nhanh
        private const val CS_MOTION = """#version 310 es
layout(local_size_x = 8, local_size_y = 8) in;
precision highp float;
uniform highp sampler2D prevT;
uniform highp sampler2D currT;
layout(rgba16f, binding = 0) writeonly uniform highp image2D mvOut;

float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

void main() {
    ivec2 b = ivec2(gl_GlobalInvocationID.xy);
    ivec2 mvSize = imageSize(mvOut);
    if (b.x >= mvSize.x || b.y >= mvSize.y) return;

    ivec2 sz = textureSize(currT, 0);
    ivec2 o = b * 16;

    float best = 1e9;
    ivec2 bd = ivec2(0);
    for (int dy = -8; dy <= 8; dy += 2) {
        for (int dx = -8; dx <= 8; dx += 2) {
            ivec2 d = ivec2(dx, dy);
            float sad = 0.0;
            for (int y = 0; y < 16; y += 2) {
                for (int x = 0; x < 16; x += 2) {
                    ivec2 c = clamp(o + ivec2(x, y), ivec2(0), sz - 1);
                    ivec2 p = clamp(c + d, ivec2(0), sz - 1);
                    sad += abs(luma(texelFetch(currT, c, 0).rgb) -
                               luma(texelFetch(prevT, p, 0).rgb));
                }
            }
            sad += length(vec2(d)) * 0.05; // thiên về vector 0 để đỡ nhiễu
            if (sad < best) { best = sad; bd = d; }
        }
    }
    // d = vị trí vật thể ở prev so với curr, lưu theo đơn vị UV; z = độ sai (SAD/64)
    imageStore(mvOut, b, vec4(vec2(bd) / vec2(sz), best / 64.0, 0.0));
}"""

        // Nội suy: vật thể ở curr tại x thì ở prev tại x+d => giữa 2 khung tại q+0.5d (prev) và q-0.5d (curr)
        private const val FS_INTERP = """#version 300 es
precision highp float;
uniform sampler2D prevT;
uniform sampler2D currT;
uniform sampler2D mvT; // NEAREST
in vec2 uv; out vec4 o;
void main() {
    vec4 m = texture(mvT, uv);
    float conf = 1.0 - smoothstep(0.06, 0.18, m.z); // SAD cao -> bỏ qua chuyển động
    vec2 d = m.xy * conf;
    vec4 a = texture(prevT, uv + 0.5 * d);
    vec4 b = texture(currT, uv - 0.5 * d);
    o = mix(a, b, 0.5);
}"""
    }
}
