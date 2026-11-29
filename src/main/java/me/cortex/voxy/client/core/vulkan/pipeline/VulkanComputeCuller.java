package me.cortex.voxy.client.core.vulkan.pipeline;

import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.vulkan.bridge.VulkanBridge;
import me.cortex.voxy.client.core.vulkan.compute.VulkanBuffer;
import me.cortex.voxy.client.core.vulkan.compute.VulkanComputePipeline;
import me.cortex.voxy.common.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.HashMap;
import java.util.Map;

public class VulkanComputeCuller {
    public static final int OPAQUE_DRAW_COUNT = 400_000;
    public static final int TRANSLUCENT_DRAW_COUNT = 100_000;
    private static final int TEMPORAL_OFFSET = OPAQUE_DRAW_COUNT + TRANSLUCENT_DRAW_COUNT;

    private final VulkanBridge bridge;
    private final VulkanComputePipeline prepPipeline;
    private final VulkanComputePipeline skirtMaskPipeline;
    private final VulkanComputePipeline hizCullPipeline;
    private final VulkanComputePipeline cmdgenPipeline;
    private final VulkanComputePipeline prefixSumPipeline;
    private final VulkanComputePipeline buildTranslucentsPipeline;

    public VulkanComputeCuller(VulkanBridge bridge) {
        this.bridge = bridge;

        // 1. Prep Pipeline
        String prepSrc = ShaderLoader.parse("voxy:lod/gl46/prep.comp");
        this.prepPipeline = new VulkanComputePipeline(bridge, "prep.comp", prepSrc, Map.of("VULKAN_INDIRECT", "1"),
                new int[]{1, 2}, // DRAW_COUNT (1), INDIRECT_LOOKUP (2)
                new int[]{VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER},
                4 // push constant: uint maxSectionCount
        );

        // 1b. Skirt Mask Pipeline (computes 4-bit LOD1 boundary skirt masks from GPU traversal hash table)
        String skirtSrc = ShaderLoader.parse("voxy:vulkan/traversal/skirt_mask.comp");
        this.skirtMaskPipeline = new VulkanComputePipeline(bridge, "skirt_mask.comp", skirtSrc,
                Map.of("SKIRT_HASH_MASK", VulkanGpuTraverser.SKIRT_HASH_MASK + "u"),
                new int[]{0, 1, 2, 3},
                new int[]{
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 0: SectionBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 1: IndirectLookupBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 2: SkirtHashKeys
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER  // 3: SkirtHashFlags
                },
                12 // push constant: ivec3 camSecPos
        );

        // 2. Hi-Z Occlusion Culling Pipeline
        String hizCullSrc = ShaderLoader.parse("voxy:vulkan/cull/cull_hiz.comp");
        this.hizCullPipeline = new VulkanComputePipeline(bridge, "cull_hiz.comp", hizCullSrc, Map.of(),
                new int[]{0, 1, 2, 3, 4, 5},
                new int[]{
                        VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, // 0: SceneUniform
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 1: SectionBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 2: IndirectLookupBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 3: VisibilityBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 4: StatisticsBuffer
                        VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER // 5: hizDepthSampler
                },
                20 // 5 uints: count, hizWidth, hizHeight, hizLevels, isHiZReady
        );

        // 3. Cmdgen Pipeline
        String cmdgenSrc = ShaderLoader.parse("voxy:lod/gl46/cmdgen.comp");
        Map<String, String> defines = new HashMap<>();
        defines.put("TRANSLUCENT_WRITE_BASE", "1024");
        defines.put("TEMPORAL_OFFSET", String.valueOf(TEMPORAL_OFFSET));
        defines.put("TRANSLUCENT_DISTANCE_BUFFER_BINDING", "7");

        this.cmdgenPipeline = new VulkanComputePipeline(bridge, "cmdgen.comp", cmdgenSrc, defines,
                new int[]{0, 1, 2, 3, 4, 5, 6, 7},
                new int[]{
                        VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, // 0: SceneUniform
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 1: drawCallBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 2: drawCountCallBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 3: sectionMetadataBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 4: visibilityBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 5: indirectLookupBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 6: positionScratchBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER  // 7: distanceCountBuffer
                }
        );

        // 3. Prefix Sum Pipeline (for distance radix sorting)
        String prefixSumSrc = ShaderLoader.parse("voxy:util/prefixsum/simple.comp");
        this.prefixSumPipeline = new VulkanComputePipeline(bridge, "simple.comp", prefixSumSrc, Map.of("IO_BUFFER", "0"),
                new int[]{0},
                new int[]{VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER}
        );

        // 4. Build Translucents Pipeline (places sorted indirect draw commands)
        String buildTransSrc = ShaderLoader.parse("voxy:lod/gl46/buildtranslucents.comp");
        Map<String, String> transDefines = new HashMap<>();
        transDefines.put("TRANSLUCENT_WRITE_BASE", "1024");
        transDefines.put("TRANSLUCENT_DISTANCE_BUFFER_BINDING", "5");
        transDefines.put("TRANSLUCENT_OFFSET", String.valueOf(OPAQUE_DRAW_COUNT));
        this.buildTranslucentsPipeline = new VulkanComputePipeline(bridge, "buildtranslucents.comp", buildTransSrc, transDefines,
                new int[]{0, 1, 2, 3, 4, 5},
                new int[]{
                        VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER, // 0: SceneUniform
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 1: drawCallBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 2: drawCountCallBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 3: sectionMetadataBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER, // 4: indirectLookupBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER  // 5: distanceCountBuffer
                }
        );

        Logger.info("VulkanComputeCuller initialized successfully");
    }

    public void dispatchCulling(VkCommandBuffer cb, int sectionCount,
                                int maxOpaqueDrawCount,
                                int maxTranslucentDrawCount,
                                VulkanBuffer uniformBuffer,
                                VulkanBuffer drawCallBuffer,
                                VulkanBuffer drawCountBuffer,
                                VulkanBuffer metadataBuffer,
                                VulkanBuffer visibilityBuffer,
                                VulkanBuffer indirectLookupBuffer,
                                VulkanBuffer positionScratchBuffer,
                                VulkanBuffer distanceCountBuffer,
                                VulkanHiZBuffer hizBuffer,
                                VulkanBuffer statisticsBuffer) {
        if (sectionCount <= 0) return;
        dispatchInternal(cb, false, sectionCount, 0,
                maxOpaqueDrawCount, maxTranslucentDrawCount,
                uniformBuffer, drawCallBuffer, drawCountBuffer, metadataBuffer,
                visibilityBuffer, indirectLookupBuffer, positionScratchBuffer,
                distanceCountBuffer, hizBuffer, statisticsBuffer,
                null, null, 0, 0, 0);
    }

    public void dispatchCullingIndirect(VkCommandBuffer cb, int maxSectionCount,
                                        int maxOpaqueDrawCount,
                                        int maxTranslucentDrawCount,
                                        VulkanBuffer uniformBuffer,
                                        VulkanBuffer drawCallBuffer,
                                        VulkanBuffer drawCountBuffer,
                                        VulkanBuffer metadataBuffer,
                                        VulkanBuffer visibilityBuffer,
                                        VulkanBuffer indirectLookupBuffer,
                                        VulkanBuffer positionScratchBuffer,
                                        VulkanBuffer distanceCountBuffer,
                                        VulkanHiZBuffer hizBuffer,
                                        VulkanBuffer statisticsBuffer,
                                        VulkanBuffer skirtHashKeys,
                                        VulkanBuffer skirtHashFlags,
                                        int camSecX, int camSecY, int camSecZ) {
        dispatchInternal(cb, true, -1, maxSectionCount,
                maxOpaqueDrawCount, maxTranslucentDrawCount,
                uniformBuffer, drawCallBuffer, drawCountBuffer, metadataBuffer,
                visibilityBuffer, indirectLookupBuffer, positionScratchBuffer,
                distanceCountBuffer, hizBuffer, statisticsBuffer,
                skirtHashKeys, skirtHashFlags, camSecX, camSecY, camSecZ);
    }

    private void dispatchInternal(VkCommandBuffer cb, boolean indirect, int sectionCount, int maxSectionCount,
                                  int maxOpaqueDrawCount, int maxTranslucentDrawCount,
                                  VulkanBuffer uniformBuffer,
                                  VulkanBuffer drawCallBuffer,
                                  VulkanBuffer drawCountBuffer,
                                  VulkanBuffer metadataBuffer,
                                  VulkanBuffer visibilityBuffer,
                                  VulkanBuffer indirectLookupBuffer,
                                  VulkanBuffer positionScratchBuffer,
                                  VulkanBuffer distanceCountBuffer,
                                  VulkanHiZBuffer hizBuffer,
                                  VulkanBuffer statisticsBuffer,
                                  VulkanBuffer skirtHashKeys,
                                  VulkanBuffer skirtHashFlags,
                                  int camSecX, int camSecY, int camSecZ) {
        // 1. Zero active opaque & translucent slices of drawCallBuffer, distance histogram bins, and statisticsBuffer
        long opaqueClearBytes = Math.min((long) Math.max(0, maxOpaqueDrawCount) * 20L, (long) OPAQUE_DRAW_COUNT * 20L);
        long translucentClearBytes = Math.min((long) Math.max(0, maxTranslucentDrawCount) * 20L, (long) TRANSLUCENT_DRAW_COUNT * 20L);
        if (opaqueClearBytes > 0) {
            VK12.vkCmdFillBuffer(cb, drawCallBuffer.getHandle(), 0, opaqueClearBytes, 0);
        }
        if (translucentClearBytes > 0) {
            VK12.vkCmdFillBuffer(cb, drawCallBuffer.getHandle(), (long) OPAQUE_DRAW_COUNT * 20L, translucentClearBytes, 0);
        }
        VK12.vkCmdFillBuffer(cb, distanceCountBuffer.getHandle(), 0, 1024L * 4, 0);
        if (statisticsBuffer != null) {
            VK12.vkCmdFillBuffer(cb, statisticsBuffer.getHandle(), 0, statisticsBuffer.getSize(), 0);
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            int fillCount = statisticsBuffer != null ? 3 : 2;
            VkBufferMemoryBarrier.Buffer fillBarriers = VkBufferMemoryBarrier.calloc(fillCount, stack);
            setBarrier(fillBarriers.get(0), drawCallBuffer, VK12.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            setBarrier(fillBarriers.get(1), distanceCountBuffer, VK12.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            if (statisticsBuffer != null) {
                setBarrier(fillBarriers.get(2), statisticsBuffer, VK12.VK_ACCESS_TRANSFER_WRITE_BIT,
                        VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            }
            VK12.vkCmdPipelineBarrier(cb,
                    VK12.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, null, fillBarriers, null);
        }

        // 2. Dispatch Prep first (computes cmdGenDispatchX = (clampedCount+127)/128 in drawCountBuffer)
        this.prepPipeline.pushBuffers(cb, new VulkanBuffer[]{drawCountBuffer, indirectLookupBuffer});
        this.prepPipeline.pushConstants(cb, indirect ? maxSectionCount : sectionCount);
        this.prepPipeline.dispatch(cb, 1, 1, 1);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier.Buffer prepBarriers = VkBufferMemoryBarrier.calloc(indirect ? 2 : 1, stack);
            setBarrier(prepBarriers.get(0), drawCountBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT,
                    VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT | VK12.VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
            if (indirect) {
                setBarrier(prepBarriers.get(1), indirectLookupBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT,
                        VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            }
            VK12.vkCmdPipelineBarrier(cb,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK12.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                    0, null, prepBarriers, null);
        }

        // 2b. Optional GPU Skirt Mask computation (packs 4-bit LOD1 boundary skirt masks into indirectLookupBuffer)
        if (indirect && skirtHashKeys != null && skirtHashFlags != null) {
            this.skirtMaskPipeline.pushBuffers(cb, new VulkanBuffer[]{
                    metadataBuffer, indirectLookupBuffer, skirtHashKeys, skirtHashFlags
            });
            this.skirtMaskPipeline.pushConstants(cb, camSecX, camSecY, camSecZ);
            this.skirtMaskPipeline.dispatchIndirect(cb, drawCountBuffer, 0L);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferMemoryBarrier.Buffer skirtBarrier = VkBufferMemoryBarrier.calloc(1, stack);
                setBarrier(skirtBarrier.get(0), indirectLookupBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT,
                        VK12.VK_ACCESS_SHADER_READ_BIT);
                VK12.vkCmdPipelineBarrier(cb,
                        VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        0, null, skirtBarrier, null);
            }
        }

        int groupCountX = indirect ? 0 : (sectionCount + 127) / 128;

        // 3. Dispatch Hi-Z Occlusion Culling
        if (hizBuffer != null && statisticsBuffer != null) {
            hizBuffer.ensureReadableLayout(cb);
            this.hizCullPipeline.pushDescriptors(cb,
                    new VulkanComputePipeline.BufferBinding[]{
                            VulkanComputePipeline.BufferBinding.uniform(0, uniformBuffer),
                            VulkanComputePipeline.BufferBinding.storage(1, metadataBuffer),
                            VulkanComputePipeline.BufferBinding.storage(2, indirectLookupBuffer),
                            VulkanComputePipeline.BufferBinding.storage(3, visibilityBuffer),
                            VulkanComputePipeline.BufferBinding.storage(4, statisticsBuffer)
                    },
                    new VulkanComputePipeline.ImageBinding[]{
                            VulkanComputePipeline.ImageBinding.sampled(5, hizBuffer.getVkImageView(), hizBuffer.getVkSampler())
                    }
            );
            this.hizCullPipeline.pushConstants(cb,
                    indirect ? -1 : sectionCount,
                    hizBuffer.getWidth(),
                    hizBuffer.getHeight(),
                    hizBuffer.getLevels(),
                    hizBuffer.isReady() ? 1 : 0
            );
            if (indirect) {
                this.hizCullPipeline.dispatchIndirect(cb, drawCountBuffer, 0L);
            } else {
                this.hizCullPipeline.dispatch(cb, groupCountX, 1, 1);
            }

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferMemoryBarrier.Buffer cullBarrier = VkBufferMemoryBarrier.calloc(1, stack);
                setBarrier(cullBarrier.get(0), visibilityBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT,
                        VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
                VK12.vkCmdPipelineBarrier(cb,
                        VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        0, null, cullBarrier, null);
            }
        }

        // 4. Dispatch Cmdgen
        this.cmdgenPipeline.pushBuffers(cb, new VulkanBuffer[]{
                uniformBuffer, drawCallBuffer, drawCountBuffer, metadataBuffer,
                visibilityBuffer, indirectLookupBuffer, positionScratchBuffer, distanceCountBuffer
        });
        if (indirect) {
            this.cmdgenPipeline.dispatchIndirect(cb, drawCountBuffer, 0L);
        } else {
            this.cmdgenPipeline.dispatch(cb, groupCountX, 1, 1);
        }

        // Barrier between cmdgen and prefixSum / buildTranslucents
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier.Buffer barriers = VkBufferMemoryBarrier.calloc(2, stack);
            setBarrier(barriers.get(0), distanceCountBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT,
                    VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            setBarrier(barriers.get(1), drawCountBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT,
                    VK12.VK_ACCESS_SHADER_READ_BIT);
            VK12.vkCmdPipelineBarrier(cb,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, null, barriers, null);
        }

        // 5. Dispatch Prefix Sum (distance radix sorting)
        this.prefixSumPipeline.pushBuffers(cb, new VulkanBuffer[]{distanceCountBuffer});
        this.prefixSumPipeline.dispatch(cb, 1, 1, 1);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(1, stack);
            setBarrier(barrier.get(0), distanceCountBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT,
                    VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            VK12.vkCmdPipelineBarrier(cb,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, null, barrier, null);
        }

        // 6. Dispatch Build Translucents (writes sorted indirect draw commands)
        this.buildTranslucentsPipeline.pushBuffers(cb, new VulkanBuffer[]{
                uniformBuffer, drawCallBuffer, drawCountBuffer, metadataBuffer,
                indirectLookupBuffer, distanceCountBuffer
        });
        if (indirect) {
            this.buildTranslucentsPipeline.dispatchIndirect(cb, drawCountBuffer, 0L);
        } else {
            this.buildTranslucentsPipeline.dispatch(cb, groupCountX, 1, 1);
        }

        // 7. Barrier from compute write to draw indirect read, vertex shader storage buffer read, and host read
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int finalCount = statisticsBuffer != null ? 4 : 3;
            VkBufferMemoryBarrier.Buffer barriers = VkBufferMemoryBarrier.calloc(finalCount, stack);
            setBarrier(barriers.get(0), drawCallBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT, VK12.VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
            setBarrier(barriers.get(1), positionScratchBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT, VK12.VK_ACCESS_SHADER_READ_BIT);
            setBarrier(barriers.get(2), drawCountBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT, VK12.VK_ACCESS_HOST_READ_BIT);
            if (statisticsBuffer != null) {
                setBarrier(barriers.get(3), statisticsBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT, VK12.VK_ACCESS_HOST_READ_BIT);
            }

            VK12.vkCmdPipelineBarrier(cb,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK12.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT | VK12.VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK12.VK_PIPELINE_STAGE_HOST_BIT,
                    0, null, barriers, null);
        }
    }

    private static void setBarrier(VkBufferMemoryBarrier b, VulkanBuffer buf, int srcAccess, int dstAccess) {
        b.sType(VK12.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                .srcAccessMask(srcAccess)
                .dstAccessMask(dstAccess)
                .srcQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                .buffer(buf.getHandle())
                .offset(0)
                .size(buf.getSize());
    }

    public void free() {
        this.prepPipeline.free();
        this.skirtMaskPipeline.free();
        this.hizCullPipeline.free();
        this.cmdgenPipeline.free();
        this.prefixSumPipeline.free();
        this.buildTranslucentsPipeline.free();
    }
}
