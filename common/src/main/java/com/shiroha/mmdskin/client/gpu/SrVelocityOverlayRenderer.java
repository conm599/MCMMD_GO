// 负责在 Super Resolution 调用 upscale 之前，将 MMD 角色的逐顶点真实屏幕空间运动向量
// 以深度测试（LEQUAL，只写 .rg 通道）叠加写入 SR 的 motion_vectors 纹理。
package com.shiroha.mmdskin.client.gpu;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.List;

public final class SrVelocityOverlayRenderer implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger();

    private static final String VERT_SRC = """
            #version 150
            in vec3 aCurrPos;
            in vec3 aPrevPos;
            uniform mat4 uCurrMVP;
            uniform mat4 uPrevMVP;
            uniform float uVelScale;
            out vec2 vVelocity;
            void main() {
                vec4 currClip = uCurrMVP * vec4(aCurrPos, 1.0);
                vec4 prevClip = uPrevMVP * vec4(aPrevPos, 1.0);
                gl_Position = currClip;
                float cw = abs(currClip.w) > 1e-6 ? currClip.w : (currClip.w < 0.0 ? -1e-6 : 1e-6);
                float pw = abs(prevClip.w) > 1e-6 ? prevClip.w : (prevClip.w < 0.0 ? -1e-6 : 1e-6);
                vec2 currUv = (currClip.xy / cw) * 0.5 + 0.5;
                vec2 prevUv = (prevClip.xy / pw) * 0.5 + 0.5;
                vec2 delta = (prevUv - currUv) * uVelScale;
                float lenSq = dot(delta, delta);
                if (!(lenSq >= 0.0 && lenSq < 1.0)) {
                    delta = vec2(0.0);
                }
                vVelocity = delta;
            }
            """;

    private static final String FRAG_SRC = """
            #version 150
            in vec2 vVelocity;
            out vec4 outColor;
            void main() {
                outColor = vec4(vVelocity, 0.0, 0.0);
            }
            """;

    private int program;
    private int uCurrMvp = -1;
    private int uPrevMvp = -1;
    private int uVelScale = -1;
    private int fbo;
    private int vao;
    private int vbo;
    private int ebo;
    private int lastColorTex;
    private int lastDepthTex;
    private int lastDepthAttachment = GL30.GL_DEPTH_ATTACHMENT;
    private boolean initialized;
    private boolean failed;
    private boolean loggedFirstSuccess;
    private boolean loggedFboWarning;

    public void renderOverlay(
            int motionTexId,
            int depthTexId,
            int viewportW,
            int viewportH,
            float velocityScale,
            List<SrVelocityFrameQueue.ModelSnapshot> snapshots) {
        if (failed || motionTexId <= 0 || depthTexId <= 0
                || viewportW <= 0 || viewportH <= 0
                || snapshots == null || snapshots.isEmpty()) {
            return;
        }
        if (!ensureInit()) {
            return;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            int prevFbo = GL11.glGetInteger(GL30.GL_FRAMEBUFFER_BINDING);
            int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
            int prevEbo = GL11.glGetInteger(GL15.GL_ELEMENT_ARRAY_BUFFER_BINDING);
            int prevDepthFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
            boolean prevDepthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
            boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
            boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
            boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
            boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            IntBuffer prevViewport = stack.mallocInt(4);
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, prevViewport);
            ByteBuffer prevColorMask = stack.malloc(4);
            GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, prevColorMask);
            FloatBuffer matBuf = stack.mallocFloat(16);

            try {
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
                if (motionTexId != lastColorTex || depthTexId != lastDepthTex) {
                    GL30.glFramebufferTexture2D(
                            GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
                            GL11.GL_TEXTURE_2D, motionTexId, 0);
                    int depthAttach = resolveDepthAttachment(depthTexId);
                    if (lastDepthAttachment != depthAttach) {
                        GL30.glFramebufferTexture2D(
                                GL30.GL_FRAMEBUFFER, lastDepthAttachment,
                                GL11.GL_TEXTURE_2D, 0, 0);
                    }
                    GL30.glFramebufferTexture2D(
                            GL30.GL_FRAMEBUFFER, depthAttach,
                            GL11.GL_TEXTURE_2D, depthTexId, 0);
                    GL20.glDrawBuffers(GL30.GL_COLOR_ATTACHMENT0);
                    lastColorTex = motionTexId;
                    lastDepthTex = depthTexId;
                    lastDepthAttachment = depthAttach;
                }
                int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
                if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                    if (!loggedFboWarning) {
                        loggedFboWarning = true;
                        LOGGER.warn("SR 速度叠加 FBO 不完整: status=0x{} (motionTex={}, depthTex={})",
                                Integer.toHexString(status), motionTexId, depthTexId);
                    }
                    return;
                }

                GL11.glViewport(0, 0, viewportW, viewportH);
                GL11.glColorMask(true, true, false, false);
                GL11.glEnable(GL11.GL_DEPTH_TEST);
                GL11.glDepthFunc(depthFuncFor(snapshots.get(0).reversedZ));
                GL11.glDepthMask(false);
                GL11.glDisable(GL11.GL_BLEND);
                GL11.glDisable(GL11.GL_CULL_FACE);
                GL11.glDisable(GL11.GL_SCISSOR_TEST);

                GL20.glUseProgram(program);
                GL20.glUniform1f(uVelScale, velocityScale);
                GL30.glBindVertexArray(vao);

                int drawn = 0;
                for (int i = 0; i < snapshots.size(); i++) {
                    SrVelocityFrameQueue.ModelSnapshot snap = snapshots.get(i);
                    if (snap.interleavedPositions == null || snap.indexData == null || snap.indexCount <= 0) {
                        continue;
                    }
                    snap.currMvp.get(matBuf);
                    GL20.glUniformMatrix4fv(uCurrMvp, false, matBuf);
                    snap.prevMvp.get(matBuf);
                    GL20.glUniformMatrix4fv(uPrevMvp, false, matBuf);

                    GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
                    GL15.glBufferData(GL15.GL_ARRAY_BUFFER, snap.interleavedPositions, GL15.GL_STREAM_DRAW);
                    GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, ebo);
                    GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, snap.indexData, GL15.GL_STREAM_DRAW);

                    int glIndexType = snap.shortIndices ? GL11.GL_UNSIGNED_SHORT : GL11.GL_UNSIGNED_INT;
                    GL11.glDrawElements(GL11.GL_TRIANGLES, snap.indexCount, glIndexType, 0L);
                    drawn++;
                }
                if (drawn > 0 && !loggedFirstSuccess) {
                    loggedFirstSuccess = true;
                    LOGGER.info("SR 逐顶点运动向量叠加已生效: models={}, viewport={}x{}, velScale={}, motionTex={}, depthTex={}",
                            drawn, viewportW, viewportH, velocityScale, motionTexId, depthTexId);
                }
            } finally {
                GL30.glBindVertexArray(prevVao);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, prevEbo);
                GL20.glUseProgram(prevProg);
                GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, prevFbo);
                GL11.glViewport(prevViewport.get(0), prevViewport.get(1), prevViewport.get(2), prevViewport.get(3));
                GL11.glColorMask(
                        prevColorMask.get(0) != 0,
                        prevColorMask.get(1) != 0,
                        prevColorMask.get(2) != 0,
                        prevColorMask.get(3) != 0);
                GL11.glDepthMask(prevDepthMask);
                GL11.glDepthFunc(prevDepthFunc);
                setEnabled(GL11.GL_DEPTH_TEST, prevDepthTest);
                setEnabled(GL11.GL_BLEND, prevBlend);
                setEnabled(GL11.GL_CULL_FACE, prevCull);
                setEnabled(GL11.GL_SCISSOR_TEST, prevScissor);
            }
        }
    }

    static int depthFuncFor(boolean reversedZ) {
        return reversedZ ? GL11.GL_GEQUAL : GL11.GL_LEQUAL;
    }

    /**
     * 基于纯透视投影矩阵 {@code P}（切勿传入合并后的 {@code P * MV}）判断 Reversed-Z 与标准 Z。
     * <p>标准 GL {@code [-1, 1]} 与 {@code [0, 1]} 透视矩阵满足 {@code m22 < 0 && m32 < 0}；
     * Reversed-Z {@code [1, 0]}（有限或无限远平面）满足 {@code m22 >= 0 && m32 > 0}。</p>
     */
    static boolean isReversedZProjection(org.joml.Matrix4fc proj) {
        if (proj == null || !proj.isFinite()) {
            return true;
        }
        return proj.m22() >= 0.0F && proj.m32() > 0.0F;
    }

    private int resolveDepthAttachment(int depthTexId) {
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthTexId);
        int internalFormat = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        if (internalFormat == GL30.GL_DEPTH24_STENCIL8 || internalFormat == GL30.GL_DEPTH32F_STENCIL8) {
            return GL30.GL_DEPTH_STENCIL_ATTACHMENT;
        }
        return GL30.GL_DEPTH_ATTACHMENT;
    }

    private boolean ensureInit() {
        if (initialized) {
            return true;
        }
        int vs = 0;
        int fs = 0;
        try {
            vs = compileShader(GL20.GL_VERTEX_SHADER, VERT_SRC);
            fs = compileShader(GL20.GL_FRAGMENT_SHADER, FRAG_SRC);
            program = GL20.glCreateProgram();
            GL20.glAttachShader(program, vs);
            GL20.glAttachShader(program, fs);
            GL20.glBindAttribLocation(program, 0, "aCurrPos");
            GL20.glBindAttribLocation(program, 1, "aPrevPos");
            GL20.glLinkProgram(program);
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException("Program link failed: " + GL20.glGetProgramInfoLog(program));
            }
            uCurrMvp = GL20.glGetUniformLocation(program, "uCurrMVP");
            uPrevMvp = GL20.glGetUniformLocation(program, "uPrevMVP");
            uVelScale = GL20.glGetUniformLocation(program, "uVelScale");

            fbo = GL30.glGenFramebuffers();
            vao = GL30.glGenVertexArrays();
            vbo = GL15.glGenBuffers();
            ebo = GL15.glGenBuffers();

            int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
            GL30.glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 24, 0L);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 3, GL11.GL_FLOAT, false, 24, 12L);
            GL30.glBindVertexArray(prevVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);

            initialized = true;
            return true;
        } catch (RuntimeException e) {
            failed = true;
            LOGGER.warn("初始化 SR 逐顶点运动向量叠加着色器失败，已降级关闭", e);
            close();
            return false;
        } finally {
            if (vs != 0) {
                GL20.glDeleteShader(vs);
            }
            if (fs != 0) {
                GL20.glDeleteShader(fs);
            }
        }
    }

    private static int compileShader(int type, String src) {
        int shader = GL20.glCreateShader(type);
        GL20.glShaderSource(shader, src);
        GL20.glCompileShader(shader);
        if (GL20.glGetShaderi(shader, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(shader);
            GL20.glDeleteShader(shader);
            throw new IllegalStateException("Shader compile failed: " + log);
        }
        return shader;
    }

    private static void setEnabled(int cap, boolean enabled) {
        if (enabled) {
            GL11.glEnable(cap);
        } else {
            GL11.glDisable(cap);
        }
    }

    @Override
    public void close() {
        if (program != 0) {
            GL20.glDeleteProgram(program);
            program = 0;
        }
        if (vao != 0) {
            GL30.glDeleteVertexArrays(vao);
            vao = 0;
        }
        if (vbo != 0) {
            GL15.glDeleteBuffers(vbo);
            vbo = 0;
        }
        if (ebo != 0) {
            GL15.glDeleteBuffers(ebo);
            ebo = 0;
        }
        if (fbo != 0) {
            GL30.glDeleteFramebuffers(fbo);
            fbo = 0;
        }
        lastColorTex = 0;
        lastDepthTex = 0;
        initialized = false;
    }
}
