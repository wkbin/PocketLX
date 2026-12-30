#pragma once

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ============================================================================
 * PocketLX Host <-> Guest GPU & Wayland Extension Wire Protocol (v1)
 * Shared between:
 *   - Host:  native/display/ (libpocketlx_display.so)
 *   - Guest: rootfs/ubuntu-noble/guest-icd/ (libvulkan_pocketlx.so)
 * ========================================================================== */

/* ----------------------------------------------------------------------------
 * 1. Wayland Extension: zwp_pocketlx_gpu_v1 (version 1)
 * -------------------------------------------------------------------------- */
#define ZWP_POCKETLX_GPU_V1_INTERFACE_NAME "zwp_pocketlx_gpu_v1"
#define ZWP_POCKETLX_GPU_V1_VERSION        1u

/* Requests (client -> compositor) */
#define ZWP_POCKETLX_GPU_V1_REQ_REGISTER_SURFACE 0u /* (surface: object_id, nonce_lo: u32, nonce_hi: u32) */
#define ZWP_POCKETLX_GPU_V1_REQ_CREATE_BUFFER    1u /* (new_id: u32, token_lo: u32, token_hi: u32, width: u32, height: u32) */

/* Events (compositor -> client) */
#define ZWP_POCKETLX_GPU_V1_EVT_SURFACE_REGISTERED 0u /* (nonce_lo: u32, nonce_hi: u32, token_lo: u32, token_hi: u32) */

/* ----------------------------------------------------------------------------
 * 2. /tmp/.pocketlx_gpu (SOCK_SEQPACKET) Handshake & 4 MB memfd SPSC Ring
 * -------------------------------------------------------------------------- */
#define POCKETLX_GPU_HANDSHAKE_MAGIC 0x504C5847u /* "PLXG" */
#define POCKETLX_GPU_PROTO_VERSION   1u
#define POCKETLX_GPU_RING_BYTES      4194304u    /* 4 MB total memfd */
#define POCKETLX_GPU_MAX_PAYLOAD     1048576u    /* 1 MB max single cmd/resp */

#define POCKETLX_GPU_CTRL_OFFSET     0x000000u   /* 4096 bytes */
#define POCKETLX_GPU_CTRL_SIZE       0x001000u
#define POCKETLX_GPU_REQ_OFFSET      0x001000u   /* 2 MB request ring */
#define POCKETLX_GPU_REQ_SIZE        0x200000u
#define POCKETLX_GPU_RESP_OFFSET     0x201000u   /* ~2 MB response buffer */
#define POCKETLX_GPU_RESP_SIZE       (POCKETLX_GPU_RING_BYTES - POCKETLX_GPU_RESP_OFFSET)

#define POCKETLX_GPU_RING_MAGIC      0x504C5852u /* "PLXR" */

typedef struct PocketLxGpuHandshake {
    uint32_t magic;       /* POCKETLX_GPU_HANDSHAKE_MAGIC */
    uint32_t version;     /* POCKETLX_GPU_PROTO_VERSION */
    uint32_t ring_bytes;  /* POCKETLX_GPU_RING_BYTES */
    uint32_t max_payload; /* POCKETLX_GPU_MAX_PAYLOAD */
} PocketLxGpuHandshake;

typedef struct PocketLxRingCtrl {
    uint32_t magic;           /* POCKETLX_GPU_RING_MAGIC */
    uint32_t version;         /* POCKETLX_GPU_PROTO_VERSION */
    uint32_t req_ring_offset; /* POCKETLX_GPU_REQ_OFFSET */
    uint32_t req_ring_size;   /* POCKETLX_GPU_REQ_SIZE */
    uint32_t resp_offset;     /* POCKETLX_GPU_RESP_OFFSET */
    uint32_t resp_size;       /* POCKETLX_GPU_RESP_SIZE */
    uint32_t reserved0[10];

    /* Cacheline 1: Producer -> Consumer request ring state */
    uint32_t req_head;        /* Byte offset written by guest producer */
    uint32_t req_tail;        /* Byte offset consumed by host server */
    uint32_t req_doorbell;    /* Futex word incremented & woken by guest */
    uint32_t client_closed;   /* Non-zero when guest disconnects */
    uint32_t reserved1[12];

    /* Cacheline 2: Host -> Guest response state */
    uint32_t resp_seq;        /* Sequence number of completed response */
    int32_t  resp_status;     /* VkResult (or negative errno) */
    uint32_t resp_bytes;      /* Payload size at POCKETLX_GPU_RESP_OFFSET */
    int32_t  resp_fd_count;   /* Ancillary FDs sent via SOCK_SEQPACKET */
    uint32_t resp_doorbell;   /* Futex word incremented & woken by host */
    uint32_t reserved2[11];
} PocketLxRingCtrl;

typedef struct GpuCmdHeader {
    uint32_t opcode;
    uint32_t seq;
    uint32_t payload_bytes;
    int32_t  fd_count;
} GpuCmdHeader;

/* ----------------------------------------------------------------------------
 * 3. RPC Opcodes (Guest ICD -> Host PocketLxGpuServer)
 * -------------------------------------------------------------------------- */
typedef enum GpuOpcode {
    OP_NOP                          = 0,

    /* Instance & PhysicalDevice */
    OP_CREATE_INSTANCE              = 1,
    OP_DESTROY_INSTANCE             = 2,
    OP_ENUM_PHYSICAL_DEVICES        = 3,
    OP_GET_PHYSDEV_PROPS            = 4,
    OP_GET_PHYSDEV_FEATURES         = 5,
    OP_GET_PHYSDEV_MEM_PROPS        = 6,
    OP_GET_PHYSDEV_QUEUE_FAMILIES   = 7,
    OP_GET_PHYSDEV_FORMAT_PROPS     = 8,
    OP_GET_PHYSDEV_IMAGE_FORMAT_PROPS = 9,
    OP_ENUM_DEVICE_EXTS             = 10,

    /* Device & Queues */
    OP_CREATE_DEVICE                = 20,
    OP_DESTROY_DEVICE               = 21,
    OP_GET_DEVICE_QUEUE             = 22,
    OP_DEVICE_WAIT_IDLE             = 23,
    OP_QUEUE_WAIT_IDLE              = 24,

    /* Memory (memfd HOST_VISIBLE shadow & dirty-range sync) */
    OP_ALLOC_MEMORY                 = 30, /* fd_count=1 if HOST_VISIBLE memfd attached */
    OP_FREE_MEMORY                  = 31,
    OP_FLUSH_MEM_RANGES             = 32,
    OP_INVALIDATE_MEM_RANGES        = 33,

    /* Buffers & Images */
    OP_CREATE_BUFFER                = 40,
    OP_DESTROY_BUFFER               = 41,
    OP_GET_BUFFER_MEM_REQS          = 42,
    OP_BIND_BUFFER_MEMORY           = 43,
    OP_CREATE_BUFFER_VIEW           = 44,
    OP_DESTROY_BUFFER_VIEW          = 45,

    OP_CREATE_IMAGE                 = 50,
    OP_DESTROY_IMAGE                = 51,
    OP_GET_IMAGE_MEM_REQS           = 52,
    OP_BIND_IMAGE_MEMORY            = 53,
    OP_GET_IMAGE_SUBRESOURCE_LAYOUT = 54,
    OP_CREATE_IMAGE_VIEW            = 55,
    OP_DESTROY_IMAGE_VIEW           = 56,
    OP_CREATE_SAMPLER               = 57,
    OP_DESTROY_SAMPLER              = 58,

    /* Shaders, Descriptors, RenderPass, Framebuffer, Pipelines */
    OP_CREATE_SHADER_MODULE         = 60,
    OP_DESTROY_SHADER_MODULE        = 61,
    OP_CREATE_DESCRIPTOR_SET_LAYOUT = 62,
    OP_DESTROY_DESCRIPTOR_SET_LAYOUT= 63,
    OP_CREATE_PIPELINE_LAYOUT       = 64,
    OP_DESTROY_PIPELINE_LAYOUT      = 65,
    OP_CREATE_DESCRIPTOR_POOL       = 66,
    OP_DESTROY_DESCRIPTOR_POOL      = 67,
    OP_RESET_DESCRIPTOR_POOL        = 68,
    OP_ALLOC_DESCRIPTOR_SETS        = 69,
    OP_FREE_DESCRIPTOR_SETS         = 70,
    OP_UPDATE_DESCRIPTOR_SETS       = 71,
    OP_CREATE_RENDER_PASS           = 72,
    OP_DESTROY_RENDER_PASS          = 73,
    OP_CREATE_FRAMEBUFFER           = 74,
    OP_DESTROY_FRAMEBUFFER          = 75,
    OP_CREATE_GRAPHICS_PIPELINES    = 76,
    OP_CREATE_COMPUTE_PIPELINES     = 77,
    OP_DESTROY_PIPELINE             = 78,
    OP_CREATE_PIPELINE_CACHE        = 79,
    OP_DESTROY_PIPELINE_CACHE       = 80,
    OP_GET_PIPELINE_CACHE_DATA      = 81,

    /* Command Pool / Command Buffer Stream / Queries */
    OP_CREATE_COMMAND_POOL          = 90,
    OP_DESTROY_COMMAND_POOL         = 91,
    OP_RESET_COMMAND_POOL           = 92,
    OP_ALLOC_COMMAND_BUFFERS        = 93,
    OP_FREE_COMMAND_BUFFERS         = 94,
    OP_SUBMIT_CMD_BUFS              = 95,
    OP_CREATE_QUERY_POOL            = 96,
    OP_DESTROY_QUERY_POOL           = 97,
    OP_GET_QUERY_POOL_RESULTS       = 98,
    OP_RESET_QUERY_POOL             = 99,

    /* Sync (Fences, Semaphores, Events) */
    OP_CREATE_FENCE                 = 100,
    OP_DESTROY_FENCE                = 101,
    OP_RESET_FENCES                 = 102,
    OP_GET_FENCE_STATUS             = 103,
    OP_WAIT_FOR_FENCES              = 104,
    OP_CREATE_SEMAPHORE             = 105,
    OP_DESTROY_SEMAPHORE            = 106,
    OP_GET_SEMAPHORE_COUNTER_VALUE  = 107,
    OP_WAIT_SEMAPHORES              = 108,
    OP_SIGNAL_SEMAPHORE             = 109,
    OP_CREATE_EVENT                 = 110,
    OP_DESTROY_EVENT                = 111,
    OP_GET_EVENT_STATUS             = 112,
    OP_SET_EVENT                    = 113,
    OP_RESET_EVENT                  = 114,

    /* Swapchain / WSI / Present */
    OP_CREATE_SWAPCHAIN             = 120,
    OP_DESTROY_SWAPCHAIN            = 121,
    OP_GET_SWAPCHAIN_IMAGES         = 122,
    OP_ACQUIRE_NEXT_IMAGE           = 123,
    OP_QUEUE_PRESENT                = 124
} GpuOpcode;

/* ----------------------------------------------------------------------------
 * 4. Serialized Command-Buffer Stream Sub-Opcodes (inside OP_SUBMIT_CMD_BUFS)
 * -------------------------------------------------------------------------- */
typedef enum GpuCmdStreamOpcode {
    CMD_NOP                         = 0,
    CMD_BEGIN_COMMAND_BUFFER        = 1,
    CMD_END_COMMAND_BUFFER          = 2,
    CMD_BIND_PIPELINE               = 3,
    CMD_SET_VIEWPORT                = 4,
    CMD_SET_SCISSOR                 = 5,
    CMD_SET_LINE_WIDTH              = 6,
    CMD_SET_DEPTH_BIAS              = 7,
    CMD_SET_BLEND_CONSTANTS         = 8,
    CMD_SET_DEPTH_BOUNDS            = 9,
    CMD_SET_STENCIL_COMPARE_MASK    = 10,
    CMD_SET_STENCIL_WRITE_MASK      = 11,
    CMD_SET_STENCIL_REFERENCE       = 12,
    CMD_BIND_DESCRIPTOR_SETS        = 13,
    CMD_BIND_INDEX_BUFFER           = 14,
    CMD_BIND_VERTEX_BUFFERS         = 15,
    CMD_DRAW                        = 16,
    CMD_DRAW_INDEXED                = 17,
    CMD_DRAW_INDIRECT               = 18,
    CMD_DRAW_INDEXED_INDIRECT       = 19,
    CMD_DISPATCH                    = 20,
    CMD_DISPATCH_INDIRECT           = 21,
    CMD_COPY_BUFFER                 = 22,
    CMD_COPY_IMAGE                  = 23,
    CMD_BLIT_IMAGE                  = 24,
    CMD_COPY_BUFFER_TO_IMAGE        = 25,
    CMD_COPY_IMAGE_TO_BUFFER        = 26,
    CMD_UPDATE_BUFFER               = 27,
    CMD_FILL_BUFFER                 = 28,
    CMD_CLEAR_COLOR_IMAGE           = 29,
    CMD_CLEAR_DEPTH_STENCIL_IMAGE   = 30,
    CMD_CLEAR_ATTACHMENTS           = 31,
    CMD_RESOLVE_IMAGE               = 32,
    CMD_SET_EVENT                   = 33,
    CMD_RESET_EVENT                 = 34,
    CMD_WAIT_EVENTS                 = 35,
    CMD_PIPELINE_BARRIER            = 36,
    CMD_BEGIN_QUERY                 = 37,
    CMD_END_QUERY                   = 38,
    CMD_RESET_QUERY_POOL            = 39,
    CMD_WRITE_TIMESTAMP             = 40,
    CMD_COPY_QUERY_POOL_RESULTS     = 41,
    CMD_PUSH_CONSTANTS              = 42,
    CMD_BEGIN_RENDER_PASS           = 43,
    CMD_NEXT_SUBPASS                = 44,
    CMD_END_RENDER_PASS             = 45,
    CMD_EXECUTE_COMMANDS            = 46,
    CMD_SET_CULL_MODE               = 47,
    CMD_SET_FRONT_FACE              = 48,
    CMD_SET_PRIMITIVE_TOPOLOGY      = 49,
    CMD_SET_VIEWPORT_WITH_COUNT     = 50,
    CMD_SET_SCISSOR_WITH_COUNT      = 51,
    CMD_SET_DEPTH_TEST_ENABLE       = 52,
    CMD_SET_DEPTH_WRITE_ENABLE      = 53,
    CMD_SET_DEPTH_COMPARE_OP        = 54,
    CMD_SET_DEPTH_BOUNDS_TEST_ENABLE= 55,
    CMD_SET_STENCIL_TEST_ENABLE     = 56,
    CMD_SET_STENCIL_OP              = 57,
    CMD_DISPATCH_BASE               = 58,
    CMD_BEGIN_RENDERING             = 59,
    CMD_END_RENDERING               = 60
} GpuCmdStreamOpcode;

/* ----------------------------------------------------------------------------
 * 5. Binary Wire Payloads (Little-Endian, fixed-width)
 * -------------------------------------------------------------------------- */
typedef struct GpuCmdStreamPacket {
    uint32_t sub_opcode;
    uint32_t payload_bytes;
} GpuCmdStreamPacket;

typedef struct GpuMemRange {
    uint64_t memory_handle;
    uint64_t offset;
    uint64_t size;
} GpuMemRange;

typedef struct GpuAllocMemoryReq {
    uint64_t device_handle;
    uint64_t allocation_size;
    uint32_t memory_type_index;
    uint32_t has_memfd; /* 1 when 1 memfd FD is attached via SCM_RIGHTS */
    uint64_t memfd_size;
} GpuAllocMemoryReq;

typedef struct GpuAllocMemoryResp {
    uint64_t memory_handle;
    uint32_t host_visible;
    uint32_t reserved;
} GpuAllocMemoryResp;

typedef struct GpuCreateSwapchainReq {
    uint64_t device_handle;
    uint64_t surface_token; /* From zwp_pocketlx_gpu_v1.surface_registered */
    uint32_t min_image_count;
    uint32_t image_format;  /* VkFormat */
    uint32_t width;
    uint32_t height;
    uint32_t image_usage;
    uint32_t present_mode;
} GpuCreateSwapchainReq;

typedef struct GpuCreateSwapchainResp {
    uint64_t swapchain_handle;
    uint32_t image_count;
    uint32_t image_format;
    uint32_t width;
    uint32_t height;
} GpuCreateSwapchainResp;

typedef struct GpuSwapchainImageInfo {
    uint64_t image_handle;
    uint64_t buffer_token;
} GpuSwapchainImageInfo;

typedef struct GpuAcquireNextImageReq {
    uint64_t device_handle;
    uint64_t swapchain_handle;
    uint64_t timeout_ns;
    uint64_t semaphore_handle;
    uint64_t fence_handle;
} GpuAcquireNextImageReq;

typedef struct GpuAcquireNextImageResp {
    uint32_t image_index;
    uint32_t reserved;
} GpuAcquireNextImageResp;

typedef struct GpuQueuePresentReq {
    uint64_t queue_handle;
    uint64_t swapchain_handle;
    uint32_t image_index;
    uint32_t wait_semaphore_count;
    /* Followed by wait_semaphore_count * uint64_t semaphore handles */
} GpuQueuePresentReq;

typedef struct GpuQueuePresentResp {
    uint64_t buffer_token;
    uint32_t width;
    uint32_t height;
} GpuQueuePresentResp;

#ifdef __cplusplus
}
#endif
