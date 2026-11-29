package me.cortex.voxy.client.core.vulkan.pipeline;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.cortex.voxy.client.ICheekyClientChunkCache;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.gl.shader.ShaderLoader;
import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.client.core.rendering.hierachical.NodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.NodeStore;
import me.cortex.voxy.client.core.vulkan.bridge.VulkanBridge;
import me.cortex.voxy.client.core.vulkan.compute.VulkanBuffer;
import me.cortex.voxy.client.core.vulkan.compute.VulkanComputePipeline;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * GPU Compute Octree Traverser for Vulkan.
 * Mirrors {@link VulkanOctreeTraverser} logic (vanilla inner culling, boundary skirt hashing,
 * Hi-Z occlusion, zoom-aware LOD subdivision, and async request readback) on the GPU.
 */
public class VulkanGpuTraverser {
    public static final int MAX_REQUEST_QUEUE_SIZE = 50;
    public static final double TARGET_QUEUE_SIZE = 2500.0;
    public static final int MAX_QUEUE_SIZE = 200_000;
    public static final int MAX_TOP_NODES = 200_000;
    public static final int MAX_ITERATIONS = WorldEngine.MAX_LOD_LAYER + 1; // 5 (LOD 4 -> 0)
    public static final int LOCAL_SIZE_BITS = 5;
    public static final int LOCAL_SIZE = 1 << LOCAL_SIZE_BITS;
    public static final int SKIRT_HASH_SIZE = 1 << 17; // 131,072 slots (~1MB keys+flags)
    public static final int SKIRT_HASH_MASK = SKIRT_HASH_SIZE - 1;
    public static final int UNIFORM_SIZE = 320;
    public static final int VANILLA_BITMAP_BYTES = 8192; // Supports vanilla RD up to ~127 chunks
    public static final int FRAMES_IN_FLIGHT = VulkanBridge.FRAMES_IN_FLIGHT;

    private final VulkanBridge bridge;
    private final NodeManager nodeManager;
    private final RenderGenerationService renderGen;

    private final VulkanComputePipeline traversalPipeline;
    private final VulkanComputePipeline nodeScatterPipeline;

    private final VulkanBuffer nodeBuffer;
    private final VulkanBuffer lastRenderFrameBuffer;
    private final VulkanBuffer topNodeIdsBuffer;

    private final VulkanBuffer[] uniformBuffers = new VulkanBuffer[FRAMES_IN_FLIGHT];
    private final VulkanBuffer[] requestBuffers = new VulkanBuffer[FRAMES_IN_FLIGHT];
    private final boolean[] requestBufferUsed = new boolean[FRAMES_IN_FLIGHT];
    private final VulkanBuffer[] nodePatchStaging = new VulkanBuffer[FRAMES_IN_FLIGHT];
    private final int[] nodePatchCapacity = new int[FRAMES_IN_FLIGHT];
    private final VulkanBuffer[] topNodeStaging = new VulkanBuffer[FRAMES_IN_FLIGHT];
    private final VulkanBuffer[] vanillaBitmapBuffers = new VulkanBuffer[FRAMES_IN_FLIGHT];
    private final VulkanBuffer[] queueMetaBuffers = new VulkanBuffer[FRAMES_IN_FLIGHT];
    private final VulkanBuffer[] scratchQueueA = new VulkanBuffer[FRAMES_IN_FLIGHT];
    private final VulkanBuffer[] scratchQueueB = new VulkanBuffer[FRAMES_IN_FLIGHT];
    private final VulkanBuffer[] skirtHashKeys = new VulkanBuffer[FRAMES_IN_FLIGHT];
    private final VulkanBuffer[] skirtHashFlags = new VulkanBuffer[FRAMES_IN_FLIGHT];

    private int topNodeCount = 0;
    private final Int2IntOpenHashMap topNode2idxMapping = new Int2IntOpenHashMap();
    private final int[] idx2topNodeMapping = new int[MAX_TOP_NODES];
    private boolean topNodesNeedUpload = false;
    private boolean nodeBufferInitialized = false;

    private FrustumIntersection lastFrustum;
    private int lastCamSecX = 0;
    private int lastCamSecY = 0;
    private int lastCamSecZ = 0;
    private int lastTopNodeCount = 0;

    private final ByteBuffer queueMetaInitBuf = MemoryUtil.memAlloc(MAX_ITERATIONS * 16);

    public VulkanGpuTraverser(VulkanBridge bridge, NodeManager nodeManager, RenderGenerationService renderGen) {
        this.bridge = bridge;
        this.nodeManager = nodeManager;
        this.renderGen = renderGen;

        String travSrc = ShaderLoader.parse("voxy:lod/hierarchical/traversal_dev.comp");
        Map<String, String> travDefines = new HashMap<>();
        travDefines.put("USE_REVERSE_Z", "1");
        travDefines.put("USE_ZERO_ONE_DEPTH", "1");
        travDefines.put("MAX_ITERATIONS", String.valueOf(MAX_ITERATIONS));
        travDefines.put("LOCAL_SIZE_BITS", String.valueOf(LOCAL_SIZE_BITS));
        travDefines.put("MAX_REQUEST_QUEUE_SIZE", String.valueOf(MAX_REQUEST_QUEUE_SIZE));
        travDefines.put("MAX_QUEUE_SIZE", String.valueOf(MAX_QUEUE_SIZE));
        travDefines.put("SKIRT_HASH_MASK", SKIRT_HASH_MASK + "u");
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

        this.traversalPipeline = new VulkanComputePipeline(
                bridge,
                "traversal_dev.comp",
                travSrc,
                travDefines,
                new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11},
                new int[]{
                        VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, // 0: hizDepthSampler
                        VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER,         // 1: SceneUniform
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,         // 2: requestQueue
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,         // 3: renderQueue
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,         // 4: nodeBuffer
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,         // 5: nodeQueueMetadata
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,         // 6: nodeQueueSource
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,         // 7: nodeQueueSink
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,         // 8: lastRenderFrame
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,         // 9: vanillaChunkBitmap
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,         // 10: skirtHashKeys
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER          // 11: skirtHashFlags
                },
                4 // push constant: uint queueIdx
        );

        String scatterSrc = ShaderLoader.parse("voxy:vulkan/traversal/node_scatter.comp");
        this.nodeScatterPipeline = new VulkanComputePipeline(
                bridge,
                "node_scatter.comp",
                scatterSrc,
                Map.of(),
                new int[]{0, 1},
                new int[]{
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK12.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                },
                4 // push constant: uint count
        );

        this.nodeBuffer = VulkanBuffer.createDeviceStorage(bridge, (long) nodeManager.maxNodeCount * 16L, 0);
        this.lastRenderFrameBuffer = VulkanBuffer.createHostVisible(bridge, (long) nodeManager.maxNodeCount * 4L, 0);
        MemoryUtil.memSet(this.lastRenderFrameBuffer.map(), 0, this.lastRenderFrameBuffer.getSize());
        this.topNodeIdsBuffer = VulkanBuffer.createDeviceStorage(bridge, (long) MAX_TOP_NODES * 4L, 0);

        for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
            this.uniformBuffers[i] = VulkanBuffer.createHostVisible(bridge, UNIFORM_SIZE, VK12.VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
            this.requestBuffers[i] = VulkanBuffer.createHostVisible(bridge, 8L + (long) MAX_REQUEST_QUEUE_SIZE * 8L, 0);
            this.nodePatchCapacity[i] = 4096;
            this.nodePatchStaging[i] = VulkanBuffer.createHostVisible(bridge, (long) this.nodePatchCapacity[i] * 32L, 0);
            this.topNodeStaging[i] = VulkanBuffer.createHostVisible(bridge, (long) MAX_TOP_NODES * 4L, 0);
            this.vanillaBitmapBuffers[i] = VulkanBuffer.createHostVisible(bridge, VANILLA_BITMAP_BYTES, 0);
            this.queueMetaBuffers[i] = VulkanBuffer.createDeviceStorage(bridge, (long) MAX_ITERATIONS * 16L,
                    VK12.VK_BUFFER_USAGE_INDIRECT_BUFFER_BIT | VK12.VK_BUFFER_USAGE_TRANSFER_DST_BIT);
            this.scratchQueueA[i] = VulkanBuffer.createDeviceStorage(bridge, (long) MAX_QUEUE_SIZE * 4L, 0);
            this.scratchQueueB[i] = VulkanBuffer.createDeviceStorage(bridge, (long) MAX_QUEUE_SIZE * 4L, 0);
            this.skirtHashKeys[i] = VulkanBuffer.createDeviceStorage(bridge, (long) SKIRT_HASH_SIZE * 4L, 0);
            this.skirtHashFlags[i] = VulkanBuffer.createDeviceStorage(bridge, (long) SKIRT_HASH_SIZE * 4L, 0);
        }

        this.topNode2idxMapping.defaultReturnValue(-1);
        var existingTop = this.nodeManager.getTopLevelNodeIds();
        if (!existingTop.isEmpty()) {
            var iter = existingTop.intIterator();
            while (iter.hasNext()) {
                addTLN(iter.nextInt());
            }
        }
        this.nodeManager.setTLNCallbacks(this::addTLN, this::remTLN);

        Logger.info("VulkanGpuTraverser initialized successfully (maxNodes=" + nodeManager.maxNodeCount + ")");
    }

    private void addTLN(int id) {
        if (this.topNodeCount >= MAX_TOP_NODES) {
            throw new IllegalStateException("Top level node count greater than capacity: " + MAX_TOP_NODES);
        }
        int aid = this.topNodeCount++;
        if (this.topNode2idxMapping.put(id, aid) != -1) {
            throw new IllegalStateException("Duplicate top level node id: " + id);
        }
        this.idx2topNodeMapping[aid] = id;
        this.topNodesNeedUpload = true;
    }

    private void remTLN(int id) {
        int idx = this.topNode2idxMapping.remove(id);
        if (idx == -1) {
            throw new IllegalStateException("Removing unknown top level node id: " + id);
        }
        this.topNodeCount--;
        if (idx != this.topNodeCount) {
            int endTLNId = this.idx2topNodeMapping[this.topNodeCount];
            this.idx2topNodeMapping[idx] = endTLNId;
            if (this.topNode2idxMapping.put(endTLNId, idx) == -1) {
                throw new IllegalStateException();
            }
        }
        this.topNodesNeedUpload = true;
    }

    /**
     * Reads back GPU traversal requests submitted {@link #FRAMES_IN_FLIGHT} frames ago
     * and dispatches them into {@link NodeManager#processRequest(long)}.
     */
    public void processPendingRequests(int frameIndex) {
        int idx = Math.floorMod(frameIndex, FRAMES_IN_FLIGHT);
        if (!this.requestBufferUsed[idx]) return;

        VulkanBuffer reqBuf = this.requestBuffers[idx];
        reqBuf.invalidate(0, reqBuf.getSize());
        long ptr = reqBuf.map();
        int count = MemoryUtil.memGetInt(ptr);
        if (count <= 0) return;
        if (count > MAX_REQUEST_QUEUE_SIZE) {
            count = MAX_REQUEST_QUEUE_SIZE;
        }
        long dataPtr = ptr + 8L;
        for (int i = 0; i < count; i++) {
            int hi = MemoryUtil.memGetInt(dataPtr);
            int lo = MemoryUtil.memGetInt(dataPtr + 4L);
            dataPtr += 8L;
            long pos = ((long) hi << 32) | Integer.toUnsignedLong(lo);
            this.nodeManager.processRequest(pos);
        }
    }

    public long getLastRenderFramePointer() {
        return this.lastRenderFrameBuffer.map();
    }

    public FrustumIntersection getLastFrustum() {
        return this.lastFrustum;
    }

    public VulkanBuffer getSkirtHashKeys(int frameIndex) {
        return this.skirtHashKeys[Math.floorMod(frameIndex, FRAMES_IN_FLIGHT)];
    }

    public VulkanBuffer getSkirtHashFlags(int frameIndex) {
        return this.skirtHashFlags[Math.floorMod(frameIndex, FRAMES_IN_FLIGHT)];
    }

    public int getLastCamSecX() {
        return this.lastCamSecX;
    }

    public int getLastCamSecY() {
        return this.lastCamSecY;
    }

    public int getLastCamSecZ() {
        return this.lastCamSecZ;
    }

    public int getLastTopNodeCount() {
        return this.lastTopNodeCount;
    }

    /**
     * Records node sync, vanilla chunk bitmap upload, and GPU hierarchical octree traversal into {@code cb}.
     * Outputs visible sections into {@code renderQueueBuffer} (which is also {@code indirectLookupBuffer}).
     */
    public void dispatchTraversal(
            VkCommandBuffer cb,
            int frameIndex,
            Camera camera,
            Matrix4fc viewRotation,
            Matrix4fc rawMcProj,
            VulkanViewport viewport,
            VulkanHiZBuffer hiZBuffer,
            VulkanBuffer renderQueueBuffer,
            int maxRenderQueueSize,
            float sectionRenderDistance,
            double admissionScale,
            int evictorFrameId,
            boolean isCameraMoving
    ) {
        int idx = Math.floorMod(frameIndex, FRAMES_IN_FLIGHT);
        int viewportWidth = Minecraft.getInstance().getWindow().getWidth();
        int viewportHeight = Math.max(1, Minecraft.getInstance().getWindow().getHeight());

        double camX = camera.position().x();
        double camY = camera.position().y();
        double camZ = camera.position().z();

        int camSecX = viewport.section.x;
        int camSecY = viewport.section.y;
        int camSecZ = viewport.section.z;
        this.lastCamSecX = camSecX;
        this.lastCamSecY = camSecY;
        this.lastCamSecZ = camSecZ;

        float maxDistBlocks = sectionRenderDistance * 512.0f;
        float maxDistSq = maxDistBlocks * maxDistBlocks;

        float nearFrustum = 0.05f;
        float farFrustum = VulkanViewport.computeFarPlane(maxDistBlocks, camY);
        Matrix4f frustumProj = new Matrix4f(rawMcProj)
                .m22((farFrustum + nearFrustum) / (nearFrustum - farFrustum))
                .m32((2.0f * farFrustum * nearFrustum) / (nearFrustum - farFrustum));
        Matrix4f viewProj = frustumProj.mul(viewRotation);
        this.lastFrustum = new FrustumIntersection(viewProj);

        float m11 = Math.abs(rawMcProj.m11());
        float baseFovM11 = 1.37f;
        float zoomRatio = Math.max(1.0f, m11 / baseFovM11);

        float subDivSize = Math.max(16.0f, VoxyConfig.CONFIG.subDivisionSize);
        float focalLength = viewportHeight * m11 * 0.5f;
        float factor = focalLength / subDivSize;
        float factorSq = factor * factor;

        float maxDist1 = Math.min(maxDistBlocks, 384.0f * zoomRatio);
        float maxDist2 = Math.min(maxDistBlocks, 896.0f * zoomRatio);
        float maxDist3 = Math.min(maxDistBlocks, 1792.0f * zoomRatio);

        int pendingTasks = this.renderGen.getTaskCount();
        double fullness = Math.max(0.0, (TARGET_QUEUE_SIZE - pendingTasks) / TARGET_QUEUE_SIZE);
        double clampedScale = Math.clamp(admissionScale, 0.0, 1.0);
        int maxRequests = clampedScale > 0.0
                ? (int) Math.ceil(fullness * fullness * MAX_REQUEST_QUEUE_SIZE * clampedScale)
                : 0;
        maxRequests = Math.clamp(maxRequests, 0, MAX_REQUEST_QUEUE_SIZE);

        // Vanilla chunk loaded bitmap upload
        Minecraft client = Minecraft.getInstance();
        ClientLevel level = client != null ? client.level : null;
        ClientChunkCache chunkCache = level != null ? level.getChunkSource() : null;
        int vanillaRd = (client != null && client.options != null) ? client.options.getEffectiveRenderDistance() : 0;
        int camChunkX = (int) Math.floor(camX) >> 4;
        int camChunkZ = (int) Math.floor(camZ) >> 4;
        int camChunkSecY = (int) Math.floor(camY) >> 4;
        int originChunkX = camChunkX - vanillaRd;
        int originChunkZ = camChunkZ - vanillaRd;
        int gridDim = (chunkCache != null && vanillaRd > 0) ? (2 * vanillaRd + 1) : 0;
        if ((long) gridDim * gridDim > (long) VANILLA_BITMAP_BYTES * 8L) {
            gridDim = 0; // Safety guard against extreme RD
        }
        if (gridDim > 0) {
            int totalBits = gridDim * gridDim;
            int wordCount = (totalBits + 31) >>> 5;
            long bmpPtr = this.vanillaBitmapBuffers[idx].map();
            MemoryUtil.memSet(bmpPtr, 0, (long) wordCount * 4L);
            for (int lz = 0; lz < gridDim; lz++) {
                int cz = originChunkZ + lz;
                for (int lx = 0; lx < gridDim; lx++) {
                    int cx = originChunkX + lx;
                    var chunk = ((ICheekyClientChunkCache) chunkCache).voxy$cheekyGetChunk(cx, cz);
                    if (chunk != null && !(chunk instanceof EmptyLevelChunk)) {
                        int bitIdx = lz * gridDim + lx;
                        long wordAddr = bmpPtr + ((long) (bitIdx >>> 5) * 4L);
                        int prev = MemoryUtil.memGetInt(wordAddr);
                        MemoryUtil.memPutInt(wordAddr, prev | (1 << (bitIdx & 31)));
                    }
                }
            }
        }

        double safeHorizBlocks = Math.max(16.0, (vanillaRd - 5.0) * 16.0);
        float safeHorizSq = (float) (safeHorizBlocks * safeHorizBlocks);
        int safeVertSections = Math.max(1, vanillaRd - 2);
        float vanillaRdBlocks = vanillaRd * 16.0f;
        float vanillaRdSq = vanillaRdBlocks * vanillaRdBlocks;

        // Fill Traversal SceneUniform (untranslated MVP = voxyProj * viewRotation)
        long uPtr = this.uniformBuffers[idx].map();
        new Matrix4f(viewport.MVP).getToAddress(uPtr); // 0..63

        // 64..79: camSecAndHizSize
        MemoryUtil.memPutInt(uPtr + 64, camSecX);
        MemoryUtil.memPutInt(uPtr + 68, camSecY);
        MemoryUtil.memPutInt(uPtr + 72, camSecZ);
        int packedHizSize = ((hiZBuffer.getWidth() & 0xFFFF) << 16) | (hiZBuffer.getHeight() & 0xFFFF);
        MemoryUtil.memPutInt(uPtr + 76, packedHizSize);

        // 80..95: camSubSecAndMinSSS
        MemoryUtil.memPutFloat(uPtr + 80, (float) viewport.innerTranslation.x);
        MemoryUtil.memPutFloat(uPtr + 84, (float) viewport.innerTranslation.y);
        MemoryUtil.memPutFloat(uPtr + 88, (float) viewport.innerTranslation.z);
        float subDivArea = subDivSize * subDivSize;
        MemoryUtil.memPutFloat(uPtr + 92, subDivArea / Math.max(1.0f, (float) viewportWidth * (float) viewportHeight));

        // 96..191: Frustum 6 planes (Left, Right, Bottom, Top, Near, Far)
        writePlane(uPtr + 96,  viewProj.m03() + viewProj.m00(), viewProj.m13() + viewProj.m10(), viewProj.m23() + viewProj.m20(), viewProj.m33() + viewProj.m30());
        writePlane(uPtr + 112, viewProj.m03() - viewProj.m00(), viewProj.m13() - viewProj.m10(), viewProj.m23() - viewProj.m20(), viewProj.m33() - viewProj.m30());
        writePlane(uPtr + 128, viewProj.m03() + viewProj.m01(), viewProj.m13() + viewProj.m11(), viewProj.m23() + viewProj.m21(), viewProj.m33() + viewProj.m31());
        writePlane(uPtr + 144, viewProj.m03() - viewProj.m01(), viewProj.m13() - viewProj.m11(), viewProj.m23() - viewProj.m21(), viewProj.m33() - viewProj.m31());
        writePlane(uPtr + 160, viewProj.m03() + viewProj.m02(), viewProj.m13() + viewProj.m12(), viewProj.m23() + viewProj.m22(), viewProj.m33() + viewProj.m32());
        writePlane(uPtr + 176, viewProj.m03() - viewProj.m02(), viewProj.m13() - viewProj.m12(), viewProj.m23() - viewProj.m22(), viewProj.m33() - viewProj.m32());

        // 192..207: renderQueueMaxSize, frameId, requestQueueSize, renderDistance (maxDistSq)
        MemoryUtil.memPutInt(uPtr + 192, maxRenderQueueSize);
        MemoryUtil.memPutInt(uPtr + 196, evictorFrameId);
        MemoryUtil.memPutInt(uPtr + 200, maxRequests);
        MemoryUtil.memPutFloat(uPtr + 204, maxDistSq);

        // 208..223: lodParams
        MemoryUtil.memPutFloat(uPtr + 208, factorSq);
        MemoryUtil.memPutFloat(uPtr + 212, maxDist1 * maxDist1);
        MemoryUtil.memPutFloat(uPtr + 216, maxDist2 * maxDist2);
        MemoryUtil.memPutFloat(uPtr + 220, maxDist3 * maxDist3);

        // 224..239: vanillaChunkInfo
        MemoryUtil.memPutInt(uPtr + 224, originChunkX);
        MemoryUtil.memPutInt(uPtr + 228, originChunkZ);
        MemoryUtil.memPutInt(uPtr + 232, gridDim);
        MemoryUtil.memPutInt(uPtr + 236, vanillaRd);

        // 240..255: vanillaVertAndCam
        MemoryUtil.memPutInt(uPtr + 240, camChunkSecY);
        MemoryUtil.memPutInt(uPtr + 244, safeVertSections);
        MemoryUtil.memPutInt(uPtr + 248, camChunkX);
        MemoryUtil.memPutInt(uPtr + 252, camChunkZ);

        // 256..271: vanillaDistParams
        MemoryUtil.memPutFloat(uPtr + 256, safeHorizSq);
        MemoryUtil.memPutFloat(uPtr + 260, vanillaRdSq);
        MemoryUtil.memPutFloat(uPtr + 264, 0.0f);
        MemoryUtil.memPutFloat(uPtr + 268, 0.0f);

        // 272..287: hizInfo
        MemoryUtil.memPutInt(uPtr + 272, hiZBuffer.getWidth());
        MemoryUtil.memPutInt(uPtr + 276, hiZBuffer.getHeight());
        MemoryUtil.memPutInt(uPtr + 280, hiZBuffer.getLevels());
        int flags = (hiZBuffer.isReady() ? 1 : 0) | (isCameraMoving ? 2 : 0);
        MemoryUtil.memPutInt(uPtr + 284, flags);

        // Prepare dirty node patches
        IntOpenHashSet updates = this.nodeManager.getNodeUpdates();
        int patchCount = updates.size();
        if (patchCount > 0) {
            ensurePatchStagingCapacity(idx, patchCount);
            NodeStore nodeData = this.nodeManager.getNodeData();
            long patchPtr = this.nodePatchStaging[idx].map();
            var iter = updates.intIterator();
            while (iter.hasNext()) {
                int nodeId = iter.nextInt();
                MemoryUtil.memPutInt(patchPtr, nodeId);
                MemoryUtil.memPutInt(patchPtr + 4L, 0);
                MemoryUtil.memPutInt(patchPtr + 8L, 0);
                MemoryUtil.memPutInt(patchPtr + 12L, 0);
                nodeData.writeNode(patchPtr + 16L, nodeId);
                patchPtr += 32L;
            }
            updates.clear();
        }

        // Prepare top-level node upload if dirty
        boolean uploadTopNodes = this.topNodesNeedUpload;
        int curTopCount = this.topNodeCount;
        this.lastTopNodeCount = curTopCount;
        if (uploadTopNodes) {
            if (curTopCount > 0) {
                long topPtr = this.topNodeStaging[idx].map();
                for (int i = 0; i < curTopCount; i++) {
                    MemoryUtil.memPutInt(topPtr + (long) i * 4L, this.idx2topNodeMapping[i]);
                }
            }
            this.topNodesNeedUpload = false;
        }

        // Ensure Hi-Z image is in SHADER_READ_ONLY_OPTIMAL before binding
        hiZBuffer.ensureReadableLayout(cb);

        // First-frame nodeBuffer fill
        boolean filledNodeBuf = false;
        if (!this.nodeBufferInitialized) {
            VK12.vkCmdFillBuffer(cb, this.nodeBuffer.getHandle(), 0, this.nodeBuffer.getSize(), -1);
            this.nodeBufferInitialized = true;
            filledNodeBuf = true;
        }

        // Synchronize previous frame's compute writes on shared buffers before modifying them
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier.Buffer preBarriers = VkBufferMemoryBarrier.calloc(2, stack);
            preBarriers.get(0)
                    .sType(VK12.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                    .srcAccessMask(VK12.VK_ACCESS_SHADER_WRITE_BIT)
                    .dstAccessMask(VK12.VK_ACCESS_TRANSFER_WRITE_BIT | VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT)
                    .srcQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                    .buffer(this.nodeBuffer.getHandle())
                    .offset(0)
                    .size(this.nodeBuffer.getSize());
            preBarriers.get(1)
                    .sType(VK12.VK_STRUCTURE_TYPE_BUFFER_MEMORY_BARRIER)
                    .srcAccessMask(VK12.VK_ACCESS_SHADER_WRITE_BIT)
                    .dstAccessMask(VK12.VK_ACCESS_TRANSFER_WRITE_BIT | VK12.VK_ACCESS_SHADER_READ_BIT)
                    .srcQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK12.VK_QUEUE_FAMILY_IGNORED)
                    .buffer(this.topNodeIdsBuffer.getHandle())
                    .offset(0)
                    .size(this.topNodeIdsBuffer.getSize());

            VK12.vkCmdPipelineBarrier(cb,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK12.VK_PIPELINE_STAGE_TRANSFER_BIT | VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, null, preBarriers, null);
        }

        if (uploadTopNodes && curTopCount > 0) {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack)
                        .srcOffset(0)
                        .dstOffset(0)
                        .size((long) curTopCount * 4L);
                VK12.vkCmdCopyBuffer(cb, this.topNodeStaging[idx].getHandle(), this.topNodeIdsBuffer.getHandle(), copy);
            }
        }

        // Clear per-frame traversal buffers
        VK12.vkCmdFillBuffer(cb, this.requestBuffers[idx].getHandle(), 0, 8L, 0);
        this.requestBufferUsed[idx] = true;
        VK12.vkCmdFillBuffer(cb, renderQueueBuffer.getHandle(), 0, 4L, 0);
        VK12.vkCmdFillBuffer(cb, this.skirtHashKeys[idx].getHandle(), 0, this.skirtHashKeys[idx].getSize(), 0);
        VK12.vkCmdFillBuffer(cb, this.skirtHashFlags[idx].getHandle(), 0, this.skirtHashFlags[idx].getSize(), 0);

        int firstDispatchSize = (curTopCount + LOCAL_SIZE - 1) >> LOCAL_SIZE_BITS;
        long metaInitPtr = MemoryUtil.memAddress(this.queueMetaInitBuf);
        MemoryUtil.memPutInt(metaInitPtr, firstDispatchSize);
        MemoryUtil.memPutInt(metaInitPtr + 4L, 1);
        MemoryUtil.memPutInt(metaInitPtr + 8L, 1);
        MemoryUtil.memPutInt(metaInitPtr + 12L, curTopCount);
        for (int iter = 1; iter < MAX_ITERATIONS; iter++) {
            long off = iter * 16L;
            MemoryUtil.memPutInt(metaInitPtr + off, 0);
            MemoryUtil.memPutInt(metaInitPtr + off + 4L, 1);
            MemoryUtil.memPutInt(metaInitPtr + off + 8L, 1);
            MemoryUtil.memPutInt(metaInitPtr + off + 12L, 0);
        }
        this.queueMetaInitBuf.position(0).limit(MAX_ITERATIONS * 16);
        VK12.vkCmdUpdateBuffer(cb, this.queueMetaBuffers[idx].getHandle(), 0, this.queueMetaInitBuf);

        // Barrier: transfer fills/copies -> compute read/write & indirect dispatch
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int bCount = 6 + (filledNodeBuf ? 1 : 0);
            VkBufferMemoryBarrier.Buffer tBarriers = VkBufferMemoryBarrier.calloc(bCount, stack);
            fillBarrier(tBarriers.get(0), this.requestBuffers[idx], VK12.VK_ACCESS_TRANSFER_WRITE_BIT, VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            fillBarrier(tBarriers.get(1), renderQueueBuffer, VK12.VK_ACCESS_TRANSFER_WRITE_BIT, VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            fillBarrier(tBarriers.get(2), this.skirtHashKeys[idx], VK12.VK_ACCESS_TRANSFER_WRITE_BIT, VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            fillBarrier(tBarriers.get(3), this.skirtHashFlags[idx], VK12.VK_ACCESS_TRANSFER_WRITE_BIT, VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            fillBarrier(tBarriers.get(4), this.queueMetaBuffers[idx], VK12.VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT | VK12.VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
            fillBarrier(tBarriers.get(5), this.topNodeIdsBuffer, VK12.VK_ACCESS_TRANSFER_WRITE_BIT, VK12.VK_ACCESS_SHADER_READ_BIT);
            if (filledNodeBuf) {
                fillBarrier(tBarriers.get(6), this.nodeBuffer, VK12.VK_ACCESS_TRANSFER_WRITE_BIT, VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            }

            VK12.vkCmdPipelineBarrier(cb,
                    VK12.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK12.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                    0, null, tBarriers, null);
        }

        // Scatter dirty nodes into nodeBuffer
        if (patchCount > 0) {
            this.nodeScatterPipeline.pushBuffers(cb, new VulkanBuffer[]{this.nodePatchStaging[idx], this.nodeBuffer});
            this.nodeScatterPipeline.pushConstants(cb, patchCount);
            this.nodeScatterPipeline.dispatch(cb, (patchCount + 127) / 128, 1, 1);

            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkBufferMemoryBarrier.Buffer nodeBarrier = VkBufferMemoryBarrier.calloc(1, stack);
                fillBarrier(nodeBarrier.get(0), this.nodeBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT, VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
                VK12.vkCmdPipelineBarrier(cb,
                        VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                        0, null, nodeBarrier, null);
            }
        }

        // Execute multi-level GPU octree traversal (LOD 4 -> LOD 0)
        if (curTopCount > 0) {
            VulkanComputePipeline.ImageBinding[] hizBinding = new VulkanComputePipeline.ImageBinding[]{
                    VulkanComputePipeline.ImageBinding.sampled(0, hiZBuffer.getVkImageView(), hiZBuffer.getVkSampler())
            };

            for (int iter = 0; iter < MAX_ITERATIONS; iter++) {
                VulkanBuffer srcQueue = (iter == 0)
                        ? this.topNodeIdsBuffer
                        : ((iter & 1) == 0 ? this.scratchQueueA[idx] : this.scratchQueueB[idx]);
                VulkanBuffer dstQueue = ((iter & 1) == 0 ? this.scratchQueueB[idx] : this.scratchQueueA[idx]);

                this.traversalPipeline.pushDescriptors(cb,
                        new VulkanComputePipeline.BufferBinding[]{
                                VulkanComputePipeline.BufferBinding.uniform(1, this.uniformBuffers[idx]),
                                VulkanComputePipeline.BufferBinding.storage(2, this.requestBuffers[idx]),
                                VulkanComputePipeline.BufferBinding.storage(3, renderQueueBuffer),
                                VulkanComputePipeline.BufferBinding.storage(4, this.nodeBuffer),
                                VulkanComputePipeline.BufferBinding.storage(5, this.queueMetaBuffers[idx]),
                                VulkanComputePipeline.BufferBinding.storage(6, srcQueue),
                                VulkanComputePipeline.BufferBinding.storage(7, dstQueue),
                                VulkanComputePipeline.BufferBinding.storage(8, this.lastRenderFrameBuffer),
                                VulkanComputePipeline.BufferBinding.storage(9, this.vanillaBitmapBuffers[idx]),
                                VulkanComputePipeline.BufferBinding.storage(10, this.skirtHashKeys[idx]),
                                VulkanComputePipeline.BufferBinding.storage(11, this.skirtHashFlags[idx])
                        },
                        hizBinding
                );
                this.traversalPipeline.pushConstants(cb, iter);

                if (iter == 0) {
                    this.traversalPipeline.dispatch(cb, firstDispatchSize, 1, 1);
                } else {
                    this.traversalPipeline.dispatchIndirect(cb, this.queueMetaBuffers[idx], (long) iter * 16L);
                }

                if (iter < MAX_ITERATIONS - 1) {
                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        VkBufferMemoryBarrier.Buffer iterBarriers = VkBufferMemoryBarrier.calloc(5, stack);
                        fillBarrier(iterBarriers.get(0), this.queueMetaBuffers[idx], VK12.VK_ACCESS_SHADER_WRITE_BIT,
                                VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT | VK12.VK_ACCESS_INDIRECT_COMMAND_READ_BIT);
                        fillBarrier(iterBarriers.get(1), dstQueue, VK12.VK_ACCESS_SHADER_WRITE_BIT,
                                VK12.VK_ACCESS_SHADER_READ_BIT);
                        fillBarrier(iterBarriers.get(2), this.nodeBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT,
                                VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
                        fillBarrier(iterBarriers.get(3), this.skirtHashKeys[idx], VK12.VK_ACCESS_SHADER_WRITE_BIT,
                                VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
                        fillBarrier(iterBarriers.get(4), this.skirtHashFlags[idx], VK12.VK_ACCESS_SHADER_WRITE_BIT,
                                VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);

                        VK12.vkCmdPipelineBarrier(cb,
                                VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                                VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK12.VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT,
                                0, null, iterBarriers, null);
                    }
                }
            }
        }

        // Post-traversal barriers:
        // - renderQueueBuffer, skirtHashKeys, skirtHashFlags -> downstream compute (prep, skirtMask, cull_hiz, cmdgen)
        // - requestBuffers[idx], lastRenderFrameBuffer -> host read
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferMemoryBarrier.Buffer postCompute = VkBufferMemoryBarrier.calloc(3, stack);
            fillBarrier(postCompute.get(0), renderQueueBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT,
                    VK12.VK_ACCESS_SHADER_READ_BIT | VK12.VK_ACCESS_SHADER_WRITE_BIT);
            fillBarrier(postCompute.get(1), this.skirtHashKeys[idx], VK12.VK_ACCESS_SHADER_WRITE_BIT,
                    VK12.VK_ACCESS_SHADER_READ_BIT);
            fillBarrier(postCompute.get(2), this.skirtHashFlags[idx], VK12.VK_ACCESS_SHADER_WRITE_BIT,
                    VK12.VK_ACCESS_SHADER_READ_BIT);

            VK12.vkCmdPipelineBarrier(cb,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    0, null, postCompute, null);

            VkBufferMemoryBarrier.Buffer postHost = VkBufferMemoryBarrier.calloc(2, stack);
            fillBarrier(postHost.get(0), this.requestBuffers[idx], VK12.VK_ACCESS_SHADER_WRITE_BIT, VK12.VK_ACCESS_HOST_READ_BIT);
            fillBarrier(postHost.get(1), this.lastRenderFrameBuffer, VK12.VK_ACCESS_SHADER_WRITE_BIT, VK12.VK_ACCESS_HOST_READ_BIT);

            VK12.vkCmdPipelineBarrier(cb,
                    VK12.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK12.VK_PIPELINE_STAGE_HOST_BIT,
                    0, null, postHost, null);
        }
    }

    private void ensurePatchStagingCapacity(int idx, int requiredCount) {
        if (requiredCount <= this.nodePatchCapacity[idx]) return;
        int newCap = Math.max(requiredCount, this.nodePatchCapacity[idx] << 1);
        this.nodePatchStaging[idx].free();
        this.nodePatchStaging[idx] = VulkanBuffer.createHostVisible(this.bridge, (long) newCap * 32L, 0);
        this.nodePatchCapacity[idx] = newCap;
    }

    private static void writePlane(long ptr, float x, float y, float z, float w) {
        MemoryUtil.memPutFloat(ptr, x);
        MemoryUtil.memPutFloat(ptr + 4L, y);
        MemoryUtil.memPutFloat(ptr + 8L, z);
        MemoryUtil.memPutFloat(ptr + 12L, w);
    }

    private static void fillBarrier(VkBufferMemoryBarrier b, VulkanBuffer buf, int srcAccess, int dstAccess) {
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
        this.traversalPipeline.free();
        this.nodeScatterPipeline.free();
        this.nodeBuffer.free();
        this.lastRenderFrameBuffer.free();
        this.topNodeIdsBuffer.free();
        for (int i = 0; i < FRAMES_IN_FLIGHT; i++) {
            if (this.uniformBuffers[i] != null) this.uniformBuffers[i].free();
            if (this.requestBuffers[i] != null) this.requestBuffers[i].free();
            if (this.nodePatchStaging[i] != null) this.nodePatchStaging[i].free();
            if (this.topNodeStaging[i] != null) this.topNodeStaging[i].free();
            if (this.vanillaBitmapBuffers[i] != null) this.vanillaBitmapBuffers[i].free();
            if (this.queueMetaBuffers[i] != null) this.queueMetaBuffers[i].free();
            if (this.scratchQueueA[i] != null) this.scratchQueueA[i].free();
            if (this.scratchQueueB[i] != null) this.scratchQueueB[i].free();
            if (this.skirtHashKeys[i] != null) this.skirtHashKeys[i].free();
            if (this.skirtHashFlags[i] != null) this.skirtHashFlags[i].free();
        }
        MemoryUtil.memFree(this.queueMetaInitBuf);
    }
}
