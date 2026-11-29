package me.cortex.voxy.client.core.vulkan.pipeline;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IVoxyRenderSystem;
import me.cortex.voxy.client.core.model.ModelBakerySubsystem;
import me.cortex.voxy.client.core.rendering.RenderDistanceTracker;
import me.cortex.voxy.client.core.rendering.SectionUpdateRouter;
import me.cortex.voxy.client.core.rendering.building.BuiltSection;
import me.cortex.voxy.client.core.rendering.building.RenderGenerationService;
import me.cortex.voxy.client.core.rendering.hierachical.NodeManager;
import me.cortex.voxy.client.core.vulkan.bridge.VulkanBridge;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

public class VulkanRenderSystem implements IVoxyRenderSystem {
    private record ChildChange(long key, byte childExistence) {}

    private static final Matrix4f CAPTURED_LEVEL_PROJECTION = new Matrix4f();
    private static boolean HAS_CAPTURED_LEVEL_PROJECTION = false;
    private static boolean loggedCapturedProj = false;

    public static void setCapturedLevelProjection(Matrix4f projection) {
        CAPTURED_LEVEL_PROJECTION.set(projection);
        HAS_CAPTURED_LEVEL_PROJECTION = true;
    }

    public static org.joml.Matrix4fc getCapturedLevelProjection() {
        return HAS_CAPTURED_LEVEL_PROJECTION ? CAPTURED_LEVEL_PROJECTION : null;
    }

    private final WorldEngine worldIn;
    private final VulkanBridge bridge;
    private final VulkanModelStore modelStore;
    private final ModelBakerySubsystem modelService;
    private final VulkanSectionGeometryData geometryData;
    private final VulkanGeometryManager geometryManager;
    private final VulkanSectionRenderer sectionRenderer;
    private final VulkanSSAO ssao;
    private final SectionUpdateRouter router;
    private final NodeManager nodeManager;
    private final VulkanLodEvictor lodEvictor;
    private final VulkanOctreeTraverser traverser;
    private final VulkanGpuTraverser gpuTraverser;
    private final boolean useGpuTraversal;
    private final RenderGenerationService renderGen;
    private final RenderDistanceTracker renderDistanceTracker;

    private final ConcurrentLinkedQueue<BuiltSection> completedMeshesQueue = new ConcurrentLinkedQueue<>();
    private final Long2ObjectLinkedOpenHashMap<BuiltSection> pendingMeshes = new Long2ObjectLinkedOpenHashMap<>(256);
    private final ConcurrentLinkedQueue<ChildChange> childChangesQueue = new ConcurrentLinkedQueue<>();
    private final IntArrayList activeSectionIds = new IntArrayList(8192);

    public VulkanRenderSystem(WorldEngine world, ServiceManager sm) {
        this.worldIn = world;
        this.worldIn.acquireRef();
        this.bridge = VulkanBridge.getInstance();

        Logger.info("Creating Vulkan render system on " + this.bridge.getDevice().toString());

        int maxSections = 1 << 19; // 524,288 sections
        long geometryCapacity = 1536L * 1024 * 1024; // 1.5GB geometry buffer for distant LoDs and zoom

        this.modelStore = new VulkanModelStore(this.bridge);
        this.geometryData = new VulkanSectionGeometryData(this.bridge, maxSections, geometryCapacity);
        this.geometryManager = new VulkanGeometryManager(this.geometryData);

        // VK_FORMAT_R8G8B8A8_UNORM (37), VK_FORMAT_D32_SFLOAT (126)
        this.sectionRenderer = new VulkanSectionRenderer(this.bridge, this.modelStore, this.geometryData,
                VK12.VK_FORMAT_R8G8B8A8_UNORM, VK12.VK_FORMAT_D32_SFLOAT);
        this.ssao = new VulkanSSAO(this.bridge, VK12.VK_FORMAT_R8G8B8A8_UNORM);

        this.modelService = new ModelBakerySubsystem(world.getMapper(), this.modelStore);
        this.renderGen = new RenderGenerationService(world, this.modelService, sm, false);
        this.renderGen.setResultConsumer(this.completedMeshesQueue::add);

        this.router = new SectionUpdateRouter();
        this.nodeManager = new NodeManager(1 << 20, this.geometryManager, this.router);
        this.router.setCallbacks(
                this.renderGen::enqueueTask,
                this.renderGen::enqueueTask,
                section -> this.childChangesQueue.add(new ChildChange(section.key, section.getNonEmptyChildren()))
        );

        this.lodEvictor = new VulkanLodEvictor(this.nodeManager, this.geometryManager);
        this.useGpuTraversal = VoxyConfig.CONFIG == null || VoxyConfig.CONFIG.isGpuTraversalEnabled();
        if (this.useGpuTraversal) {
            this.gpuTraverser = new VulkanGpuTraverser(this.bridge, this.nodeManager, this.renderGen);
            this.lodEvictor.setGpuLastRenderFramePtr(this.gpuTraverser.getLastRenderFramePointer());
            this.traverser = null;
        } else {
            this.gpuTraverser = null;
            this.traverser = new VulkanOctreeTraverser(this.nodeManager, this.renderGen);
            this.traverser.setNodeTouchCallback(this.lodEvictor::touchNode);
        }

        Arrays.stream(world.getMapper().getBiomeEntries()).forEach(this.modelService::addBiome);
        world.getMapper().setBiomeCallback(this.modelService::addBiome);

        int minSec = Minecraft.getInstance().level.getMinSectionY() >> 5;
        int maxSec = (Minecraft.getInstance().level.getMaxSectionY() - 1) >> 5;
        Camera cam = Minecraft.getInstance().gameRenderer.mainCamera();
        double initX = cam != null ? cam.position().x() : (Minecraft.getInstance().player != null ? Minecraft.getInstance().player.getX() : 0.0);
        double initZ = cam != null ? cam.position().z() : (Minecraft.getInstance().player != null ? Minecraft.getInstance().player.getZ() : 0.0);
        this.renderDistanceTracker = new RenderDistanceTracker(250, minSec, maxSec, initX, initZ,
                this.nodeManager::insertTopLevelNode, this.nodeManager::removeTopLevelNode);

        this.setRenderDistance(VoxyConfig.CONFIG.sectionRenderDistance);

        world.setDirtyCallback((section, flags, neighborMask) -> {
            this.router.forwardEvent(section, flags);
            if (neighborMask != 0) {
                if ((neighborMask & 0b000001) != 0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x, section.y - 1, section.z));
                if ((neighborMask & 0b000010) != 0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x, section.y + 1, section.z));
                if ((neighborMask & 0b000100) != 0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x - 1, section.y, section.z));
                if ((neighborMask & 0b001000) != 0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x + 1, section.y, section.z));
                if ((neighborMask & 0b010000) != 0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x, section.y, section.z - 1));
                if ((neighborMask & 0b100000) != 0) this.router.triggerRemesh(WorldEngine.getWorldSectionId(section.lvl, section.x, section.y, section.z + 1));
            }
        });

        Logger.info("Vulkan render system initialized successfully with NodeManager and " +
                (this.useGpuTraversal ? "GPU Compute Octree Traversal" : "CPU Octree Traversal"));
    }

    @Override
    public void onFrameStart() {
        int frameIdx = this.sectionRenderer.beginFrame();
        this.geometryManager.beginFrame(frameIdx);
        this.lodEvictor.beginFrame();

        // Drain child changes
        ChildChange change;
        while ((change = this.childChangesQueue.poll()) != null) {
            this.nodeManager.processChildChange(change.key, change.childExistence);
        }

        // Coalesce completed meshes by section position and upload all meshes that currently fit
        // (empty updates and smaller meshes are never head-of-line blocked by a deferred large mesh).
        BuiltSection built;
        while ((built = this.completedMeshesQueue.poll()) != null) {
            if (built.isEmpty() && !this.pendingMeshes.containsKey(built.position)) {
                this.nodeManager.processGeometryResult(built);
                continue;
            }
            BuiltSection superseded = this.pendingMeshes.put(built.position, built);
            if (superseded != null) {
                superseded.free();
            }
        }
        if (!this.pendingMeshes.isEmpty()) {
            ObjectIterator<Long2ObjectMap.Entry<BuiltSection>> iter = this.pendingMeshes.long2ObjectEntrySet().fastIterator();
            while (iter.hasNext()) {
                Long2ObjectMap.Entry<BuiltSection> entry = iter.next();
                BuiltSection mesh = entry.getValue();
                if (!this.nodeManager.isTrackedPosition(mesh.position)) {
                    iter.remove();
                    mesh.free();
                } else if (mesh.isEmpty() || this.geometryManager.canAllocate(mesh)) {
                    iter.remove();
                    this.nodeManager.processGeometryResult(mesh);
                }
            }
        }

        if (this.gpuTraverser != null) {
            this.gpuTraverser.processPendingRequests(frameIdx);
        } else {
            this.nodeManager.getNodeUpdates().clear();
        }

        this.modelService.tick(100_000_000);

        Minecraft client = Minecraft.getInstance();
        Camera camera = client.gameRenderer.mainCamera();
        if (camera == null) return;

        double camX = camera.position().x();
        double camY = camera.position().y();
        double camZ = camera.position().z();

        // Process render distance tracking (top-level nodes)
        int trackerIters = 0;
        while (this.renderDistanceTracker.setCenterAndProcess(camX, camZ) && trackerIters++ < 4) {}

        // Update Viewport
        var mcProj = client.gameRenderer.gameRenderState().levelRenderState.cameraRenderState.projectionMatrix;
        org.joml.Matrix4fc activeProj = HAS_CAPTURED_LEVEL_PROJECTION ? CAPTURED_LEVEL_PROJECTION : mcProj;
        if (HAS_CAPTURED_LEVEL_PROJECTION && !loggedCapturedProj) {
            loggedCapturedProj = true;
            Logger.info("Voxy Vulkan: Successfully captured and applied level projection matrix with view bobbing");
        }
        Matrix4f voxyProj = VulkanViewport.computeVulkanProjection(activeProj);
        Matrix4f viewMatrix = camera.getViewRotationMatrix(new Matrix4f());

        // Compute Fog & Fade parameters
        org.joml.Vector4f fogColor = new org.joml.Vector4f(0, 0, 0, 0);
        org.joml.Vector4f fogParams = new org.joml.Vector4f(0, 0, 0, 0);
        org.joml.Vector4f fadeParams = new org.joml.Vector4f(0, 0, 0, 0);

        var gameRenderState = client.gameRenderer.gameRenderState();
        if (gameRenderState != null && gameRenderState.levelRenderState != null && gameRenderState.levelRenderState.cameraRenderState != null) {
            var cameraRenderState = gameRenderState.levelRenderState.cameraRenderState;
            var fogData = cameraRenderState.fogData;
            if (fogData != null) {
                fogColor.set(fogData.color.x, fogData.color.y, fogData.color.z, fogData.color.w);

                var fogMode = VoxyConfig.CONFIG.getFogMode();
                float vanillaRd = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0f;
                float start = fogData.environmentalStart;
                float end = fogData.environmentalEnd;
                boolean fogCoversAllRendering = end < vanillaRd;

                if (fogMode.hasFog || fogCoversAllRendering) {
                    if (Math.abs(end - start) > 1.0f) {
                        float invEndFogDelta = 1.0f / (end - start);
                        float endDistance = Math.max(vanillaRd, 20.0f * 16.0f) * (float) Math.sqrt(3.0);
                        float startDelta = -start * invEndFogDelta;
                        float maxFogLerp = fogCoversAllRendering ? 1.0f : Math.clamp(endDistance * invEndFogDelta + startDelta, 0.0f, 1.0f);
                        fogParams.set(invEndFogDelta, startDelta, maxFogLerp, fogCoversAllRendering ? 1.0f : 0.0f);
                    }
                }

                if (fogMode.hasFade && !fogCoversAllRendering) {
                    int mode = 1; // 1: XZ distance
                    float rd = VoxyConfig.CONFIG.sectionRenderDistance * 16.0f * 32.0f - (float) Math.sqrt(32.0 * 32.0);
                    float fadeStart = Math.max(vanillaRd, rd * 0.9f);
                    float fadeEnd = Math.max(vanillaRd, rd);
                    if (fadeEnd > fadeStart) {
                        float scale = 1.0f / (fadeEnd - fadeStart);
                        fadeParams.set(mode, (-fadeStart) * scale, scale, 0.0f);
                    }
                }
            }
        }

        this.sectionRenderer.getViewport().update(voxyProj, viewMatrix, camX, camY, camZ, fogColor, fogParams, fadeParams, frameIdx);

        int width = client.getWindow().getWidth();
        int height = client.getWindow().getHeight();

        // Run hierarchical octree traversal with smooth VRAM admission scaling
        boolean hasDeferred = !this.pendingMeshes.isEmpty();
        double admissionScale = this.lodEvictor.computeAdmissionScale(hasDeferred);
        VkCommandBuffer cb = this.bridge.getOrCreateActiveCommandBuffer();

        org.joml.FrustumIntersection evictorFrustum;
        if (this.gpuTraverser != null) {
            int maxRenderQueueSize = this.geometryData.getMaxSectionCount();
            this.gpuTraverser.dispatchTraversal(
                    cb, frameIdx, camera, viewMatrix, activeProj,
                    this.sectionRenderer.getViewport(),
                    this.sectionRenderer.getHiZBuffer(),
                    this.sectionRenderer.getIndirectLookupBuffer(frameIdx),
                    maxRenderQueueSize,
                    VoxyConfig.CONFIG.sectionRenderDistance,
                    admissionScale,
                    this.lodEvictor.getCurrentFrame(),
                    this.sectionRenderer.getViewport().isCameraMoving()
            );
            int maxPossibleSections = Math.min(maxRenderQueueSize, this.geometryManager.getSectionCount());
            this.sectionRenderer.buildDrawCallsIndirect(
                    cb, maxRenderQueueSize, maxPossibleSections,
                    this.gpuTraverser.getSkirtHashKeys(frameIdx),
                    this.gpuTraverser.getSkirtHashFlags(frameIdx),
                    this.gpuTraverser.getLastCamSecX(),
                    this.gpuTraverser.getLastCamSecY(),
                    this.gpuTraverser.getLastCamSecZ()
            );
            evictorFrustum = this.gpuTraverser.getLastFrustum();
        } else {
            int visibleCount = this.traverser.traverse(
                    camera, viewMatrix, mcProj, width, height,
                    VoxyConfig.CONFIG.sectionRenderDistance, this.activeSectionIds, admissionScale
            );

            if (visibleCount > 0) {
                this.sectionRenderer.updateVisibleSections(
                        this.activeSectionIds.elements(),
                        this.traverser.getLastSkirtMasks().elements(),
                        visibleCount
                );
                this.sectionRenderer.buildDrawCalls(cb, visibleCount);
            } else {
                this.sectionRenderer.clearDrawCalls();
            }
            evictorFrustum = this.traverser.getLastFrustum();
        }

        // O(1) LRU eviction for outside-frustum fine LODs
        float m11 = Math.abs(activeProj.m11());
        float zoomRatio = Math.max(1.0f, m11 / 1.37f);
        this.lodEvictor.evict(camX, camY, camZ, zoomRatio, evictorFrustum, hasDeferred);
    }

    @Override
    public void renderOpaque(RenderPass renderPass) {
        VkCommandBuffer cb = this.bridge.extractCommandBuffer(renderPass);
        if (cb == null) return;

        if (!this.sectionRenderer.hasOpaqueDraws()) return;

        GpuTextureView lightmapView = Minecraft.getInstance().gameRenderer.levelLightmap();
        GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(com.mojang.renderpearl.api.textures.FilterMode.LINEAR);
        long vkLightmapView = this.bridge.getVkImageView(lightmapView);
        long vkLightmapSampler = this.bridge.getVkSampler(sampler);

        this.sectionRenderer.renderOpaque(cb, vkLightmapView, vkLightmapSampler);
    }

    @Override
    public void renderTranslucent(RenderPass renderPass) {
        VkCommandBuffer cb = this.bridge.extractCommandBuffer(renderPass);
        if (cb == null) return;

        if (!this.sectionRenderer.hasTranslucentDraws()) return;

        GpuTextureView lightmapView = Minecraft.getInstance().gameRenderer.levelLightmap();
        GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(com.mojang.renderpearl.api.textures.FilterMode.LINEAR);
        long vkLightmapView = this.bridge.getVkImageView(lightmapView);
        long vkLightmapSampler = this.bridge.getVkSampler(sampler);

        this.sectionRenderer.renderTranslucent(cb, vkLightmapView, vkLightmapSampler);
    }

    @Override
    public void renderSSAO() {
        if (!VoxyConfig.CONFIG.enabled || !VoxyConfig.CONFIG.isRenderingEnabled()) return;

        Minecraft mc = Minecraft.getInstance();
        var mainTarget = mc.gameRenderer.mainRenderTarget();
        if (mainTarget == null) return;

        GpuTextureView colorView = mainTarget.getColorTextureView();
        GpuTextureView depthView = mainTarget.getDepthTextureView();
        if (colorView == null || depthView == null) return;

        var gameRenderState = mc.gameRenderer.gameRenderState();
        if (gameRenderState == null || gameRenderState.levelRenderState == null ||
                gameRenderState.levelRenderState.cameraRenderState == null) return;

        var rawMCProj = gameRenderState.levelRenderState.cameraRenderState.projectionMatrix;
        if (rawMCProj == null) return;

        int width = mainTarget.width;
        int height = mainTarget.height;

        RenderPassDescriptor descriptor = RenderPassDescriptor.builder(() -> "Voxy SSAO")
                .withColorAttachment(colorView)
                .build();

        try (RenderPass renderPass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(descriptor)) {
            VkCommandBuffer cb = this.bridge.getRenderPassCommandBuffer(renderPass);
            long vkDepthView = this.bridge.getVkImageView(depthView);
            GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(com.mojang.renderpearl.api.textures.FilterMode.NEAREST);
            long vkDepthSampler = this.bridge.getVkSampler(sampler);

            float vanillaRd = mc.options != null ? mc.options.getEffectiveRenderDistance() * 16.0f : 192.0f;
            this.ssao.render(cb, vkDepthView, vkDepthSampler, this.sectionRenderer.getViewport().projection, width, height, vanillaRd, this.sectionRenderer.getFrameIndex());
        }
    }

    @Override
    public void buildHiZPyramid() {
        if (!VoxyConfig.CONFIG.enabled || !VoxyConfig.CONFIG.isRenderingEnabled()) return;

        Minecraft mc = Minecraft.getInstance();
        var mainTarget = mc.gameRenderer.mainRenderTarget();
        if (mainTarget == null) return;

        GpuTextureView depthView = mainTarget.getDepthTextureView();
        if (depthView == null) return;

        int width = mainTarget.width;
        int height = mainTarget.height;
        if (width <= 0 || height <= 0) return;

        long vkDepthImage = this.bridge.getVkImage(depthView);
        long vkDepthView = this.bridge.getVkImageView(depthView);
        GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(com.mojang.renderpearl.api.textures.FilterMode.NEAREST);
        long vkDepthSampler = this.bridge.getVkSampler(sampler);

        VkCommandBuffer cb = this.bridge.getOrCreateActiveCommandBuffer();
        this.sectionRenderer.getHiZBuffer().build(cb, vkDepthImage, vkDepthView, vkDepthSampler, width, height, this.sectionRenderer.getFrameIndex());
    }

    @Override
    public void setRenderDistance(float renderDistance) {
        this.renderDistanceTracker.setRenderDistance((int) Math.ceil(renderDistance + 2));
    }

    @Override
    public WorldEngine getEngine() {
        return this.worldIn;
    }

    @Override
    public void addDebugInfo(List<String> debug) {
        float cullPct = this.sectionRenderer.getCullPercentage();
        int culledQuads = this.sectionRenderer.getCulledQuads();
        int totalQuads = this.sectionRenderer.getTotalQuads();
        int culledSecs = this.sectionRenderer.getCulledSections();
        int totalSecs = this.sectionRenderer.getTotalSections();
        var hiz = this.sectionRenderer.getHiZBuffer();

        debug.add(String.format("Hi-Z Occlusion: %.1f%% culled (%d/%d quads, %d/%d secs, hiz=%dx%d/%dmips)",
                cullPct, culledQuads, totalQuads, culledSecs, totalSecs, hiz.getWidth(), hiz.getHeight(), hiz.getLevels()));
        int vis = this.gpuTraverser != null ? totalSecs : this.activeSectionIds.size();
        String extra = this.gpuTraverser != null
                ? "Mode=GPU"
                : ("Mode=CPU, Culled=" + this.traverser.getLastCulledByVanillaCount());
        debug.add("Voxy Vulkan: " + extra +
                ", Vis=" + vis +
                ", Top=" + this.nodeManager.getTopLevelNodeIds().size() +
                ", Geo=" + this.geometryManager.getSectionCount() +
                ", VRAM=" + (this.geometryManager.getAllocatedBytes() / (1024 * 1024)) + "/" +
                (this.geometryManager.getCapacityBytes() / (1024 * 1024)) + "MB" +
                ", SSAO=" + VoxyConfig.CONFIG.getSSAOMode().name().toLowerCase());
        this.modelService.addDebugData(debug);
        this.nodeManager.addDebug(debug);
    }

    @Override
    public void shutdown() {
        Logger.info("Shutting down Vulkan render system");
        this.worldIn.setDirtyCallback(null);
        this.worldIn.getMapper().setBiomeCallback(null);
        this.worldIn.getMapper().setStateCallback(null);
        this.renderGen.shutdown();
        this.modelService.shutdown();
        if (this.gpuTraverser != null) {
            this.gpuTraverser.free();
        }
        this.sectionRenderer.free();
        this.ssao.free();
        this.geometryManager.free();
        this.geometryData.free();
        this.modelStore.free();

        BuiltSection built;
        while ((built = this.completedMeshesQueue.poll()) != null) {
            built.free();
        }
        for (BuiltSection pending : this.pendingMeshes.values()) {
            pending.free();
        }
        this.pendingMeshes.clear();
        this.childChangesQueue.clear();

        this.worldIn.releaseRef();
        this.bridge.waitIdle();
        Logger.info("Vulkan render system shutdown complete");
    }
}
