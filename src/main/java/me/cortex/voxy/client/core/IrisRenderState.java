package me.cortex.voxy.client.core;

import org.lwjgl.opengl.GL;

import static org.lwjgl.opengl.GL46C.*;
import static org.lwjgl.opengl.NVRepresentativeFragmentTest.GL_REPRESENTATIVE_FRAGMENT_TEST_NV;

/** Reused on the render thread. Restore the incoming Iris pass only if a Voxy pass aborts.
 * Normal completion still hands the pass back to Sodium with its usual cleanup. */
final class IrisRenderState {
    private static final int[] CAPS = {GL_DEPTH_TEST, GL_STENCIL_TEST, GL_CULL_FACE, GL_SCISSOR_TEST};
    private static final int[] STENCIL = {GL_STENCIL_FUNC, GL_STENCIL_REF, GL_STENCIL_VALUE_MASK,
            GL_STENCIL_WRITEMASK, GL_STENCIL_FAIL, GL_STENCIL_PASS_DEPTH_FAIL, GL_STENCIL_PASS_DEPTH_PASS,
            GL_STENCIL_BACK_FUNC, GL_STENCIL_BACK_REF, GL_STENCIL_BACK_VALUE_MASK, GL_STENCIL_BACK_WRITEMASK,
            GL_STENCIL_BACK_FAIL, GL_STENCIL_BACK_PASS_DEPTH_FAIL, GL_STENCIL_BACK_PASS_DEPTH_PASS};
    private final int[] stencil = new int[STENCIL.length];
    private final boolean[] enabled = new boolean[CAPS.length];
    private final int[] scissor = new int[4], polygon = new int[2];
    private final float[] clearColor = new float[4];
    private final int[][] outputs, textures;
    private final int[][] images = new int[7][6];
    private final IndexedBuffers storage, uniforms;
    private final boolean nv = GL.getCapabilities().GL_NV_representative_fragment_test;
    private final boolean indirect = GL.getCapabilities().GL_ARB_indirect_parameters || GL.getCapabilities().OpenGL46;
    private boolean representative, depthWrite;
    private int readFB, program, vao, active, depthFunc, cullFace, clearStencil, drawBuffer, dispatchBuffer, parameters;

    IrisRenderState(int textureCount, int storageCount) {
        outputs = new int[glGetInteger(GL_MAX_DRAW_BUFFERS)][9];
        textures = new int[Math.min(glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS), textureCount)][4];
        storage = new IndexedBuffers(GL_SHADER_STORAGE_BUFFER, GL_SHADER_STORAGE_BUFFER_BINDING,
                GL_SHADER_STORAGE_BUFFER_START, GL_SHADER_STORAGE_BUFFER_SIZE,
                Math.min(glGetInteger(GL_MAX_SHADER_STORAGE_BUFFER_BINDINGS), storageCount));
        uniforms = new IndexedBuffers(GL_UNIFORM_BUFFER, GL_UNIFORM_BUFFER_BINDING,
                GL_UNIFORM_BUFFER_START, GL_UNIFORM_BUFFER_SIZE, 6);
    }

    void capture() {
        readFB = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
        program = glGetInteger(GL_CURRENT_PROGRAM);
        vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
        active = glGetInteger(GL_ACTIVE_TEXTURE);
        depthFunc = glGetInteger(GL_DEPTH_FUNC);
        depthWrite = glGetBoolean(GL_DEPTH_WRITEMASK);
        cullFace = glGetInteger(GL_CULL_FACE_MODE);
        clearStencil = glGetInteger(GL_STENCIL_CLEAR_VALUE);
        drawBuffer = glGetInteger(GL_DRAW_INDIRECT_BUFFER_BINDING);
        dispatchBuffer = glGetInteger(GL_DISPATCH_INDIRECT_BUFFER_BINDING);
        if (indirect) parameters = glGetInteger(GL_PARAMETER_BUFFER_BINDING);
        if (nv) representative = glIsEnabled(GL_REPRESENTATIVE_FRAGMENT_TEST_NV);
        glGetIntegerv(GL_SCISSOR_BOX, scissor);
        glGetIntegerv(GL_POLYGON_MODE, polygon);
        glGetFloatv(GL_COLOR_CLEAR_VALUE, clearColor);
        for (int i = 0; i < CAPS.length; i++) enabled[i] = glIsEnabled(CAPS[i]);
        for (int i = 0; i < STENCIL.length; i++) stencil[i] = glGetInteger(STENCIL[i]);
        for (int i = 0; i < outputs.length; i++) {
            int[] o = outputs[i];
            glGetIntegeri_v(GL_COLOR_WRITEMASK, i, o);
            o[4] = glIsEnabledi(GL_BLEND, i) ? 1 : 0;
            o[5] = glGetIntegeri(GL_BLEND_SRC_RGB, i);
            o[6] = glGetIntegeri(GL_BLEND_DST_RGB, i);
            o[7] = glGetIntegeri(GL_BLEND_SRC_ALPHA, i);
            o[8] = glGetIntegeri(GL_BLEND_DST_ALPHA, i);
        }
        for (int i = 0; i < textures.length; i++) {
            int[] t = textures[i];
            t[0] = glGetIntegeri(GL_TEXTURE_BINDING_2D, i);
            t[1] = glGetIntegeri(GL_TEXTURE_BINDING_2D_ARRAY, i);
            t[2] = glGetIntegeri(GL_TEXTURE_BINDING_3D, i);
            t[3] = glGetIntegeri(GL_SAMPLER_BINDING, i);
        }
        for (int i = 0; i < images.length; i++) {
            int[] a = images[i];
            a[0] = glGetIntegeri(GL_IMAGE_BINDING_NAME, i);
            if (a[0] == 0) continue;
            a[1] = glGetIntegeri(GL_IMAGE_BINDING_LEVEL, i);
            a[2] = glGetIntegeri(GL_IMAGE_BINDING_LAYERED, i);
            a[3] = glGetIntegeri(GL_IMAGE_BINDING_LAYER, i);
            a[4] = glGetIntegeri(GL_IMAGE_BINDING_ACCESS, i);
            a[5] = glGetIntegeri(GL_IMAGE_BINDING_FORMAT, i);
        }
        storage.capture();
        uniforms.capture();
    }

    void copyStorageBindings(int[] target) {
        System.arraycopy(storage.ids, 0, target, 0, Math.min(storage.ids.length, target.length));
    }

    void restore(int drawFB, int[] viewport) {
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, drawFB);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, readFB);
        glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        glScissor(scissor[0], scissor[1], scissor[2], scissor[3]);
        glDepthFunc(depthFunc);
        glDepthMask(depthWrite);
        glCullFace(cullFace);
        glPolygonMode(GL_FRONT_AND_BACK, polygon[0]);
        glClearColor(clearColor[0], clearColor[1], clearColor[2], clearColor[3]);
        glClearStencil(clearStencil);
        for (int i = 0; i < CAPS.length; i++) set(CAPS[i], enabled[i]);
        if (nv) set(GL_REPRESENTATIVE_FRAGMENT_TEST_NV, representative);
        for (int base = 0; base <= 7; base += 7) {
            int face = base == 0 ? GL_FRONT : GL_BACK;
            glStencilFuncSeparate(face, stencil[base], stencil[base+1], stencil[base+2]);
            glStencilMaskSeparate(face, stencil[base+3]);
            glStencilOpSeparate(face, stencil[base+4], stencil[base+5], stencil[base+6]);
        }
        for (int i = 0; i < outputs.length; i++) {
            int[] o = outputs[i];
            glColorMaski(i, o[0]!=0, o[1]!=0, o[2]!=0, o[3]!=0);
            if (o[4]!=0) glEnablei(GL_BLEND, i); else glDisablei(GL_BLEND, i);
            glBlendFuncSeparatei(i, o[5], o[6], o[7], o[8]);
        }
        for (int i = 0; i < textures.length; i++) {
            int[] t = textures[i];
            glActiveTexture(GL_TEXTURE0 + i);
            glBindTexture(GL_TEXTURE_2D, t[0]);
            glBindTexture(GL_TEXTURE_2D_ARRAY, t[1]);
            glBindTexture(GL_TEXTURE_3D, t[2]);
            glBindSampler(i, t[3]);
        }
        glActiveTexture(active);
        for (int i = 0; i < images.length; i++) {
            int[] a = images[i];
            if (a[0] == 0) glBindImageTexture(i, 0, 0, false, 0, GL_READ_ONLY, GL_R8);
            else glBindImageTexture(i, a[0], a[1], a[2]!=0, a[3], a[4], a[5]);
        }
        storage.restore();
        uniforms.restore();
        glBindBuffer(GL_DRAW_INDIRECT_BUFFER, drawBuffer);
        glBindBuffer(GL_DISPATCH_INDIRECT_BUFFER, dispatchBuffer);
        if (indirect) glBindBuffer(GL_PARAMETER_BUFFER, parameters);
        glBindVertexArray(vao);
        glUseProgram(program);
    }

    private static void set(int cap, boolean on) {
        if (on) glEnable(cap); else glDisable(cap);
    }

    private static final class IndexedBuffers {
        final int target, binding, start, size;
        final int[] ids;
        final long[] offsets, sizes;
        int generic;

        IndexedBuffers(int target, int binding, int start, int size, int count) {
            this.target = target;
            this.binding = binding;
            this.start = start;
            this.size = size;
            ids = new int[count];
            offsets = new long[count];
            sizes = new long[count];
        }

        void capture() {
            generic = glGetInteger(binding);
            for (int i = 0; i < ids.length; i++) {
                ids[i] = glGetIntegeri(binding, i);
                if (ids[i] == 0) continue;
                offsets[i] = glGetInteger64i(start, i);
                sizes[i] = glGetInteger64i(size, i);
            }
        }

        void restore() {
            for (int i = 0; i < ids.length; i++) {
                if (ids[i] == 0 || sizes[i] == 0) glBindBufferBase(target, i, ids[i]);
                else glBindBufferRange(target, i, ids[i], offsets[i], sizes[i]);
            }
            glBindBuffer(target, generic);
        }
    }
}
