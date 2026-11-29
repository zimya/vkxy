package me.cortex.voxy;

import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.vulkan.compute.VulkanSpirvCompiler;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

public class VulkanShaderCompileTest {
    public static void main(String[] args) {
        System.out.println("Testing prep.comp...");
        String prepSrc = ShaderLoader.parse("voxy:lod/gl46/prep.comp");
        ByteBuffer spvPrep = VulkanSpirvCompiler.compile("prep.comp", prepSrc, VulkanSpirvCompiler.STAGE_COMPUTE, Map.of("VULKAN_INDIRECT", "1"));
        System.out.println("prep.comp compiled successfully! Bytes: " + spvPrep.remaining());

        System.out.println("Testing cmdgen.comp...");
        String cmdgenSrc = ShaderLoader.parse("voxy:lod/gl46/cmdgen.comp");
        Map<String, String> defines = new HashMap<>();
        defines.put("TRANSLUCENT_WRITE_BASE", "1024");
        defines.put("TEMPORAL_OFFSET", "500000");
        defines.put("TRANSLUCENT_DISTANCE_BUFFER_BINDING", "7");
        ByteBuffer spvCmdgen = VulkanSpirvCompiler.compile("cmdgen.comp", cmdgenSrc, VulkanSpirvCompiler.STAGE_COMPUTE, defines);
        System.out.println("cmdgen.comp compiled successfully! Bytes: " + spvCmdgen.remaining());

        System.out.println("Testing quads3.vert...");
        String vertSrc = ShaderLoader.parse("voxy:lod/gl46/quads3.vert");
        // For Vulkan, gl_VertexID is gl_VertexIndex, and gl_BaseInstance is gl_InstanceIndex
        Map<String, String> vertDefines = new HashMap<>();
        vertDefines.put("gl_VertexID", "gl_VertexIndex");
        vertDefines.put("gl_BaseInstance", "gl_InstanceIndex");
        vertDefines.put("NO_SHADE_FACE_TINT", "1.0f");
        vertDefines.put("UP_FACE_TINT", "1.0f");
        vertDefines.put("DOWN_FACE_TINT", "0.5f");
        vertDefines.put("Z_AXIS_FACE_TINT", "0.8f");
        vertDefines.put("X_AXIS_FACE_TINT", "0.6f");
        try {
            ByteBuffer spvVert = VulkanSpirvCompiler.compile("quads3.vert", vertSrc, VulkanSpirvCompiler.STAGE_VERTEX, vertDefines);
            System.out.println("quads3.vert compiled successfully! Bytes: " + spvVert.remaining());
        } catch (Exception e) {
            System.err.println("quads3.vert failed: " + e.getMessage());
        }

        System.out.println("Testing quads.frag...");
        String fragSrc = ShaderLoader.parse("voxy:lod/gl46/quads.frag");
        // Replace layout(binding = 0) uniform sampler2D blockModelAtlas with binding 6
        // and layout(binding = 2) uniform sampler2D depthTex with binding 8
        fragSrc = fragSrc.replace("layout(binding = 0) uniform sampler2D blockModelAtlas;", "layout(binding = 6) uniform sampler2D blockModelAtlas;");
        fragSrc = fragSrc.replace("layout(binding = 2) uniform sampler2D depthTex;", "layout(binding = 8) uniform sampler2D depthTex;");
        Map<String, String> fragDefines = new HashMap<>();
        fragDefines.put("LIGHTING_SAMPLER_BINDING", "7");
        try {
            ByteBuffer spvFrag = VulkanSpirvCompiler.compile("quads.frag", fragSrc, VulkanSpirvCompiler.STAGE_FRAGMENT, fragDefines);
            System.out.println("quads.frag compiled successfully! Bytes: " + spvFrag.remaining());
        } catch (Exception e) {
            System.err.println("quads.frag failed: " + e.getMessage());
        }

        System.out.println("Testing translucent quads.frag...");
        Map<String, String> transFragDefines = new HashMap<>(fragDefines);
        transFragDefines.put("TRANSLUCENT", "1");
        try {
            ByteBuffer spvTransFrag = VulkanSpirvCompiler.compile("quads.frag", fragSrc, VulkanSpirvCompiler.STAGE_FRAGMENT, transFragDefines);
            System.out.println("translucent quads.frag compiled successfully! Bytes: " + spvTransFrag.remaining());
        } catch (Exception e) {
            System.err.println("translucent quads.frag failed: " + e.getMessage());
        }

        System.out.println("Testing simple.comp (prefix sum)...");
        String simpleSrc = ShaderLoader.parse("voxy:util/prefixsum/simple.comp");
        Map<String, String> simpleDefines = new HashMap<>();
        simpleDefines.put("IO_BUFFER", "0");
        try {
            ByteBuffer spvSimple = VulkanSpirvCompiler.compile("simple.comp", simpleSrc, VulkanSpirvCompiler.STAGE_COMPUTE, simpleDefines);
            System.out.println("simple.comp compiled successfully! Bytes: " + spvSimple.remaining());
        } catch (Exception e) {
            System.err.println("simple.comp failed: " + e.getMessage());
        }

        System.out.println("Testing buildtranslucents.comp...");
        String buildTransSrc = ShaderLoader.parse("voxy:lod/gl46/buildtranslucents.comp");
        Map<String, String> transDefines = new HashMap<>();
        transDefines.put("TRANSLUCENT_WRITE_BASE", "1024");
        transDefines.put("TRANSLUCENT_DISTANCE_BUFFER_BINDING", "5");
        transDefines.put("TRANSLUCENT_OFFSET", "400000");
        try {
            ByteBuffer spvTrans = VulkanSpirvCompiler.compile("buildtranslucents.comp", buildTransSrc, VulkanSpirvCompiler.STAGE_COMPUTE, transDefines);
            System.out.println("buildtranslucents.comp compiled successfully! Bytes: " + spvTrans.remaining());
        } catch (Exception e) {
            System.err.println("buildtranslucents.comp failed: " + e.getMessage());
        }

        System.out.println("Testing ssao_fullscreen.vert...");
        String ssaoVertSrc = ShaderLoader.parse("voxy:post/ssao_fullscreen.vert");
        try {
            ByteBuffer spvSsaoVert = VulkanSpirvCompiler.compile("ssao_fullscreen.vert", ssaoVertSrc, VulkanSpirvCompiler.STAGE_VERTEX, Map.of());
            System.out.println("ssao_fullscreen.vert compiled successfully! Bytes: " + spvSsaoVert.remaining());
        } catch (Exception e) {
            System.err.println("ssao_fullscreen.vert failed: " + e.getMessage());
        }

        System.out.println("Testing ssao_raster.frag...");
        String ssaoFragSrc = ShaderLoader.parse("voxy:post/ssao_raster.frag");
        try {
            ByteBuffer spvSsaoFrag = VulkanSpirvCompiler.compile("ssao_raster.frag", ssaoFragSrc, VulkanSpirvCompiler.STAGE_FRAGMENT, Map.of());
            System.out.println("ssao_raster.frag compiled successfully! Bytes: " + spvSsaoFrag.remaining());
        } catch (Exception e) {
            System.err.println("ssao_raster.frag failed: " + e.getMessage());
        }

        System.out.println("Testing hiz_level0.comp...");
        String hizLevel0Src = ShaderLoader.parse("voxy:vulkan/hiz/hiz_level0.comp");
        try {
            ByteBuffer spvHiz0 = VulkanSpirvCompiler.compile("hiz_level0.comp", hizLevel0Src, VulkanSpirvCompiler.STAGE_COMPUTE, Map.of());
            System.out.println("hiz_level0.comp compiled successfully! Bytes: " + spvHiz0.remaining());
        } catch (Exception e) {
            System.err.println("hiz_level0.comp failed: " + e.getMessage());
            e.printStackTrace();
        }

        System.out.println("Testing hiz_downsample.comp...");
        String hizDownsampleSrc = ShaderLoader.parse("voxy:vulkan/hiz/hiz_downsample.comp");
        try {
            ByteBuffer spvHizDown = VulkanSpirvCompiler.compile("hiz_downsample.comp", hizDownsampleSrc, VulkanSpirvCompiler.STAGE_COMPUTE, Map.of());
            System.out.println("hiz_downsample.comp compiled successfully! Bytes: " + spvHizDown.remaining());
        } catch (Exception e) {
            System.err.println("hiz_downsample.comp failed: " + e.getMessage());
            e.printStackTrace();
        }

        System.out.println("Testing cull_hiz.comp...");
        String cullHizSrc = ShaderLoader.parse("voxy:vulkan/cull/cull_hiz.comp");
        try {
            ByteBuffer spvCull = VulkanSpirvCompiler.compile("cull_hiz.comp", cullHizSrc, VulkanSpirvCompiler.STAGE_COMPUTE, Map.of());
            System.out.println("cull_hiz.comp compiled successfully! Bytes: " + spvCull.remaining());
        } catch (Exception e) {
            System.err.println("cull_hiz.comp failed: " + e.getMessage());
            e.printStackTrace();
        }

        System.out.println("Testing traversal_dev.comp (Vulkan)...");
        String travSrc = ShaderLoader.parse("voxy:lod/hierarchical/traversal_dev.comp");
        Map<String, String> travDefines = new HashMap<>();
        travDefines.put("USE_REVERSE_Z", "1");
        travDefines.put("USE_ZERO_ONE_DEPTH", "1");
        travDefines.put("MAX_ITERATIONS", "5");
        travDefines.put("LOCAL_SIZE_BITS", "5");
        travDefines.put("MAX_REQUEST_QUEUE_SIZE", "50");
        travDefines.put("MAX_QUEUE_SIZE", "200000");
        travDefines.put("SKIRT_HASH_MASK", "524287u");
        travDefines.put("HIZ_BINDING", "0");
        travDefines.put("SCENE_UNIFORM_BINDING", "1");
        travDefines.put("REQUEST_QUEUE_BINDING", "2");
        travDefines.put("RENDER_QUEUE_BINDING", "3");
        travDefines.put("NODE_DATA_BINDING", "4");
        travDefines.put("NODE_QUEUE_META_BINDING", "5");
        travDefines.put("NODE_QUEUE_SOURCE_BINDING", "6");
        travDefines.put("NODE_QUEUE_SINK_BINDING", "7");
        travDefines.put("RENDER_TRACKER_BINDING", "8");
        travDefines.put("VANILLA_BITMAP_BINDING", "9");
        travDefines.put("SKIRT_HASH_KEYS_BINDING", "10");
        travDefines.put("SKIRT_HASH_FLAGS_BINDING", "11");
        ByteBuffer spvTrav = VulkanSpirvCompiler.compile("traversal_dev.comp", travSrc, VulkanSpirvCompiler.STAGE_COMPUTE, travDefines);
        System.out.println("traversal_dev.comp compiled successfully! Bytes: " + spvTrav.remaining());

        System.out.println("Testing node_scatter.comp...");
        String scatterSrc = ShaderLoader.parse("voxy:vulkan/traversal/node_scatter.comp");
        ByteBuffer spvScatter = VulkanSpirvCompiler.compile("node_scatter.comp", scatterSrc, VulkanSpirvCompiler.STAGE_COMPUTE, Map.of());
        System.out.println("node_scatter.comp compiled successfully! Bytes: " + spvScatter.remaining());

        System.out.println("Testing skirt_mask.comp...");
        String skirtSrc = ShaderLoader.parse("voxy:vulkan/traversal/skirt_mask.comp");
        ByteBuffer spvSkirt = VulkanSpirvCompiler.compile("skirt_mask.comp", skirtSrc, VulkanSpirvCompiler.STAGE_COMPUTE, Map.of("SKIRT_HASH_MASK", "524287u"));
        System.out.println("skirt_mask.comp compiled successfully! Bytes: " + spvSkirt.remaining());
    }
}
