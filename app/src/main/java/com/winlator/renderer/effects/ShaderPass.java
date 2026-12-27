package com.winlator.renderer.effects;

import java.util.ArrayList;

/**
 * One pass of an mpv user shader (the "//!HOOK" format Anime4K is published in), turned into a
 * GLES 3 fragment shader. Only what the CNN upscalers use is understood: BIND, SAVE and a
 * WIDTH that is the size of the input or twice that.
 */
public class ShaderPass {
    public static final String MAIN = "MAIN";
    public final ArrayList<String> inputs = new ArrayList<>();
    public String output = MAIN;
    public byte scale = 1;
    private final StringBuilder code = new StringBuilder();

    public static ArrayList<ShaderPass> parse(String source) {
        ArrayList<ShaderPass> passes = new ArrayList<>();
        ShaderPass pass = null;
        for (String line : source.split("\r?\n")) {
            if (line.startsWith("//!DESC")) {
                pass = new ShaderPass();
                passes.add(pass);
            }
            else if (pass == null) continue;
            else if (line.startsWith("//!BIND ")) pass.inputs.add(line.substring(8).trim());
            else if (line.startsWith("//!SAVE ")) pass.output = line.substring(8).trim();
            else if (line.startsWith("//!WIDTH ")) pass.scale = (byte)(line.trim().endsWith(" 2 *") ? 2 : 1);
            else if (!line.startsWith("//")) pass.code.append(line).append('\n');
        }
        return passes;
    }

    public String getFragmentShader() {
        StringBuilder sb = new StringBuilder();
        /* the feature maps are signed: the default lowp sampler would cut them off */
        sb.append("precision mediump float;\nprecision mediump sampler2D;\n");
        sb.append("in highp vec2 vUV;\nlayout(location = 0) out vec4 outFragColor;\n");
        for (String name : inputs) {
            /* the shaders count rows from the top of the picture, framebuffers from the bottom */
            sb.append("uniform sampler2D ").append(name).append("_raw;\n");
            sb.append("uniform highp vec2 ").append(name).append("_size;\n");
            sb.append("#define ").append(name).append("_pos vec2(vUV.x, 1.0 - vUV.y)\n");
            sb.append("#define ").append(name).append("_pt (1.0 / ").append(name).append("_size)\n");
            sb.append("#define ").append(name).append("_tex(p) texture(").append(name).append("_raw, vec2((p).x, 1.0 - (p).y))\n");
            sb.append("#define ").append(name).append("_texOff(o) ").append(name).append("_tex(").append(name).append("_pos + ").append(name).append("_pt * (o))\n");
        }
        sb.append(code);
        sb.append("void main() {\n");
        sb.append(output.equals(MAIN) ? "outFragColor = vec4(hook().rgb, 1.0);\n" : "outFragColor = hook();\n");
        sb.append("}\n");
        return sb.toString();
    }
}
