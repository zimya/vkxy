package me.cortex.voxy.client.core.vulkan.pipeline;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet;
import me.cortex.voxy.client.core.rendering.hierachical.NodeManager;
import me.cortex.voxy.client.core.rendering.hierachical.NodeStore;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import org.joml.FrustumIntersection;

import java.util.Arrays;

/**
 * O(1) incremental LRU-based fine-LOD evictor backed by {@link NodeManager.ICleaner}.
 * Avoids full-table scans and sorting while prioritizing eviction of outside-frustum
 * Level 0/1 leaf groups that have been unseen the longest.
 */
public final class VulkanLodEvictor {
    private static final long STALE_PRUNE_WHEN_ZOOMED_FREE_BYTES = 768L * 1024 * 1024;
    private static final int STALE_PRUNE_WHEN_ZOOMED_FREE_SECTIONS = 131_072;
    private static final long SOFT_FREE_BYTES = 384L * 1024 * 1024;
    private static final long TARGET_FREE_BYTES = 512L * 1024 * 1024;
    private static final long REQUEST_PAUSE_FREE_BYTES = 192L * 1024 * 1024;
    private static final int SOFT_FREE_SECTIONS = 65_536;
    private static final int TARGET_FREE_SECTIONS = 81_920;
    private static final int REQUEST_PAUSE_FREE_SECTIONS = 16_384;
    private static final int STALE_GRACE_FRAMES = 60;

    private final NodeManager nodeManager;
    private final VulkanGeometryManager geometryManager;
    private final IntLinkedOpenHashSet lruFineNodes = new IntLinkedOpenHashSet(8192);
    private int[] nodeLastSeenFrame;
    private int currentFrame = 0;
    private long gpuLastRenderFramePtr = 0;

    public VulkanLodEvictor(NodeManager nodeManager, VulkanGeometryManager geometryManager) {
        this.nodeManager = nodeManager;
        this.geometryManager = geometryManager;
        this.nodeLastSeenFrame = new int[Math.min(nodeManager.maxNodeCount, 1 << 16)];

        this.nodeManager.setClear(new NodeManager.ICleaner() {
            @Override
            public void alloc(int id) {
                VulkanLodEvictor.this.onAlloc(id);
            }

            @Override
            public void move(int from, int to) {
                VulkanLodEvictor.this.onMove(from, to);
            }

            @Override
            public void free(int id) {
                VulkanLodEvictor.this.onFree(id);
            }
        });
    }

    private void ensureCapacity(int id) {
        if (id >= this.nodeLastSeenFrame.length) {
            int newLen = Math.min(this.nodeManager.maxNodeCount, Math.max(id + 1, this.nodeLastSeenFrame.length << 1));
            this.nodeLastSeenFrame = Arrays.copyOf(this.nodeLastSeenFrame, newLen);
        }
    }

    private void onAlloc(int id) {
        if (id < 0) return;
        this.ensureCapacity(id);
        this.nodeLastSeenFrame[id] = this.currentFrame;
        if (this.gpuLastRenderFramePtr != 0 && id < this.nodeManager.maxNodeCount) {
            org.lwjgl.system.MemoryUtil.memPutInt(this.gpuLastRenderFramePtr + (long) id * 4L, this.currentFrame);
        }
        long pos = this.nodeManager.getNodeData().nodePosition(id);
        if (pos != -1 && WorldEngine.getLevel(pos) < 2) {
            this.lruFineNodes.addAndMoveToLast(id);
        }
    }

    private void onMove(int from, int to) {
        if (to < 0) return;
        this.ensureCapacity(to);
        int seen = getLastSeenFrame(from);
        this.nodeLastSeenFrame[to] = seen;
        if (this.gpuLastRenderFramePtr != 0 && to < this.nodeManager.maxNodeCount) {
            org.lwjgl.system.MemoryUtil.memPutInt(this.gpuLastRenderFramePtr + (long) to * 4L, seen);
        }
        if (this.lruFineNodes.remove(from)) {
            this.lruFineNodes.addAndMoveToLast(to);
        }
    }

    private void onFree(int id) {
        this.lruFineNodes.remove(id);
        if (id >= 0 && id < this.nodeLastSeenFrame.length) {
            this.nodeLastSeenFrame[id] = 0;
        }
        if (this.gpuLastRenderFramePtr != 0 && id >= 0 && id < this.nodeManager.maxNodeCount) {
            org.lwjgl.system.MemoryUtil.memPutInt(this.gpuLastRenderFramePtr + (long) id * 4L, 0);
        }
    }

    public void setGpuLastRenderFramePtr(long ptr) {
        this.gpuLastRenderFramePtr = ptr;
    }

    public int getCurrentFrame() {
        return this.currentFrame;
    }

    private int getLastSeenFrame(int id) {
        int cpuSeen = (id >= 0 && id < this.nodeLastSeenFrame.length) ? this.nodeLastSeenFrame[id] : 0;
        if (this.gpuLastRenderFramePtr != 0 && id >= 0 && id < this.nodeManager.maxNodeCount) {
            int gpuSeen = org.lwjgl.system.MemoryUtil.memGetInt(this.gpuLastRenderFramePtr + (long) id * 4L);
            if (gpuSeen > cpuSeen && gpuSeen <= this.currentFrame) {
                this.ensureCapacity(id);
                this.nodeLastSeenFrame[id] = gpuSeen;
                return gpuSeen;
            }
        }
        return cpuSeen;
    }

    public void beginFrame() {
        this.currentFrame++;
    }

    public void touchNode(int nodeId) {
        if (nodeId < 0) return;
        this.ensureCapacity(nodeId);
        if (this.nodeLastSeenFrame[nodeId] != this.currentFrame) {
            this.nodeLastSeenFrame[nodeId] = this.currentFrame;
            if (this.lruFineNodes.contains(nodeId)) {
                this.lruFineNodes.addAndMoveToLast(nodeId);
            }
        }
    }

    public double computeAdmissionScale(boolean hasDeferred) {
        if (hasDeferred) {
            return 0.0;
        }
        long projectedFree = this.geometryManager.getProjectedFreeBytes();
        int projectedFreeSections = this.geometryManager.getProjectedFreeSections();
        if (projectedFree <= REQUEST_PAUSE_FREE_BYTES || projectedFreeSections <= REQUEST_PAUSE_FREE_SECTIONS) {
            return 0.0;
        }
        double memScale = projectedFree >= SOFT_FREE_BYTES
                ? 1.0
                : (double) (projectedFree - REQUEST_PAUSE_FREE_BYTES) / (double) (SOFT_FREE_BYTES - REQUEST_PAUSE_FREE_BYTES);
        double secScale = projectedFreeSections >= SOFT_FREE_SECTIONS
                ? 1.0
                : (double) (projectedFreeSections - REQUEST_PAUSE_FREE_SECTIONS) / (double) (SOFT_FREE_SECTIONS - REQUEST_PAUSE_FREE_SECTIONS);
        return Math.min(memScale, secScale);
    }

    public void evict(double camX, double camY, double camZ, float zoomRatio, FrustumIntersection frustum, boolean hasDeferred) {
        if (this.lruFineNodes.isEmpty()) return;

        long projectedFree = this.geometryManager.getProjectedFreeBytes();
        int projectedFreeSections = this.geometryManager.getProjectedFreeSections();
        boolean needsMoreFreeSpace = projectedFree < SOFT_FREE_BYTES || projectedFreeSections < SOFT_FREE_SECTIONS;
        boolean needsFragmentationRelief = hasDeferred && this.geometryManager.getPendingRemovalBytes() < 64L * 1024 * 1024;
        boolean underPressure = needsMoreFreeSpace || needsFragmentationRelief;

        boolean shouldPruneStale = (this.currentFrame % 15 == 0)
                && (zoomRatio <= 1.25f
                    || projectedFree < STALE_PRUNE_WHEN_ZOOMED_FREE_BYTES
                    || projectedFreeSections < STALE_PRUNE_WHEN_ZOOMED_FREE_SECTIONS);

        if (!underPressure && !shouldPruneStale) return;

        NodeStore nodeData = this.nodeManager.getNodeData();

        if (!underPressure) {
            this.pruneStaleLru(nodeData, camX, camY, camZ, zoomRatio, frustum);
            return;
        }

        this.evictPressureLru(nodeData, camX, camY, camZ, frustum, hasDeferred);
    }

    private void pruneStaleLru(NodeStore nodeData, double camX, double camY, double camZ,
                               float zoomRatio, FrustumIntersection frustum) {
        double clampedZoom = Math.min(zoomRatio, 1.5);
        double maxLvl0DistSq = (480.0 * clampedZoom) * (480.0 * clampedZoom);
        double maxLvl1DistSq = (960.0 * clampedZoom) * (960.0 * clampedZoom);

        int maxScan = Math.min(this.lruFineNodes.size(), 512);
        int evicted = 0;
        for (int s = 0; s < maxScan && !this.lruFineNodes.isEmpty() && evicted < 256; s++) {
            int id = this.lruFineNodes.firstInt();
            if (!nodeData.nodeExists(id)) {
                this.lruFineNodes.removeFirstInt();
                continue;
            }
            long pos = nodeData.nodePosition(id);
            if (pos == -1) {
                this.lruFineNodes.removeFirstInt();
                continue;
            }
            int lvl = WorldEngine.getLevel(pos);
            if (lvl >= 2) {
                this.lruFineNodes.removeFirstInt();
                continue;
            }

            int lastSeen = getLastSeenFrame(id);
            boolean recentlySeen = (this.currentFrame - lastSeen) < STALE_GRACE_FRAMES;
            if (recentlySeen || !this.nodeManager.isLeafNode(pos)
                    || isInsideFrustum(frustum, pos, camX, camY, camZ)
                    || isParentInsideFrustum(frustum, pos, camX, camY, camZ)) {
                this.lruFineNodes.addAndMoveToLast(id);
                continue;
            }

            double distSq = getHorizontalDistanceSq(pos, camX, camZ);
            boolean beyondStale = (lvl == 0 && distSq > maxLvl0DistSq) || (lvl == 1 && distSq > maxLvl1DistSq);
            if (!beyondStale) {
                this.lruFineNodes.addAndMoveToLast(id);
                continue;
            }

            this.nodeManager.removeNodeGeometry(pos);
            evicted++;
        }

        if (evicted > 0) {
            Logger.info("Vulkan LOD pruning: collapsed " + evicted + " stale fine-level leaf groups (tracked fine nodes: " + this.lruFineNodes.size() + ")");
        }
    }

    private void evictPressureLru(NodeStore nodeData, double camX, double camY, double camZ,
                                  FrustumIntersection frustum, boolean hasDeferred) {
        int maxScan = this.lruFineNodes.size();
        int totalEvicted = 0;
        IntArrayList straddlingLvl0Ids = null;

        for (int s = 0; s < maxScan && !this.lruFineNodes.isEmpty() && totalEvicted < 2048; s++) {
            if (this.hasReachedTargetHeadroom(hasDeferred)) {
                break;
            }
            int id = this.lruFineNodes.firstInt();
            if (!nodeData.nodeExists(id)) {
                this.lruFineNodes.removeFirstInt();
                continue;
            }
            long pos = nodeData.nodePosition(id);
            if (pos == -1) {
                this.lruFineNodes.removeFirstInt();
                continue;
            }
            int lvl = WorldEngine.getLevel(pos);
            if (lvl >= 2) {
                this.lruFineNodes.removeFirstInt();
                continue;
            }

            int lastSeen = getLastSeenFrame(id);
            int minActiveFrame = this.gpuLastRenderFramePtr != 0 ? (this.currentFrame - 2) : this.currentFrame;
            if (lastSeen >= minActiveFrame || !this.nodeManager.isLeafNode(pos)
                    || isInsideFrustum(frustum, pos, camX, camY, camZ)) {
                this.lruFineNodes.addAndMoveToLast(id);
                continue;
            }

            if (isParentInsideFrustum(frustum, pos, camX, camY, camZ)) {
                if (lvl == 0) {
                    if (straddlingLvl0Ids == null) straddlingLvl0Ids = new IntArrayList(64);
                    straddlingLvl0Ids.add(id);
                }
                this.lruFineNodes.addAndMoveToLast(id);
                continue;
            }

            this.nodeManager.removeNodeGeometry(pos);
            totalEvicted++;
        }

        // Fallback pass only under severe shortage (< 192MB free or blocked uploads)
        if (straddlingLvl0Ids != null && !this.hasReachedTargetHeadroom(hasDeferred)
                && (this.geometryManager.getProjectedFreeBytes() < REQUEST_PAUSE_FREE_BYTES
                    || this.geometryManager.getProjectedFreeSections() < REQUEST_PAUSE_FREE_SECTIONS
                    || (hasDeferred && this.geometryManager.getPendingRemovalBytes() < 64L * 1024 * 1024))) {
            for (int i = 0; i < straddlingLvl0Ids.size() && totalEvicted < 2560; i++) {
                if (this.hasReachedTargetHeadroom(hasDeferred)) {
                    break;
                }
                int id = straddlingLvl0Ids.getInt(i);
                if (!nodeData.nodeExists(id)) continue;
                long pos = nodeData.nodePosition(id);
                if (pos != -1 && this.nodeManager.isLeafNode(pos) && !isInsideFrustum(frustum, pos, camX, camY, camZ)) {
                    this.nodeManager.removeNodeGeometry(pos);
                    totalEvicted++;
                }
            }
        }

        if (totalEvicted > 0) {
            Logger.info("Vulkan geometry eviction triggered: collapsed " + totalEvicted +
                    " LRU outside-frustum leaf groups. Free: " + (this.geometryManager.getFreeBytes() / (1024 * 1024)) +
                    "MB (projected " + (this.geometryManager.getProjectedFreeBytes() / (1024 * 1024)) + "MB) / " +
                    (this.geometryManager.getCapacityBytes() / (1024 * 1024)) + "MB");
        }
    }

    private boolean hasReachedTargetHeadroom(boolean hasDeferred) {
        return this.geometryManager.getProjectedFreeBytes() >= TARGET_FREE_BYTES
                && this.geometryManager.getProjectedFreeSections() >= TARGET_FREE_SECTIONS
                && (!hasDeferred || this.geometryManager.getPendingRemovalBytes() >= 64L * 1024 * 1024);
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

        double dx = Math.max(0.0, Math.max(minX - camX, camX - maxX));
        double dy = Math.max(0.0, Math.max(minY - camY, camY - maxY));
        double dz = Math.max(0.0, Math.max(minZ - camZ, camZ - maxZ));
        if (dx * dx + dy * dy + dz * dz < size * size * 2.0) {
            return true;
        }

        if (frustum == null) return true;

        return frustum.testAab(
                (float) (minX - camX), (float) (minY - camY), (float) (minZ - camZ),
                (float) (maxX - camX), (float) (maxY - camY), (float) (maxZ - camZ)
        );
    }

    private static double getHorizontalDistanceSq(long pos, double camX, double camZ) {
        int lvl = WorldEngine.getLevel(pos);
        double x = (double) ((WorldEngine.getX(pos) << lvl) * 32 + (16 << lvl));
        double z = (double) ((WorldEngine.getZ(pos) << lvl) * 32 + (16 << lvl));
        double dx = x - camX;
        double dz = z - camZ;
        return dx * dx + dz * dz;
    }
}
