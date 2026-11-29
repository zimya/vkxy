package me.cortex.voxy.client.core.vulkan.pipeline;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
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
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.util.ArrayDeque;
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
    private final VulkanOctreeTraverser traverser;
    private final RenderGenerationService renderGen;
    private final RenderDistanceTracker renderDistanceTracker;

    private static final long STALE_PRUNE_WHEN_ZOOMED_FREE_BYTES = 768L * 1024 * 1024;
    private static final int STALE_PRUNE_WHEN_ZOOMED_FREE_SECTIONS = 131_072;
    private static final long SOFT_FREE_BYTES = 384L * 1024 * 1024;
    private static final long TARGET_FREE_BYTES = 512L * 1024 * 1024;
    private static final long REQUEST_PAUSE_FREE_BYTES = 192L * 1024 * 1024;
    private static final int SOFT_FREE_SECTIONS = 65_536;
    private static final int TARGET_FREE_SECTIONS = 81_920;
    private static final int REQUEST_PAUSE_FREE_SECTIONS = 16_384;

    private final ConcurrentLinkedQueue<BuiltSection> completedMeshesQueue = new ConcurrentLinkedQueue<>();
    private final ArrayDeque<BuiltSection> pendingMeshesQueue = new ArrayDeque<>(512);
    private final ConcurrentLinkedQueue<ChildChange> childChangesQueue = new ConcurrentLinkedQueue<>();
    private final IntArrayList activeSectionIds = new IntArrayList(8192);
    private int evictionTickCounter = 0;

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

        this.traverser = new VulkanOctreeTraverser(this.nodeManager, this.renderGen);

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

        Logger.info("Vulkan render system initialized successfully with NodeManager and Octree Traversal");
    }

    @Override
    public void onFrameStart() {
        int frameIdx = this.sectionRenderer.beginFrame();
        this.geometryManager.beginFrame(frameIdx);

        // Drain child changes
        ChildChange change;
        while ((change = this.childChangesQueue.poll()) != null) {
            this.nodeManager.processChildChange(change.key, change.childExistence);
        }

        // Drain completed mesh results (defer non-empty meshes if VRAM/arena is temporarily full
        // so nodes never get falsely marked as EMPTY_GEOMETRY_ID)
        BuiltSection built;
        while ((built = this.completedMeshesQueue.poll()) != null) {
            this.pendingMeshesQueue.addLast(built);
        }
        while (!this.pendingMeshesQueue.isEmpty()) {
            BuiltSection next = this.pendingMeshesQueue.peekFirst();
            if (!this.nodeManager.isTrackedPosition(next.position)) {
                this.pendingMeshesQueue.pollFirst();
                next.free();
                continue;
            }
            if (next.isEmpty() || this.geometryManager.canAllocate(next)) {
                this.pendingMeshesQueue.pollFirst();
                this.nodeManager.processGeometryResult(next);
            } else {
                break;
            }
        }

        this.nodeManager.getNodeUpdates().clear();

        this.modelService.tick(100_000_000);

        this.sectionRenderer.getHiZBuffer().updateCoarseDepthGrid(frameIdx);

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

        // Run hierarchical octree traversal (pause new requests while VRAM pressure or deferred queue clears)
        boolean allowNewRequests = this.pendingMeshesQueue.isEmpty()
                && this.geometryManager.getProjectedFreeBytes() >= REQUEST_PAUSE_FREE_BYTES
                && this.geometryManager.getProjectedFreeSections() >= REQUEST_PAUSE_FREE_SECTIONS;
        int visibleCount = this.traverser.traverse(
                camera, viewMatrix, mcProj, width, height,
                VoxyConfig.CONFIG.sectionRenderDistance, this.activeSectionIds, allowNewRequests
        );

        if (visibleCount > 0) {
            this.sectionRenderer.updateVisibleSections(
                    this.activeSectionIds.elements(),
                    this.traverser.getLastSkirtMasks().elements(),
                    visibleCount
            );
            this.sectionRenderer.buildDrawCalls(visibleCount);
        } else {
            this.sectionRenderer.clearDrawCalls();
        }

        // Evict distant node geometry if memory is tight or stale after zoom
        float m11 = Math.abs(activeProj.m11());
        float zoomRatio = Math.max(1.0f, m11 / 1.37f);
        this.tickEviction(camX, camY, camZ, zoomRatio);
    }

    private void tickEviction(double camX, double camY, double camZ, float zoomRatio) {
        this.evictionTickCounter++;

        boolean hasDeferred = !this.pendingMeshesQueue.isEmpty();
        long projectedFree = this.geometryManager.getProjectedFreeBytes();
        int projectedFreeSections = this.geometryManager.getProjectedFreeSections();
        boolean needsMoreFreeSpace = projectedFree < SOFT_FREE_BYTES || projectedFreeSections < SOFT_FREE_SECTIONS;
        boolean needsFragmentationRelief = hasDeferred && this.geometryManager.getPendingRemovalBytes() < 64L * 1024 * 1024;
        boolean underPressure = needsMoreFreeSpace || needsFragmentationRelief;
        boolean shouldPruneStaleWhileZoomed = zoomRatio <= 1.25f
                || projectedFree < STALE_PRUNE_WHEN_ZOOMED_FREE_BYTES
                || projectedFreeSections < STALE_PRUNE_WHEN_ZOOMED_FREE_SECTIONS;
        boolean periodicStale = (this.evictionTickCounter % 15 == 0) && shouldPruneStaleWhileZoomed;

        if (!underPressure && !periodicStale) return;

        long[] positions = this.nodeManager.getActiveSectionPositions();
        if (positions.length == 0) return;

        FrustumIntersection frustum = this.traverser.getLastFrustum();

        // 1. Stale fine-level node pruning (periodic):
        // Evict Level 0 and Level 1 LEAF nodes whose parent is also strictly outside the frustum,
        // avoiding collapse/rebuild thrashing on nodes straddling the zoomed frustum boundary.
        if (periodicStale) {
            LongArrayList staleList = new LongArrayList();
            double clampedZoom = Math.min(zoomRatio, 1.5);
            double maxLvl0Dist = 480.0 * clampedZoom;
            double maxLvl0DistSq = maxLvl0Dist * maxLvl0Dist;
            double maxLvl1Dist = 960.0 * clampedZoom;
            double maxLvl1DistSq = maxLvl1Dist * maxLvl1Dist;

            for (long pos : positions) {
                int lvl = WorldEngine.getLevel(pos);
                if (lvl >= 2 || !this.nodeManager.isLeafNode(pos)) continue;

                if (isInsideFrustum(frustum, pos, camX, camY, camZ)) continue;
                if (isParentInsideFrustum(frustum, pos, camX, camY, camZ)) continue;

                double distSq = getHorizontalDistanceSq(pos, camX, camZ);
                if ((lvl == 0 && distSq > maxLvl0DistSq) || (lvl == 1 && distSq > maxLvl1DistSq)) {
                    staleList.add(pos);
                }
            }

            if (!staleList.isEmpty()) {
                sortCandidatesByLevelAndDist(staleList, camX, camZ);
                int evicted = evictLeafCandidates(staleList, 512, false);
                if (evicted > 0) {
                    Logger.info("Vulkan LOD pruning: collapsed " + evicted + " stale fine-level leaf groups (active: " + positions.length + ")");
                }
            }
        }

        // 2. Pressure eviction (runs every frame when projected free memory/slots are below target)
        projectedFree = this.geometryManager.getProjectedFreeBytes();
        projectedFreeSections = this.geometryManager.getProjectedFreeSections();
        needsMoreFreeSpace = projectedFree < SOFT_FREE_BYTES || projectedFreeSections < SOFT_FREE_SECTIONS;
        needsFragmentationRelief = hasDeferred && this.geometryManager.getPendingRemovalBytes() < 64L * 1024 * 1024;
        if (!needsMoreFreeSpace && !needsFragmentationRelief) {
            return;
        }

        LongArrayList primaryCandidates = new LongArrayList();
        LongArrayList straddlingCandidates = new LongArrayList();
        for (long pos : positions) {
            int lvl = WorldEngine.getLevel(pos);
            if (lvl >= 2 || !this.nodeManager.isLeafNode(pos)) continue;
            if (isInsideFrustum(frustum, pos, camX, camY, camZ)) continue;

            if (isParentInsideFrustum(frustum, pos, camX, camY, camZ)) {
                if (lvl == 0) {
                    straddlingCandidates.add(pos);
                }
            } else {
                primaryCandidates.add(pos);
            }
        }

        int totalEvicted = 0;
        if (!primaryCandidates.isEmpty()) {
            sortCandidatesByLevelAndDist(primaryCandidates, camX, camZ);
            totalEvicted += evictLeafCandidates(primaryCandidates, 2048, true);
        }

        // Pass B: only in genuine severe shortage (< 192MB free or blocked deferred uploads), allow collapsing
        // outside-frustum Level 0 leaves whose Level 1 parent straddles the frustum boundary.
        if (!straddlingCandidates.isEmpty()
                && (this.geometryManager.getProjectedFreeBytes() < REQUEST_PAUSE_FREE_BYTES
                    || this.geometryManager.getProjectedFreeSections() < REQUEST_PAUSE_FREE_SECTIONS
                    || (hasDeferred && this.geometryManager.getPendingRemovalBytes() < 64L * 1024 * 1024))) {
            sortCandidatesByLevelAndDist(straddlingCandidates, camX, camZ);
            totalEvicted += evictLeafCandidates(straddlingCandidates, 512, true);
        }

        if (totalEvicted > 0) {
            Logger.info("Vulkan geometry eviction triggered: collapsed " + totalEvicted +
                    " outside-frustum leaf groups. Free: " + (this.geometryManager.getFreeBytes() / (1024 * 1024)) +
                    "MB (projected " + (this.geometryManager.getProjectedFreeBytes() / (1024 * 1024)) + "MB) / " +
                    (this.geometryManager.getCapacityBytes() / (1024 * 1024)) + "MB");
        }
    }

    private int evictLeafCandidates(LongArrayList candidates, int maxCollapses, boolean stopAtTargetHeadroom) {
        int collapsed = 0;
        for (int i = 0; i < candidates.size() && collapsed < maxCollapses; i++) {
            if (stopAtTargetHeadroom
                    && this.geometryManager.getProjectedFreeBytes() >= TARGET_FREE_BYTES
                    && this.geometryManager.getProjectedFreeSections() >= TARGET_FREE_SECTIONS
                    && (this.pendingMeshesQueue.isEmpty() || this.geometryManager.getPendingRemovalBytes() >= 64L * 1024 * 1024)) {
                break;
            }
            long pos = candidates.getLong(i);
            // Only evict if still an active leaf; collapsing one Level 0 sibling removes all siblings at once
            if (!this.nodeManager.isLeafNode(pos)) {
                continue;
            }
            this.nodeManager.removeNodeGeometry(pos);
            collapsed++;
        }
        return collapsed;
    }

    private static void sortCandidatesByLevelAndDist(LongArrayList list, double camX, double camZ) {
        list.sort((a, b) -> {
            int lvlA = WorldEngine.getLevel(a);
            int lvlB = WorldEngine.getLevel(b);
            if (lvlA != lvlB) {
                return Integer.compare(lvlA, lvlB);
            }
            return Double.compare(getHorizontalDistanceSq(b, camX, camZ), getHorizontalDistanceSq(a, camX, camZ));
        });
    }

    private static boolean isParentInsideFrustum(FrustumIntersection frustum, long pos, double camX, double camY, double camZ) {
        int lvl = WorldEngine.getLevel(pos);
        if (lvl >= WorldEngine.MAX_LOD_LAYER) return true;
        long parentPos = WorldEngine.getWorldSectionId(
                lvl + 1,
                WorldEngine.getX(pos) >> 1,
                WorldEngine.getY(pos) >> 1,
                WorldEngine.getZ(pos) >> 1
        );
        return isInsideFrustum(frustum, parentPos, camX, camY, camZ);
    }

    private static boolean isInsideFrustum(FrustumIntersection frustum, long pos, double camX, double camY, double camZ) {
        int lvl = WorldEngine.getLevel(pos);
        double minX = (double) (WorldEngine.getX(pos) << lvl) * 32.0;
        double minY = (double) (WorldEngine.getY(pos) << lvl) * 32.0;
        double minZ = (double) (WorldEngine.getZ(pos) << lvl) * 32.0;
        double size = (double) (32 << lvl);
        double maxX = minX + size;
        double maxY = minY + size;
        double maxZ = minZ + size;

        // If camera is near or inside the node bounding box, protect it
        double dx = Math.max(0.0, Math.max(minX - camX, camX - maxX));
        double dy = Math.max(0.0, Math.max(minY - camY, camY - maxY));
        double dz = Math.max(0.0, Math.max(minZ - camZ, camZ - maxZ));
        if (dx * dx + dy * dy + dz * dz < size * size * 2.0) {
            return true;
        }

        if (frustum == null) return true;

        float relMinX = (float) (minX - camX);
        float relMaxX = (float) (maxX - camX);
        float relMinY = (float) (minY - camY);
        float relMaxY = (float) (maxY - camY);
        float relMinZ = (float) (minZ - camZ);
        float relMaxZ = (float) (maxZ - camZ);

        return frustum.testAab(relMinX, relMinY, relMinZ, relMaxX, relMaxY, relMaxZ);
    }

    private static double getHorizontalDistanceSq(long pos, double camX, double camZ) {
        int lvl = WorldEngine.getLevel(pos);
        double x = (double) ((WorldEngine.getX(pos) << lvl) * 32 + (16 << lvl));
        double z = (double) ((WorldEngine.getZ(pos) << lvl) * 32 + (16 << lvl));
        double dx = x - camX;
        double dz = z - camZ;
        return dx * dx + dz * dz;
    }

    @Override
    public void renderOpaque(RenderPass renderPass) {
        VkCommandBuffer cb = this.bridge.extractCommandBuffer(renderPass);
        if (cb == null) return;

        GpuTextureView lightmapView = Minecraft.getInstance().gameRenderer.levelLightmap();
        GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(com.mojang.renderpearl.api.textures.FilterMode.LINEAR);
        long vkLightmapView = this.bridge.getVkImageView(lightmapView);
        long vkLightmapSampler = this.bridge.getVkSampler(sampler);

        int count = this.activeSectionIds.size();
        if (count > 0) {
            this.sectionRenderer.renderOpaque(cb, vkLightmapView, vkLightmapSampler, count);
        }
    }

    @Override
    public void renderTranslucent(RenderPass renderPass) {
        VkCommandBuffer cb = this.bridge.extractCommandBuffer(renderPass);
        if (cb == null) return;

        GpuTextureView lightmapView = Minecraft.getInstance().gameRenderer.levelLightmap();
        GpuSampler sampler = RenderSystem.getSamplerCache().getClampToEdge(com.mojang.renderpearl.api.textures.FilterMode.LINEAR);
        long vkLightmapView = this.bridge.getVkImageView(lightmapView);
        long vkLightmapSampler = this.bridge.getVkSampler(sampler);

        int count = this.activeSectionIds.size();
        if (count > 0) {
            this.sectionRenderer.renderTranslucent(cb, vkLightmapView, vkLightmapSampler, count);
        }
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

        VkCommandBuffer cb = this.bridge.allocateAndBeginCommandEncoderTransientBuffer();
        try {
            this.sectionRenderer.getHiZBuffer().build(cb, vkDepthImage, vkDepthView, vkDepthSampler, width, height, this.sectionRenderer.getFrameIndex());
        } finally {
            VK12.vkEndCommandBuffer(cb);
            this.bridge.executeCommandBuffer(cb);
        }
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

        float[] grid = this.sectionRenderer.getHiZBuffer().getCoarseDepthGrid();
        float minD = 1.0f, maxD = 0.0f;
        int nonZero = 0;
        if (grid != null) {
            for (float d : grid) {
                if (d > 0.0f) {
                    minD = Math.min(minD, d);
                    maxD = Math.max(maxD, d);
                    nonZero++;
                }
            }
        }
        int totalGrid = grid != null ? grid.length : 0;

        debug.add(String.format("Hi-Z Occlusion: %.1f%% culled (%d/%d quads, %d/%d secs, hizRange=[%.4f, %.4f], solid=%d/%d)",
                cullPct, culledQuads, totalQuads, culledSecs, totalSecs, (nonZero > 0 ? minD : 0f), maxD, nonZero, totalGrid));
        debug.add("Voxy Vulkan: Vis=" + this.activeSectionIds.size() +
                ", Culled=" + this.traverser.getLastCulledByVanillaCount() +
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
        this.sectionRenderer.free();
        this.ssao.free();
        this.geometryManager.free();
        this.geometryData.free();
        this.modelStore.free();

        BuiltSection built;
        while ((built = this.completedMeshesQueue.poll()) != null) {
            built.free();
        }
        while ((built = this.pendingMeshesQueue.pollFirst()) != null) {
            built.free();
        }
        this.childChangesQueue.clear();

        this.worldIn.releaseRef();
        this.bridge.waitIdle();
        Logger.info("Vulkan render system shutdown complete");
    }
}
