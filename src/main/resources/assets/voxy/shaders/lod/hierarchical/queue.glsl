#define SENTINAL_OUT_OF_BOUNDS uint(-1)

#ifdef VULKAN
layout(push_constant) uniform PushConstants {
    uint queueIdx;
};
#else
layout(location = NODE_QUEUE_INDEX_BINDING) uniform uint queueIdx;
#endif

layout(binding = NODE_QUEUE_META_BINDING, std430) restrict buffer NodeQueueMeta {
    uvec4 nodeQueueMetadata[MAX_ITERATIONS];
};

layout(binding = NODE_QUEUE_SOURCE_BINDING, std430) restrict readonly buffer NodeQueueSource {
    uint[] nodeQueueSource;
};

layout(binding = NODE_QUEUE_SINK_BINDING, std430) restrict writeonly buffer NodeQueueSink {
    uint[] nodeQueueSink;
};

uint getCurrentNode() {
    #ifdef VULKAN
    uint count = min(nodeQueueMetadata[queueIdx].w, MAX_QUEUE_SIZE);
    if (count <= gl_GlobalInvocationID.x) {
        return SENTINAL_OUT_OF_BOUNDS;
    }
    #else
    if (nodeQueueMetadata[queueIdx].w <= gl_GlobalInvocationID.x) {
        return SENTINAL_OUT_OF_BOUNDS;
    }
    #endif
    return nodeQueueSource[gl_GlobalInvocationID.x];
}


//TODO: limit the size/writing out of bounds
uint nodePushIndex = SENTINAL_OUT_OF_BOUNDS;
void pushNodesInit(uint nodeCount) {
    #ifdef VULKAN
    if (queueIdx >= (MAX_ITERATIONS - 1u)) {
        nodePushIndex = SENTINAL_OUT_OF_BOUNDS;
        return;
    }
    uint oldCount = atomicAdd(nodeQueueMetadata[queueIdx+1].w, nodeCount);
    uint oldClamped = min(oldCount, MAX_QUEUE_SIZE);
    uint newClamped = min(oldCount + nodeCount, MAX_QUEUE_SIZE);
    uint oldGroups = (oldClamped + LOCAL_SIZE_MSK) >> LOCAL_SIZE_BITS;
    uint newGroups = (newClamped + LOCAL_SIZE_MSK) >> LOCAL_SIZE_BITS;
    if (newGroups > oldGroups) {
        atomicAdd(nodeQueueMetadata[queueIdx+1].x, newGroups - oldGroups);
    }
    nodePushIndex = oldCount;
    #else
    //Debug
    #ifdef DEBUG
    if (queueIdx >= (MAX_ITERATIONS-1)) {
        printf("LOG: Traversal tried inserting a node into next iteration, which is outside max iteration bounds. GID: %d, count: %d", gl_GlobalInvocationID.x, nodeCount);
        nodePushIndex = -1;
        return;
    }
    #endif

    uint index = atomicAdd(nodeQueueMetadata[queueIdx+1].w, nodeCount);
    //Increment first metadata value if it changes threash hold
    uint inc = ((index+LOCAL_SIZE)>>LOCAL_SIZE_BITS)-(index>>LOCAL_SIZE_BITS);
    atomicAdd(nodeQueueMetadata[queueIdx+1].x, inc);//TODO: see if making this conditional on inc != 0 is faster
    nodePushIndex = index;
    #endif
}

void pushNode(uint nodeId) {
    #ifdef VULKAN
    if (nodePushIndex >= MAX_QUEUE_SIZE) {
        return;
    }
    #else
    #ifdef DEBUG
    if (nodePushIndex == -1) {
        printf("LOG: Tried pushing node when push node wasnt successful. GID: %d, pushing: %d", gl_GlobalInvocationID.x, nodeId);
        return;
    }
    #endif
    #endif
    nodeQueueSink[nodePushIndex++] = nodeId;
}

#define SIMPLE_QUEUE(type, name, bindingIndex) layout(binding = bindingIndex, std430) restrict buffer name##Struct { \
    type name##Index; \
    type##[] name; \
};