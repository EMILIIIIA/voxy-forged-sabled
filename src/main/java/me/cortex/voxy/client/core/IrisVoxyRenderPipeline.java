package me.cortex.voxy.client.core;

import me.cortex.voxy.client.core.gl.GlBuffer;
import me.cortex.voxy.client.core.gl.GlTexture;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.rendering.Viewport;
import me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.HierarchicalOcclusionTraverser;
import me.cortex.voxy.client.core.rendering.hierachical.NodeCleaner;
import me.cortex.voxy.client.core.rendering.post.FullscreenBlit;
import me.cortex.voxy.client.core.rendering.section.backend.AbstractSectionRenderer;
import me.cortex.voxy.client.core.rendering.util.DepthFramebuffer;
import me.cortex.voxy.client.core.rendering.util.UploadStream;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import net.irisshaders.iris.shaderpack.materialmap.WorldRenderingSettings;
import org.joml.Matrix4f;
import org.joml.Vector4i;
import org.lwjgl.opengl.GL30;

import java.util.List;
import java.util.function.BooleanSupplier;

import static org.lwjgl.opengl.GL11.GL_DEPTH_BUFFER_BIT;
import static org.lwjgl.opengl.GL33C.glBindSampler;
import static org.lwjgl.opengl.GL43C.GL_DEPTH_STENCIL_TEXTURE_MODE;
import static org.lwjgl.opengl.GL30C.*;
import static org.lwjgl.opengl.GL31.GL_UNIFORM_BUFFER;
import static org.lwjgl.opengl.GL45C.*;

public class IrisVoxyRenderPipeline extends AbstractRenderPipeline {
    private final IrisVoxyRenderPipelineData data;
    private final FullscreenBlit depthBlit = new FullscreenBlit("voxy:post/blit_texture_depth_cutout.frag");
    private FullscreenBlit sableDepthBlit;
    private GlTexture sableStencilView;
    private final Vector4i sableRect = new Vector4i();
    private final DepthScissor sableScissor = new DepthScissor();

    public final DepthFramebuffer fbTranslucent = new DepthFramebuffer(this.fb.getFormat());

    // Draws the far plane over every pixel vanilla terrain covers, once the opaque LODs are down - see
    // postOpaquePreTranslucent. Null when the shaderpack asked to keep the old depth (skipShaderDepthHackFix).
    private final FullscreenBlit shaderDepthHackFixTransformBlit;

    private final GlBuffer shaderUniforms;

    public IrisVoxyRenderPipeline(IrisVoxyRenderPipelineData data, AsyncNodeManager nodeManager, NodeCleaner nodeCleaner, HierarchicalOcclusionTraverser traversal, BooleanSupplier frexSupplier) {
        super(nodeManager, nodeCleaner, traversal, frexSupplier, data.shouldDeferTranslucency());
        this.data = data;
        if (this.data.thePipeline != null) {
            throw new IllegalStateException("Pipeline data already bound");
        }
        this.data.thePipeline = this;

        //Bind the drawbuffers
        var oDT = this.data.opaqueDrawTargets;
        int[] binding = new int[oDT.length];
        for (int i = 0; i < oDT.length; i++) {
            binding[i] = GL30.GL_COLOR_ATTACHMENT0+i;
            glNamedFramebufferTexture(this.fb.framebuffer.id, GL30.GL_COLOR_ATTACHMENT0+i, oDT[i], 0);
        }
        glNamedFramebufferDrawBuffers(this.fb.framebuffer.id, binding);

        var tDT = this.data.translucentDrawTargets;
        binding = new int[tDT.length];
        for (int i = 0; i < tDT.length; i++) {
            binding[i] = GL30.GL_COLOR_ATTACHMENT0+i;
            glNamedFramebufferTexture(this.fbTranslucent.framebuffer.id, GL30.GL_COLOR_ATTACHMENT0+i, tDT[i], 0);
        }
        glNamedFramebufferDrawBuffers(this.fbTranslucent.framebuffer.id, binding);

        this.fb.framebuffer.verify();
        this.fbTranslucent.framebuffer.verify();

        if (data.getUniforms() != null) {
            this.shaderUniforms = new GlBuffer(data.getUniforms().size());
        } else {
            this.shaderUniforms = null;
        }

        if (!this.data.skipShaderDepthHackFix) {
            this.shaderDepthHackFixTransformBlit = new FullscreenBlit("voxy:post/fullscreen2.vert", "voxy:post/noop.frag");
        } else {
            this.shaderDepthHackFixTransformBlit = null;
        }
    }

    @Override
    public void setupExtraModelBakeryData(ModelBakerySubsystem modelService) {
        modelService.factory.setCustomBlockStateMapping(WorldRenderingSettings.INSTANCE.getBlockStateIds());
    }

    @Override
    public void free() {
        if (this.data.thePipeline != this) {
            throw new IllegalStateException();
        }
        this.data.thePipeline = null;

        this.depthBlit.delete();
        if (this.sableDepthBlit != null) {
            this.sableDepthBlit.delete();
        }
        if (this.sableStencilView != null) {
            this.sableStencilView.free();
        }
        this.fbTranslucent.free();

        if (this.shaderDepthHackFixTransformBlit != null) {
            this.shaderDepthHackFixTransformBlit.delete();
        }

        if (this.shaderUniforms != null) {
            this.shaderUniforms.free();
        }

        super.free0();
    }

    @Override
    public void preSetup(Viewport<?> viewport) {
        super.preSetup(viewport);
        if (viewport.sableVanillaDepthTexture != 0 && this.data.useViewportDims) {
            // Upscaling packs can write scene depth into a smaller rectangle of the bound
            // texture without reducing the GL viewport. Match the regular Iris depth copy.
            var source = viewport.sableSourceViewport;
            source.z = Math.min(source.z, viewport.width);
            source.w = Math.min(source.w, viewport.height);
        }
        if (this.shaderUniforms != null) {
            //Update the uniforms
            long ptr = UploadStream.INSTANCE.uploadTo(this.shaderUniforms);
            this.data.getUniforms().updater().accept(ptr);
            UploadStream.INSTANCE.commit();
        }
    }

    @Override
    protected int setup(Viewport<?> viewport, int sourceFramebuffer, int srcWidth, int srcHeight) {

        // In the Iris path the viewport can arrive un-sized (0x0), which would build an incomplete
        // framebuffer and disable LOD under shaders. Fall back to the real window size.
        if (viewport.width <= 0 || viewport.height <= 0) {
            var window = net.minecraft.client.Minecraft.getInstance().getWindow();
            viewport.setScreenSize(window.getWidth(), window.getHeight());
        }

        if (this.fb.resize(viewport.width, viewport.height) && this.sableStencilView != null) {
            this.sableStencilView.free();
            this.sableStencilView = null;
        }
        this.fbTranslucent.resize(viewport.width, viewport.height);

        if (false) {//TODO: only do this if shader specifies
            //Clear the colour component
            glBindFramebuffer(GL_FRAMEBUFFER, this.fb.framebuffer.id);
            glClearColor(0, 0, 0, 0);
            glClear(GL_COLOR_BUFFER_BIT);
        }

        if (!this.data.useViewportDims) {
            srcWidth = viewport.width;
            srcHeight = viewport.height;
        }
        this.initDepthStencil(sourceFramebuffer, this.fb.framebuffer.id, srcWidth, srcHeight, viewport);
        return this.fb.getDepthTex().id;
    }

    @Override
    protected void postOpaquePreTranslucent(Viewport<?> viewport) {
        // initDepthStencil seeds the LOD depth buffer from the vanilla depth wherever vanilla terrain covers
        // the pixel, so LODs behind it fail the depth test and the occlusion traversal can cull against it.
        // That seed is not an LOD depth - it is not even in Voxy's projection - yet it is what a shaderpack
        // gets from vxDepthTexOpaque / vxDepthTexTrans there: an LOD surface where there is none, for any
        // neighbour tap (LOD ambient occlusion) or ray (LOD shadows) that crosses the handoff.
        // Now that the opaque LODs are down and culling has run, reset those pixels (stencil 0 = vanilla
        // terrain) to the far plane so they read as "no LOD here". Upstream does the same from 0.2.13 on,
        // and it is what VOXY >= 2 promises a pack; skipShaderDepthHackFix in voxy.json opts out.
        if (this.shaderDepthHackFixTransformBlit != null) {
            this.fb.bind();
            glEnable(GL_DEPTH_TEST);
            glColorMask(false, false, false, false);
            glDepthFunc(GL_ALWAYS);
            glStencilFunc(GL_EQUAL, 0, 0xFF);//set the depth to 1 where the mask is 0
            this.shaderDepthHackFixTransformBlit.blit();
            glStencilFunc(GL_EQUAL, 1, 1);//Restore vanilla coverage. Bit 1 identifies drawn Sable fragments.
            glDepthFunc(GL_LEQUAL);
            glColorMask(true, true, true, true);
        } else if (viewport.sableVanillaDepthTexture != 0) {
            this.clearSableOccluders();
        }

        glTextureBarrier();

        int msk = GL_DEPTH_BUFFER_BIT|GL_STENCIL_BUFFER_BIT;
        if (true) {//TODO: make shader specified
            if (false) {//TODO: only do this if shader specifies
                glBindFramebuffer(GL_FRAMEBUFFER, this.fbTranslucent.framebuffer.id);
                glClearColor(0, 0, 0, 0);
                glClear(GL_COLOR_BUFFER_BIT);
            }
        } else {
            msk |= GL_COLOR_BUFFER_BIT;
        }
        glBlitNamedFramebuffer(this.fb.framebuffer.id, this.fbTranslucent.framebuffer.id, 0,0, viewport.width, viewport.height, 0,0, viewport.width, viewport.height, msk, GL_NEAREST);
    }

    @Override
    protected void finish(Viewport<?> viewport, int sourceFrameBuffer, int srcWidth, int srcHeight) {
        if (this.data.renderToVanillaDepth && srcWidth == viewport.width  && srcHeight == viewport.height) {//We can only depthblit out if destination size is the same
            glColorMask(false, false, false, false);
            AbstractRenderPipeline.transformBlitDepth(this.depthBlit,
                    this.fbTranslucent.getDepthTex().id, sourceFrameBuffer,
                    viewport, new Matrix4f(viewport.vanillaProjection).mul(viewport.modelView));
            glColorMask(true, true, true, true);
        } else if (viewport.sableVanillaDepthTexture != 0) {
            this.publishSableDepth(viewport, sourceFrameBuffer);
        } else {
            // normally disabled by AbstractRenderPipeline but since we are skipping it we do it here
            glDisable(GL_STENCIL_TEST);
            glDisable(GL_DEPTH_TEST);
        }
    }


    private void publishSableDepth(Viewport<?> viewport, int sourceFramebuffer) {
        // Iris packs can opt out of ordinary LOD depth. An opaque Sable surface can still
        // replace scene colour in front of terrain, so publish its matching depth at those pixels.
        if (this.sableDepthBlit == null) {
            this.sableDepthBlit = new FullscreenBlit("voxy:post/blit_texture_depth_cutout.frag",
                    shader -> shader.define("SABLE_GHOST_DEPTH_ONLY"));
        }
        var depth = this.fb.getDepthTex();
        if (this.sableStencilView == null) {
            this.sableStencilView = depth.createView();
            int viewId = this.sableStencilView.id;
            glTextureParameteri(viewId, GL_DEPTH_STENCIL_TEXTURE_MODE, GL_STENCIL_INDEX);
            glTextureParameteri(viewId, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTextureParameteri(viewId, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        }

        var source = viewport.sableSourceViewport;
        viewport.sableRegion.rectangle(source, this.sableRect);
        glViewport(source.x, source.y, source.z, source.w);
        glColorMask(false, false, false, false);
        glDepthMask(true);
        glDepthFunc(GL_LEQUAL);
        glBindSampler(1, 0);
        glBindTextureUnit(1, this.sableStencilView.id);
        try {
            this.sableScissor.begin(this.sableRect, source);
            AbstractRenderPipeline.transformBlitDepth(this.sableDepthBlit, depth.id, sourceFramebuffer,
                    viewport, new Matrix4f(viewport.vanillaProjection).mul(viewport.modelView));
        } finally {
            this.sableScissor.end();
            glBindTextureUnit(1, 0);
            glColorMask(true, true, true, true);
            glViewport(0, 0, viewport.width, viewport.height);
        }
    }

    // Keep the original viewport and UVs even when Iris renders into a scaled
    // subregion. Intersect any existing clip and restore both box and enable bit.
    static final class DepthScissor {
        private final int[] saved = new int[4];
        private boolean changed, enabled;

        void begin(Vector4i rect, Vector4i source) {
            changed = false;
            if (rect.equals(source)) return;
            enabled = glIsEnabledi(GL_SCISSOR_TEST, 0);
            glGetIntegeri_v(GL_SCISSOR_BOX, 0, saved);
            if (enabled) {
                int x = Math.max(rect.x, saved[0]);
                int y = Math.max(rect.y, saved[1]);
                int endX = Math.min(rect.x + rect.z, saved[0] + saved[2]);
                int endY = Math.min(rect.y + rect.w, saved[1] + saved[3]);
                rect.set(x, y, Math.max(0, endX - x), Math.max(0, endY - y));
            }
            changed = true;
            glScissorIndexed(0, rect.x, rect.y, rect.z, rect.w);
            if (!enabled) glEnablei(GL_SCISSOR_TEST, 0);
        }

        void end() {
            if (!changed) return;
            if (!enabled) glDisablei(GL_SCISSOR_TEST, 0);
            glScissorIndexed(0, saved[0], saved[1], saved[2], saved[3]);
        }
    }

    @Override
    public void bindUniforms() {
        this.bindUniforms(UNIFORM_BINDING_POINT);
    }

    @Override
    public void bindUniforms(int bindingPoint) {
        if (this.shaderUniforms != null) {
            GL30.glBindBufferBase(GL_UNIFORM_BUFFER, bindingPoint, this.shaderUniforms.id);// todo: dont randomly select this to 5
        }
    }

    IrisRenderState createRenderState() {
        int textures = 6 + (this.data.getImageSet() == null ? 0 : this.data.getImageSet().count());
        int storage = 10 + (this.data.getSsboSet() == null ? 0 : this.data.getSsboSet().count());
        return new IrisRenderState(Math.max(12, textures), storage);
    }

    private void doBindings() {
        this.bindUniforms();
        if (this.data.getSsboSet() != null) {
            this.data.getSsboSet().bindingFunction().accept(10);
        }
        if (this.data.getImageSet() != null) {
            this.data.getImageSet().bindingFunction().accept(6);
        }
    }
    @Override
    public void setupAndBindOpaque(Viewport<?> viewport) {
        this.fb.bind();
        this.doBindings();
    }

    @Override
    public void setupAndBindTranslucent(Viewport<?> viewport) {
        this.fbTranslucent.bind();
        this.doBindings();
        if (this.data.getBlender() != null) {
            this.data.getBlender().run();
        }
    }

    @Override
    public void addDebug(List<String> debug) {
        debug.add("Using: " + this.getClass().getSimpleName());
        super.addDebug(debug);
    }

    private static final int UNIFORM_BINDING_POINT = 5;//TODO make ths binding point... not randomly 5

    private StringBuilder buildGenericShaderHeader(AbstractSectionRenderer<?, ?> renderer, String input) {
        StringBuilder builder = new StringBuilder(input).append("\n\n\n");

        if (this.data.getUniforms() != null) {
            builder.append("layout(binding = "+UNIFORM_BINDING_POINT+", std140) uniform ShaderUniformBindings ")
                    .append(this.data.getUniforms().layout())
                    .append(";\n\n");
        }

        if (this.data.getSsboSet() != null) {
            builder.append("#define BUFFER_BINDING_INDEX_BASE 10\n");//TODO: DONT RANDOMLY MAKE THIS 10
            builder.append(this.data.getSsboSet().layout()).append("\n\n");
        }

        if (this.data.getImageSet() != null) {
            builder.append("#define BASE_SAMPLER_BINDING_INDEX 6\n");//TODO: DONT RANDOMLY MAKE THIS 6
            builder.append(this.data.getImageSet().layout()).append("\n\n");
        }

        return builder.append("\n\n");
    }



    @Override
    public String patchOpaqueShader(AbstractSectionRenderer<?, ?> renderer, String input) {
        var builder = this.buildGenericShaderHeader(renderer, input);

        builder.append(this.data.opaqueFragPatch());

        return builder.toString();
    }

    @Override
    public String patchTranslucentShader(AbstractSectionRenderer<?, ?> renderer, String input) {
        if (this.data.translucentFragPatch() == null) return null;

        var builder = this.buildGenericShaderHeader(renderer, input);
        builder.append(this.data.translucentFragPatch());
        return builder.toString();
    }

    @Override
    public String taaFunction(String functionName) {
        return this.taaFunction(UNIFORM_BINDING_POINT, functionName);
    }

    @Override
    public String taaFunction(int uboBindingPoint, String functionName) {
        var builder = new StringBuilder();

        if (this.data.getUniforms() != null) {
            builder.append("layout(binding = "+uboBindingPoint+", std140) uniform ShaderUniformBindings ")
                    .append(this.data.getUniforms().layout())
                    .append(";\n\n");
        }

        builder.append("vec2 ").append(functionName).append("()\n");
        builder.append(this.data.TAA);
        builder.append("\n");
        return builder.toString();
    }

    @Override
    public float[] getRenderScalingFactor() {
        return this.data.resolutionScale;
    }
}
