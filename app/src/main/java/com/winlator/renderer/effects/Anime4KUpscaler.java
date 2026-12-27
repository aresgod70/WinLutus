package com.winlator.renderer.effects;

import android.content.Context;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.util.Log;

import com.winlator.core.FileUtils;
import com.winlator.renderer.RenderTarget;
import com.winlator.renderer.VertexAttribute;
import com.winlator.renderer.material.ScreenMaterial;
import com.winlator.renderer.material.ShaderMaterial;

import java.util.ArrayList;
import java.util.HashMap;

/**
 * Doubles the size of the picture with Anime4K (https://github.com/bloc97/Anime4K, MIT, see the
 * header of the shader file). Unlike the other effects it needs the picture in its own
 * resolution, before it is scaled to the device's screen. GL thread only.
 */
public class Anime4KUpscaler {
    private static final String SHADER_FILE = "shaders/Anime4K_Upscale_CNN_x2_S.glsl";
    /* below this the picture is shown almost 1:1 and the network has nothing to add */
    private static final float MIN_SCALE = 1.2f;

    private static class PassMaterial extends ScreenMaterial {
        private final ShaderPass pass;
        private final Uniform[] textures;
        private final Uniform[] sizes;

        private PassMaterial(ShaderPass pass) {
            this.pass = pass;
            textures = new Uniform[pass.inputs.size()];
            sizes = new Uniform[pass.inputs.size()];
            for (int i = 0; i < textures.length; i++) {
                textures[i] = new Uniform(pass.inputs.get(i)+"_raw");
                sizes[i] = new Uniform(pass.inputs.get(i)+"_size");
            }
        }

        @Override
        protected String getFragmentShader() {
            return pass.getFragmentShader();
        }
    }

    private final ArrayList<PassMaterial> passes = new ArrayList<>();
    private final HashMap<String, RenderTarget> targets = new HashMap<>();
    private final ScreenMaterial outputMaterial = new ScreenMaterial() {
        @Override
        protected String getFragmentShader() {
            /* highp: half precision can't address every pixel of a picture this wide */
            return String.join("\n",
                "precision highp float;",
                "uniform sampler2D screenTexture;",
                "in vec2 vUV;",
                "layout(location = 0) out vec4 outFragColor;",
                "void main() {",
                    "outFragColor = vec4(texture(screenTexture, vUV).rgb, 1.0);",
                "}"
            );
        }
    };
    private RenderTarget input;
    private RenderTarget output;
    private int width;
    private int height;
    private boolean failed = false;

    public static boolean isUseful(int width, int height, int viewWidth, int viewHeight) {
        return width > 0 && height > 0 && viewWidth >= width * MIN_SCALE && viewHeight >= height * MIN_SCALE;
    }

    /** Returns the framebuffer to draw the picture into, or 0 if the device can't run the shader. */
    public int begin(Context context, int width, int height) {
        if (failed) return 0;
        if (input != null && this.width == width && this.height == height) return input.getFramebuffer();

        destroyTargets();
        this.width = width;
        this.height = height;
        try {
            if (passes.isEmpty()) {
                for (ShaderPass pass : ShaderPass.parse(FileUtils.readString(context, SHADER_FILE))) passes.add(new PassMaterial(pass));
                if (passes.isEmpty()) throw new RuntimeException("no passes in "+SHADER_FILE);
            }

            input = createTarget(width, height, false);
            for (PassMaterial material : passes) {
                ShaderPass pass = material.pass;
                if (pass.output.equals(ShaderPass.MAIN)) {
                    output = createTarget(width * pass.scale, height * pass.scale, false);
                }
                else targets.put(pass.output, createTarget(width, height, true));
                use(material);
            }
            use(outputMaterial);
        }
        catch (RuntimeException e) {
            Log.e("Anime4KUpscaler", "Not supported on this device", e);
            failed = true;
            destroy();
            return 0;
        }
        return input.getFramebuffer();
    }

    /* the feature maps between the passes are signed, so they need a float format */
    private static RenderTarget createTarget(int width, int height, boolean signed) {
        RenderTarget target = new RenderTarget();
        boolean complete = signed ?
            target.allocateFramebuffer(width, height, GLES30.GL_RGBA16F, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT) :
            target.allocateFramebuffer(width, height, GLES30.GL_RGBA8, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE);
        if (!complete) {
            target.destroyFramebuffer();
            throw new RuntimeException("incomplete framebuffer, signed="+signed);
        }
        return target;
    }

    private static void use(ShaderMaterial material) {
        boolean compiled = material.programId == 0;
        material.use();
        if (compiled) {
            int[] linked = new int[1];
            GLES20.glGetProgramiv(material.programId, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] == 0) throw new RuntimeException("Could not link program: "+GLES20.glGetProgramInfoLog(material.programId));
        }
    }

    /** Runs the network on the picture drawn since begin(). Leaves its last framebuffer bound. */
    public void process(VertexAttribute quadVertices) {
        GLES20.glDisable(GLES20.GL_BLEND);
        for (PassMaterial material : passes) {
            ShaderPass pass = material.pass;
            RenderTarget target = pass.output.equals(ShaderPass.MAIN) ? output : targets.get(pass.output);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, target.getFramebuffer());
            GLES20.glViewport(0, 0, width * pass.scale, height * pass.scale);

            material.use();
            for (int i = 0; i < material.textures.length; i++) {
                String name = pass.inputs.get(i);
                RenderTarget source = name.equals(ShaderPass.MAIN) ? input : targets.get(name);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, source.getTextureId());
                material.setUniformInt(material.textures[i], i);
                material.setUniformVec2(material.sizes[i], width, height);
            }
            drawQuad(quadVertices, material);

            for (int i = material.textures.length - 1; i >= 0; i--) {
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i);
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
            }
        }
        GLES20.glEnable(GLES20.GL_BLEND);
    }

    /** Draws the enlarged picture into the current viewport. */
    public void drawOutput(VertexAttribute quadVertices) {
        outputMaterial.use();
        outputMaterial.setUniformBool(outputMaterial.uniforms.flipY, false);
        outputMaterial.setUniformInt(outputMaterial.uniforms.screenTexture, 0);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, output.getTextureId());
        drawQuad(quadVertices, outputMaterial);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0);
    }

    private static void drawQuad(VertexAttribute quadVertices, ShaderMaterial material) {
        quadVertices.bind(material.programId);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, quadVertices.count());
        quadVertices.disable();
    }

    private void destroyTargets() {
        if (input != null) input.destroyFramebuffer();
        if (output != null) output.destroyFramebuffer();
        for (RenderTarget target : targets.values()) target.destroyFramebuffer();
        input = null;
        output = null;
        targets.clear();
    }

    public void destroy() {
        destroyTargets();
        for (PassMaterial material : passes) if (material.programId != 0) material.destroy();
        if (outputMaterial.programId != 0) outputMaterial.destroy();
        passes.clear();
    }

    /* the GL objects are gone with the old context: only forget them */
    public void onContextLost() {
        input = null;
        output = null;
        targets.clear();
        passes.clear();
        outputMaterial.onContextLost();
        failed = false;
    }
}
