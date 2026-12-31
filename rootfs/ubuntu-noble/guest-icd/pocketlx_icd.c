/*
 * PocketLX Guest Vulkan 1.1+ ICD (libvulkan_pocketlx.so)
 *
 * Protocol-aligned with native/display/pocketlx_gpu_proto.h & gpu_server.cpp:
 *   - /tmp/.pocketlx_gpu (SOCK_SEQPACKET + 4 MB memfd SPSC ring + futex)
 *   - /tmp/wayland-0 zwp_pocketlx_gpu_v1 (register_surface / create_buffer)
 *   - memfd-backed HOST_VISIBLE | HOST_COHERENT shadow memory sync
 *   - XCB/Xlib Xwayland GPU-backed swapchain blit via staging memfd buffer
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/futex.h>
#include <poll.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define VK_NO_PROTOTYPES
#include <vulkan/vulkan_core.h>

#if __has_include(<vulkan/vk_icd.h>)
#include <vulkan/vk_icd.h>
#else
#define ICD_LOADER_MAGIC 0x01CDC0DEu
typedef union {
    uintptr_t loaderMagic;
    void* loaderData;
} VK_LOADER_DATA;
static inline void set_loader_magic_value(void* pNewObject) {
    VK_LOADER_DATA* loader_info = (VK_LOADER_DATA*)pNewObject;
    loader_info->loaderMagic = ICD_LOADER_MAGIC;
}
#endif

#if __has_include(<wayland-client.h>)
#define VK_USE_PLATFORM_WAYLAND_KHR
#include <wayland-client.h>
#include <vulkan/vulkan_wayland.h>
#else
struct wl_display;
struct wl_surface;
struct wl_proxy;
struct wl_event_queue;
#define VK_KHR_WAYLAND_SURFACE_SPEC_VERSION 6
#define VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME "VK_KHR_wayland_surface"
#define VK_STRUCTURE_TYPE_WAYLAND_SURFACE_CREATE_INFO_KHR ((VkStructureType)1000006000)
typedef VkFlags VkWaylandSurfaceCreateFlagsKHR;
typedef struct VkWaylandSurfaceCreateInfoKHR {
    VkStructureType sType;
    const void* pNext;
    VkWaylandSurfaceCreateFlagsKHR flags;
    struct wl_display* display;
    struct wl_surface* surface;
} VkWaylandSurfaceCreateInfoKHR;
#endif

#if __has_include(<xcb/xcb.h>)
#define VK_USE_PLATFORM_XCB_KHR
#include <xcb/xcb.h>
#include <vulkan/vulkan_xcb.h>
#else
typedef struct xcb_connection_t xcb_connection_t;
typedef uint32_t xcb_window_t;
typedef uint32_t xcb_visualid_t;
#define VK_KHR_XCB_SURFACE_SPEC_VERSION 6
#define VK_KHR_XCB_SURFACE_EXTENSION_NAME "VK_KHR_xcb_surface"
#define VK_STRUCTURE_TYPE_XCB_SURFACE_CREATE_INFO_KHR ((VkStructureType)1000005000)
typedef VkFlags VkXcbSurfaceCreateFlagsKHR;
typedef struct VkXcbSurfaceCreateInfoKHR {
    VkStructureType sType;
    const void* pNext;
    VkXcbSurfaceCreateFlagsKHR flags;
    xcb_connection_t* connection;
    xcb_window_t window;
} VkXcbSurfaceCreateInfoKHR;
#endif

#if __has_include(<X11/Xlib.h>)
#define VK_USE_PLATFORM_XLIB_KHR
#include <X11/Xlib.h>
#include <vulkan/vulkan_xlib.h>
#else
typedef struct _XDisplay Display;
typedef unsigned long Window;
typedef unsigned long VisualID;
#define VK_KHR_XLIB_SURFACE_SPEC_VERSION 6
#define VK_KHR_XLIB_SURFACE_EXTENSION_NAME "VK_KHR_xlib_surface"
#define VK_STRUCTURE_TYPE_XLIB_SURFACE_CREATE_INFO_KHR ((VkStructureType)1000004000)
typedef VkFlags VkXlibSurfaceCreateFlagsKHR;
typedef struct VkXlibSurfaceCreateInfoKHR {
    VkStructureType sType;
    const void* pNext;
    VkXlibSurfaceCreateFlagsKHR flags;
    Display* dpy;
    Window window;
} VkXlibSurfaceCreateInfoKHR;
#endif

#include "pocketlx_gpu_proto.h"

#define PLX_EXPORT __attribute__((visibility("default")))
#define PLX_GPU_SOCKET_DEFAULT "/tmp/.pocketlx_gpu"
#define PLX_MAX_SWAPCHAIN_IMAGES 8u
#define PLX_MAX_CACHED_EXTS 512u

#ifndef SYS_memfd_create
#if defined(__aarch64__)
#define SYS_memfd_create 279
#elif defined(__x86_64__)
#define SYS_memfd_create 319
#endif
#endif

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

static int plx_memfd_create(const char* name, unsigned int flags) {
#ifdef SYS_memfd_create
    return (int)syscall(SYS_memfd_create, name, flags);
#else
    (void)name;
    (void)flags;
    errno = ENOSYS;
    return -1;
#endif
}

static inline uint64_t plx_next_nonce(void) {
    static uint64_t g_nonce = 1;
    return __atomic_fetch_add(&g_nonce, 1ULL, __ATOMIC_RELAXED);
}

/* =========================================================================
 * Dynamic Wayland Client ABI
 * ========================================================================= */
typedef struct plx_wl_message {
    const char* name;
    const char* signature;
    const void** types;
} plx_wl_message;

typedef struct plx_wl_interface {
    const char* name;
    int version;
    int method_count;
    const plx_wl_message* methods;
    int event_count;
    const plx_wl_message* events;
} plx_wl_interface;

typedef struct plx_wl_api {
    pthread_once_t once;
    bool loaded;
    void* handle;
    struct wl_proxy* (*proxy_marshal_constructor)(struct wl_proxy*, uint32_t, const void*, ...);
    struct wl_proxy* (*proxy_marshal_constructor_versioned)(struct wl_proxy*, uint32_t, const void*, uint32_t, ...);
    void (*proxy_marshal)(struct wl_proxy*, uint32_t, ...);
    int (*proxy_add_listener)(struct wl_proxy*, void (**)(void), void*);
    void (*proxy_destroy)(struct wl_proxy*);
    void* (*proxy_create_wrapper)(void*);
    void (*proxy_wrapper_destroy)(void*);
    void (*proxy_set_queue)(struct wl_proxy*, struct wl_event_queue*);
    struct wl_event_queue* (*display_create_queue)(struct wl_display*);
    void (*event_queue_destroy)(struct wl_event_queue*);
    int (*display_roundtrip_queue)(struct wl_display*, struct wl_event_queue*);
    int (*display_flush)(struct wl_display*);
    const void* wl_registry_interface;
    const void* wl_buffer_interface;
} plx_wl_api;

static plx_wl_api g_wl = { .once = PTHREAD_ONCE_INIT };

static void plx_load_wayland_once(void) {
    g_wl.handle = dlopen("libwayland-client.so.0", RTLD_LAZY | RTLD_LOCAL);
    if (!g_wl.handle) {
        g_wl.handle = dlopen("libwayland-client.so", RTLD_LAZY | RTLD_LOCAL);
    }
    if (!g_wl.handle) return;

    g_wl.proxy_marshal_constructor = (struct wl_proxy* (*)(struct wl_proxy*, uint32_t, const void*, ...))
        dlsym(g_wl.handle, "wl_proxy_marshal_constructor");
    g_wl.proxy_marshal_constructor_versioned = (struct wl_proxy* (*)(struct wl_proxy*, uint32_t, const void*, uint32_t, ...))
        dlsym(g_wl.handle, "wl_proxy_marshal_constructor_versioned");
    g_wl.proxy_marshal = (void (*)(struct wl_proxy*, uint32_t, ...))
        dlsym(g_wl.handle, "wl_proxy_marshal");
    g_wl.proxy_add_listener = (int (*)(struct wl_proxy*, void (**)(void), void*))
        dlsym(g_wl.handle, "wl_proxy_add_listener");
    g_wl.proxy_destroy = (void (*)(struct wl_proxy*))
        dlsym(g_wl.handle, "wl_proxy_destroy");
    g_wl.proxy_create_wrapper = (void* (*)(void*))
        dlsym(g_wl.handle, "wl_proxy_create_wrapper");
    g_wl.proxy_wrapper_destroy = (void (*)(void*))
        dlsym(g_wl.handle, "wl_proxy_wrapper_destroy");
    g_wl.proxy_set_queue = (void (*)(struct wl_proxy*, struct wl_event_queue*))
        dlsym(g_wl.handle, "wl_proxy_set_queue");
    g_wl.display_create_queue = (struct wl_event_queue* (*)(struct wl_display*))
        dlsym(g_wl.handle, "wl_display_create_queue");
    g_wl.event_queue_destroy = (void (*)(struct wl_event_queue*))
        dlsym(g_wl.handle, "wl_event_queue_destroy");
    g_wl.display_roundtrip_queue = (int (*)(struct wl_display*, struct wl_event_queue*))
        dlsym(g_wl.handle, "wl_display_roundtrip_queue");
    g_wl.display_flush = (int (*)(struct wl_display*))
        dlsym(g_wl.handle, "wl_display_flush");
    g_wl.wl_registry_interface = dlsym(g_wl.handle, "wl_registry_interface");
    g_wl.wl_buffer_interface = dlsym(g_wl.handle, "wl_buffer_interface");

    if (g_wl.proxy_marshal_constructor &&
        g_wl.proxy_marshal_constructor_versioned &&
        g_wl.proxy_marshal &&
        g_wl.proxy_add_listener &&
        g_wl.proxy_destroy &&
        g_wl.proxy_create_wrapper &&
        g_wl.proxy_wrapper_destroy &&
        g_wl.proxy_set_queue &&
        g_wl.display_create_queue &&
        g_wl.event_queue_destroy &&
        g_wl.display_roundtrip_queue &&
        g_wl.display_flush &&
        g_wl.wl_registry_interface &&
        g_wl.wl_buffer_interface) {
        g_wl.loaded = true;
    }
}

static bool plx_ensure_wayland_api(void) {
    pthread_once(&g_wl.once, plx_load_wayland_once);
    return g_wl.loaded;
}

static const void* g_zwp_req_reg_types[3] = { NULL, NULL, NULL };
static const void* g_zwp_req_buf_types[5] = { NULL, NULL, NULL, NULL, NULL };
static const void* g_zwp_evt_reg_types[4] = { NULL, NULL, NULL, NULL };

static plx_wl_message g_zwp_gpu_requests[2] = {
    { "register_surface", "ouu", g_zwp_req_reg_types },
    { "create_buffer", "nuuuu", g_zwp_req_buf_types },
};
static plx_wl_message g_zwp_gpu_events[1] = {
    { "surface_registered", "uuuu", g_zwp_evt_reg_types },
};
static plx_wl_interface g_zwp_pocketlx_gpu_v1_interface = {
    ZWP_POCKETLX_GPU_V1_INTERFACE_NAME,
    (int)ZWP_POCKETLX_GPU_V1_VERSION,
    2,
    g_zwp_gpu_requests,
    1,
    g_zwp_gpu_events,
};

/* =========================================================================
 * Dynamic XCB / X11 ABI
 * ========================================================================= */
typedef struct plx_xcb_generic_error {
    uint8_t response_type;
    uint8_t error_code;
    uint16_t sequence;
    uint32_t resource_id;
    uint16_t minor_code;
    uint8_t major_code;
    uint8_t pad0;
    uint32_t pad[5];
    uint32_t full_sequence;
} plx_xcb_generic_error;

typedef struct plx_xcb_get_geometry_reply {
    uint8_t response_type;
    uint8_t depth;
    uint16_t sequence;
    uint32_t length;
    uint32_t root;
    int16_t x;
    int16_t y;
    uint16_t width;
    uint16_t height;
    uint16_t border_width;
    uint8_t pad0[2];
} plx_xcb_get_geometry_reply;

typedef struct plx_xcb_void_cookie {
    unsigned int sequence;
} plx_xcb_void_cookie;

typedef struct plx_xcb_api {
    pthread_once_t once;
    bool loaded;
    void* xcb_handle;
    void* xcb_shm_handle;
    void* x11xcb_handle;
    plx_xcb_void_cookie (*get_geometry)(xcb_connection_t*, uint32_t);
    plx_xcb_get_geometry_reply* (*get_geometry_reply)(xcb_connection_t*, plx_xcb_void_cookie, plx_xcb_generic_error**);
    uint32_t (*generate_id)(xcb_connection_t*);
    plx_xcb_void_cookie (*create_gc)(xcb_connection_t*, uint32_t, uint32_t, uint32_t, const void*);
    plx_xcb_void_cookie (*free_gc)(xcb_connection_t*, uint32_t);
    plx_xcb_void_cookie (*create_pixmap)(xcb_connection_t*, uint8_t, uint32_t, uint32_t, uint16_t, uint16_t);
    plx_xcb_void_cookie (*free_pixmap)(xcb_connection_t*, uint32_t);
    plx_xcb_void_cookie (*copy_area)(xcb_connection_t*, uint32_t, uint32_t, uint32_t, int16_t, int16_t, int16_t, int16_t, uint16_t, uint16_t);
    plx_xcb_void_cookie (*get_input_focus)(xcb_connection_t*);
    void* (*get_input_focus_reply)(xcb_connection_t*, plx_xcb_void_cookie, plx_xcb_generic_error**);
    plx_xcb_generic_error* (*request_check)(xcb_connection_t*, plx_xcb_void_cookie);
    plx_xcb_void_cookie (*put_image)(xcb_connection_t*, uint8_t, uint32_t, uint32_t, uint16_t, uint16_t, int16_t, int16_t, uint8_t, uint8_t, uint32_t, const uint8_t*);
    plx_xcb_void_cookie (*shm_attach_fd_checked)(xcb_connection_t*, uint32_t, int32_t, uint8_t);
    plx_xcb_void_cookie (*shm_detach)(xcb_connection_t*, uint32_t);
    plx_xcb_void_cookie (*shm_put_image)(xcb_connection_t*, uint32_t, uint32_t, uint16_t, uint16_t, uint16_t, uint16_t, uint16_t, uint16_t, int16_t, int16_t, uint8_t, uint8_t, uint8_t, uint32_t, uint32_t);
    int (*flush)(xcb_connection_t*);
    uint32_t (*get_max_request_length)(xcb_connection_t*);
    xcb_connection_t* (*xget_xcb_connection)(Display*);
} plx_xcb_api;

static plx_xcb_api g_xcb = { .once = PTHREAD_ONCE_INIT };

static void plx_load_xcb_once(void) {
    g_xcb.xcb_handle = dlopen("libxcb.so.1", RTLD_LAZY | RTLD_LOCAL);
    if (!g_xcb.xcb_handle) return;
    g_xcb.get_geometry = (plx_xcb_void_cookie (*)(xcb_connection_t*, uint32_t))
        dlsym(g_xcb.xcb_handle, "xcb_get_geometry");
    g_xcb.get_geometry_reply = (plx_xcb_get_geometry_reply* (*)(xcb_connection_t*, plx_xcb_void_cookie, plx_xcb_generic_error**))
        dlsym(g_xcb.xcb_handle, "xcb_get_geometry_reply");
    g_xcb.generate_id = (uint32_t (*)(xcb_connection_t*))
        dlsym(g_xcb.xcb_handle, "xcb_generate_id");
    g_xcb.create_gc = (plx_xcb_void_cookie (*)(xcb_connection_t*, uint32_t, uint32_t, uint32_t, const void*))
        dlsym(g_xcb.xcb_handle, "xcb_create_gc");
    g_xcb.free_gc = (plx_xcb_void_cookie (*)(xcb_connection_t*, uint32_t))
        dlsym(g_xcb.xcb_handle, "xcb_free_gc");
    g_xcb.create_pixmap = (plx_xcb_void_cookie (*)(xcb_connection_t*, uint8_t, uint32_t, uint32_t, uint16_t, uint16_t))
        dlsym(g_xcb.xcb_handle, "xcb_create_pixmap");
    g_xcb.free_pixmap = (plx_xcb_void_cookie (*)(xcb_connection_t*, uint32_t))
        dlsym(g_xcb.xcb_handle, "xcb_free_pixmap");
    g_xcb.copy_area = (plx_xcb_void_cookie (*)(xcb_connection_t*, uint32_t, uint32_t, uint32_t, int16_t, int16_t, int16_t, int16_t, uint16_t, uint16_t))
        dlsym(g_xcb.xcb_handle, "xcb_copy_area");
    g_xcb.get_input_focus = (plx_xcb_void_cookie (*)(xcb_connection_t*))
        dlsym(g_xcb.xcb_handle, "xcb_get_input_focus");
    g_xcb.get_input_focus_reply = (void* (*)(xcb_connection_t*, plx_xcb_void_cookie, plx_xcb_generic_error**))
        dlsym(g_xcb.xcb_handle, "xcb_get_input_focus_reply");
    g_xcb.request_check = (plx_xcb_generic_error* (*)(xcb_connection_t*, plx_xcb_void_cookie))
        dlsym(g_xcb.xcb_handle, "xcb_request_check");
    g_xcb.put_image = (plx_xcb_void_cookie (*)(xcb_connection_t*, uint8_t, uint32_t, uint32_t, uint16_t, uint16_t, int16_t, int16_t, uint8_t, uint8_t, uint32_t, const uint8_t*))
        dlsym(g_xcb.xcb_handle, "xcb_put_image");
    g_xcb.flush = (int (*)(xcb_connection_t*))
        dlsym(g_xcb.xcb_handle, "xcb_flush");
    g_xcb.get_max_request_length = (uint32_t (*)(xcb_connection_t*))
        dlsym(g_xcb.xcb_handle, "xcb_get_maximum_request_length");

    g_xcb.xcb_shm_handle = dlopen("libxcb-shm.so.0", RTLD_LAZY | RTLD_LOCAL);
    if (g_xcb.xcb_shm_handle) {
        g_xcb.shm_attach_fd_checked = (plx_xcb_void_cookie (*)(xcb_connection_t*, uint32_t, int32_t, uint8_t))
            dlsym(g_xcb.xcb_shm_handle, "xcb_shm_attach_fd_checked");
        g_xcb.shm_detach = (plx_xcb_void_cookie (*)(xcb_connection_t*, uint32_t))
            dlsym(g_xcb.xcb_shm_handle, "xcb_shm_detach");
        g_xcb.shm_put_image = (plx_xcb_void_cookie (*)(xcb_connection_t*, uint32_t, uint32_t, uint16_t, uint16_t, uint16_t, uint16_t, uint16_t, uint16_t, int16_t, int16_t, uint8_t, uint8_t, uint8_t, uint32_t, uint32_t))
            dlsym(g_xcb.xcb_shm_handle, "xcb_shm_put_image");
    }

    g_xcb.x11xcb_handle = dlopen("libX11-xcb.so.1", RTLD_LAZY | RTLD_LOCAL);
    if (g_xcb.x11xcb_handle) {
        g_xcb.xget_xcb_connection = (xcb_connection_t* (*)(Display*))
            dlsym(g_xcb.x11xcb_handle, "XGetXCBConnection");
    }

    if (g_xcb.get_geometry && g_xcb.get_geometry_reply && g_xcb.generate_id &&
        g_xcb.create_gc && g_xcb.free_gc && g_xcb.put_image && g_xcb.flush) {
        g_xcb.loaded = true;
    }
}

static bool plx_ensure_xcb_api(void) {
    pthread_once(&g_xcb.once, plx_load_xcb_once);
    return g_xcb.loaded;
}

/* =========================================================================
 * GPU Transport (/tmp/.pocketlx_gpu SOCK_SEQPACKET + 4 MB memfd SPSC ring)
 * ========================================================================= */
typedef struct PocketLxTransport {
    pthread_mutex_t lock;
    bool            connected;
    int             sock_fd;
    uint8_t*        ring_base;
    size_t          ring_bytes;
    uint32_t        max_payload;
    uint32_t        next_seq;
} PocketLxTransport;

static PocketLxTransport g_gpu = {
    .lock = PTHREAD_MUTEX_INITIALIZER,
    .connected = false,
    .sock_fd = -1,
    .ring_base = NULL,
    .ring_bytes = 0,
    .max_payload = POCKETLX_GPU_MAX_PAYLOAD,
    .next_seq = 1,
};

static uint32_t g_active_instances = 0;

static bool plx_trace_enabled(void) {
    static int cached = -1;
    if (cached < 0) {
        const char* v = getenv("POCKETLX_ICD_TRACE");
        cached = (v && v[0] == '1') ? 1 : 0;
    }
    return cached == 1;
}

static void plx_transport_disconnect_locked(void) {
    if (g_gpu.ring_base && g_gpu.ring_base != MAP_FAILED) {
        PocketLxRingCtrl* ctrl = (PocketLxRingCtrl*)(g_gpu.ring_base + POCKETLX_GPU_CTRL_OFFSET);
        __atomic_store_n(&ctrl->client_closed, 1u, __ATOMIC_RELEASE);
        syscall(SYS_futex, &ctrl->req_doorbell, FUTEX_WAKE, 1, NULL, NULL, 0);
        munmap(g_gpu.ring_base, g_gpu.ring_bytes);
    }
    g_gpu.ring_base = NULL;
    g_gpu.ring_bytes = 0;
    if (g_gpu.sock_fd >= 0) close(g_gpu.sock_fd);
    g_gpu.sock_fd = -1;
    g_gpu.connected = false;
}

static bool plx_transport_connect_locked(void) {
    if (g_gpu.connected) return true;

    const char* sock_path = getenv("POCKETLX_GPU_SOCKET");
    if (!sock_path || sock_path[0] == '\0') {
        sock_path = PLX_GPU_SOCKET_DEFAULT;
    }

    int fd = socket(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(sock_path) >= sizeof(addr.sun_path)) {
        close(fd);
        return false;
    }
    strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);

    if (connect(fd, (struct sockaddr*)&addr, sizeof(addr)) != 0) {
        close(fd);
        return false;
    }

    PocketLxGpuHandshake hs;
    memset(&hs, 0, sizeof(hs));
    char cmsg_buf[CMSG_SPACE(sizeof(int))];
    memset(cmsg_buf, 0, sizeof(cmsg_buf));
    struct iovec iov = { .iov_base = &hs, .iov_len = sizeof(hs) };
    struct msghdr msg;
    memset(&msg, 0, sizeof(msg));
    msg.msg_iov = &iov;
    msg.msg_iovlen = 1;
    msg.msg_control = cmsg_buf;
    msg.msg_controllen = sizeof(cmsg_buf);

    ssize_t n = recvmsg(fd, &msg, MSG_CMSG_CLOEXEC);
    if (n < (ssize_t)sizeof(hs) ||
        hs.magic != POCKETLX_GPU_HANDSHAKE_MAGIC ||
        hs.version != POCKETLX_GPU_PROTO_VERSION ||
        hs.ring_bytes < POCKETLX_GPU_RING_BYTES) {
        close(fd);
        return false;
    }

    int ring_fd = -1;
    for (struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg); cmsg != NULL; cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS &&
            cmsg->cmsg_len >= CMSG_LEN(sizeof(int))) {
            memcpy(&ring_fd, CMSG_DATA(cmsg), sizeof(int));
            break;
        }
    }
    if (ring_fd < 0) {
        close(fd);
        return false;
    }

    void* map = mmap(NULL, hs.ring_bytes, PROT_READ | PROT_WRITE, MAP_SHARED, ring_fd, 0);
    close(ring_fd);
    if (map == MAP_FAILED) {
        close(fd);
        return false;
    }

    PocketLxRingCtrl* ctrl = (PocketLxRingCtrl*)((uint8_t*)map + POCKETLX_GPU_CTRL_OFFSET);
    if (ctrl->magic != POCKETLX_GPU_RING_MAGIC || ctrl->version != POCKETLX_GPU_PROTO_VERSION) {
        munmap(map, hs.ring_bytes);
        close(fd);
        return false;
    }

    g_gpu.sock_fd = fd;
    g_gpu.ring_base = (uint8_t*)map;
    g_gpu.ring_bytes = hs.ring_bytes;
    g_gpu.max_payload = hs.max_payload ? hs.max_payload : POCKETLX_GPU_MAX_PAYLOAD;
    g_gpu.connected = true;
    return true;
}

__attribute__((destructor)) static void plx_library_fini(void) {
    pthread_mutex_lock(&g_gpu.lock);
    plx_transport_disconnect_locked();
    g_active_instances = 0;
    pthread_mutex_unlock(&g_gpu.lock);
}

static void plx_ring_copy_in(uint8_t* ring, uint32_t ring_size, uint32_t head, const void* src, uint32_t len) {
    uint32_t off = head % ring_size;
    uint32_t first = ring_size - off;
    if (first >= len) {
        memcpy(ring + off, src, len);
    } else {
        memcpy(ring + off, src, first);
        memcpy(ring, (const uint8_t*)src + first, len - first);
    }
}

static VkResult plx_gpu_rpc_ex(
    uint32_t opcode,
    const void* req_data,
    uint32_t req_bytes,
    const int* fds,
    int fd_count,
    void* resp_out,
    uint32_t resp_cap,
    uint32_t* resp_bytes_out
) {
    if (req_bytes > POCKETLX_GPU_MAX_PAYLOAD || fd_count < 0 || fd_count > 8) {
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }

    pthread_mutex_lock(&g_gpu.lock);
    if (!plx_transport_connect_locked()) {
        pthread_mutex_unlock(&g_gpu.lock);
        return VK_ERROR_INITIALIZATION_FAILED;
    }

    PocketLxRingCtrl* ctrl = (PocketLxRingCtrl*)(g_gpu.ring_base + POCKETLX_GPU_CTRL_OFFSET);
    uint8_t* req_ring = g_gpu.ring_base + POCKETLX_GPU_REQ_OFFSET;
    uint8_t* resp_area = g_gpu.ring_base + POCKETLX_GPU_RESP_OFFSET;

    uint32_t seq = g_gpu.next_seq++;
    if (g_gpu.next_seq == 0) g_gpu.next_seq = 1;

    GpuCmdHeader hdr = {
        .opcode = opcode,
        .seq = seq,
        .payload_bytes = req_bytes,
        .fd_count = fd_count,
    };

    uint32_t total_msg = (uint32_t)sizeof(GpuCmdHeader) + req_bytes;
    uint32_t head = __atomic_load_n(&ctrl->req_head, __ATOMIC_RELAXED);

    /* Wait if request ring does not have space for total_msg */
    bool has_space = false;
    for (int tries = 0; tries < 2000; ++tries) {
        uint32_t tail = __atomic_load_n(&ctrl->req_tail, __ATOMIC_ACQUIRE);
        uint32_t used = head - tail;
        if (used + total_msg <= POCKETLX_GPU_REQ_SIZE) {
            has_space = true;
            break;
        }
        struct pollfd pfd = { .fd = g_gpu.sock_fd, .events = POLLHUP | POLLERR, .revents = 0 };
        if (poll(&pfd, 1, 0) > 0 && (pfd.revents & (POLLHUP | POLLERR))) {
            plx_transport_disconnect_locked();
            pthread_mutex_unlock(&g_gpu.lock);
            return VK_ERROR_DEVICE_LOST;
        }
        struct timespec ts = { 0, 100000 };
        nanosleep(&ts, NULL);
    }
    if (!has_space) {
        plx_transport_disconnect_locked();
        pthread_mutex_unlock(&g_gpu.lock);
        return VK_ERROR_DEVICE_LOST;
    }

    /* Send SCM_RIGHTS FDs over SOCK_SEQPACKET only when fd_count > 0 */
    if (fd_count > 0 && fds) {
        uint8_t dummy = 0x50;
        char cmsg_buf[CMSG_SPACE(sizeof(int) * 8)];
        memset(cmsg_buf, 0, sizeof(cmsg_buf));
        struct iovec iov = { .iov_base = &dummy, .iov_len = 1 };
        struct msghdr msg;
        memset(&msg, 0, sizeof(msg));
        msg.msg_iov = &iov;
        msg.msg_iovlen = 1;
        msg.msg_control = cmsg_buf;
        msg.msg_controllen = CMSG_SPACE((size_t)fd_count * sizeof(int));
        struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg);
        cmsg->cmsg_level = SOL_SOCKET;
        cmsg->cmsg_type = SCM_RIGHTS;
        cmsg->cmsg_len = CMSG_LEN((size_t)fd_count * sizeof(int));
        memcpy(CMSG_DATA(cmsg), fds, (size_t)fd_count * sizeof(int));

        if (sendmsg(g_gpu.sock_fd, &msg, MSG_NOSIGNAL) < 0) {
            plx_transport_disconnect_locked();
            pthread_mutex_unlock(&g_gpu.lock);
            return VK_ERROR_DEVICE_LOST;
        }
    }

    plx_ring_copy_in(req_ring, POCKETLX_GPU_REQ_SIZE, head, &hdr, (uint32_t)sizeof(hdr));
    if (req_bytes > 0 && req_data) {
        plx_ring_copy_in(req_ring, POCKETLX_GPU_REQ_SIZE, head + (uint32_t)sizeof(hdr), req_data, req_bytes);
    }

    __atomic_store_n(&ctrl->req_head, head + total_msg, __ATOMIC_RELEASE);
    __atomic_add_fetch(&ctrl->req_doorbell, 1u, __ATOMIC_RELEASE);
    syscall(SYS_futex, &ctrl->req_doorbell, FUTEX_WAKE, 1, NULL, NULL, 0);

    /* Wait for host completion via resp_seq + futex(resp_doorbell) */
    for (;;) {
        uint32_t cur_seq = __atomic_load_n(&ctrl->resp_seq, __ATOMIC_ACQUIRE);
        if (cur_seq == seq) break;

        struct pollfd pfd = { .fd = g_gpu.sock_fd, .events = POLLHUP | POLLERR, .revents = 0 };
        if (poll(&pfd, 1, 0) > 0 && (pfd.revents & (POLLHUP | POLLERR))) {
            plx_transport_disconnect_locked();
            pthread_mutex_unlock(&g_gpu.lock);
            return VK_ERROR_DEVICE_LOST;
        }

        uint32_t cur_rbell = __atomic_load_n(&ctrl->resp_doorbell, __ATOMIC_RELAXED);
        if (__atomic_load_n(&ctrl->resp_seq, __ATOMIC_ACQUIRE) == seq) break;
        struct timespec fto = { 0, 5000000 }; /* 5 ms */
        syscall(SYS_futex, &ctrl->resp_doorbell, FUTEX_WAIT, cur_rbell, &fto, NULL, 0);
    }

    VkResult status = (VkResult)__atomic_load_n(&ctrl->resp_status, __ATOMIC_RELAXED);
    uint32_t rbytes = __atomic_load_n(&ctrl->resp_bytes, __ATOMIC_RELAXED);
    if (rbytes > POCKETLX_GPU_RESP_SIZE) rbytes = POCKETLX_GPU_RESP_SIZE;
    if (resp_bytes_out) *resp_bytes_out = rbytes;
    if (resp_out && resp_cap > 0 && rbytes > 0) {
        uint32_t copy_len = rbytes < resp_cap ? rbytes : resp_cap;
        memcpy(resp_out, resp_area, copy_len);
    }

    pthread_mutex_unlock(&g_gpu.lock);
    if (plx_trace_enabled()) {
        fprintf(stderr, "[pocketlx_icd] rpc op=%u seq=%u req=%u -> status=%d resp=%u\n",
                opcode, seq, req_bytes, (int)status, rbytes);
    }
    return status;
}

static VkResult plx_gpu_rpc(
    uint32_t opcode,
    const void* req_data,
    uint32_t req_bytes,
    void* resp_out,
    uint32_t resp_cap,
    uint32_t* resp_bytes_out
) {
    return plx_gpu_rpc_ex(opcode, req_data, req_bytes, NULL, 0, resp_out, resp_cap, resp_bytes_out);
}

/* =========================================================================
 * Byte Buffer & Object Structures
 * ========================================================================= */
typedef struct PlxByteBuf {
    uint8_t* data;
    size_t   size;
    size_t   cap;
} PlxByteBuf;

static bool plx_bb_append(PlxByteBuf* bb, const void* src, size_t len) {
    if (len == 0) return true;
    if (bb->size + len > bb->cap) {
        size_t nc = bb->cap ? bb->cap * 2 : 4096;
        while (nc < bb->size + len) nc *= 2;
        uint8_t* p = (uint8_t*)realloc(bb->data, nc);
        if (!p) return false;
        bb->data = p;
        bb->cap = nc;
    }
    memcpy(bb->data + bb->size, src, len);
    bb->size += len;
    return true;
}

typedef struct PocketLxPhysicalDevice PocketLxPhysicalDevice;
typedef struct PocketLxDevice PocketLxDevice;

typedef struct PocketLxInstance {
    VK_LOADER_DATA loader_data;
    uint64_t handle_id;
    uint32_t api_version;
    PocketLxPhysicalDevice* phys_dev;
} PocketLxInstance;

struct PocketLxPhysicalDevice {
    VK_LOADER_DATA loader_data;
    PocketLxInstance* instance;
    uint64_t handle_id;
    bool cached_props;
    VkPhysicalDeviceProperties props;
    bool cached_feats;
    VkPhysicalDeviceFeatures feats;
    bool cached_mem_props;
    VkPhysicalDeviceMemoryProperties mem_props;
    bool cached_qfs;
    uint32_t qf_count;
    VkQueueFamilyProperties qfs[8];
    bool cached_exts;
    uint32_t ext_count;
    VkExtensionProperties exts[PLX_MAX_CACHED_EXTS];
    bool has_host_timeline_sem;
    bool has_host_ext_dyn_state;
    bool has_host_query_reset;
    bool has_host_robustness2;
};

typedef struct PocketLxMemory {
    uint64_t handle_id;
    uint64_t size;
    uint32_t memory_type_index;
    bool     is_host_visible;
    int      memfd;
    void*    mapped_ptr;
    uint64_t mapped_offset;
    uint64_t mapped_size;
    bool     is_mapped;
    bool     is_internal_readback;
    struct PocketLxMemory* prev;
    struct PocketLxMemory* next;
} PocketLxMemory;

typedef struct PocketLxQueue {
    VK_LOADER_DATA loader_data;
    PocketLxDevice* device;
    uint64_t handle_id;
    uint32_t family_index;
    uint32_t queue_index;
} PocketLxQueue;

typedef struct PocketLxCommandBuffer {
    VK_LOADER_DATA loader_data;
    PocketLxDevice* device;
    uint64_t handle_id;
    uint64_t pool_id;
    VkCommandBufferLevel level;
    bool     recording;
    PlxByteBuf stream;
} PocketLxCommandBuffer;

struct PocketLxDevice {
    VK_LOADER_DATA loader_data;
    PocketLxPhysicalDevice* phys_dev;
    uint64_t handle_id;
    uint32_t queue_count;
    PocketLxQueue queues[8];
    pthread_mutex_t mem_mutex;
    PocketLxMemory* mem_head;
};

typedef enum PocketLxSurfaceType {
    PLX_SURFACE_WAYLAND = 1,
    PLX_SURFACE_XCB = 2,
    PLX_SURFACE_XLIB = 3,
} PocketLxSurfaceType;

typedef struct PocketLxSurface {
    PocketLxSurfaceType type;
    struct wl_display*  wl_display;
    struct wl_surface*  wl_surface;
    struct wl_display*  wl_display_wrapper;
    struct wl_event_queue* wl_queue;
    struct wl_proxy*    wl_registry;
    struct wl_proxy*    wl_gpu;
    uint64_t            expected_nonce;
    uint64_t            surface_token;
    bool                registered;
    xcb_connection_t*   xcb_conn;
    xcb_window_t        xcb_window;
    uint8_t             xcb_depth;
    Display*            xlib_dpy;
    Window              xlib_window;
} PocketLxSurface;

typedef struct PocketLxSwapchain {
    uint64_t         handle_id;
    PocketLxSurface* surface;
    uint32_t         width;
    uint32_t         height;
    VkFormat         format;
    uint32_t         image_count;
    uint64_t         image_handles[PLX_MAX_SWAPCHAIN_IMAGES];
    uint64_t         buffer_tokens[PLX_MAX_SWAPCHAIN_IMAGES];
    struct wl_proxy* wl_buffers[PLX_MAX_SWAPCHAIN_IMAGES];
    /* X11 staging readback resources (when surface is XCB/Xlib) */
    uint32_t         xcb_gc;
    uint32_t         xcb_pixmap;
    uint32_t         xcb_shm_seg;
    int              xcb_shm_fd;
    uint8_t*         xcb_shm_ptr;
    size_t           xcb_shm_size;
    bool             xcb_shm_ok;
    uint64_t         x11_stage_buf;
    PocketLxMemory*  x11_stage_mem;
    void*            x11_stage_ptr;
    size_t           x11_stage_size;
    uint64_t         x11_cmd_pool;
    PocketLxCommandBuffer* x11_cmd_buf;
    uint64_t         x11_fence;
    uint8_t*         x11_bgra_tmp;
} PocketLxSwapchain;

static void plx_cmd_emit(PocketLxCommandBuffer* cb, uint32_t sub_op, const void* body, size_t len) {
    if (!cb || !cb->recording) return;
    GpuCmdStreamPacket pkt = { .sub_opcode = sub_op, .payload_bytes = (uint32_t)len };
    plx_bb_append(&cb->stream, &pkt, sizeof(pkt));
    if (len > 0 && body) plx_bb_append(&cb->stream, body, len);
}

/* =========================================================================
 * HOST_COHERENT memfd Sync Helpers
 * ========================================================================= */
static void plx_flush_mapped_memories(PocketLxDevice* dev) {
    if (!dev) return;
    PlxByteBuf bb = { 0 };
    uint32_t count = 0;

    pthread_mutex_lock(&dev->mem_mutex);
    for (PocketLxMemory* m = dev->mem_head; m != NULL; m = m->next) {
        if (m->is_host_visible && m->is_mapped && !m->is_internal_readback && m->mapped_size > 0) count++;
    }
    if (count > 0) {
        plx_bb_append(&bb, &count, sizeof(uint32_t));
        for (PocketLxMemory* m = dev->mem_head; m != NULL; m = m->next) {
            if (m->is_host_visible && m->is_mapped && !m->is_internal_readback && m->mapped_size > 0) {
                GpuMemRange rng = {
                    .memory_handle = m->handle_id,
                    .offset = m->mapped_offset,
                    .size = m->mapped_size,
                };
                plx_bb_append(&bb, &rng, sizeof(rng));
            }
        }
    }
    pthread_mutex_unlock(&dev->mem_mutex);

    if (count > 0 && bb.size > 0) {
        plx_gpu_rpc(OP_FLUSH_MEM_RANGES, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    }
    free(bb.data);
}

static void plx_invalidate_mapped_memories(PocketLxDevice* dev) {
    if (!dev) return;
    PlxByteBuf bb = { 0 };
    uint32_t count = 0;

    pthread_mutex_lock(&dev->mem_mutex);
    for (PocketLxMemory* m = dev->mem_head; m != NULL; m = m->next) {
        if (m->is_host_visible && m->is_mapped && m->mapped_size > 0) count++;
    }
    if (count > 0) {
        plx_bb_append(&bb, &count, sizeof(uint32_t));
        for (PocketLxMemory* m = dev->mem_head; m != NULL; m = m->next) {
            if (m->is_host_visible && m->is_mapped && m->mapped_size > 0) {
                GpuMemRange rng = {
                    .memory_handle = m->handle_id,
                    .offset = m->mapped_offset,
                    .size = m->mapped_size,
                };
                plx_bb_append(&bb, &rng, sizeof(rng));
            }
        }
    }
    pthread_mutex_unlock(&dev->mem_mutex);

    if (count > 0 && bb.size > 0) {
        plx_gpu_rpc(OP_INVALIDATE_MEM_RANGES, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    }
    free(bb.data);
}

/* =========================================================================
 * Extension Catalogs (WSI + Mesa Zink Required Extensions)
 * ========================================================================= */
static const VkExtensionProperties g_instance_exts[] = {
    { VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_SURFACE_SPEC_VERSION },
    { VK_KHR_WAYLAND_SURFACE_EXTENSION_NAME, VK_KHR_WAYLAND_SURFACE_SPEC_VERSION },
    { VK_KHR_XCB_SURFACE_EXTENSION_NAME, VK_KHR_XCB_SURFACE_SPEC_VERSION },
    { VK_KHR_XLIB_SURFACE_EXTENSION_NAME, VK_KHR_XLIB_SURFACE_SPEC_VERSION },
    { VK_KHR_GET_PHYSICAL_DEVICE_PROPERTIES_2_EXTENSION_NAME, 2 },
    { VK_KHR_EXTERNAL_MEMORY_CAPABILITIES_EXTENSION_NAME, 1 },
    { VK_KHR_EXTERNAL_SEMAPHORE_CAPABILITIES_EXTENSION_NAME, 1 },
    { VK_KHR_EXTERNAL_FENCE_CAPABILITIES_EXTENSION_NAME, 1 },
    { VK_KHR_GET_SURFACE_CAPABILITIES_2_EXTENSION_NAME, 1 },
};

static const VkExtensionProperties g_zink_baseline_exts[] = {
    { VK_KHR_SWAPCHAIN_EXTENSION_NAME, 70 },
    { VK_KHR_MAINTENANCE1_EXTENSION_NAME, 2 },
    { VK_KHR_MAINTENANCE2_EXTENSION_NAME, 1 },
    { VK_KHR_MAINTENANCE3_EXTENSION_NAME, 1 },
    { VK_KHR_DRIVER_PROPERTIES_EXTENSION_NAME, 1 },
    { VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME, 1 },
    { VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME, 1 },
    { VK_KHR_CREATE_RENDERPASS_2_EXTENSION_NAME, 1 },
    { VK_KHR_DEPTH_STENCIL_RESOLVE_EXTENSION_NAME, 1 },
    { VK_KHR_SHADER_DRAW_PARAMETERS_EXTENSION_NAME, 1 },
    { VK_KHR_STORAGE_BUFFER_STORAGE_CLASS_EXTENSION_NAME, 1 },
    { VK_KHR_BIND_MEMORY_2_EXTENSION_NAME, 1 },
    { VK_KHR_GET_MEMORY_REQUIREMENTS_2_EXTENSION_NAME, 1 },
    { VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME, 3 },
    { VK_KHR_DESCRIPTOR_UPDATE_TEMPLATE_EXTENSION_NAME, 1 },
    { VK_KHR_IMAGE_FORMAT_LIST_EXTENSION_NAME, 1 },
    { VK_KHR_RELAXED_BLOCK_LAYOUT_EXTENSION_NAME, 1 },
    { VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME, 1 },
};

/* =========================================================================
 * Wayland zwp_pocketlx_gpu_v1 Listeners
 * ========================================================================= */
static void plx_wl_gpu_surface_registered(
    void* data,
    struct wl_proxy* gpu,
    uint32_t nonce_lo,
    uint32_t nonce_hi,
    uint32_t token_lo,
    uint32_t token_hi
) {
    (void)gpu;
    PocketLxSurface* surf = (PocketLxSurface*)data;
    uint64_t nonce = ((uint64_t)nonce_hi << 32) | (uint64_t)nonce_lo;
    if (surf && nonce == surf->expected_nonce) {
        surf->surface_token = ((uint64_t)token_hi << 32) | (uint64_t)token_lo;
        surf->registered = true;
    }
}

static void (*g_wl_gpu_listener[1])(void) = {
    (void (*)(void))plx_wl_gpu_surface_registered
};

static void plx_wl_registry_global(
    void* data,
    struct wl_proxy* registry,
    uint32_t name,
    const char* interface,
    uint32_t version
) {
    PocketLxSurface* surf = (PocketLxSurface*)data;
    if (!surf || !interface) return;
    if (strcmp(interface, ZWP_POCKETLX_GPU_V1_INTERFACE_NAME) == 0 && !surf->wl_gpu) {
        uint32_t bind_ver = version < ZWP_POCKETLX_GPU_V1_VERSION ? version : ZWP_POCKETLX_GPU_V1_VERSION;
        surf->wl_gpu = g_wl.proxy_marshal_constructor_versioned(
            registry, 0, &g_zwp_pocketlx_gpu_v1_interface, bind_ver,
            name, interface, bind_ver, NULL);
        if (surf->wl_gpu) {
            g_wl.proxy_add_listener(surf->wl_gpu, g_wl_gpu_listener, surf);
        }
    }
}

static void plx_wl_registry_global_remove(void* data, struct wl_proxy* registry, uint32_t name) {
    (void)data; (void)registry; (void)name;
}

static void (*g_wl_registry_listener[2])(void) = {
    (void (*)(void))plx_wl_registry_global,
    (void (*)(void))plx_wl_registry_global_remove,
};

/* =========================================================================
 * PhysicalDevice Cached Queries
 * ========================================================================= */
static void plx_ensure_pd_props(PocketLxPhysicalDevice* pd) {
    if (!pd || pd->cached_props) return;
    uint32_t rb = 0;
    if (plx_gpu_rpc(OP_GET_PHYSDEV_PROPS, NULL, 0, &pd->props, sizeof(pd->props), &rb) == VK_SUCCESS &&
        rb >= sizeof(pd->props)) {
        pd->props.apiVersion = VK_API_VERSION_1_1;
        pd->cached_props = true;
    } else {
        memset(&pd->props, 0, sizeof(pd->props));
        pd->props.apiVersion = VK_API_VERSION_1_1;
        pd->props.driverVersion = 1;
        pd->props.vendorID = 0x13B5;
        pd->props.deviceID = 1;
        pd->props.deviceType = VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU;
        snprintf(pd->props.deviceName, sizeof(pd->props.deviceName), "PocketLX Virtual GPU");
        pd->props.limits.maxImageDimension2D = 16384;
        pd->props.limits.maxUniformBufferRange = 65536;
        pd->props.limits.maxStorageBufferRange = 134217728;
        pd->props.limits.maxPushConstantsSize = 128;
        pd->props.limits.maxMemoryAllocationCount = 4096;
        pd->props.limits.maxSamplerAllocationCount = 4000;
        pd->props.limits.maxBoundDescriptorSets = 8;
        pd->props.limits.maxColorAttachments = 8;
        pd->props.limits.maxViewports = 16;
        pd->props.limits.maxFramebufferWidth = 16384;
        pd->props.limits.maxFramebufferHeight = 16384;
        pd->props.limits.nonCoherentAtomSize = 64;
    }
}

static void plx_ensure_pd_feats(PocketLxPhysicalDevice* pd) {
    if (!pd || pd->cached_feats) return;
    uint32_t rb = 0;
    if (plx_gpu_rpc(OP_GET_PHYSDEV_FEATURES, NULL, 0, &pd->feats, sizeof(pd->feats), &rb) == VK_SUCCESS &&
        rb >= sizeof(pd->feats)) {
        pd->cached_feats = true;
    }
}

static void plx_ensure_pd_mem_props(PocketLxPhysicalDevice* pd) {
    if (!pd || pd->cached_mem_props) return;
    uint32_t rb = 0;
    if (plx_gpu_rpc(OP_GET_PHYSDEV_MEM_PROPS, NULL, 0, &pd->mem_props, sizeof(pd->mem_props), &rb) == VK_SUCCESS &&
        rb >= sizeof(pd->mem_props) && pd->mem_props.memoryTypeCount > 0) {
        pd->cached_mem_props = true;
    } else {
        memset(&pd->mem_props, 0, sizeof(pd->mem_props));
        pd->mem_props.memoryHeapCount = 1;
        pd->mem_props.memoryHeaps[0].size = 2ULL * 1024ULL * 1024ULL * 1024ULL;
        pd->mem_props.memoryHeaps[0].flags = VK_MEMORY_HEAP_DEVICE_LOCAL_BIT;
        pd->mem_props.memoryTypeCount = 2;
        pd->mem_props.memoryTypes[0].propertyFlags = VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
        pd->mem_props.memoryTypes[0].heapIndex = 0;
        pd->mem_props.memoryTypes[1].propertyFlags =
            VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT |
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT |
            VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
        pd->mem_props.memoryTypes[1].heapIndex = 0;
    }
}

static void plx_ensure_pd_qfs(PocketLxPhysicalDevice* pd) {
    if (!pd || pd->cached_qfs) return;
    uint8_t buf[sizeof(uint32_t) + 8 * sizeof(VkQueueFamilyProperties)];
    uint32_t rb = 0;
    if (plx_gpu_rpc(OP_GET_PHYSDEV_QUEUE_FAMILIES, NULL, 0, buf, sizeof(buf), &rb) == VK_SUCCESS &&
        rb >= sizeof(uint32_t)) {
        uint32_t cnt = 0;
        memcpy(&cnt, buf, sizeof(uint32_t));
        if (cnt > 8) cnt = 8;
        if (rb >= sizeof(uint32_t) + cnt * sizeof(VkQueueFamilyProperties) && cnt > 0) {
            memcpy(pd->qfs, buf + sizeof(uint32_t), cnt * sizeof(VkQueueFamilyProperties));
            pd->qf_count = cnt;
            pd->cached_qfs = true;
            return;
        }
    }
    pd->qf_count = 1;
    pd->qfs[0].queueFlags = VK_QUEUE_GRAPHICS_BIT | VK_QUEUE_COMPUTE_BIT | VK_QUEUE_TRANSFER_BIT;
    pd->qfs[0].queueCount = 1;
    pd->qfs[0].timestampValidBits = 64;
    pd->qfs[0].minImageTransferGranularity = (VkExtent3D){ 1, 1, 1 };
}

static void plx_add_ext_unique(PocketLxPhysicalDevice* pd, const char* name, uint32_t ver) {
    if (!name || pd->ext_count >= PLX_MAX_CACHED_EXTS) return;
    for (uint32_t i = 0; i < pd->ext_count; ++i) {
        if (strcmp(pd->exts[i].extensionName, name) == 0) return;
    }
    memset(&pd->exts[pd->ext_count], 0, sizeof(VkExtensionProperties));
    snprintf(pd->exts[pd->ext_count].extensionName, VK_MAX_EXTENSION_NAME_SIZE, "%s", name);
    pd->exts[pd->ext_count].specVersion = ver;
    pd->ext_count++;
}

static bool plx_is_allowed_device_ext(const char* name) {
    if (!name) return false;
    static const char* const kAllowed[] = {
        VK_KHR_SWAPCHAIN_EXTENSION_NAME,
        VK_KHR_MAINTENANCE1_EXTENSION_NAME,
        VK_KHR_MAINTENANCE2_EXTENSION_NAME,
        VK_KHR_MAINTENANCE3_EXTENSION_NAME,
        VK_KHR_DRIVER_PROPERTIES_EXTENSION_NAME,
        VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME,
        VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME,
        VK_KHR_CREATE_RENDERPASS_2_EXTENSION_NAME,
        VK_KHR_DEPTH_STENCIL_RESOLVE_EXTENSION_NAME,
        VK_KHR_IMAGELESS_FRAMEBUFFER_EXTENSION_NAME,
        VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME,
        VK_KHR_SHADER_DRAW_PARAMETERS_EXTENSION_NAME,
        VK_KHR_STORAGE_BUFFER_STORAGE_CLASS_EXTENSION_NAME,
        VK_KHR_8BIT_STORAGE_EXTENSION_NAME,
        VK_KHR_16BIT_STORAGE_EXTENSION_NAME,
        VK_KHR_BIND_MEMORY_2_EXTENSION_NAME,
        VK_KHR_GET_MEMORY_REQUIREMENTS_2_EXTENSION_NAME,
        VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME,
        VK_KHR_DESCRIPTOR_UPDATE_TEMPLATE_EXTENSION_NAME,
        VK_KHR_IMAGE_FORMAT_LIST_EXTENSION_NAME,
        VK_KHR_RELAXED_BLOCK_LAYOUT_EXTENSION_NAME,
        VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME,
        VK_KHR_UNIFORM_BUFFER_STANDARD_LAYOUT_EXTENSION_NAME,
        VK_KHR_SEPARATE_DEPTH_STENCIL_LAYOUTS_EXTENSION_NAME,
        VK_KHR_SPIRV_1_4_EXTENSION_NAME,
        VK_KHR_SHADER_FLOAT_CONTROLS_EXTENSION_NAME,
        VK_EXT_SCALAR_BLOCK_LAYOUT_EXTENSION_NAME,
        VK_EXT_SHADER_STENCIL_EXPORT_EXTENSION_NAME,
        VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME,
        VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME,
        VK_EXT_HOST_QUERY_RESET_EXTENSION_NAME,
        VK_EXT_ROBUSTNESS_2_EXTENSION_NAME,
    };
    for (size_t i = 0; i < sizeof(kAllowed) / sizeof(kAllowed[0]); ++i) {
        if (strcmp(name, kAllowed[i]) == 0) return true;
    }
    return false;
}

static void plx_ensure_pd_exts(PocketLxPhysicalDevice* pd) {
    if (!pd || pd->cached_exts) return;
    pd->ext_count = 0;
    pd->has_host_timeline_sem = false;
    pd->has_host_ext_dyn_state = false;
    pd->has_host_query_reset = false;
    pd->has_host_robustness2 = false;

    uint32_t cap = (uint32_t)(sizeof(uint32_t) + PLX_MAX_CACHED_EXTS * sizeof(VkExtensionProperties));
    uint8_t* buf = (uint8_t*)malloc(cap);
    if (buf) {
        uint32_t rb = 0;
        if (plx_gpu_rpc(OP_ENUM_DEVICE_EXTS, NULL, 0, buf, cap, &rb) == VK_SUCCESS && rb >= sizeof(uint32_t)) {
            uint32_t cnt = 0;
            memcpy(&cnt, buf, sizeof(uint32_t));
            uint32_t max_in = (rb - (uint32_t)sizeof(uint32_t)) / (uint32_t)sizeof(VkExtensionProperties);
            if (cnt > max_in) cnt = max_in;
            const VkExtensionProperties* host_exts = (const VkExtensionProperties*)(buf + sizeof(uint32_t));
            for (uint32_t i = 0; i < cnt; ++i) {
                const char* nm = host_exts[i].extensionName;
                if (!plx_is_allowed_device_ext(nm)) continue;
                if (strcmp(nm, VK_KHR_TIMELINE_SEMAPHORE_EXTENSION_NAME) == 0) {
                    pd->has_host_timeline_sem = true;
                } else if (strcmp(nm, VK_EXT_EXTENDED_DYNAMIC_STATE_EXTENSION_NAME) == 0) {
                    pd->has_host_ext_dyn_state = true;
                } else if (strcmp(nm, VK_EXT_HOST_QUERY_RESET_EXTENSION_NAME) == 0) {
                    pd->has_host_query_reset = true;
                } else if (strcmp(nm, VK_EXT_ROBUSTNESS_2_EXTENSION_NAME) == 0) {
                    pd->has_host_robustness2 = true;
                }
                plx_add_ext_unique(pd, nm, host_exts[i].specVersion);
            }
            pd->cached_exts = true;
        }
        free(buf);
    }

    size_t n_base = sizeof(g_zink_baseline_exts) / sizeof(g_zink_baseline_exts[0]);
    for (size_t i = 0; i < n_base; ++i) {
        plx_add_ext_unique(pd, g_zink_baseline_exts[i].extensionName, g_zink_baseline_exts[i].specVersion);
    }
}

static bool plx_has_ext(PocketLxPhysicalDevice* pd, const char* name) {
    if (!pd || !name) return false;
    plx_ensure_pd_exts(pd);
    for (uint32_t i = 0; i < pd->ext_count; ++i) {
        if (strcmp(pd->exts[i].extensionName, name) == 0) return true;
    }
    return false;
}

/* =========================================================================
 * Instance & PhysicalDevice Entrypoints
 * ========================================================================= */
static VKAPI_ATTR VkResult VKAPI_CALL plx_vkEnumerateInstanceVersion(uint32_t* pApiVersion) {
    if (!pApiVersion) return VK_ERROR_OUT_OF_HOST_MEMORY;
    *pApiVersion = VK_API_VERSION_1_1;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkEnumerateInstanceExtensionProperties(
    const char* pLayerName,
    uint32_t* pPropertyCount,
    VkExtensionProperties* pProperties
) {
    if (pLayerName) return VK_ERROR_LAYER_NOT_PRESENT;
    uint32_t total = (uint32_t)(sizeof(g_instance_exts) / sizeof(g_instance_exts[0]));
    if (!pProperties) {
        *pPropertyCount = total;
        return VK_SUCCESS;
    }
    uint32_t n = *pPropertyCount < total ? *pPropertyCount : total;
    memcpy(pProperties, g_instance_exts, n * sizeof(VkExtensionProperties));
    *pPropertyCount = n;
    return (n < total) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkEnumerateInstanceLayerProperties(
    uint32_t* pPropertyCount,
    VkLayerProperties* pProperties
) {
    (void)pProperties;
    *pPropertyCount = 0;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateInstance(
    const VkInstanceCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkInstance* pInstance
) {
    (void)pAllocator;
    if (!pInstance) return VK_ERROR_INITIALIZATION_FAILED;

    PocketLxInstance* inst = (PocketLxInstance*)calloc(1, sizeof(PocketLxInstance));
    if (!inst) return VK_ERROR_OUT_OF_HOST_MEMORY;
    set_loader_magic_value(inst);
    inst->api_version = (pCreateInfo && pCreateInfo->pApplicationInfo && pCreateInfo->pApplicationInfo->apiVersion)
                            ? pCreateInfo->pApplicationInfo->apiVersion
                            : VK_API_VERSION_1_1;

    uint64_t h = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_INSTANCE, NULL, 0, &h, sizeof(h), &rb);
    if (res != VK_SUCCESS) {
        free(inst);
        return res;
    }
    pthread_mutex_lock(&g_gpu.lock);
    g_active_instances++;
    pthread_mutex_unlock(&g_gpu.lock);
    inst->handle_id = h;
    *pInstance = (VkInstance)inst;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyInstance(
    VkInstance instance,
    const VkAllocationCallbacks* pAllocator
) {
    (void)pAllocator;
    PocketLxInstance* inst = (PocketLxInstance*)instance;
    if (!inst) return;
    plx_gpu_rpc(OP_DESTROY_INSTANCE, NULL, 0, NULL, 0, NULL);
    pthread_mutex_lock(&g_gpu.lock);
    if (g_active_instances > 0) g_active_instances--;
    if (g_active_instances == 0) {
        plx_transport_disconnect_locked();
    }
    pthread_mutex_unlock(&g_gpu.lock);
    free(inst->phys_dev);
    free(inst);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkEnumeratePhysicalDevices(
    VkInstance instance,
    uint32_t* pPhysicalDeviceCount,
    VkPhysicalDevice* pPhysicalDevices
) {
    PocketLxInstance* inst = (PocketLxInstance*)instance;
    if (!inst || !pPhysicalDeviceCount) return VK_ERROR_INITIALIZATION_FAILED;

    if (!inst->phys_dev) {
        uint8_t buf[sizeof(uint32_t) + sizeof(uint64_t)];
        uint32_t rb = 0;
        VkResult res = plx_gpu_rpc(OP_ENUM_PHYSICAL_DEVICES, NULL, 0, buf, sizeof(buf), &rb);
        if (res != VK_SUCCESS || rb < sizeof(buf)) {
            *pPhysicalDeviceCount = 0;
            return (res != VK_SUCCESS) ? res : VK_ERROR_INITIALIZATION_FAILED;
        }
        inst->phys_dev = (PocketLxPhysicalDevice*)calloc(1, sizeof(PocketLxPhysicalDevice));
        if (!inst->phys_dev) return VK_ERROR_OUT_OF_HOST_MEMORY;
        set_loader_magic_value(inst->phys_dev);
        inst->phys_dev->instance = inst;
        memcpy(&inst->phys_dev->handle_id, buf + sizeof(uint32_t), sizeof(uint64_t));
    }

    if (!pPhysicalDevices) {
        *pPhysicalDeviceCount = 1;
        return VK_SUCCESS;
    }
    if (*pPhysicalDeviceCount == 0) return VK_INCOMPLETE;
    pPhysicalDevices[0] = (VkPhysicalDevice)inst->phys_dev;
    *pPhysicalDeviceCount = 1;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkEnumeratePhysicalDeviceGroups(
    VkInstance instance,
    uint32_t* pPhysicalDeviceGroupCount,
    VkPhysicalDeviceGroupProperties* pPhysicalDeviceGroupProperties
) {
    VkPhysicalDevice pd = VK_NULL_HANDLE;
    uint32_t count = 1;
    VkResult res = plx_vkEnumeratePhysicalDevices(instance, &count, &pd);
    if (res != VK_SUCCESS) {
        *pPhysicalDeviceGroupCount = 0;
        return res;
    }
    if (!pPhysicalDeviceGroupProperties) {
        *pPhysicalDeviceGroupCount = 1;
        return VK_SUCCESS;
    }
    if (*pPhysicalDeviceGroupCount == 0) return VK_INCOMPLETE;
    memset(&pPhysicalDeviceGroupProperties[0], 0, sizeof(VkPhysicalDeviceGroupProperties));
    pPhysicalDeviceGroupProperties[0].sType = VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_GROUP_PROPERTIES;
    pPhysicalDeviceGroupProperties[0].physicalDeviceCount = 1;
    pPhysicalDeviceGroupProperties[0].physicalDevices[0] = pd;
    *pPhysicalDeviceGroupCount = 1;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceProperties(
    VkPhysicalDevice physicalDevice,
    VkPhysicalDeviceProperties* pProperties
) {
    PocketLxPhysicalDevice* pd = (PocketLxPhysicalDevice*)physicalDevice;
    if (!pd || !pProperties) return;
    plx_ensure_pd_props(pd);
    *pProperties = pd->props;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceProperties2(
    VkPhysicalDevice physicalDevice,
    VkPhysicalDeviceProperties2* pProperties
) {
    PocketLxPhysicalDevice* pd = (PocketLxPhysicalDevice*)physicalDevice;
    if (!pd || !pProperties) return;
    plx_vkGetPhysicalDeviceProperties(physicalDevice, &pProperties->properties);

    for (VkBaseOutStructure* cur = (VkBaseOutStructure*)pProperties->pNext; cur != NULL; cur = cur->pNext) {
        switch (cur->sType) {
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ID_PROPERTIES: {
                VkPhysicalDeviceIDProperties* id = (VkPhysicalDeviceIDProperties*)cur;
                memcpy(id->deviceUUID, pd->props.pipelineCacheUUID, VK_UUID_SIZE);
                memcpy(id->driverUUID, pd->props.pipelineCacheUUID, VK_UUID_SIZE);
                id->deviceLUIDValid = VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SUBGROUP_PROPERTIES: {
                VkPhysicalDeviceSubgroupProperties* sg = (VkPhysicalDeviceSubgroupProperties*)cur;
                sg->subgroupSize = 16;
                sg->supportedStages = VK_SHADER_STAGE_ALL;
                sg->supportedOperations = VK_SUBGROUP_FEATURE_BASIC_BIT;
                sg->quadOperationsInAllStages = VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_MAINTENANCE_3_PROPERTIES: {
                VkPhysicalDeviceMaintenance3Properties* m3 = (VkPhysicalDeviceMaintenance3Properties*)cur;
                m3->maxPerSetDescriptors = 1024;
                m3->maxMemoryAllocationSize = 1024ULL * 1024ULL * 1024ULL;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DRIVER_PROPERTIES: {
                VkPhysicalDeviceDriverProperties* dp = (VkPhysicalDeviceDriverProperties*)cur;
                dp->driverID = (pd->props.vendorID == 0x5143u) ? VK_DRIVER_ID_QUALCOMM_PROPRIETARY : VK_DRIVER_ID_ARM_PROPRIETARY;
                snprintf(dp->driverName, sizeof(dp->driverName), "PocketLX GPU Bridge");
                snprintf(dp->driverInfo, sizeof(dp->driverInfo), "%s", pd->props.deviceName);
                dp->conformanceVersion = (VkConformanceVersion){ 1, 3, 0, 0 };
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_PROPERTIES: {
                VkPhysicalDeviceTimelineSemaphoreProperties* ts = (VkPhysicalDeviceTimelineSemaphoreProperties*)cur;
                ts->maxTimelineSemaphoreValueDifference = 0x7FFFFFFFULL;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DEPTH_STENCIL_RESOLVE_PROPERTIES: {
                VkPhysicalDeviceDepthStencilResolveProperties* ds = (VkPhysicalDeviceDepthStencilResolveProperties*)cur;
                ds->supportedDepthResolveModes = VK_RESOLVE_MODE_SAMPLE_ZERO_BIT;
                ds->supportedStencilResolveModes = VK_RESOLVE_MODE_SAMPLE_ZERO_BIT;
                ds->independentResolveNone = VK_TRUE;
                ds->independentResolve = VK_TRUE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_PROPERTIES: {
                VkPhysicalDeviceVulkan11Properties* v11 = (VkPhysicalDeviceVulkan11Properties*)cur;
                memcpy(v11->deviceUUID, pd->props.pipelineCacheUUID, VK_UUID_SIZE);
                memcpy(v11->driverUUID, pd->props.pipelineCacheUUID, VK_UUID_SIZE);
                v11->deviceLUIDValid = VK_FALSE;
                v11->subgroupSize = 16;
                v11->subgroupSupportedStages = VK_SHADER_STAGE_ALL;
                v11->subgroupSupportedOperations = VK_SUBGROUP_FEATURE_BASIC_BIT;
                v11->maxPerSetDescriptors = 1024;
                v11->maxMemoryAllocationSize = 1024ULL * 1024ULL * 1024ULL;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_PROPERTIES: {
                VkPhysicalDeviceVulkan12Properties* v12p = (VkPhysicalDeviceVulkan12Properties*)cur;
                v12p->driverID = (pd->props.vendorID == 0x5143u) ? VK_DRIVER_ID_QUALCOMM_PROPRIETARY : VK_DRIVER_ID_ARM_PROPRIETARY;
                snprintf(v12p->driverName, sizeof(v12p->driverName), "PocketLX GPU Bridge");
                snprintf(v12p->driverInfo, sizeof(v12p->driverInfo), "%s", pd->props.deviceName);
                v12p->conformanceVersion = (VkConformanceVersion){ 1, 3, 0, 0 };
                v12p->supportedDepthResolveModes = VK_RESOLVE_MODE_SAMPLE_ZERO_BIT;
                v12p->supportedStencilResolveModes = VK_RESOLVE_MODE_SAMPLE_ZERO_BIT;
                v12p->independentResolveNone = VK_TRUE;
                v12p->independentResolve = VK_TRUE;
                v12p->maxTimelineSemaphoreValueDifference = 0x7FFFFFFFULL;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_PROPERTIES_EXT: {
                VkPhysicalDeviceRobustness2PropertiesEXT* r2p = (VkPhysicalDeviceRobustness2PropertiesEXT*)cur;
                r2p->robustStorageBufferAccessSizeAlignment = 4;
                r2p->robustUniformBufferAccessSizeAlignment = 256;
                break;
            }
            default:
                break;
        }
    }
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceFeatures(
    VkPhysicalDevice physicalDevice,
    VkPhysicalDeviceFeatures* pFeatures
) {
    PocketLxPhysicalDevice* pd = (PocketLxPhysicalDevice*)physicalDevice;
    if (!pd || !pFeatures) return;
    plx_ensure_pd_feats(pd);
    *pFeatures = pd->feats;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceFeatures2(
    VkPhysicalDevice physicalDevice,
    VkPhysicalDeviceFeatures2* pFeatures
) {
    PocketLxPhysicalDevice* pd = (PocketLxPhysicalDevice*)physicalDevice;
    if (!pd || !pFeatures) return;
    plx_vkGetPhysicalDeviceFeatures(physicalDevice, &pFeatures->features);
    plx_ensure_pd_exts(pd);

    for (VkBaseOutStructure* cur = (VkBaseOutStructure*)pFeatures->pNext; cur != NULL; cur = cur->pNext) {
        switch (cur->sType) {
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_TIMELINE_SEMAPHORE_FEATURES: {
                ((VkPhysicalDeviceTimelineSemaphoreFeatures*)cur)->timelineSemaphore =
                    pd->has_host_timeline_sem ? VK_TRUE : VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_FEATURES_EXT: {
                ((VkPhysicalDeviceExtendedDynamicStateFeaturesEXT*)cur)->extendedDynamicState =
                    pd->has_host_ext_dyn_state ? VK_TRUE : VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SCALAR_BLOCK_LAYOUT_FEATURES: {
                ((VkPhysicalDeviceScalarBlockLayoutFeatures*)cur)->scalarBlockLayout = VK_TRUE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_HOST_QUERY_RESET_FEATURES: {
                ((VkPhysicalDeviceHostQueryResetFeatures*)cur)->hostQueryReset =
                    pd->has_host_query_reset ? VK_TRUE : VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SHADER_DRAW_PARAMETERS_FEATURES: {
                ((VkPhysicalDeviceShaderDrawParametersFeatures*)cur)->shaderDrawParameters = VK_TRUE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_8BIT_STORAGE_FEATURES: {
                VkPhysicalDevice8BitStorageFeatures* s8 = (VkPhysicalDevice8BitStorageFeatures*)cur;
                VkBool32 has8 = plx_has_ext(pd, VK_KHR_8BIT_STORAGE_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                s8->storageBuffer8BitAccess = has8;
                s8->uniformAndStorageBuffer8BitAccess = has8;
                s8->storagePushConstant8 = has8;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_16BIT_STORAGE_FEATURES: {
                VkPhysicalDevice16BitStorageFeatures* s16 = (VkPhysicalDevice16BitStorageFeatures*)cur;
                VkBool32 has16 = plx_has_ext(pd, VK_KHR_16BIT_STORAGE_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                s16->storageBuffer16BitAccess = has16;
                s16->uniformAndStorageBuffer16BitAccess = has16;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_UNIFORM_BUFFER_STANDARD_LAYOUT_FEATURES: {
                ((VkPhysicalDeviceUniformBufferStandardLayoutFeatures*)cur)->uniformBufferStandardLayout =
                    plx_has_ext(pd, VK_KHR_UNIFORM_BUFFER_STANDARD_LAYOUT_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SEPARATE_DEPTH_STENCIL_LAYOUTS_FEATURES: {
                ((VkPhysicalDeviceSeparateDepthStencilLayoutsFeatures*)cur)->separateDepthStencilLayouts =
                    plx_has_ext(pd, VK_KHR_SEPARATE_DEPTH_STENCIL_LAYOUTS_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_INDEX_TYPE_UINT8_FEATURES_EXT: {
                ((VkPhysicalDeviceIndexTypeUint8FeaturesEXT*)cur)->indexTypeUint8 =
                    plx_has_ext(pd, VK_EXT_INDEX_TYPE_UINT8_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_SAMPLER_YCBCR_CONVERSION_FEATURES: {
                ((VkPhysicalDeviceSamplerYcbcrConversionFeatures*)cur)->samplerYcbcrConversion = VK_TRUE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_1_FEATURES: {
                ((VkPhysicalDeviceVulkan11Features*)cur)->shaderDrawParameters = VK_TRUE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_2_FEATURES: {
                VkPhysicalDeviceVulkan12Features* v12 = (VkPhysicalDeviceVulkan12Features*)cur;
                v12->scalarBlockLayout = VK_TRUE;
                v12->imagelessFramebuffer = plx_has_ext(pd, VK_KHR_IMAGELESS_FRAMEBUFFER_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                v12->uniformBufferStandardLayout = plx_has_ext(pd, VK_KHR_UNIFORM_BUFFER_STANDARD_LAYOUT_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                v12->separateDepthStencilLayouts = plx_has_ext(pd, VK_KHR_SEPARATE_DEPTH_STENCIL_LAYOUTS_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                v12->hostQueryReset = pd->has_host_query_reset ? VK_TRUE : VK_FALSE;
                v12->timelineSemaphore = pd->has_host_timeline_sem ? VK_TRUE : VK_FALSE;
                v12->bufferDeviceAddress = VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES: {
                VkPhysicalDeviceVulkan13Features* v13 = (VkPhysicalDeviceVulkan13Features*)cur;
                v13->robustImageAccess = VK_FALSE;
                v13->synchronization2 = VK_FALSE;
                v13->dynamicRendering = plx_has_ext(pd, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_IMAGELESS_FRAMEBUFFER_FEATURES: {
                ((VkPhysicalDeviceImagelessFramebufferFeatures*)cur)->imagelessFramebuffer =
                    plx_has_ext(pd, VK_KHR_IMAGELESS_FRAMEBUFFER_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_DYNAMIC_RENDERING_FEATURES: {
                ((VkPhysicalDeviceDynamicRenderingFeatures*)cur)->dynamicRendering =
                    plx_has_ext(pd, VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_BUFFER_DEVICE_ADDRESS_FEATURES: {
                VkPhysicalDeviceBufferDeviceAddressFeatures* bda = (VkPhysicalDeviceBufferDeviceAddressFeatures*)cur;
                bda->bufferDeviceAddress = VK_FALSE;
                bda->bufferDeviceAddressCaptureReplay = VK_FALSE;
                bda->bufferDeviceAddressMultiDevice = VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_EXTENDED_DYNAMIC_STATE_2_FEATURES_EXT: {
                ((VkPhysicalDeviceExtendedDynamicState2FeaturesEXT*)cur)->extendedDynamicState2 = VK_FALSE;
                break;
            }
            case VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ROBUSTNESS_2_FEATURES_EXT: {
                VkPhysicalDeviceRobustness2FeaturesEXT* r2 = (VkPhysicalDeviceRobustness2FeaturesEXT*)cur;
                r2->robustBufferAccess2 = VK_FALSE;
                r2->robustImageAccess2 = VK_FALSE;
                r2->nullDescriptor = plx_has_ext(pd, VK_EXT_ROBUSTNESS_2_EXTENSION_NAME) ? VK_TRUE : VK_FALSE;
                break;
            }
            default:
                break;
        }
    }
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceMemoryProperties(
    VkPhysicalDevice physicalDevice,
    VkPhysicalDeviceMemoryProperties* pMemoryProperties
) {
    PocketLxPhysicalDevice* pd = (PocketLxPhysicalDevice*)physicalDevice;
    if (!pd || !pMemoryProperties) return;
    plx_ensure_pd_mem_props(pd);
    *pMemoryProperties = pd->mem_props;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceMemoryProperties2(
    VkPhysicalDevice physicalDevice,
    VkPhysicalDeviceMemoryProperties2* pMemoryProperties
) {
    if (!pMemoryProperties) return;
    plx_vkGetPhysicalDeviceMemoryProperties(physicalDevice, &pMemoryProperties->memoryProperties);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceQueueFamilyProperties(
    VkPhysicalDevice physicalDevice,
    uint32_t* pQueueFamilyPropertyCount,
    VkQueueFamilyProperties* pQueueFamilyProperties
) {
    PocketLxPhysicalDevice* pd = (PocketLxPhysicalDevice*)physicalDevice;
    if (!pd || !pQueueFamilyPropertyCount) return;
    plx_ensure_pd_qfs(pd);
    if (!pQueueFamilyProperties) {
        *pQueueFamilyPropertyCount = pd->qf_count;
        return;
    }
    uint32_t n = *pQueueFamilyPropertyCount < pd->qf_count ? *pQueueFamilyPropertyCount : pd->qf_count;
    memcpy(pQueueFamilyProperties, pd->qfs, n * sizeof(VkQueueFamilyProperties));
    *pQueueFamilyPropertyCount = n;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceQueueFamilyProperties2(
    VkPhysicalDevice physicalDevice,
    uint32_t* pQueueFamilyPropertyCount,
    VkQueueFamilyProperties2* pQueueFamilyProperties
) {
    if (!pQueueFamilyProperties) {
        plx_vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, pQueueFamilyPropertyCount, NULL);
        return;
    }
    uint32_t n = *pQueueFamilyPropertyCount;
    if (n > 8) n = 8;
    VkQueueFamilyProperties raw[8];
    plx_vkGetPhysicalDeviceQueueFamilyProperties(physicalDevice, &n, raw);
    for (uint32_t i = 0; i < n; ++i) {
        pQueueFamilyProperties[i].queueFamilyProperties = raw[i];
    }
    *pQueueFamilyPropertyCount = n;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceFormatProperties(
    VkPhysicalDevice physicalDevice,
    VkFormat format,
    VkFormatProperties* pFormatProperties
) {
    (void)physicalDevice;
    if (!pFormatProperties) return;
    uint32_t fmt = (uint32_t)format;
    uint32_t rb = 0;
    if (plx_gpu_rpc(OP_GET_PHYSDEV_FORMAT_PROPS, &fmt, sizeof(fmt),
                    pFormatProperties, sizeof(*pFormatProperties), &rb) != VK_SUCCESS ||
        rb < sizeof(*pFormatProperties)) {
        memset(pFormatProperties, 0, sizeof(*pFormatProperties));
    }
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceFormatProperties2(
    VkPhysicalDevice physicalDevice,
    VkFormat format,
    VkFormatProperties2* pFormatProperties
) {
    if (!pFormatProperties) return;
    plx_vkGetPhysicalDeviceFormatProperties(physicalDevice, format, &pFormatProperties->formatProperties);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetPhysicalDeviceImageFormatProperties(
    VkPhysicalDevice physicalDevice,
    VkFormat format,
    VkImageType type,
    VkImageTiling tiling,
    VkImageUsageFlags usage,
    VkImageCreateFlags flags,
    VkImageFormatProperties* pImageFormatProperties
) {
    (void)physicalDevice;
    if (!pImageFormatProperties) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t req[5] = { (uint32_t)format, (uint32_t)type, (uint32_t)tiling, (uint32_t)usage, (uint32_t)flags };
    uint32_t rb = 0;
    return plx_gpu_rpc(OP_GET_PHYSDEV_IMAGE_FORMAT_PROPS, req, sizeof(req),
                       pImageFormatProperties, sizeof(*pImageFormatProperties), &rb);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetPhysicalDeviceImageFormatProperties2(
    VkPhysicalDevice physicalDevice,
    const VkPhysicalDeviceImageFormatInfo2* pImageFormatInfo,
    VkImageFormatProperties2* pImageFormatProperties
) {
    if (!pImageFormatInfo || !pImageFormatProperties) return VK_ERROR_OUT_OF_HOST_MEMORY;
    return plx_vkGetPhysicalDeviceImageFormatProperties(
        physicalDevice,
        pImageFormatInfo->format,
        pImageFormatInfo->type,
        pImageFormatInfo->tiling,
        pImageFormatInfo->usage,
        pImageFormatInfo->flags,
        &pImageFormatProperties->imageFormatProperties);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceSparseImageFormatProperties(
    VkPhysicalDevice physicalDevice,
    VkFormat format,
    VkImageType type,
    VkSampleCountFlagBits samples,
    VkImageUsageFlags usage,
    VkImageTiling tiling,
    uint32_t* pPropertyCount,
    VkSparseImageFormatProperties* pProperties
) {
    (void)physicalDevice; (void)format; (void)type; (void)samples; (void)usage; (void)tiling; (void)pProperties;
    *pPropertyCount = 0;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceSparseImageFormatProperties2(
    VkPhysicalDevice physicalDevice,
    const VkPhysicalDeviceSparseImageFormatInfo2* pFormatInfo,
    uint32_t* pPropertyCount,
    VkSparseImageFormatProperties2* pProperties
) {
    (void)physicalDevice; (void)pFormatInfo; (void)pProperties;
    *pPropertyCount = 0;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceExternalBufferProperties(
    VkPhysicalDevice physicalDevice,
    const VkPhysicalDeviceExternalBufferInfo* pExternalBufferInfo,
    VkExternalBufferProperties* pExternalBufferProperties
) {
    (void)physicalDevice; (void)pExternalBufferInfo;
    if (!pExternalBufferProperties) return;
    pExternalBufferProperties->externalMemoryProperties.externalMemoryFeatures =
        VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT | VK_EXTERNAL_MEMORY_FEATURE_IMPORTABLE_BIT;
    pExternalBufferProperties->externalMemoryProperties.exportFromImportedHandleTypes =
        VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
    pExternalBufferProperties->externalMemoryProperties.compatibleHandleTypes =
        VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_FD_BIT;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceExternalSemaphoreProperties(
    VkPhysicalDevice physicalDevice,
    const VkPhysicalDeviceExternalSemaphoreInfo* pExternalSemaphoreInfo,
    VkExternalSemaphoreProperties* pExternalSemaphoreProperties
) {
    (void)physicalDevice; (void)pExternalSemaphoreInfo;
    if (!pExternalSemaphoreProperties) return;
    memset(&pExternalSemaphoreProperties->externalSemaphoreFeatures, 0, sizeof(VkExternalSemaphoreProperties) - offsetof(VkExternalSemaphoreProperties, externalSemaphoreFeatures));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetPhysicalDeviceExternalFenceProperties(
    VkPhysicalDevice physicalDevice,
    const VkPhysicalDeviceExternalFenceInfo* pExternalFenceInfo,
    VkExternalFenceProperties* pExternalFenceProperties
) {
    (void)physicalDevice; (void)pExternalFenceInfo;
    if (!pExternalFenceProperties) return;
    memset(&pExternalFenceProperties->externalFenceFeatures, 0, sizeof(VkExternalFenceProperties) - offsetof(VkExternalFenceProperties, externalFenceFeatures));
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkEnumerateDeviceExtensionProperties(
    VkPhysicalDevice physicalDevice,
    const char* pLayerName,
    uint32_t* pPropertyCount,
    VkExtensionProperties* pProperties
) {
    if (pLayerName) return VK_ERROR_LAYER_NOT_PRESENT;
    PocketLxPhysicalDevice* pd = (PocketLxPhysicalDevice*)physicalDevice;
    if (!pd || !pPropertyCount) return VK_ERROR_INITIALIZATION_FAILED;
    plx_ensure_pd_exts(pd);

    if (!pProperties) {
        *pPropertyCount = pd->ext_count;
        return VK_SUCCESS;
    }
    uint32_t n = *pPropertyCount < pd->ext_count ? *pPropertyCount : pd->ext_count;
    memcpy(pProperties, pd->exts, n * sizeof(VkExtensionProperties));
    *pPropertyCount = n;
    return (n < pd->ext_count) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkEnumerateDeviceLayerProperties(
    VkPhysicalDevice physicalDevice,
    uint32_t* pPropertyCount,
    VkLayerProperties* pProperties
) {
    (void)physicalDevice; (void)pProperties;
    *pPropertyCount = 0;
    return VK_SUCCESS;
}

/* =========================================================================
 * Device & Queue Lifecycle
 * ========================================================================= */
static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateDevice(
    VkPhysicalDevice physicalDevice,
    const VkDeviceCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkDevice* pDevice
) {
    (void)pAllocator;
    PocketLxPhysicalDevice* pd = (PocketLxPhysicalDevice*)physicalDevice;
    if (!pd || !pCreateInfo || !pDevice) return VK_ERROR_INITIALIZATION_FAILED;

    PocketLxDevice* dev = (PocketLxDevice*)calloc(1, sizeof(PocketLxDevice));
    if (!dev) return VK_ERROR_OUT_OF_HOST_MEMORY;
    set_loader_magic_value(dev);
    dev->phys_dev = pd;
    pthread_mutex_init(&dev->mem_mutex, NULL);

    uint64_t devH = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_DEVICE, NULL, 0, &devH, sizeof(devH), &rb);
    if (res != VK_SUCCESS) {
        pthread_mutex_destroy(&dev->mem_mutex);
        free(dev);
        return res;
    }
    dev->handle_id = devH;

    dev->queue_count = pCreateInfo->queueCreateInfoCount ? pCreateInfo->queueCreateInfoCount : 1u;
    if (dev->queue_count > 8) dev->queue_count = 8;
    for (uint32_t i = 0; i < dev->queue_count; ++i) {
        uint64_t qH = 0;
        uint32_t qrb = 0;
        plx_gpu_rpc(OP_GET_DEVICE_QUEUE, NULL, 0, &qH, sizeof(qH), &qrb);
        set_loader_magic_value(&dev->queues[i]);
        dev->queues[i].device = dev;
        dev->queues[i].family_index = pCreateInfo->pQueueCreateInfos ? pCreateInfo->pQueueCreateInfos[i].queueFamilyIndex : 0u;
        dev->queues[i].queue_index = 0;
        dev->queues[i].handle_id = qH ? qH : 1u;
    }

    *pDevice = (VkDevice)dev;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyDevice(
    VkDevice device,
    const VkAllocationCallbacks* pAllocator
) {
    (void)pAllocator;
    PocketLxDevice* dev = (PocketLxDevice*)device;
    if (!dev) return;

    plx_gpu_rpc(OP_DESTROY_DEVICE, NULL, 0, NULL, 0, NULL);

    pthread_mutex_lock(&dev->mem_mutex);
    PocketLxMemory* m = dev->mem_head;
    while (m) {
        PocketLxMemory* next = m->next;
        if (m->mapped_ptr && m->mapped_ptr != MAP_FAILED) munmap(m->mapped_ptr, (size_t)m->size);
        if (m->memfd >= 0) close(m->memfd);
        free(m);
        m = next;
    }
    dev->mem_head = NULL;
    pthread_mutex_unlock(&dev->mem_mutex);
    pthread_mutex_destroy(&dev->mem_mutex);
    free(dev);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetDeviceQueue(
    VkDevice device,
    uint32_t queueFamilyIndex,
    uint32_t queueIndex,
    VkQueue* pQueue
) {
    PocketLxDevice* dev = (PocketLxDevice*)device;
    if (!dev || !pQueue) return;
    (void)queueIndex;
    for (uint32_t i = 0; i < dev->queue_count; ++i) {
        if (dev->queues[i].family_index == queueFamilyIndex) {
            *pQueue = (VkQueue)&dev->queues[i];
            return;
        }
    }
    *pQueue = (VkQueue)&dev->queues[0];
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetDeviceQueue2(
    VkDevice device,
    const VkDeviceQueueInfo2* pQueueInfo,
    VkQueue* pQueue
) {
    if (!pQueueInfo) return;
    plx_vkGetDeviceQueue(device, pQueueInfo->queueFamilyIndex, pQueueInfo->queueIndex, pQueue);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkDeviceWaitIdle(VkDevice device) {
    (void)device;
    return plx_gpu_rpc(OP_DEVICE_WAIT_IDLE, NULL, 0, NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkQueueWaitIdle(VkQueue queue) {
    (void)queue;
    return plx_gpu_rpc(OP_QUEUE_WAIT_IDLE, NULL, 0, NULL, 0, NULL);
}

/* =========================================================================
 * Device Memory (memfd-backed HOST_VISIBLE + HOST_COHERENT Sync)
 * ========================================================================= */
static VKAPI_ATTR VkResult VKAPI_CALL plx_vkAllocateMemory(
    VkDevice device,
    const VkMemoryAllocateInfo* pAllocateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkDeviceMemory* pMemory
) {
    (void)pAllocator;
    PocketLxDevice* dev = (PocketLxDevice*)device;
    if (!dev || !pAllocateInfo || !pMemory) return VK_ERROR_OUT_OF_HOST_MEMORY;

    PocketLxMemory* mem = (PocketLxMemory*)calloc(1, sizeof(PocketLxMemory));
    if (!mem) return VK_ERROR_OUT_OF_HOST_MEMORY;
    mem->size = pAllocateInfo->allocationSize ? pAllocateInfo->allocationSize : 4096ULL;
    mem->memory_type_index = pAllocateInfo->memoryTypeIndex;
    mem->memfd = -1;

    plx_ensure_pd_mem_props(dev->phys_dev);
    uint32_t prop_flags = 0;
    if (pAllocateInfo->memoryTypeIndex < dev->phys_dev->mem_props.memoryTypeCount) {
        prop_flags = dev->phys_dev->mem_props.memoryTypes[pAllocateInfo->memoryTypeIndex].propertyFlags;
    }
    mem->is_host_visible = (prop_flags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0;

    if (mem->is_host_visible) {
        mem->memfd = plx_memfd_create("pocketlx_vram", MFD_CLOEXEC);
        if (mem->memfd < 0 || ftruncate(mem->memfd, (off_t)mem->size) != 0) {
            if (mem->memfd >= 0) close(mem->memfd);
            free(mem);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
    }

    GpuAllocMemoryReq req = {
        .device_handle = dev->handle_id,
        .allocation_size = mem->size,
        .memory_type_index = mem->memory_type_index,
        .has_memfd = mem->is_host_visible ? 1u : 0u,
        .memfd_size = mem->is_host_visible ? mem->size : 0ULL,
    };
    GpuAllocMemoryResp resp;
    memset(&resp, 0, sizeof(resp));
    uint32_t rb = 0;
    int fds[1] = { mem->memfd };
    VkResult res = plx_gpu_rpc_ex(
        OP_ALLOC_MEMORY,
        &req,
        sizeof(req),
        mem->is_host_visible ? fds : NULL,
        mem->is_host_visible ? 1 : 0,
        &resp,
        sizeof(resp),
        &rb);
    if (res != VK_SUCCESS || resp.memory_handle == 0) {
        if (mem->memfd >= 0) close(mem->memfd);
        free(mem);
        return (res != VK_SUCCESS) ? res : VK_ERROR_OUT_OF_DEVICE_MEMORY;
    }
    mem->handle_id = resp.memory_handle;

    pthread_mutex_lock(&dev->mem_mutex);
    mem->next = dev->mem_head;
    if (dev->mem_head) dev->mem_head->prev = mem;
    dev->mem_head = mem;
    pthread_mutex_unlock(&dev->mem_mutex);

    *pMemory = (VkDeviceMemory)(uintptr_t)mem;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkFreeMemory(
    VkDevice device,
    VkDeviceMemory memory,
    const VkAllocationCallbacks* pAllocator
) {
    (void)pAllocator;
    PocketLxDevice* dev = (PocketLxDevice*)device;
    PocketLxMemory* mem = (PocketLxMemory*)(uintptr_t)memory;
    if (!dev || !mem) return;

    uint64_t mh = mem->handle_id;
    plx_gpu_rpc(OP_FREE_MEMORY, &mh, sizeof(mh), NULL, 0, NULL);

    pthread_mutex_lock(&dev->mem_mutex);
    if (mem->prev) mem->prev->next = mem->next;
    else if (dev->mem_head == mem) dev->mem_head = mem->next;
    if (mem->next) mem->next->prev = mem->prev;
    pthread_mutex_unlock(&dev->mem_mutex);

    if (mem->mapped_ptr && mem->mapped_ptr != MAP_FAILED) {
        munmap(mem->mapped_ptr, (size_t)mem->size);
    }
    if (mem->memfd >= 0) close(mem->memfd);
    free(mem);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkMapMemory(
    VkDevice device,
    VkDeviceMemory memory,
    VkDeviceSize offset,
    VkDeviceSize size,
    VkMemoryMapFlags flags,
    void** ppData
) {
    (void)flags;
    PocketLxDevice* dev = (PocketLxDevice*)device;
    PocketLxMemory* mem = (PocketLxMemory*)(uintptr_t)memory;
    if (!dev || !mem || !ppData || !mem->is_host_visible || mem->memfd < 0) {
        return VK_ERROR_MEMORY_MAP_FAILED;
    }

    VkDeviceSize map_size = (size == VK_WHOLE_SIZE) ? (mem->size - offset) : size;
    if (offset > mem->size || offset + map_size > mem->size) {
        return VK_ERROR_MEMORY_MAP_FAILED;
    }

    pthread_mutex_lock(&dev->mem_mutex);
    if (!mem->mapped_ptr) {
        void* p = mmap(NULL, (size_t)mem->size, PROT_READ | PROT_WRITE, MAP_SHARED, mem->memfd, 0);
        if (p == MAP_FAILED) {
            pthread_mutex_unlock(&dev->mem_mutex);
            return VK_ERROR_MEMORY_MAP_FAILED;
        }
        mem->mapped_ptr = p;
    }
    mem->mapped_offset = offset;
    mem->mapped_size = map_size;
    mem->is_mapped = true;
    *ppData = (uint8_t*)mem->mapped_ptr + offset;
    pthread_mutex_unlock(&dev->mem_mutex);
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkUnmapMemory(VkDevice device, VkDeviceMemory memory) {
    PocketLxDevice* dev = (PocketLxDevice*)device;
    PocketLxMemory* mem = (PocketLxMemory*)(uintptr_t)memory;
    if (!dev || !mem) return;

    uint64_t mh = mem->handle_id, off = 0, sz = 0;
    bool need_flush = false;
    pthread_mutex_lock(&dev->mem_mutex);
    if (mem->is_mapped && mem->is_host_visible && mem->mapped_size > 0) {
        off = mem->mapped_offset;
        sz = mem->mapped_size;
        need_flush = true;
    }
    mem->is_mapped = false;
    if (mem->mapped_ptr && mem->mapped_ptr != MAP_FAILED) {
        munmap(mem->mapped_ptr, (size_t)mem->size);
        mem->mapped_ptr = NULL;
    }
    pthread_mutex_unlock(&dev->mem_mutex);

    if (need_flush) {
        uint8_t buf[sizeof(uint32_t) + sizeof(GpuMemRange)];
        uint32_t cnt = 1;
        GpuMemRange rng = { .memory_handle = mh, .offset = off, .size = sz };
        memcpy(buf, &cnt, sizeof(cnt));
        memcpy(buf + sizeof(cnt), &rng, sizeof(rng));
        plx_gpu_rpc(OP_FLUSH_MEM_RANGES, buf, sizeof(buf), NULL, 0, NULL);
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkFlushMappedMemoryRanges(
    VkDevice device,
    uint32_t memoryRangeCount,
    const VkMappedMemoryRange* pMemoryRanges
) {
    (void)device;
    if (!pMemoryRanges || memoryRangeCount == 0) return VK_SUCCESS;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &memoryRangeCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < memoryRangeCount; ++i) {
        PocketLxMemory* mem = (PocketLxMemory*)(uintptr_t)pMemoryRanges[i].memory;
        GpuMemRange rng = {
            .memory_handle = mem ? mem->handle_id : 0ULL,
            .offset = pMemoryRanges[i].offset,
            .size = pMemoryRanges[i].size,
        };
        plx_bb_append(&bb, &rng, sizeof(rng));
    }
    VkResult res = plx_gpu_rpc(OP_FLUSH_MEM_RANGES, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
    return res;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkInvalidateMappedMemoryRanges(
    VkDevice device,
    uint32_t memoryRangeCount,
    const VkMappedMemoryRange* pMemoryRanges
) {
    (void)device;
    if (!pMemoryRanges || memoryRangeCount == 0) return VK_SUCCESS;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &memoryRangeCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < memoryRangeCount; ++i) {
        PocketLxMemory* mem = (PocketLxMemory*)(uintptr_t)pMemoryRanges[i].memory;
        GpuMemRange rng = {
            .memory_handle = mem ? mem->handle_id : 0ULL,
            .offset = pMemoryRanges[i].offset,
            .size = pMemoryRanges[i].size,
        };
        plx_bb_append(&bb, &rng, sizeof(rng));
    }
    VkResult res = plx_gpu_rpc(OP_INVALIDATE_MEM_RANGES, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
    return res;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetDeviceMemoryCommitment(
    VkDevice device,
    VkDeviceMemory memory,
    VkDeviceSize* pCommittedMemoryInBytes
) {
    (void)device;
    PocketLxMemory* mem = (PocketLxMemory*)(uintptr_t)memory;
    if (pCommittedMemoryInBytes) *pCommittedMemoryInBytes = mem ? mem->size : 0;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetMemoryFdKHR(
    VkDevice device,
    const VkMemoryGetFdInfoKHR* pGetFdInfo,
    int* pFd
) {
    (void)device;
    if (!pGetFdInfo || !pFd) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    PocketLxMemory* mem = (PocketLxMemory*)(uintptr_t)pGetFdInfo->memory;
    if (!mem || mem->memfd < 0) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    *pFd = fcntl(mem->memfd, F_DUPFD_CLOEXEC, 0);
    return (*pFd >= 0) ? VK_SUCCESS : VK_ERROR_TOO_MANY_OBJECTS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetMemoryFdPropertiesKHR(
    VkDevice device,
    VkExternalMemoryHandleTypeFlagBits handleType,
    int fd,
    VkMemoryFdPropertiesKHR* pMemoryFdProperties
) {
    (void)device; (void)handleType; (void)fd;
    if (!pMemoryFdProperties) return VK_ERROR_INVALID_EXTERNAL_HANDLE;
    pMemoryFdProperties->memoryTypeBits = 0x3u;
    return VK_SUCCESS;
}

/* =========================================================================
 * Buffers, Images, Views & Samplers
 * ========================================================================= */
static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateBuffer(
    VkDevice device,
    const VkBufferCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkBuffer* pBuffer
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pBuffer) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    uint32_t flags = pCreateInfo->flags;
    uint64_t size = pCreateInfo->size;
    uint32_t usage = pCreateInfo->usage;
    uint32_t sharing = (uint32_t)pCreateInfo->sharingMode;
    plx_bb_append(&bb, &flags, sizeof(flags));
    plx_bb_append(&bb, &size, sizeof(size));
    plx_bb_append(&bb, &usage, sizeof(usage));
    plx_bb_append(&bb, &sharing, sizeof(sharing));
    uint64_t bh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_BUFFER, bb.data, (uint32_t)bb.size, &bh, sizeof(bh), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pBuffer = (VkBuffer)(uintptr_t)bh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyBuffer(
    VkDevice device,
    VkBuffer buffer,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (buffer == VK_NULL_HANDLE) return;
    uint64_t bh = (uint64_t)(uintptr_t)buffer;
    plx_gpu_rpc(OP_DESTROY_BUFFER, &bh, sizeof(bh), NULL, 0, NULL);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetBufferMemoryRequirements(
    VkDevice device,
    VkBuffer buffer,
    VkMemoryRequirements* pMemoryRequirements
) {
    (void)device;
    if (!pMemoryRequirements) return;
    uint64_t bh = (uint64_t)(uintptr_t)buffer;
    uint32_t rb = 0;
    if (plx_gpu_rpc(OP_GET_BUFFER_MEM_REQS, &bh, sizeof(bh),
                    pMemoryRequirements, sizeof(*pMemoryRequirements), &rb) != VK_SUCCESS ||
        rb < sizeof(*pMemoryRequirements)) {
        pMemoryRequirements->size = 4096;
        pMemoryRequirements->alignment = 64;
        pMemoryRequirements->memoryTypeBits = 0x3u;
    }
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetBufferMemoryRequirements2(
    VkDevice device,
    const VkBufferMemoryRequirementsInfo2* pInfo,
    VkMemoryRequirements2* pMemoryRequirements
) {
    if (!pInfo || !pMemoryRequirements) return;
    plx_vkGetBufferMemoryRequirements(device, pInfo->buffer, &pMemoryRequirements->memoryRequirements);
    for (VkBaseOutStructure* cur = (VkBaseOutStructure*)pMemoryRequirements->pNext; cur != NULL; cur = cur->pNext) {
        if (cur->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS) {
            VkMemoryDedicatedRequirements* dr = (VkMemoryDedicatedRequirements*)cur;
            dr->prefersDedicatedAllocation = VK_FALSE;
            dr->requiresDedicatedAllocation = VK_FALSE;
        }
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkBindBufferMemory(
    VkDevice device,
    VkBuffer buffer,
    VkDeviceMemory memory,
    VkDeviceSize memoryOffset
) {
    (void)device;
    PocketLxMemory* mem = (PocketLxMemory*)(uintptr_t)memory;
    if (!mem) return VK_ERROR_OUT_OF_DEVICE_MEMORY;
    uint64_t req[3] = { (uint64_t)(uintptr_t)buffer, mem->handle_id, memoryOffset };
    return plx_gpu_rpc(OP_BIND_BUFFER_MEMORY, req, sizeof(req), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkBindBufferMemory2(
    VkDevice device,
    uint32_t bindInfoCount,
    const VkBindBufferMemoryInfo* pBindInfos
) {
    for (uint32_t i = 0; i < bindInfoCount; ++i) {
        VkResult res = plx_vkBindBufferMemory(device, pBindInfos[i].buffer, pBindInfos[i].memory, pBindInfos[i].memoryOffset);
        if (res != VK_SUCCESS) return res;
    }
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateBufferView(
    VkDevice device,
    const VkBufferViewCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkBufferView* pView
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pView) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    uint64_t bh = (uint64_t)(uintptr_t)pCreateInfo->buffer;
    uint32_t flags = pCreateInfo->flags;
    uint32_t fmt = (uint32_t)pCreateInfo->format;
    uint64_t off = pCreateInfo->offset;
    uint64_t rng = pCreateInfo->range;
    plx_bb_append(&bb, &bh, sizeof(bh));
    plx_bb_append(&bb, &flags, sizeof(flags));
    plx_bb_append(&bb, &fmt, sizeof(fmt));
    plx_bb_append(&bb, &off, sizeof(off));
    plx_bb_append(&bb, &rng, sizeof(rng));
    uint64_t bvh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_BUFFER_VIEW, bb.data, (uint32_t)bb.size, &bvh, sizeof(bvh), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pView = (VkBufferView)(uintptr_t)bvh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyBufferView(
    VkDevice device,
    VkBufferView bufferView,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (bufferView == VK_NULL_HANDLE) return;
    uint64_t bvh = (uint64_t)(uintptr_t)bufferView;
    plx_gpu_rpc(OP_DESTROY_BUFFER_VIEW, &bvh, sizeof(bvh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateImage(
    VkDevice device,
    const VkImageCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkImage* pImage
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pImage) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &pCreateInfo->flags, sizeof(pCreateInfo->flags));
    plx_bb_append(&bb, &pCreateInfo->imageType, sizeof(pCreateInfo->imageType));
    plx_bb_append(&bb, &pCreateInfo->format, sizeof(pCreateInfo->format));
    plx_bb_append(&bb, &pCreateInfo->extent, sizeof(pCreateInfo->extent));
    plx_bb_append(&bb, &pCreateInfo->mipLevels, sizeof(pCreateInfo->mipLevels));
    plx_bb_append(&bb, &pCreateInfo->arrayLayers, sizeof(pCreateInfo->arrayLayers));
    plx_bb_append(&bb, &pCreateInfo->samples, sizeof(pCreateInfo->samples));
    plx_bb_append(&bb, &pCreateInfo->tiling, sizeof(pCreateInfo->tiling));
    plx_bb_append(&bb, &pCreateInfo->usage, sizeof(pCreateInfo->usage));
    plx_bb_append(&bb, &pCreateInfo->sharingMode, sizeof(pCreateInfo->sharingMode));
    plx_bb_append(&bb, &pCreateInfo->initialLayout, sizeof(pCreateInfo->initialLayout));
    uint64_t ih = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_IMAGE, bb.data, (uint32_t)bb.size, &ih, sizeof(ih), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pImage = (VkImage)(uintptr_t)ih;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyImage(
    VkDevice device,
    VkImage image,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (image == VK_NULL_HANDLE) return;
    uint64_t ih = (uint64_t)(uintptr_t)image;
    plx_gpu_rpc(OP_DESTROY_IMAGE, &ih, sizeof(ih), NULL, 0, NULL);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetImageMemoryRequirements(
    VkDevice device,
    VkImage image,
    VkMemoryRequirements* pMemoryRequirements
) {
    (void)device;
    if (!pMemoryRequirements) return;
    uint64_t ih = (uint64_t)(uintptr_t)image;
    uint32_t rb = 0;
    if (plx_gpu_rpc(OP_GET_IMAGE_MEM_REQS, &ih, sizeof(ih),
                    pMemoryRequirements, sizeof(*pMemoryRequirements), &rb) != VK_SUCCESS ||
        rb < sizeof(*pMemoryRequirements)) {
        pMemoryRequirements->size = 4096;
        pMemoryRequirements->alignment = 4096;
        pMemoryRequirements->memoryTypeBits = 0x3u;
    }
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetImageMemoryRequirements2(
    VkDevice device,
    const VkImageMemoryRequirementsInfo2* pInfo,
    VkMemoryRequirements2* pMemoryRequirements
) {
    if (!pInfo || !pMemoryRequirements) return;
    plx_vkGetImageMemoryRequirements(device, pInfo->image, &pMemoryRequirements->memoryRequirements);
    for (VkBaseOutStructure* cur = (VkBaseOutStructure*)pMemoryRequirements->pNext; cur != NULL; cur = cur->pNext) {
        if (cur->sType == VK_STRUCTURE_TYPE_MEMORY_DEDICATED_REQUIREMENTS) {
            VkMemoryDedicatedRequirements* dr = (VkMemoryDedicatedRequirements*)cur;
            dr->prefersDedicatedAllocation = VK_FALSE;
            dr->requiresDedicatedAllocation = VK_FALSE;
        }
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkBindImageMemory(
    VkDevice device,
    VkImage image,
    VkDeviceMemory memory,
    VkDeviceSize memoryOffset
) {
    (void)device;
    PocketLxMemory* mem = (PocketLxMemory*)(uintptr_t)memory;
    if (!mem) return VK_ERROR_OUT_OF_DEVICE_MEMORY;
    uint64_t req[3] = { (uint64_t)(uintptr_t)image, mem->handle_id, memoryOffset };
    return plx_gpu_rpc(OP_BIND_IMAGE_MEMORY, req, sizeof(req), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkBindImageMemory2(
    VkDevice device,
    uint32_t bindInfoCount,
    const VkBindImageMemoryInfo* pBindInfos
) {
    for (uint32_t i = 0; i < bindInfoCount; ++i) {
        VkResult res = plx_vkBindImageMemory(device, pBindInfos[i].image, pBindInfos[i].memory, pBindInfos[i].memoryOffset);
        if (res != VK_SUCCESS) return res;
    }
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetImageSubresourceLayout(
    VkDevice device,
    VkImage image,
    const VkImageSubresource* pSubresource,
    VkSubresourceLayout* pLayout
) {
    (void)device;
    if (!pSubresource || !pLayout) return;
    PlxByteBuf bb = { 0 };
    uint64_t ih = (uint64_t)(uintptr_t)image;
    plx_bb_append(&bb, &ih, sizeof(ih));
    plx_bb_append(&bb, pSubresource, sizeof(*pSubresource));
    uint32_t rb = 0;
    if (plx_gpu_rpc(OP_GET_IMAGE_SUBRESOURCE_LAYOUT, bb.data, (uint32_t)bb.size,
                    pLayout, sizeof(*pLayout), &rb) != VK_SUCCESS ||
        rb < sizeof(*pLayout)) {
        memset(pLayout, 0, sizeof(*pLayout));
    }
    free(bb.data);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateImageView(
    VkDevice device,
    const VkImageViewCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkImageView* pView
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pView) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    uint64_t ih = (uint64_t)(uintptr_t)pCreateInfo->image;
    plx_bb_append(&bb, &ih, sizeof(ih));
    plx_bb_append(&bb, &pCreateInfo->flags, sizeof(pCreateInfo->flags));
    plx_bb_append(&bb, &pCreateInfo->viewType, sizeof(pCreateInfo->viewType));
    plx_bb_append(&bb, &pCreateInfo->format, sizeof(pCreateInfo->format));
    plx_bb_append(&bb, &pCreateInfo->components, sizeof(pCreateInfo->components));
    plx_bb_append(&bb, &pCreateInfo->subresourceRange, sizeof(pCreateInfo->subresourceRange));
    uint64_t ivh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_IMAGE_VIEW, bb.data, (uint32_t)bb.size, &ivh, sizeof(ivh), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pView = (VkImageView)(uintptr_t)ivh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyImageView(
    VkDevice device,
    VkImageView imageView,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (imageView == VK_NULL_HANDLE) return;
    uint64_t ivh = (uint64_t)(uintptr_t)imageView;
    plx_gpu_rpc(OP_DESTROY_IMAGE_VIEW, &ivh, sizeof(ivh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateSampler(
    VkDevice device,
    const VkSamplerCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkSampler* pSampler
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pSampler) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &pCreateInfo->flags, sizeof(pCreateInfo->flags));
    plx_bb_append(&bb, &pCreateInfo->magFilter, sizeof(pCreateInfo->magFilter));
    plx_bb_append(&bb, &pCreateInfo->minFilter, sizeof(pCreateInfo->minFilter));
    plx_bb_append(&bb, &pCreateInfo->mipmapMode, sizeof(pCreateInfo->mipmapMode));
    plx_bb_append(&bb, &pCreateInfo->addressModeU, sizeof(pCreateInfo->addressModeU));
    plx_bb_append(&bb, &pCreateInfo->addressModeV, sizeof(pCreateInfo->addressModeV));
    plx_bb_append(&bb, &pCreateInfo->addressModeW, sizeof(pCreateInfo->addressModeW));
    plx_bb_append(&bb, &pCreateInfo->mipLodBias, sizeof(pCreateInfo->mipLodBias));
    plx_bb_append(&bb, &pCreateInfo->anisotropyEnable, sizeof(pCreateInfo->anisotropyEnable));
    plx_bb_append(&bb, &pCreateInfo->maxAnisotropy, sizeof(pCreateInfo->maxAnisotropy));
    plx_bb_append(&bb, &pCreateInfo->compareEnable, sizeof(pCreateInfo->compareEnable));
    plx_bb_append(&bb, &pCreateInfo->compareOp, sizeof(pCreateInfo->compareOp));
    plx_bb_append(&bb, &pCreateInfo->minLod, sizeof(pCreateInfo->minLod));
    plx_bb_append(&bb, &pCreateInfo->maxLod, sizeof(pCreateInfo->maxLod));
    plx_bb_append(&bb, &pCreateInfo->borderColor, sizeof(pCreateInfo->borderColor));
    plx_bb_append(&bb, &pCreateInfo->unnormalizedCoordinates, sizeof(pCreateInfo->unnormalizedCoordinates));
    uint64_t sh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_SAMPLER, bb.data, (uint32_t)bb.size, &sh, sizeof(sh), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pSampler = (VkSampler)(uintptr_t)sh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroySampler(
    VkDevice device,
    VkSampler sampler,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (sampler == VK_NULL_HANDLE) return;
    uint64_t sh = (uint64_t)(uintptr_t)sampler;
    plx_gpu_rpc(OP_DESTROY_SAMPLER, &sh, sizeof(sh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateSamplerYcbcrConversion(
    VkDevice device,
    const VkSamplerYcbcrConversionCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkSamplerYcbcrConversion* pYcbcrConversion
) {
    (void)device; (void)pCreateInfo; (void)pAllocator;
    if (!pYcbcrConversion) return VK_ERROR_OUT_OF_HOST_MEMORY;
    *pYcbcrConversion = (VkSamplerYcbcrConversion)(uintptr_t)plx_next_nonce();
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroySamplerYcbcrConversion(
    VkDevice device,
    VkSamplerYcbcrConversion ycbcrConversion,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)ycbcrConversion; (void)pAllocator;
}

/* =========================================================================
 * Shaders, RenderPasses, Framebuffers, Descriptors & Pipelines
 * ========================================================================= */
static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateShaderModule(
    VkDevice device,
    const VkShaderModuleCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkShaderModule* pShaderModule
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pShaderModule || pCreateInfo->codeSize == 0) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    uint32_t code_sz = (uint32_t)pCreateInfo->codeSize;
    plx_bb_append(&bb, &code_sz, sizeof(code_sz));
    plx_bb_append(&bb, pCreateInfo->pCode, code_sz);
    uint64_t smh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_SHADER_MODULE, bb.data, (uint32_t)bb.size, &smh, sizeof(smh), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pShaderModule = (VkShaderModule)(uintptr_t)smh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyShaderModule(
    VkDevice device,
    VkShaderModule shaderModule,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (shaderModule == VK_NULL_HANDLE) return;
    uint64_t smh = (uint64_t)(uintptr_t)shaderModule;
    plx_gpu_rpc(OP_DESTROY_SHADER_MODULE, &smh, sizeof(smh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateRenderPass(
    VkDevice device,
    const VkRenderPassCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkRenderPass* pRenderPass
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pRenderPass) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &pCreateInfo->flags, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->attachmentCount, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->subpassCount, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->dependencyCount, sizeof(uint32_t));
    if (pCreateInfo->attachmentCount > 0) {
        plx_bb_append(&bb, pCreateInfo->pAttachments, pCreateInfo->attachmentCount * sizeof(VkAttachmentDescription));
    }
    for (uint32_t i = 0; i < pCreateInfo->subpassCount; ++i) {
        const VkSubpassDescription* sp = &pCreateInfo->pSubpasses[i];
        uint32_t resC = sp->pResolveAttachments ? sp->colorAttachmentCount : 0u;
        uint32_t hasD = sp->pDepthStencilAttachment ? 1u : 0u;
        plx_bb_append(&bb, &sp->flags, sizeof(uint32_t));
        plx_bb_append(&bb, &sp->pipelineBindPoint, sizeof(uint32_t));
        plx_bb_append(&bb, &sp->inputAttachmentCount, sizeof(uint32_t));
        plx_bb_append(&bb, &sp->colorAttachmentCount, sizeof(uint32_t));
        plx_bb_append(&bb, &resC, sizeof(uint32_t));
        plx_bb_append(&bb, &hasD, sizeof(uint32_t));
        plx_bb_append(&bb, &sp->preserveAttachmentCount, sizeof(uint32_t));
        if (sp->inputAttachmentCount > 0)
            plx_bb_append(&bb, sp->pInputAttachments, sp->inputAttachmentCount * sizeof(VkAttachmentReference));
        if (sp->colorAttachmentCount > 0)
            plx_bb_append(&bb, sp->pColorAttachments, sp->colorAttachmentCount * sizeof(VkAttachmentReference));
        if (resC > 0)
            plx_bb_append(&bb, sp->pResolveAttachments, resC * sizeof(VkAttachmentReference));
        if (hasD)
            plx_bb_append(&bb, sp->pDepthStencilAttachment, sizeof(VkAttachmentReference));
        if (sp->preserveAttachmentCount > 0)
            plx_bb_append(&bb, sp->pPreserveAttachments, sp->preserveAttachmentCount * sizeof(uint32_t));
    }
    if (pCreateInfo->dependencyCount > 0) {
        plx_bb_append(&bb, pCreateInfo->pDependencies, pCreateInfo->dependencyCount * sizeof(VkSubpassDependency));
    }
    uint64_t rph = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_RENDER_PASS, bb.data, (uint32_t)bb.size, &rph, sizeof(rph), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pRenderPass = (VkRenderPass)(uintptr_t)rph;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateRenderPass2(
    VkDevice device,
    const VkRenderPassCreateInfo2* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkRenderPass* pRenderPass
) {
    if (!pCreateInfo) return VK_ERROR_OUT_OF_HOST_MEMORY;
    VkAttachmentDescription* atts = pCreateInfo->attachmentCount
        ? (VkAttachmentDescription*)calloc(pCreateInfo->attachmentCount, sizeof(VkAttachmentDescription))
        : NULL;
    for (uint32_t i = 0; i < pCreateInfo->attachmentCount; ++i) {
        atts[i].flags = pCreateInfo->pAttachments[i].flags;
        atts[i].format = pCreateInfo->pAttachments[i].format;
        atts[i].samples = pCreateInfo->pAttachments[i].samples;
        atts[i].loadOp = pCreateInfo->pAttachments[i].loadOp;
        atts[i].storeOp = pCreateInfo->pAttachments[i].storeOp;
        atts[i].stencilLoadOp = pCreateInfo->pAttachments[i].stencilLoadOp;
        atts[i].stencilStoreOp = pCreateInfo->pAttachments[i].stencilStoreOp;
        atts[i].initialLayout = pCreateInfo->pAttachments[i].initialLayout;
        atts[i].finalLayout = pCreateInfo->pAttachments[i].finalLayout;
    }
    VkSubpassDescription* subs = pCreateInfo->subpassCount
        ? (VkSubpassDescription*)calloc(pCreateInfo->subpassCount, sizeof(VkSubpassDescription))
        : NULL;
    VkAttachmentReference** refs_to_free = pCreateInfo->subpassCount
        ? (VkAttachmentReference**)calloc(pCreateInfo->subpassCount * 4, sizeof(VkAttachmentReference*))
        : NULL;
    size_t rf_cnt = 0;
    for (uint32_t i = 0; i < pCreateInfo->subpassCount; ++i) {
        const VkSubpassDescription2* s2 = &pCreateInfo->pSubpasses[i];
        subs[i].flags = s2->flags;
        subs[i].pipelineBindPoint = s2->pipelineBindPoint;
        subs[i].inputAttachmentCount = s2->inputAttachmentCount;
        subs[i].colorAttachmentCount = s2->colorAttachmentCount;
        subs[i].preserveAttachmentCount = s2->preserveAttachmentCount;
        subs[i].pPreserveAttachments = s2->pPreserveAttachments;
        if (s2->inputAttachmentCount > 0) {
            VkAttachmentReference* r = (VkAttachmentReference*)calloc(s2->inputAttachmentCount, sizeof(VkAttachmentReference));
            for (uint32_t j = 0; j < s2->inputAttachmentCount; ++j) {
                r[j].attachment = s2->pInputAttachments[j].attachment;
                r[j].layout = s2->pInputAttachments[j].layout;
            }
            subs[i].pInputAttachments = r;
            refs_to_free[rf_cnt++] = r;
        }
        if (s2->colorAttachmentCount > 0) {
            VkAttachmentReference* r = (VkAttachmentReference*)calloc(s2->colorAttachmentCount, sizeof(VkAttachmentReference));
            for (uint32_t j = 0; j < s2->colorAttachmentCount; ++j) {
                r[j].attachment = s2->pColorAttachments[j].attachment;
                r[j].layout = s2->pColorAttachments[j].layout;
            }
            subs[i].pColorAttachments = r;
            refs_to_free[rf_cnt++] = r;
            if (s2->pResolveAttachments) {
                VkAttachmentReference* rr = (VkAttachmentReference*)calloc(s2->colorAttachmentCount, sizeof(VkAttachmentReference));
                for (uint32_t j = 0; j < s2->colorAttachmentCount; ++j) {
                    rr[j].attachment = s2->pResolveAttachments[j].attachment;
                    rr[j].layout = s2->pResolveAttachments[j].layout;
                }
                subs[i].pResolveAttachments = rr;
                refs_to_free[rf_cnt++] = rr;
            }
        }
        if (s2->pDepthStencilAttachment) {
            VkAttachmentReference* ds = (VkAttachmentReference*)calloc(1, sizeof(VkAttachmentReference));
            ds->attachment = s2->pDepthStencilAttachment->attachment;
            ds->layout = s2->pDepthStencilAttachment->layout;
            subs[i].pDepthStencilAttachment = ds;
            refs_to_free[rf_cnt++] = ds;
        }
    }
    VkSubpassDependency* deps = pCreateInfo->dependencyCount
        ? (VkSubpassDependency*)calloc(pCreateInfo->dependencyCount, sizeof(VkSubpassDependency))
        : NULL;
    for (uint32_t i = 0; i < pCreateInfo->dependencyCount; ++i) {
        deps[i].srcSubpass = pCreateInfo->pDependencies[i].srcSubpass;
        deps[i].dstSubpass = pCreateInfo->pDependencies[i].dstSubpass;
        deps[i].srcStageMask = pCreateInfo->pDependencies[i].srcStageMask;
        deps[i].dstStageMask = pCreateInfo->pDependencies[i].dstStageMask;
        deps[i].srcAccessMask = pCreateInfo->pDependencies[i].srcAccessMask;
        deps[i].dstAccessMask = pCreateInfo->pDependencies[i].dstAccessMask;
        deps[i].dependencyFlags = pCreateInfo->pDependencies[i].dependencyFlags;
    }

    VkRenderPassCreateInfo rp1 = {
        .sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO,
        .flags = pCreateInfo->flags,
        .attachmentCount = pCreateInfo->attachmentCount,
        .pAttachments = atts,
        .subpassCount = pCreateInfo->subpassCount,
        .pSubpasses = subs,
        .dependencyCount = pCreateInfo->dependencyCount,
        .pDependencies = deps,
    };
    VkResult res = plx_vkCreateRenderPass(device, &rp1, pAllocator, pRenderPass);
    for (size_t i = 0; i < rf_cnt; ++i) free(refs_to_free[i]);
    free(refs_to_free);
    free(deps);
    free(subs);
    free(atts);
    return res;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyRenderPass(
    VkDevice device,
    VkRenderPass renderPass,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (renderPass == VK_NULL_HANDLE) return;
    uint64_t rph = (uint64_t)(uintptr_t)renderPass;
    plx_gpu_rpc(OP_DESTROY_RENDER_PASS, &rph, sizeof(rph), NULL, 0, NULL);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetRenderAreaGranularity(
    VkDevice device,
    VkRenderPass renderPass,
    VkExtent2D* pGranularity
) {
    (void)device; (void)renderPass;
    if (pGranularity) *pGranularity = (VkExtent2D){ 1, 1 };
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetRenderingAreaGranularity(
    VkDevice device,
    const VkRenderingAreaInfoKHR* pRenderingAreaInfo,
    VkExtent2D* pGranularity
) {
    (void)device; (void)pRenderingAreaInfo;
    if (pGranularity) *pGranularity = (VkExtent2D){ 1, 1 };
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateFramebuffer(
    VkDevice device,
    const VkFramebufferCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkFramebuffer* pFramebuffer
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pFramebuffer) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    uint64_t rph = (uint64_t)(uintptr_t)pCreateInfo->renderPass;
    plx_bb_append(&bb, &pCreateInfo->flags, sizeof(uint32_t));
    plx_bb_append(&bb, &rph, sizeof(uint64_t));
    plx_bb_append(&bb, &pCreateInfo->attachmentCount, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->width, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->height, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->layers, sizeof(uint32_t));
    if (pCreateInfo->flags & VK_FRAMEBUFFER_CREATE_IMAGELESS_BIT) {
        const VkFramebufferAttachmentsCreateInfo* att_ci = NULL;
        for (const VkBaseInStructure* cur = (const VkBaseInStructure*)pCreateInfo->pNext; cur != NULL; cur = cur->pNext) {
            if (cur->sType == VK_STRUCTURE_TYPE_FRAMEBUFFER_ATTACHMENTS_CREATE_INFO) {
                att_ci = (const VkFramebufferAttachmentsCreateInfo*)cur;
                break;
            }
        }
        uint32_t img_info_cnt = (att_ci && att_ci->pAttachmentImageInfos) ? att_ci->attachmentImageInfoCount : 0u;
        plx_bb_append(&bb, &img_info_cnt, sizeof(uint32_t));
        for (uint32_t i = 0; i < img_info_cnt; ++i) {
            const VkFramebufferAttachmentImageInfo* ii = &att_ci->pAttachmentImageInfos[i];
            uint32_t fmt_cnt = ii->pViewFormats ? ii->viewFormatCount : 0u;
            plx_bb_append(&bb, &ii->flags, sizeof(uint32_t));
            plx_bb_append(&bb, &ii->usage, sizeof(uint32_t));
            plx_bb_append(&bb, &ii->width, sizeof(uint32_t));
            plx_bb_append(&bb, &ii->height, sizeof(uint32_t));
            plx_bb_append(&bb, &ii->layerCount, sizeof(uint32_t));
            plx_bb_append(&bb, &fmt_cnt, sizeof(uint32_t));
            if (fmt_cnt > 0) {
                plx_bb_append(&bb, ii->pViewFormats, fmt_cnt * sizeof(VkFormat));
            }
        }
    } else {
        for (uint32_t i = 0; i < pCreateInfo->attachmentCount; ++i) {
            uint64_t ivh = pCreateInfo->pAttachments ? (uint64_t)(uintptr_t)pCreateInfo->pAttachments[i] : 0ULL;
            plx_bb_append(&bb, &ivh, sizeof(uint64_t));
        }
    }
    uint64_t fbh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_FRAMEBUFFER, bb.data, (uint32_t)bb.size, &fbh, sizeof(fbh), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pFramebuffer = (VkFramebuffer)(uintptr_t)fbh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyFramebuffer(
    VkDevice device,
    VkFramebuffer framebuffer,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (framebuffer == VK_NULL_HANDLE) return;
    uint64_t fbh = (uint64_t)(uintptr_t)framebuffer;
    plx_gpu_rpc(OP_DESTROY_FRAMEBUFFER, &fbh, sizeof(fbh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateDescriptorSetLayout(
    VkDevice device,
    const VkDescriptorSetLayoutCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkDescriptorSetLayout* pSetLayout
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pSetLayout) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &pCreateInfo->flags, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->bindingCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < pCreateInfo->bindingCount; ++i) {
        const VkDescriptorSetLayoutBinding* b = &pCreateInfo->pBindings[i];
        plx_bb_append(&bb, &b->binding, sizeof(uint32_t));
        plx_bb_append(&bb, &b->descriptorType, sizeof(uint32_t));
        plx_bb_append(&bb, &b->descriptorCount, sizeof(uint32_t));
        plx_bb_append(&bb, &b->stageFlags, sizeof(uint32_t));
    }
    uint64_t dslh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_DESCRIPTOR_SET_LAYOUT, bb.data, (uint32_t)bb.size, &dslh, sizeof(dslh), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pSetLayout = (VkDescriptorSetLayout)(uintptr_t)dslh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyDescriptorSetLayout(
    VkDevice device,
    VkDescriptorSetLayout descriptorSetLayout,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (descriptorSetLayout == VK_NULL_HANDLE) return;
    uint64_t dslh = (uint64_t)(uintptr_t)descriptorSetLayout;
    plx_gpu_rpc(OP_DESTROY_DESCRIPTOR_SET_LAYOUT, &dslh, sizeof(dslh), NULL, 0, NULL);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkGetDescriptorSetLayoutSupport(
    VkDevice device,
    const VkDescriptorSetLayoutCreateInfo* pCreateInfo,
    VkDescriptorSetLayoutSupport* pSupport
) {
    (void)device; (void)pCreateInfo;
    if (pSupport) pSupport->supported = VK_TRUE;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreatePipelineLayout(
    VkDevice device,
    const VkPipelineLayoutCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkPipelineLayout* pPipelineLayout
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pPipelineLayout) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &pCreateInfo->flags, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->setLayoutCount, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->pushConstantRangeCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < pCreateInfo->setLayoutCount; ++i) {
        uint64_t sl = (uint64_t)(uintptr_t)pCreateInfo->pSetLayouts[i];
        plx_bb_append(&bb, &sl, sizeof(uint64_t));
    }
    if (pCreateInfo->pushConstantRangeCount > 0) {
        plx_bb_append(&bb, pCreateInfo->pPushConstantRanges,
                      pCreateInfo->pushConstantRangeCount * sizeof(VkPushConstantRange));
    }
    uint64_t plh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_PIPELINE_LAYOUT, bb.data, (uint32_t)bb.size, &plh, sizeof(plh), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pPipelineLayout = (VkPipelineLayout)(uintptr_t)plh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyPipelineLayout(
    VkDevice device,
    VkPipelineLayout pipelineLayout,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (pipelineLayout == VK_NULL_HANDLE) return;
    uint64_t plh = (uint64_t)(uintptr_t)pipelineLayout;
    plx_gpu_rpc(OP_DESTROY_PIPELINE_LAYOUT, &plh, sizeof(plh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateDescriptorPool(
    VkDevice device,
    const VkDescriptorPoolCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkDescriptorPool* pDescriptorPool
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pDescriptorPool) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &pCreateInfo->flags, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->maxSets, sizeof(uint32_t));
    plx_bb_append(&bb, &pCreateInfo->poolSizeCount, sizeof(uint32_t));
    if (pCreateInfo->poolSizeCount > 0) {
        plx_bb_append(&bb, pCreateInfo->pPoolSizes, pCreateInfo->poolSizeCount * sizeof(VkDescriptorPoolSize));
    }
    uint64_t dph = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_DESCRIPTOR_POOL, bb.data, (uint32_t)bb.size, &dph, sizeof(dph), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pDescriptorPool = (VkDescriptorPool)(uintptr_t)dph;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyDescriptorPool(
    VkDevice device,
    VkDescriptorPool descriptorPool,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (descriptorPool == VK_NULL_HANDLE) return;
    uint64_t dph = (uint64_t)(uintptr_t)descriptorPool;
    plx_gpu_rpc(OP_DESTROY_DESCRIPTOR_POOL, &dph, sizeof(dph), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkResetDescriptorPool(
    VkDevice device,
    VkDescriptorPool descriptorPool,
    VkDescriptorPoolResetFlags flags
) {
    (void)device;
    PlxByteBuf bb = { 0 };
    uint64_t dph = (uint64_t)(uintptr_t)descriptorPool;
    plx_bb_append(&bb, &dph, sizeof(dph));
    plx_bb_append(&bb, &flags, sizeof(flags));
    VkResult res = plx_gpu_rpc(OP_RESET_DESCRIPTOR_POOL, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
    return res;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkAllocateDescriptorSets(
    VkDevice device,
    const VkDescriptorSetAllocateInfo* pAllocateInfo,
    VkDescriptorSet* pDescriptorSets
) {
    (void)device;
    if (!pAllocateInfo || !pDescriptorSets || pAllocateInfo->descriptorSetCount == 0) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    uint64_t pool_id = (uint64_t)(uintptr_t)pAllocateInfo->descriptorPool;
    plx_bb_append(&bb, &pool_id, sizeof(uint64_t));
    plx_bb_append(&bb, &pAllocateInfo->descriptorSetCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < pAllocateInfo->descriptorSetCount; ++i) {
        uint64_t lh = (uint64_t)(uintptr_t)pAllocateInfo->pSetLayouts[i];
        plx_bb_append(&bb, &lh, sizeof(uint64_t));
    }
    uint32_t out_cap = pAllocateInfo->descriptorSetCount * (uint32_t)sizeof(uint64_t);
    uint64_t* out_ids = (uint64_t*)calloc(pAllocateInfo->descriptorSetCount, sizeof(uint64_t));
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_ALLOC_DESCRIPTOR_SETS, bb.data, (uint32_t)bb.size, out_ids, out_cap, &rb);
    free(bb.data);
    if (res == VK_SUCCESS) {
        for (uint32_t i = 0; i < pAllocateInfo->descriptorSetCount; ++i) {
            pDescriptorSets[i] = (VkDescriptorSet)(uintptr_t)out_ids[i];
        }
    }
    free(out_ids);
    return res;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkFreeDescriptorSets(
    VkDevice device,
    VkDescriptorPool descriptorPool,
    uint32_t descriptorSetCount,
    const VkDescriptorSet* pDescriptorSets
) {
    (void)device;
    PlxByteBuf bb = { 0 };
    uint64_t pool_id = (uint64_t)(uintptr_t)descriptorPool;
    plx_bb_append(&bb, &pool_id, sizeof(uint64_t));
    plx_bb_append(&bb, &descriptorSetCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < descriptorSetCount; ++i) {
        uint64_t dsh = (uint64_t)(uintptr_t)pDescriptorSets[i];
        plx_bb_append(&bb, &dsh, sizeof(uint64_t));
    }
    VkResult res = plx_gpu_rpc(OP_FREE_DESCRIPTOR_SETS, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
    return res;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkUpdateDescriptorSets(
    VkDevice device,
    uint32_t descriptorWriteCount,
    const VkWriteDescriptorSet* pDescriptorWrites,
    uint32_t descriptorCopyCount,
    const VkCopyDescriptorSet* pDescriptorCopies
) {
    (void)device; (void)descriptorCopyCount; (void)pDescriptorCopies;
    if (descriptorWriteCount == 0 || !pDescriptorWrites) return;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &descriptorWriteCount, sizeof(uint32_t));

    for (uint32_t i = 0; i < descriptorWriteCount; ++i) {
        const VkWriteDescriptorSet* w = &pDescriptorWrites[i];
        uint64_t dst_set = (uint64_t)(uintptr_t)w->dstSet;
        uint32_t kind = 1;
        if (w->pImageInfo &&
            (w->descriptorType == VK_DESCRIPTOR_TYPE_SAMPLER ||
             w->descriptorType == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER ||
             w->descriptorType == VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE ||
             w->descriptorType == VK_DESCRIPTOR_TYPE_STORAGE_IMAGE ||
             w->descriptorType == VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT)) {
            kind = 0;
        } else if (w->pBufferInfo &&
                   (w->descriptorType == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER ||
                    w->descriptorType == VK_DESCRIPTOR_TYPE_STORAGE_BUFFER ||
                    w->descriptorType == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC ||
                    w->descriptorType == VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC)) {
            kind = 1;
        } else {
            kind = 2;
        }

        plx_bb_append(&bb, &dst_set, sizeof(uint64_t));
        plx_bb_append(&bb, &w->dstBinding, sizeof(uint32_t));
        plx_bb_append(&bb, &w->dstArrayElement, sizeof(uint32_t));
        plx_bb_append(&bb, &w->descriptorCount, sizeof(uint32_t));
        plx_bb_append(&bb, &w->descriptorType, sizeof(uint32_t));
        plx_bb_append(&bb, &kind, sizeof(uint32_t));

        if (kind == 0) {
            for (uint32_t j = 0; j < w->descriptorCount; ++j) {
                uint64_t sh = w->pImageInfo ? (uint64_t)(uintptr_t)w->pImageInfo[j].sampler : 0ULL;
                uint64_t ivh = w->pImageInfo ? (uint64_t)(uintptr_t)w->pImageInfo[j].imageView : 0ULL;
                uint32_t lay = w->pImageInfo ? (uint32_t)w->pImageInfo[j].imageLayout : 0u;
                plx_bb_append(&bb, &sh, sizeof(uint64_t));
                plx_bb_append(&bb, &ivh, sizeof(uint64_t));
                plx_bb_append(&bb, &lay, sizeof(uint32_t));
            }
        } else if (kind == 1) {
            for (uint32_t j = 0; j < w->descriptorCount; ++j) {
                uint64_t bh = w->pBufferInfo ? (uint64_t)(uintptr_t)w->pBufferInfo[j].buffer : 0ULL;
                uint64_t off = w->pBufferInfo ? w->pBufferInfo[j].offset : 0ULL;
                uint64_t rng = w->pBufferInfo ? w->pBufferInfo[j].range : 0ULL;
                plx_bb_append(&bb, &bh, sizeof(uint64_t));
                plx_bb_append(&bb, &off, sizeof(uint64_t));
                plx_bb_append(&bb, &rng, sizeof(uint64_t));
            }
        } else {
            for (uint32_t j = 0; j < w->descriptorCount; ++j) {
                uint64_t bvh = w->pTexelBufferView ? (uint64_t)(uintptr_t)w->pTexelBufferView[j] : 0ULL;
                plx_bb_append(&bb, &bvh, sizeof(uint64_t));
            }
        }
    }

    plx_gpu_rpc(OP_UPDATE_DESCRIPTOR_SETS, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
}

typedef struct PocketLxDescriptorUpdateTemplate {
    uint32_t entry_count;
    VkDescriptorUpdateTemplateEntry* entries;
} PocketLxDescriptorUpdateTemplate;

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateDescriptorUpdateTemplate(
    VkDevice device,
    const VkDescriptorUpdateTemplateCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkDescriptorUpdateTemplate* pDescriptorUpdateTemplate
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pDescriptorUpdateTemplate) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PocketLxDescriptorUpdateTemplate* tpl =
        (PocketLxDescriptorUpdateTemplate*)calloc(1, sizeof(PocketLxDescriptorUpdateTemplate));
    if (!tpl) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t cnt = pCreateInfo->pDescriptorUpdateEntries ? pCreateInfo->descriptorUpdateEntryCount : 0u;
    if (cnt > 0) {
        tpl->entries = (VkDescriptorUpdateTemplateEntry*)malloc(cnt * sizeof(VkDescriptorUpdateTemplateEntry));
        if (!tpl->entries) {
            free(tpl);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        memcpy(tpl->entries, pCreateInfo->pDescriptorUpdateEntries,
               cnt * sizeof(VkDescriptorUpdateTemplateEntry));
        tpl->entry_count = cnt;
    }
    *pDescriptorUpdateTemplate = (VkDescriptorUpdateTemplate)(uintptr_t)tpl;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyDescriptorUpdateTemplate(
    VkDevice device,
    VkDescriptorUpdateTemplate descriptorUpdateTemplate,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    PocketLxDescriptorUpdateTemplate* tpl =
        (PocketLxDescriptorUpdateTemplate*)(uintptr_t)descriptorUpdateTemplate;
    if (!tpl) return;
    free(tpl->entries);
    free(tpl);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkUpdateDescriptorSetWithTemplate(
    VkDevice device,
    VkDescriptorSet descriptorSet,
    VkDescriptorUpdateTemplate descriptorUpdateTemplate,
    const void* pData
) {
    PocketLxDescriptorUpdateTemplate* tpl =
        (PocketLxDescriptorUpdateTemplate*)(uintptr_t)descriptorUpdateTemplate;
    if (!tpl || tpl->entry_count == 0 || !tpl->entries || !pData) return;

    const uint8_t* base = (const uint8_t*)pData;
    VkWriteDescriptorSet* writes =
        (VkWriteDescriptorSet*)calloc(tpl->entry_count, sizeof(VkWriteDescriptorSet));
    void** temp_arrays = (void**)calloc(tpl->entry_count, sizeof(void*));
    if (!writes || !temp_arrays) {
        free(writes);
        free(temp_arrays);
        return;
    }

    uint32_t write_count = 0;
    for (uint32_t i = 0; i < tpl->entry_count; ++i) {
        const VkDescriptorUpdateTemplateEntry* e = &tpl->entries[i];
        if (e->descriptorCount == 0) continue;

        VkWriteDescriptorSet* wr = &writes[write_count];
        wr->sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        wr->dstSet = descriptorSet;
        wr->dstBinding = e->dstBinding;
        wr->dstArrayElement = e->dstArrayElement;
        wr->descriptorCount = e->descriptorCount;
        wr->descriptorType = e->descriptorType;

        switch (e->descriptorType) {
            case VK_DESCRIPTOR_TYPE_SAMPLER:
            case VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER:
            case VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE:
            case VK_DESCRIPTOR_TYPE_STORAGE_IMAGE:
            case VK_DESCRIPTOR_TYPE_INPUT_ATTACHMENT: {
                VkDescriptorImageInfo* imgs = (VkDescriptorImageInfo*)calloc(
                    e->descriptorCount, sizeof(VkDescriptorImageInfo));
                if (!imgs) continue;
                size_t stride = e->stride ? e->stride : sizeof(VkDescriptorImageInfo);
                for (uint32_t j = 0; j < e->descriptorCount; ++j) {
                    memcpy(&imgs[j], base + e->offset + (size_t)j * stride,
                           sizeof(VkDescriptorImageInfo));
                }
                wr->pImageInfo = imgs;
                temp_arrays[write_count] = imgs;
                write_count++;
                break;
            }
            case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER:
            case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER:
            case VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC:
            case VK_DESCRIPTOR_TYPE_STORAGE_BUFFER_DYNAMIC: {
                VkDescriptorBufferInfo* bufs = (VkDescriptorBufferInfo*)calloc(
                    e->descriptorCount, sizeof(VkDescriptorBufferInfo));
                if (!bufs) continue;
                size_t stride = e->stride ? e->stride : sizeof(VkDescriptorBufferInfo);
                for (uint32_t j = 0; j < e->descriptorCount; ++j) {
                    memcpy(&bufs[j], base + e->offset + (size_t)j * stride,
                           sizeof(VkDescriptorBufferInfo));
                }
                wr->pBufferInfo = bufs;
                temp_arrays[write_count] = bufs;
                write_count++;
                break;
            }
            case VK_DESCRIPTOR_TYPE_UNIFORM_TEXEL_BUFFER:
            case VK_DESCRIPTOR_TYPE_STORAGE_TEXEL_BUFFER: {
                VkBufferView* bvs = (VkBufferView*)calloc(e->descriptorCount, sizeof(VkBufferView));
                if (!bvs) continue;
                size_t stride = e->stride ? e->stride : sizeof(VkBufferView);
                for (uint32_t j = 0; j < e->descriptorCount; ++j) {
                    memcpy(&bvs[j], base + e->offset + (size_t)j * stride, sizeof(VkBufferView));
                }
                wr->pTexelBufferView = bvs;
                temp_arrays[write_count] = bvs;
                write_count++;
                break;
            }
            default:
                break;
        }
    }

    if (write_count > 0) {
        plx_vkUpdateDescriptorSets(device, write_count, writes, 0, NULL);
    }
    for (uint32_t i = 0; i < write_count; ++i) {
        free(temp_arrays[i]);
    }
    free(temp_arrays);
    free(writes);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreatePipelineCache(
    VkDevice device,
    const VkPipelineCacheCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkPipelineCache* pPipelineCache
) {
    (void)device; (void)pCreateInfo; (void)pAllocator;
    if (!pPipelineCache) return VK_ERROR_OUT_OF_HOST_MEMORY;
    *pPipelineCache = (VkPipelineCache)(uintptr_t)plx_next_nonce();
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyPipelineCache(
    VkDevice device,
    VkPipelineCache pipelineCache,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pipelineCache; (void)pAllocator;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetPipelineCacheData(
    VkDevice device,
    VkPipelineCache pipelineCache,
    size_t* pDataSize,
    void* pData
) {
    (void)device; (void)pipelineCache; (void)pData;
    if (pDataSize) *pDataSize = 0;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkMergePipelineCaches(
    VkDevice device,
    VkPipelineCache dstCache,
    uint32_t srcCacheCount,
    const VkPipelineCache* pSrcCaches
) {
    (void)device; (void)dstCache; (void)srcCacheCount; (void)pSrcCaches;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateGraphicsPipelines(
    VkDevice device,
    VkPipelineCache pipelineCache,
    uint32_t createInfoCount,
    const VkGraphicsPipelineCreateInfo* pCreateInfos,
    const VkAllocationCallbacks* pAllocator,
    VkPipeline* pPipelines
) {
    (void)device; (void)pipelineCache; (void)pAllocator;
    if (!pCreateInfos || !pPipelines || createInfoCount == 0) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    uint64_t zero_cache = 0;
    plx_bb_append(&bb, &zero_cache, sizeof(uint64_t));
    plx_bb_append(&bb, &createInfoCount, sizeof(uint32_t));

    for (uint32_t p = 0; p < createInfoCount; ++p) {
        const VkGraphicsPipelineCreateInfo* ci = &pCreateInfos[p];
        plx_bb_append(&bb, &ci->flags, sizeof(uint32_t));
        plx_bb_append(&bb, &ci->stageCount, sizeof(uint32_t));
        for (uint32_t i = 0; i < ci->stageCount; ++i) {
            const VkPipelineShaderStageCreateInfo* st = &ci->pStages[i];
            const char* nm = st->pName ? st->pName : "main";
            uint32_t nlen = (uint32_t)(strlen(nm) + 1);
            uint64_t mh = (uint64_t)(uintptr_t)st->module;
            plx_bb_append(&bb, &st->flags, sizeof(uint32_t));
            plx_bb_append(&bb, &st->stage, sizeof(uint32_t));
            plx_bb_append(&bb, &mh, sizeof(uint64_t));
            plx_bb_append(&bb, &nlen, sizeof(uint32_t));
            plx_bb_append(&bb, nm, nlen);
        }

        uint32_t vbCnt = ci->pVertexInputState ? ci->pVertexInputState->vertexBindingDescriptionCount : 0u;
        uint32_t vaCnt = ci->pVertexInputState ? ci->pVertexInputState->vertexAttributeDescriptionCount : 0u;
        plx_bb_append(&bb, &vbCnt, sizeof(uint32_t));
        plx_bb_append(&bb, &vaCnt, sizeof(uint32_t));
        if (vbCnt > 0)
            plx_bb_append(&bb, ci->pVertexInputState->pVertexBindingDescriptions, vbCnt * sizeof(VkVertexInputBindingDescription));
        if (vaCnt > 0)
            plx_bb_append(&bb, ci->pVertexInputState->pVertexAttributeDescriptions, vaCnt * sizeof(VkVertexInputAttributeDescription));

        VkPipelineInputAssemblyStateCreateInfo def_ia = { .sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO, .topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST };
        const VkPipelineInputAssemblyStateCreateInfo* ia = ci->pInputAssemblyState ? ci->pInputAssemblyState : &def_ia;
        plx_bb_append(&bb, &ia->flags, sizeof(ia->flags));
        plx_bb_append(&bb, &ia->topology, sizeof(ia->topology));
        plx_bb_append(&bb, &ia->primitiveRestartEnable, sizeof(ia->primitiveRestartEnable));

        uint32_t vpCnt = ci->pViewportState ? ci->pViewportState->viewportCount : 0u;
        uint32_t scCnt = ci->pViewportState ? ci->pViewportState->scissorCount : 0u;
        uint32_t vpDataCnt = (ci->pViewportState && ci->pViewportState->pViewports) ? vpCnt : 0u;
        uint32_t scDataCnt = (ci->pViewportState && ci->pViewportState->pScissors) ? scCnt : 0u;
        plx_bb_append(&bb, &vpCnt, sizeof(uint32_t));
        plx_bb_append(&bb, &scCnt, sizeof(uint32_t));
        plx_bb_append(&bb, &vpDataCnt, sizeof(uint32_t));
        plx_bb_append(&bb, &scDataCnt, sizeof(uint32_t));
        if (vpDataCnt > 0) plx_bb_append(&bb, ci->pViewportState->pViewports, vpDataCnt * sizeof(VkViewport));
        if (scDataCnt > 0) plx_bb_append(&bb, ci->pViewportState->pScissors, scDataCnt * sizeof(VkRect2D));

        VkPipelineRasterizationStateCreateInfo def_rs = { .polygonMode = VK_POLYGON_MODE_FILL, .cullMode = VK_CULL_MODE_NONE, .lineWidth = 1.0f };
        const VkPipelineRasterizationStateCreateInfo* rs = ci->pRasterizationState ? ci->pRasterizationState : &def_rs;
        plx_bb_append(&bb, &rs->flags, sizeof(rs->flags));
        plx_bb_append(&bb, &rs->depthClampEnable, sizeof(rs->depthClampEnable));
        plx_bb_append(&bb, &rs->rasterizerDiscardEnable, sizeof(rs->rasterizerDiscardEnable));
        plx_bb_append(&bb, &rs->polygonMode, sizeof(rs->polygonMode));
        plx_bb_append(&bb, &rs->cullMode, sizeof(rs->cullMode));
        plx_bb_append(&bb, &rs->frontFace, sizeof(rs->frontFace));
        plx_bb_append(&bb, &rs->depthBiasEnable, sizeof(rs->depthBiasEnable));
        plx_bb_append(&bb, &rs->depthBiasConstantFactor, sizeof(rs->depthBiasConstantFactor));
        plx_bb_append(&bb, &rs->depthBiasClamp, sizeof(rs->depthBiasClamp));
        plx_bb_append(&bb, &rs->depthBiasSlopeFactor, sizeof(rs->depthBiasSlopeFactor));
        plx_bb_append(&bb, &rs->lineWidth, sizeof(rs->lineWidth));

        VkPipelineMultisampleStateCreateInfo def_ms = { .rasterizationSamples = VK_SAMPLE_COUNT_1_BIT };
        const VkPipelineMultisampleStateCreateInfo* ms = ci->pMultisampleState ? ci->pMultisampleState : &def_ms;
        plx_bb_append(&bb, &ms->rasterizationSamples, sizeof(ms->rasterizationSamples));
        plx_bb_append(&bb, &ms->sampleShadingEnable, sizeof(ms->sampleShadingEnable));
        plx_bb_append(&bb, &ms->minSampleShading, sizeof(ms->minSampleShading));

        VkPipelineDepthStencilStateCreateInfo def_ds;
        memset(&def_ds, 0, sizeof(def_ds));
        const VkPipelineDepthStencilStateCreateInfo* ds = ci->pDepthStencilState ? ci->pDepthStencilState : &def_ds;
        plx_bb_append(&bb, &ds->depthTestEnable, sizeof(ds->depthTestEnable));
        plx_bb_append(&bb, &ds->depthWriteEnable, sizeof(ds->depthWriteEnable));
        plx_bb_append(&bb, &ds->depthCompareOp, sizeof(ds->depthCompareOp));
        plx_bb_append(&bb, &ds->depthBoundsTestEnable, sizeof(ds->depthBoundsTestEnable));
        plx_bb_append(&bb, &ds->stencilTestEnable, sizeof(ds->stencilTestEnable));
        plx_bb_append(&bb, &ds->front, sizeof(ds->front));
        plx_bb_append(&bb, &ds->back, sizeof(ds->back));
        plx_bb_append(&bb, &ds->minDepthBounds, sizeof(ds->minDepthBounds));
        plx_bb_append(&bb, &ds->maxDepthBounds, sizeof(ds->maxDepthBounds));

        VkBool32 logicOpEnable = ci->pColorBlendState ? ci->pColorBlendState->logicOpEnable : VK_FALSE;
        VkLogicOp logicOp = ci->pColorBlendState ? ci->pColorBlendState->logicOp : VK_LOGIC_OP_COPY;
        uint32_t cbCnt = (ci->pColorBlendState && ci->pColorBlendState->pAttachments) ? ci->pColorBlendState->attachmentCount : 0u;
        float zeroBlend[4] = { 0, 0, 0, 0 };
        const float* bc = ci->pColorBlendState ? ci->pColorBlendState->blendConstants : zeroBlend;
        plx_bb_append(&bb, &logicOpEnable, sizeof(logicOpEnable));
        plx_bb_append(&bb, &logicOp, sizeof(logicOp));
        plx_bb_append(&bb, &cbCnt, sizeof(uint32_t));
        plx_bb_append(&bb, bc, sizeof(float) * 4);
        if (cbCnt > 0) {
            plx_bb_append(&bb, ci->pColorBlendState->pAttachments, cbCnt * sizeof(VkPipelineColorBlendAttachmentState));
        }

        uint32_t dynCnt = (ci->pDynamicState && ci->pDynamicState->pDynamicStates) ? ci->pDynamicState->dynamicStateCount : 0u;
        plx_bb_append(&bb, &dynCnt, sizeof(uint32_t));
        if (dynCnt > 0) {
            plx_bb_append(&bb, ci->pDynamicState->pDynamicStates, dynCnt * sizeof(VkDynamicState));
        }

        uint64_t layoutH = (uint64_t)(uintptr_t)ci->layout;
        uint64_t rpH = (uint64_t)(uintptr_t)ci->renderPass;
        plx_bb_append(&bb, &layoutH, sizeof(uint64_t));
        plx_bb_append(&bb, &rpH, sizeof(uint64_t));
        plx_bb_append(&bb, &ci->subpass, sizeof(uint32_t));

        const VkPipelineRenderingCreateInfo* dyn_ren = NULL;
        for (const VkBaseInStructure* cur = (const VkBaseInStructure*)ci->pNext; cur != NULL; cur = cur->pNext) {
            if (cur->sType == VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO) {
                dyn_ren = (const VkPipelineRenderingCreateInfo*)cur;
                break;
            }
        }
        uint32_t has_dyn_ren = dyn_ren ? 1u : 0u;
        plx_bb_append(&bb, &has_dyn_ren, sizeof(uint32_t));
        if (dyn_ren) {
            uint32_t col_cnt = dyn_ren->pColorAttachmentFormats ? dyn_ren->colorAttachmentCount : 0u;
            plx_bb_append(&bb, &dyn_ren->viewMask, sizeof(uint32_t));
            plx_bb_append(&bb, &col_cnt, sizeof(uint32_t));
            plx_bb_append(&bb, &dyn_ren->depthAttachmentFormat, sizeof(uint32_t));
            plx_bb_append(&bb, &dyn_ren->stencilAttachmentFormat, sizeof(uint32_t));
            if (col_cnt > 0) {
                plx_bb_append(&bb, dyn_ren->pColorAttachmentFormats, col_cnt * sizeof(VkFormat));
            }
        }
    }

    uint64_t* out_pipes = (uint64_t*)calloc(createInfoCount, sizeof(uint64_t));
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_GRAPHICS_PIPELINES, bb.data, (uint32_t)bb.size,
                               out_pipes, createInfoCount * (uint32_t)sizeof(uint64_t), &rb);
    free(bb.data);
    if (res == VK_SUCCESS) {
        for (uint32_t i = 0; i < createInfoCount; ++i) pPipelines[i] = (VkPipeline)(uintptr_t)out_pipes[i];
    }
    free(out_pipes);
    return res;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateComputePipelines(
    VkDevice device,
    VkPipelineCache pipelineCache,
    uint32_t createInfoCount,
    const VkComputePipelineCreateInfo* pCreateInfos,
    const VkAllocationCallbacks* pAllocator,
    VkPipeline* pPipelines
) {
    (void)device; (void)pipelineCache; (void)pAllocator;
    if (!pCreateInfos || !pPipelines || createInfoCount == 0) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PlxByteBuf bb = { 0 };
    uint64_t zero_cache = 0;
    plx_bb_append(&bb, &zero_cache, sizeof(uint64_t));
    plx_bb_append(&bb, &createInfoCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < createInfoCount; ++i) {
        const VkComputePipelineCreateInfo* ci = &pCreateInfos[i];
        const char* nm = ci->stage.pName ? ci->stage.pName : "main";
        uint32_t nlen = (uint32_t)(strlen(nm) + 1);
        uint64_t mh = (uint64_t)(uintptr_t)ci->stage.module;
        uint64_t lh = (uint64_t)(uintptr_t)ci->layout;
        plx_bb_append(&bb, &ci->flags, sizeof(uint32_t));
        plx_bb_append(&bb, &ci->stage.flags, sizeof(uint32_t));
        plx_bb_append(&bb, &ci->stage.stage, sizeof(uint32_t));
        plx_bb_append(&bb, &mh, sizeof(uint64_t));
        plx_bb_append(&bb, &lh, sizeof(uint64_t));
        plx_bb_append(&bb, &nlen, sizeof(uint32_t));
        plx_bb_append(&bb, nm, nlen);
    }
    uint64_t* out_pipes = (uint64_t*)calloc(createInfoCount, sizeof(uint64_t));
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_COMPUTE_PIPELINES, bb.data, (uint32_t)bb.size,
                               out_pipes, createInfoCount * (uint32_t)sizeof(uint64_t), &rb);
    free(bb.data);
    if (res == VK_SUCCESS) {
        for (uint32_t i = 0; i < createInfoCount; ++i) pPipelines[i] = (VkPipeline)(uintptr_t)out_pipes[i];
    }
    free(out_pipes);
    return res;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyPipeline(
    VkDevice device,
    VkPipeline pipeline,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (pipeline == VK_NULL_HANDLE) return;
    uint64_t ph = (uint64_t)(uintptr_t)pipeline;
    plx_gpu_rpc(OP_DESTROY_PIPELINE, &ph, sizeof(ph), NULL, 0, NULL);
}

/* =========================================================================
 * Sync Primitives & QueryPools
 * ========================================================================= */
static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateFence(
    VkDevice device,
    const VkFenceCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkFence* pFence
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pFence) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t flags = pCreateInfo->flags;
    uint64_t fh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_FENCE, &flags, sizeof(flags), &fh, sizeof(fh), &rb);
    if (res != VK_SUCCESS) return res;
    *pFence = (VkFence)(uintptr_t)fh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyFence(
    VkDevice device,
    VkFence fence,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (fence == VK_NULL_HANDLE) return;
    uint64_t fh = (uint64_t)(uintptr_t)fence;
    plx_gpu_rpc(OP_DESTROY_FENCE, &fh, sizeof(fh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkResetFences(
    VkDevice device,
    uint32_t fenceCount,
    const VkFence* pFences
) {
    (void)device;
    if (!pFences || fenceCount == 0) return VK_SUCCESS;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &fenceCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < fenceCount; ++i) {
        uint64_t fh = (uint64_t)(uintptr_t)pFences[i];
        plx_bb_append(&bb, &fh, sizeof(uint64_t));
    }
    VkResult res = plx_gpu_rpc(OP_RESET_FENCES, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
    return res;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetFenceStatus(VkDevice device, VkFence fence) {
    (void)device;
    uint64_t fh = (uint64_t)(uintptr_t)fence;
    return plx_gpu_rpc(OP_GET_FENCE_STATUS, &fh, sizeof(fh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkWaitForFences(
    VkDevice device,
    uint32_t fenceCount,
    const VkFence* pFences,
    VkBool32 waitAll,
    uint64_t timeout
) {
    (void)device;
    if (!pFences || fenceCount == 0) return VK_SUCCESS;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &fenceCount, sizeof(uint32_t));
    plx_bb_append(&bb, &waitAll, sizeof(uint32_t));
    plx_bb_append(&bb, &timeout, sizeof(uint64_t));
    for (uint32_t i = 0; i < fenceCount; ++i) {
        uint64_t fh = (uint64_t)(uintptr_t)pFences[i];
        plx_bb_append(&bb, &fh, sizeof(uint64_t));
    }
    VkResult res = plx_gpu_rpc(OP_WAIT_FOR_FENCES, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
    return res;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateSemaphore(
    VkDevice device,
    const VkSemaphoreCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkSemaphore* pSemaphore
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pSemaphore) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t flags = pCreateInfo->flags;
    uint32_t semType = (uint32_t)VK_SEMAPHORE_TYPE_BINARY;
    uint64_t initVal = 0ULL;
    for (const VkBaseInStructure* cur = (const VkBaseInStructure*)pCreateInfo->pNext; cur != NULL; cur = cur->pNext) {
        if (cur->sType == VK_STRUCTURE_TYPE_SEMAPHORE_TYPE_CREATE_INFO) {
            const VkSemaphoreTypeCreateInfo* st = (const VkSemaphoreTypeCreateInfo*)cur;
            semType = (uint32_t)st->semaphoreType;
            initVal = st->initialValue;
            break;
        }
    }
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &flags, sizeof(flags));
    plx_bb_append(&bb, &semType, sizeof(semType));
    plx_bb_append(&bb, &initVal, sizeof(initVal));
    uint64_t sh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_SEMAPHORE, bb.data, (uint32_t)bb.size, &sh, sizeof(sh), &rb);
    free(bb.data);
    if (res != VK_SUCCESS) return res;
    *pSemaphore = (VkSemaphore)(uintptr_t)sh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroySemaphore(
    VkDevice device,
    VkSemaphore semaphore,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (semaphore == VK_NULL_HANDLE) return;
    uint64_t sh = (uint64_t)(uintptr_t)semaphore;
    plx_gpu_rpc(OP_DESTROY_SEMAPHORE, &sh, sizeof(sh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetSemaphoreCounterValue(
    VkDevice device,
    VkSemaphore semaphore,
    uint64_t* pValue
) {
    (void)device;
    if (!pValue) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint64_t sh = (uint64_t)(uintptr_t)semaphore;
    uint64_t val = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_GET_SEMAPHORE_COUNTER_VALUE, &sh, sizeof(sh), &val, sizeof(val), &rb);
    if (res == VK_SUCCESS && rb >= sizeof(val)) {
        *pValue = val;
    }
    return res;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkWaitSemaphores(
    VkDevice device,
    const VkSemaphoreWaitInfo* pWaitInfo,
    uint64_t timeout
) {
    PocketLxDevice* dev = (PocketLxDevice*)device;
    if (!pWaitInfo) return VK_ERROR_OUT_OF_HOST_MEMORY;
    if (pWaitInfo->semaphoreCount == 0) return VK_SUCCESS;
    PlxByteBuf bb = { 0 };
    uint32_t flags = pWaitInfo->flags;
    uint32_t count = pWaitInfo->semaphoreCount;
    plx_bb_append(&bb, &flags, sizeof(flags));
    plx_bb_append(&bb, &count, sizeof(count));
    plx_bb_append(&bb, &timeout, sizeof(timeout));
    for (uint32_t i = 0; i < count; ++i) {
        uint64_t sh = pWaitInfo->pSemaphores ? (uint64_t)(uintptr_t)pWaitInfo->pSemaphores[i] : 0ULL;
        plx_bb_append(&bb, &sh, sizeof(sh));
    }
    for (uint32_t i = 0; i < count; ++i) {
        uint64_t v = pWaitInfo->pValues ? pWaitInfo->pValues[i] : 0ULL;
        plx_bb_append(&bb, &v, sizeof(v));
    }
    VkResult res = plx_gpu_rpc(OP_WAIT_SEMAPHORES, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
    if (res == VK_SUCCESS) plx_invalidate_mapped_memories(dev);
    return res;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkSignalSemaphore(
    VkDevice device,
    const VkSemaphoreSignalInfo* pSignalInfo
) {
    (void)device;
    if (!pSignalInfo) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint64_t req[2] = {
        (uint64_t)(uintptr_t)pSignalInfo->semaphore,
        pSignalInfo->value,
    };
    return plx_gpu_rpc(OP_SIGNAL_SEMAPHORE, req, sizeof(req), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateEvent(
    VkDevice device,
    const VkEventCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkEvent* pEvent
) {
    (void)device; (void)pAllocator;
    if (!pEvent) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t flags = pCreateInfo ? pCreateInfo->flags : 0u;
    uint64_t eh = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_EVENT, &flags, sizeof(flags), &eh, sizeof(eh), &rb);
    if (res != VK_SUCCESS) return res;
    *pEvent = (VkEvent)(uintptr_t)eh;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyEvent(
    VkDevice device,
    VkEvent event,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (event == VK_NULL_HANDLE) return;
    uint64_t eh = (uint64_t)(uintptr_t)event;
    plx_gpu_rpc(OP_DESTROY_EVENT, &eh, sizeof(eh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetEventStatus(VkDevice device, VkEvent event) {
    (void)device;
    uint64_t eh = (uint64_t)(uintptr_t)event;
    return plx_gpu_rpc(OP_GET_EVENT_STATUS, &eh, sizeof(eh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkSetEvent(VkDevice device, VkEvent event) {
    (void)device;
    uint64_t eh = (uint64_t)(uintptr_t)event;
    return plx_gpu_rpc(OP_SET_EVENT, &eh, sizeof(eh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkResetEvent(VkDevice device, VkEvent event) {
    (void)device;
    uint64_t eh = (uint64_t)(uintptr_t)event;
    return plx_gpu_rpc(OP_RESET_EVENT, &eh, sizeof(eh), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateQueryPool(
    VkDevice device,
    const VkQueryPoolCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkQueryPool* pQueryPool
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pQueryPool) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t req[4] = {
        pCreateInfo->flags,
        (uint32_t)pCreateInfo->queryType,
        pCreateInfo->queryCount,
        pCreateInfo->pipelineStatistics,
    };
    uint64_t qph = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_QUERY_POOL, req, sizeof(req), &qph, sizeof(qph), &rb);
    if (res != VK_SUCCESS) return res;
    *pQueryPool = (VkQueryPool)(uintptr_t)qph;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyQueryPool(
    VkDevice device,
    VkQueryPool queryPool,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (queryPool == VK_NULL_HANDLE) return;
    uint64_t qph = (uint64_t)(uintptr_t)queryPool;
    plx_gpu_rpc(OP_DESTROY_QUERY_POOL, &qph, sizeof(qph), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetQueryPoolResults(
    VkDevice device,
    VkQueryPool queryPool,
    uint32_t firstQuery,
    uint32_t queryCount,
    size_t dataSize,
    void* pData,
    VkDeviceSize stride,
    VkQueryResultFlags flags
) {
    PocketLxDevice* dev = (PocketLxDevice*)device;
    if (!dev || !pData) return VK_ERROR_DEVICE_LOST;
    PlxByteBuf bb = { 0 };
    uint64_t qph = (uint64_t)(uintptr_t)queryPool;
    uint64_t ds = (uint64_t)dataSize;
    plx_bb_append(&bb, &qph, sizeof(uint64_t));
    plx_bb_append(&bb, &firstQuery, sizeof(uint32_t));
    plx_bb_append(&bb, &queryCount, sizeof(uint32_t));
    plx_bb_append(&bb, &ds, sizeof(uint64_t));
    plx_bb_append(&bb, &stride, sizeof(uint64_t));
    plx_bb_append(&bb, &flags, sizeof(uint32_t));

    size_t resp_cap = sizeof(uint32_t) + dataSize;
    uint8_t* resp = (uint8_t*)malloc(resp_cap);
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_GET_QUERY_POOL_RESULTS, bb.data, (uint32_t)bb.size,
                               resp, (uint32_t)resp_cap, &rb);
    free(bb.data);
    if (resp && rb >= sizeof(uint32_t)) {
        uint32_t out_sz = 0;
        memcpy(&out_sz, resp, sizeof(uint32_t));
        uint32_t avail = rb - (uint32_t)sizeof(uint32_t);
        if (out_sz > avail) out_sz = avail;
        if (out_sz > dataSize) out_sz = (uint32_t)dataSize;
        if (out_sz > 0) memcpy(pData, resp + sizeof(uint32_t), out_sz);
    }
    free(resp);
    if (res == VK_SUCCESS) plx_invalidate_mapped_memories(dev);
    return res;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkResetQueryPool(
    VkDevice device,
    VkQueryPool queryPool,
    uint32_t firstQuery,
    uint32_t queryCount
) {
    (void)device;
    if (queryPool == VK_NULL_HANDLE || queryCount == 0) return;
    PlxByteBuf bb = { 0 };
    uint64_t qph = (uint64_t)(uintptr_t)queryPool;
    plx_bb_append(&bb, &qph, sizeof(qph));
    plx_bb_append(&bb, &firstQuery, sizeof(firstQuery));
    plx_bb_append(&bb, &queryCount, sizeof(queryCount));
    plx_gpu_rpc(OP_RESET_QUERY_POOL, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
}

/* =========================================================================
 * Command Pools, Command Buffers & Queue Submission
 * ========================================================================= */
static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateCommandPool(
    VkDevice device,
    const VkCommandPoolCreateInfo* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkCommandPool* pCommandPool
) {
    (void)device; (void)pAllocator;
    if (!pCreateInfo || !pCommandPool) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t req[2] = { pCreateInfo->flags, pCreateInfo->queueFamilyIndex };
    uint64_t cph = 0;
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_COMMAND_POOL, req, sizeof(req), &cph, sizeof(cph), &rb);
    if (res != VK_SUCCESS) return res;
    *pCommandPool = (VkCommandPool)(uintptr_t)cph;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroyCommandPool(
    VkDevice device,
    VkCommandPool commandPool,
    const VkAllocationCallbacks* pAllocator
) {
    (void)device; (void)pAllocator;
    if (commandPool == VK_NULL_HANDLE) return;
    uint64_t cph = (uint64_t)(uintptr_t)commandPool;
    plx_gpu_rpc(OP_DESTROY_COMMAND_POOL, &cph, sizeof(cph), NULL, 0, NULL);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkResetCommandPool(
    VkDevice device,
    VkCommandPool commandPool,
    VkCommandPoolResetFlags flags
) {
    (void)device;
    PlxByteBuf bb = { 0 };
    uint64_t cph = (uint64_t)(uintptr_t)commandPool;
    plx_bb_append(&bb, &cph, sizeof(uint64_t));
    plx_bb_append(&bb, &flags, sizeof(uint32_t));
    VkResult res = plx_gpu_rpc(OP_RESET_COMMAND_POOL, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
    return res;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkTrimCommandPool(
    VkDevice device,
    VkCommandPool commandPool,
    VkCommandPoolTrimFlags flags
) {
    (void)device; (void)commandPool; (void)flags;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkAllocateCommandBuffers(
    VkDevice device,
    const VkCommandBufferAllocateInfo* pAllocateInfo,
    VkCommandBuffer* pCommandBuffers
) {
    PocketLxDevice* dev = (PocketLxDevice*)device;
    if (!dev || !pAllocateInfo || !pCommandBuffers || pAllocateInfo->commandBufferCount == 0) {
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    PlxByteBuf bb = { 0 };
    uint64_t pool_id = (uint64_t)(uintptr_t)pAllocateInfo->commandPool;
    uint32_t level = (uint32_t)pAllocateInfo->level;
    plx_bb_append(&bb, &pool_id, sizeof(uint64_t));
    plx_bb_append(&bb, &level, sizeof(uint32_t));
    plx_bb_append(&bb, &pAllocateInfo->commandBufferCount, sizeof(uint32_t));

    uint32_t out_cap = pAllocateInfo->commandBufferCount * (uint32_t)sizeof(uint64_t);
    uint64_t* out_ids = (uint64_t*)calloc(pAllocateInfo->commandBufferCount, sizeof(uint64_t));
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_ALLOC_COMMAND_BUFFERS, bb.data, (uint32_t)bb.size, out_ids, out_cap, &rb);
    free(bb.data);
    if (res != VK_SUCCESS) {
        free(out_ids);
        return res;
    }

    for (uint32_t i = 0; i < pAllocateInfo->commandBufferCount; ++i) {
        PocketLxCommandBuffer* cb = (PocketLxCommandBuffer*)calloc(1, sizeof(PocketLxCommandBuffer));
        if (!cb) {
            for (uint32_t j = 0; j < i; ++j) free(pCommandBuffers[j]);
            free(out_ids);
            return VK_ERROR_OUT_OF_HOST_MEMORY;
        }
        set_loader_magic_value(cb);
        cb->device = dev;
        cb->handle_id = out_ids[i];
        cb->pool_id = pool_id;
        cb->level = pAllocateInfo->level;
        pCommandBuffers[i] = (VkCommandBuffer)cb;
    }
    free(out_ids);
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkFreeCommandBuffers(
    VkDevice device,
    VkCommandPool commandPool,
    uint32_t commandBufferCount,
    const VkCommandBuffer* pCommandBuffers
) {
    (void)device;
    if (!pCommandBuffers || commandBufferCount == 0) return;
    PlxByteBuf bb = { 0 };
    uint64_t pool_id = (uint64_t)(uintptr_t)commandPool;
    plx_bb_append(&bb, &pool_id, sizeof(uint64_t));
    plx_bb_append(&bb, &commandBufferCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < commandBufferCount; ++i) {
        PocketLxCommandBuffer* cb = (PocketLxCommandBuffer*)pCommandBuffers[i];
        uint64_t id = cb ? cb->handle_id : 0ULL;
        plx_bb_append(&bb, &id, sizeof(uint64_t));
        if (cb) {
            free(cb->stream.data);
            free(cb);
        }
    }
    plx_gpu_rpc(OP_FREE_COMMAND_BUFFERS, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkBeginCommandBuffer(
    VkCommandBuffer commandBuffer,
    const VkCommandBufferBeginInfo* pBeginInfo
) {
    PocketLxCommandBuffer* cb = (PocketLxCommandBuffer*)commandBuffer;
    if (!cb || !pBeginInfo) return VK_ERROR_OUT_OF_HOST_MEMORY;
    cb->stream.size = 0;
    cb->recording = true;
    PlxByteBuf bb = { 0 };
    uint32_t flags = pBeginInfo->flags;
    uint32_t hasInh = (pBeginInfo->pInheritanceInfo != NULL) ? 1u : 0u;
    uint64_t rp = hasInh ? (uint64_t)(uintptr_t)pBeginInfo->pInheritanceInfo->renderPass : 0ULL;
    uint32_t subpass = hasInh ? pBeginInfo->pInheritanceInfo->subpass : 0u;
    uint64_t fb = hasInh ? (uint64_t)(uintptr_t)pBeginInfo->pInheritanceInfo->framebuffer : 0ULL;
    plx_bb_append(&bb, &flags, sizeof(flags));
    plx_bb_append(&bb, &hasInh, sizeof(hasInh));
    plx_bb_append(&bb, &rp, sizeof(rp));
    plx_bb_append(&bb, &subpass, sizeof(subpass));
    plx_bb_append(&bb, &fb, sizeof(fb));
    plx_cmd_emit(cb, CMD_BEGIN_COMMAND_BUFFER, bb.data, bb.size);
    free(bb.data);
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkEndCommandBuffer(VkCommandBuffer commandBuffer) {
    PocketLxCommandBuffer* cb = (PocketLxCommandBuffer*)commandBuffer;
    if (!cb) return VK_ERROR_DEVICE_LOST;
    plx_cmd_emit(cb, CMD_END_COMMAND_BUFFER, NULL, 0);
    cb->recording = false;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkResetCommandBuffer(
    VkCommandBuffer commandBuffer,
    VkCommandBufferResetFlags flags
) {
    (void)flags;
    PocketLxCommandBuffer* cb = (PocketLxCommandBuffer*)commandBuffer;
    if (!cb) return VK_ERROR_OUT_OF_HOST_MEMORY;
    cb->stream.size = 0;
    cb->recording = false;
    return VK_SUCCESS;
}

static VkResult plx_queue_submit_internal(
    VkQueue queue,
    uint32_t submitCount,
    const VkSubmitInfo* pSubmits,
    VkFence fence,
    bool flush_mapped
) {
    PocketLxQueue* q = (PocketLxQueue*)queue;
    if (!q || !q->device) return VK_ERROR_DEVICE_LOST;

    /* Flush guest mapped HOST_VISIBLE memfd ranges before submitting */
    if (flush_mapped) {
        plx_flush_mapped_memories(q->device);
    }

    PlxByteBuf bb = { 0 };
    uint64_t qh = q->handle_id;
    uint64_t fh = (uint64_t)(uintptr_t)fence;
    plx_bb_append(&bb, &qh, sizeof(uint64_t));
    plx_bb_append(&bb, &fh, sizeof(uint64_t));
    plx_bb_append(&bb, &submitCount, sizeof(uint32_t));

    for (uint32_t i = 0; i < submitCount; ++i) {
        const VkSubmitInfo* si = &pSubmits[i];
        plx_bb_append(&bb, &si->waitSemaphoreCount, sizeof(uint32_t));
        plx_bb_append(&bb, &si->commandBufferCount, sizeof(uint32_t));
        plx_bb_append(&bb, &si->signalSemaphoreCount, sizeof(uint32_t));
        for (uint32_t j = 0; j < si->waitSemaphoreCount; ++j) {
            uint64_t sh = (uint64_t)(uintptr_t)si->pWaitSemaphores[j];
            uint32_t st = si->pWaitDstStageMask ? si->pWaitDstStageMask[j] : VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
            plx_bb_append(&bb, &sh, sizeof(uint64_t));
            plx_bb_append(&bb, &st, sizeof(uint32_t));
        }
        for (uint32_t j = 0; j < si->commandBufferCount; ++j) {
            PocketLxCommandBuffer* cb = (PocketLxCommandBuffer*)si->pCommandBuffers[j];
            uint64_t cbh = cb ? cb->handle_id : 0ULL;
            uint32_t sbytes = cb ? (uint32_t)cb->stream.size : 0u;
            plx_bb_append(&bb, &cbh, sizeof(uint64_t));
            plx_bb_append(&bb, &sbytes, sizeof(uint32_t));
            if (sbytes > 0 && cb->stream.data) {
                plx_bb_append(&bb, cb->stream.data, sbytes);
            }
        }
        for (uint32_t j = 0; j < si->signalSemaphoreCount; ++j) {
            uint64_t sh = (uint64_t)(uintptr_t)si->pSignalSemaphores[j];
            plx_bb_append(&bb, &sh, sizeof(uint64_t));
        }

        const VkTimelineSemaphoreSubmitInfo* ts = NULL;
        for (const VkBaseInStructure* cur = (const VkBaseInStructure*)si->pNext; cur != NULL; cur = cur->pNext) {
            if (cur->sType == VK_STRUCTURE_TYPE_TIMELINE_SEMAPHORE_SUBMIT_INFO) {
                ts = (const VkTimelineSemaphoreSubmitInfo*)cur;
                break;
            }
        }
        uint32_t waitValCnt = (ts && ts->pWaitSemaphoreValues) ? ts->waitSemaphoreValueCount : 0u;
        uint32_t sigValCnt = (ts && ts->pSignalSemaphoreValues) ? ts->signalSemaphoreValueCount : 0u;
        plx_bb_append(&bb, &waitValCnt, sizeof(uint32_t));
        if (waitValCnt > 0) {
            plx_bb_append(&bb, ts->pWaitSemaphoreValues, waitValCnt * sizeof(uint64_t));
        }
        plx_bb_append(&bb, &sigValCnt, sizeof(uint32_t));
        if (sigValCnt > 0) {
            plx_bb_append(&bb, ts->pSignalSemaphoreValues, sigValCnt * sizeof(uint64_t));
        }
    }

    VkResult res = plx_gpu_rpc(OP_SUBMIT_CMD_BUFS, bb.data, (uint32_t)bb.size, NULL, 0, NULL);
    free(bb.data);
    return res;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkQueueSubmit(
    VkQueue queue,
    uint32_t submitCount,
    const VkSubmitInfo* pSubmits,
    VkFence fence
) {
    return plx_queue_submit_internal(queue, submitCount, pSubmits, fence, true);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkQueueBindSparse(
    VkQueue queue,
    uint32_t bindInfoCount,
    const VkBindSparseInfo* pBindInfo,
    VkFence fence
) {
    (void)queue; (void)bindInfoCount; (void)pBindInfo; (void)fence;
    return VK_SUCCESS;
}

/* =========================================================================
 * vkCmd* Recording (matches GpuCmdStreamOpcode in gpu_server.cpp)
 * ========================================================================= */
static VKAPI_ATTR void VKAPI_CALL plx_vkCmdBeginRenderPass(
    VkCommandBuffer commandBuffer,
    const VkRenderPassBeginInfo* pRenderPassBegin,
    VkSubpassContents contents
) {
    PocketLxCommandBuffer* cb = (PocketLxCommandBuffer*)commandBuffer;
    if (!cb || !pRenderPassBegin) return;
    PlxByteBuf bb = { 0 };
    uint64_t rp = (uint64_t)(uintptr_t)pRenderPassBegin->renderPass;
    uint64_t fb = (uint64_t)(uintptr_t)pRenderPassBegin->framebuffer;
    uint32_t cnt = (uint32_t)contents;
    plx_bb_append(&bb, &rp, sizeof(uint64_t));
    plx_bb_append(&bb, &fb, sizeof(uint64_t));
    plx_bb_append(&bb, &pRenderPassBegin->renderArea, sizeof(VkRect2D));
    plx_bb_append(&bb, &pRenderPassBegin->clearValueCount, sizeof(uint32_t));
    plx_bb_append(&bb, &cnt, sizeof(uint32_t));
    if (pRenderPassBegin->clearValueCount > 0 && pRenderPassBegin->pClearValues) {
        plx_bb_append(&bb, pRenderPassBegin->pClearValues, pRenderPassBegin->clearValueCount * sizeof(VkClearValue));
    }
    const VkRenderPassAttachmentBeginInfo* att_bi = NULL;
    for (const VkBaseInStructure* cur = (const VkBaseInStructure*)pRenderPassBegin->pNext; cur != NULL; cur = cur->pNext) {
        if (cur->sType == VK_STRUCTURE_TYPE_RENDER_PASS_ATTACHMENT_BEGIN_INFO) {
            att_bi = (const VkRenderPassAttachmentBeginInfo*)cur;
            break;
        }
    }
    uint32_t att_begin_cnt = (att_bi && att_bi->pAttachments) ? att_bi->attachmentCount : 0u;
    plx_bb_append(&bb, &att_begin_cnt, sizeof(uint32_t));
    for (uint32_t i = 0; i < att_begin_cnt; ++i) {
        uint64_t ivh = (uint64_t)(uintptr_t)att_bi->pAttachments[i];
        plx_bb_append(&bb, &ivh, sizeof(uint64_t));
    }
    plx_cmd_emit(cb, CMD_BEGIN_RENDER_PASS, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdBeginRenderPass2(
    VkCommandBuffer commandBuffer,
    const VkRenderPassBeginInfo* pRenderPassBegin,
    const VkSubpassBeginInfo* pSubpassBeginInfo
) {
    plx_vkCmdBeginRenderPass(commandBuffer, pRenderPassBegin,
                             pSubpassBeginInfo ? pSubpassBeginInfo->contents : VK_SUBPASS_CONTENTS_INLINE);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdNextSubpass(VkCommandBuffer commandBuffer, VkSubpassContents contents) {
    uint32_t c = (uint32_t)contents;
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_NEXT_SUBPASS, &c, sizeof(c));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdNextSubpass2(
    VkCommandBuffer commandBuffer,
    const VkSubpassBeginInfo* pSubpassBeginInfo,
    const VkSubpassEndInfo* pSubpassEndInfo
) {
    (void)pSubpassEndInfo;
    plx_vkCmdNextSubpass(commandBuffer, pSubpassBeginInfo ? pSubpassBeginInfo->contents : VK_SUBPASS_CONTENTS_INLINE);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdEndRenderPass(VkCommandBuffer commandBuffer) {
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_END_RENDER_PASS, NULL, 0);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdEndRenderPass2(
    VkCommandBuffer commandBuffer,
    const VkSubpassEndInfo* pSubpassEndInfo
) {
    (void)pSubpassEndInfo;
    plx_vkCmdEndRenderPass(commandBuffer);
}

static void plx_bb_append_rendering_att(PlxByteBuf* bb, const VkRenderingAttachmentInfo* att) {
    uint64_t ivh = (uint64_t)(uintptr_t)att->imageView;
    uint32_t layout = (uint32_t)att->imageLayout;
    uint32_t rmode = (uint32_t)att->resolveMode;
    uint64_t rivh = (uint64_t)(uintptr_t)att->resolveImageView;
    uint32_t rlayout = (uint32_t)att->resolveImageLayout;
    uint32_t lop = (uint32_t)att->loadOp;
    uint32_t sop = (uint32_t)att->storeOp;
    plx_bb_append(bb, &ivh, sizeof(uint64_t));
    plx_bb_append(bb, &layout, sizeof(uint32_t));
    plx_bb_append(bb, &rmode, sizeof(uint32_t));
    plx_bb_append(bb, &rivh, sizeof(uint64_t));
    plx_bb_append(bb, &rlayout, sizeof(uint32_t));
    plx_bb_append(bb, &lop, sizeof(uint32_t));
    plx_bb_append(bb, &sop, sizeof(uint32_t));
    plx_bb_append(bb, &att->clearValue, sizeof(VkClearValue));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdBeginRendering(
    VkCommandBuffer commandBuffer,
    const VkRenderingInfo* pRenderingInfo
) {
    PocketLxCommandBuffer* cb = (PocketLxCommandBuffer*)commandBuffer;
    if (!cb || !pRenderingInfo) return;
    PlxByteBuf bb = { 0 };
    uint32_t flags = pRenderingInfo->flags;
    uint32_t col_cnt = pRenderingInfo->pColorAttachments ? pRenderingInfo->colorAttachmentCount : 0u;
    plx_bb_append(&bb, &flags, sizeof(uint32_t));
    plx_bb_append(&bb, &pRenderingInfo->renderArea, sizeof(VkRect2D));
    plx_bb_append(&bb, &pRenderingInfo->layerCount, sizeof(uint32_t));
    plx_bb_append(&bb, &pRenderingInfo->viewMask, sizeof(uint32_t));
    plx_bb_append(&bb, &col_cnt, sizeof(uint32_t));
    for (uint32_t i = 0; i < col_cnt; ++i) {
        plx_bb_append_rendering_att(&bb, &pRenderingInfo->pColorAttachments[i]);
    }
    uint32_t has_depth = pRenderingInfo->pDepthAttachment ? 1u : 0u;
    plx_bb_append(&bb, &has_depth, sizeof(uint32_t));
    if (has_depth) {
        plx_bb_append_rendering_att(&bb, pRenderingInfo->pDepthAttachment);
    }
    uint32_t has_stencil = pRenderingInfo->pStencilAttachment ? 1u : 0u;
    plx_bb_append(&bb, &has_stencil, sizeof(uint32_t));
    if (has_stencil) {
        plx_bb_append_rendering_att(&bb, pRenderingInfo->pStencilAttachment);
    }
    plx_cmd_emit(cb, CMD_BEGIN_RENDERING, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdEndRendering(VkCommandBuffer commandBuffer) {
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_END_RENDERING, NULL, 0);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdBindPipeline(
    VkCommandBuffer commandBuffer,
    VkPipelineBindPoint pipelineBindPoint,
    VkPipeline pipeline
) {
    PlxByteBuf bb = { 0 };
    uint32_t bp = (uint32_t)pipelineBindPoint;
    uint64_t ph = (uint64_t)(uintptr_t)pipeline;
    plx_bb_append(&bb, &bp, sizeof(uint32_t));
    plx_bb_append(&bb, &ph, sizeof(uint64_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_BIND_PIPELINE, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdBindDescriptorSets(
    VkCommandBuffer commandBuffer,
    VkPipelineBindPoint pipelineBindPoint,
    VkPipelineLayout layout,
    uint32_t firstSet,
    uint32_t descriptorSetCount,
    const VkDescriptorSet* pDescriptorSets,
    uint32_t dynamicOffsetCount,
    const uint32_t* pDynamicOffsets
) {
    PlxByteBuf bb = { 0 };
    uint32_t bp = (uint32_t)pipelineBindPoint;
    uint64_t lay = (uint64_t)(uintptr_t)layout;
    plx_bb_append(&bb, &bp, sizeof(uint32_t));
    plx_bb_append(&bb, &lay, sizeof(uint64_t));
    plx_bb_append(&bb, &firstSet, sizeof(uint32_t));
    plx_bb_append(&bb, &descriptorSetCount, sizeof(uint32_t));
    plx_bb_append(&bb, &dynamicOffsetCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < descriptorSetCount; ++i) {
        uint64_t ds = (uint64_t)(uintptr_t)pDescriptorSets[i];
        plx_bb_append(&bb, &ds, sizeof(uint64_t));
    }
    if (dynamicOffsetCount > 0 && pDynamicOffsets) {
        plx_bb_append(&bb, pDynamicOffsets, dynamicOffsetCount * sizeof(uint32_t));
    }
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_BIND_DESCRIPTOR_SETS, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdBindVertexBuffers(
    VkCommandBuffer commandBuffer,
    uint32_t firstBinding,
    uint32_t bindingCount,
    const VkBuffer* pBuffers,
    const VkDeviceSize* pOffsets
) {
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &firstBinding, sizeof(uint32_t));
    plx_bb_append(&bb, &bindingCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < bindingCount; ++i) {
        uint64_t bh = (uint64_t)(uintptr_t)pBuffers[i];
        uint64_t off = pOffsets ? pOffsets[i] : 0ULL;
        plx_bb_append(&bb, &bh, sizeof(uint64_t));
        plx_bb_append(&bb, &off, sizeof(uint64_t));
    }
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_BIND_VERTEX_BUFFERS, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdBindVertexBuffers2EXT(
    VkCommandBuffer commandBuffer,
    uint32_t firstBinding,
    uint32_t bindingCount,
    const VkBuffer* pBuffers,
    const VkDeviceSize* pOffsets,
    const VkDeviceSize* pSizes,
    const VkDeviceSize* pStrides
) {
    (void)pSizes; (void)pStrides;
    plx_vkCmdBindVertexBuffers(commandBuffer, firstBinding, bindingCount, pBuffers, pOffsets);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdBindIndexBuffer(
    VkCommandBuffer commandBuffer,
    VkBuffer buffer,
    VkDeviceSize offset,
    VkIndexType indexType
) {
    PlxByteBuf bb = { 0 };
    uint64_t bh = (uint64_t)(uintptr_t)buffer;
    uint32_t it = (uint32_t)indexType;
    plx_bb_append(&bb, &bh, sizeof(uint64_t));
    plx_bb_append(&bb, &offset, sizeof(uint64_t));
    plx_bb_append(&bb, &it, sizeof(uint32_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_BIND_INDEX_BUFFER, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdPushConstants(
    VkCommandBuffer commandBuffer,
    VkPipelineLayout layout,
    VkShaderStageFlags stageFlags,
    uint32_t offset,
    uint32_t size,
    const void* pValues
) {
    PlxByteBuf bb = { 0 };
    uint64_t lay = (uint64_t)(uintptr_t)layout;
    plx_bb_append(&bb, &lay, sizeof(uint64_t));
    plx_bb_append(&bb, &stageFlags, sizeof(uint32_t));
    plx_bb_append(&bb, &offset, sizeof(uint32_t));
    plx_bb_append(&bb, &size, sizeof(uint32_t));
    if (size > 0 && pValues) plx_bb_append(&bb, pValues, size);
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_PUSH_CONSTANTS, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetViewport(
    VkCommandBuffer commandBuffer,
    uint32_t firstViewport,
    uint32_t viewportCount,
    const VkViewport* pViewports
) {
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &firstViewport, sizeof(uint32_t));
    plx_bb_append(&bb, &viewportCount, sizeof(uint32_t));
    if (viewportCount > 0 && pViewports) plx_bb_append(&bb, pViewports, viewportCount * sizeof(VkViewport));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_VIEWPORT, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetViewportWithCountEXT(
    VkCommandBuffer commandBuffer,
    uint32_t viewportCount,
    const VkViewport* pViewports
) {
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &viewportCount, sizeof(uint32_t));
    if (viewportCount > 0 && pViewports) {
        plx_bb_append(&bb, pViewports, viewportCount * sizeof(VkViewport));
    }
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_VIEWPORT_WITH_COUNT, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetScissor(
    VkCommandBuffer commandBuffer,
    uint32_t firstScissor,
    uint32_t scissorCount,
    const VkRect2D* pScissors
) {
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &firstScissor, sizeof(uint32_t));
    plx_bb_append(&bb, &scissorCount, sizeof(uint32_t));
    if (scissorCount > 0 && pScissors) plx_bb_append(&bb, pScissors, scissorCount * sizeof(VkRect2D));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_SCISSOR, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetScissorWithCountEXT(
    VkCommandBuffer commandBuffer,
    uint32_t scissorCount,
    const VkRect2D* pScissors
) {
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &scissorCount, sizeof(uint32_t));
    if (scissorCount > 0 && pScissors) {
        plx_bb_append(&bb, pScissors, scissorCount * sizeof(VkRect2D));
    }
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_SCISSOR_WITH_COUNT, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetLineWidth(VkCommandBuffer commandBuffer, float lineWidth) {
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_LINE_WIDTH, &lineWidth, sizeof(lineWidth));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetDepthBias(
    VkCommandBuffer commandBuffer,
    float depthBiasConstantFactor,
    float depthBiasClamp,
    float depthBiasSlopeFactor
) {
    float v[3] = { depthBiasConstantFactor, depthBiasClamp, depthBiasSlopeFactor };
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_DEPTH_BIAS, v, sizeof(v));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetBlendConstants(VkCommandBuffer commandBuffer, const float blendConstants[4]) {
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_BLEND_CONSTANTS, blendConstants, sizeof(float) * 4);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetDepthBounds(
    VkCommandBuffer commandBuffer,
    float minDepthBounds,
    float maxDepthBounds
) {
    float v[2] = { minDepthBounds, maxDepthBounds };
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_DEPTH_BOUNDS, v, sizeof(v));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetStencilCompareMask(
    VkCommandBuffer commandBuffer,
    VkStencilFaceFlags faceMask,
    uint32_t compareMask
) {
    uint32_t v[2] = { faceMask, compareMask };
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_STENCIL_COMPARE_MASK, v, sizeof(v));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetStencilWriteMask(
    VkCommandBuffer commandBuffer,
    VkStencilFaceFlags faceMask,
    uint32_t writeMask
) {
    uint32_t v[2] = { faceMask, writeMask };
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_STENCIL_WRITE_MASK, v, sizeof(v));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetStencilReference(
    VkCommandBuffer commandBuffer,
    VkStencilFaceFlags faceMask,
    uint32_t reference
) {
    uint32_t v[2] = { faceMask, reference };
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_STENCIL_REFERENCE, v, sizeof(v));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetCullModeEXT(VkCommandBuffer commandBuffer, VkCullModeFlags cullMode) {
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_CULL_MODE, &cullMode, sizeof(cullMode));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetFrontFaceEXT(VkCommandBuffer commandBuffer, VkFrontFace frontFace) {
    uint32_t ff = (uint32_t)frontFace;
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_FRONT_FACE, &ff, sizeof(ff));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetPrimitiveTopologyEXT(
    VkCommandBuffer commandBuffer,
    VkPrimitiveTopology primitiveTopology
) {
    uint32_t pt = (uint32_t)primitiveTopology;
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_PRIMITIVE_TOPOLOGY, &pt, sizeof(pt));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetDepthTestEnableEXT(VkCommandBuffer commandBuffer, VkBool32 depthTestEnable) {
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_DEPTH_TEST_ENABLE, &depthTestEnable, sizeof(depthTestEnable));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetDepthWriteEnableEXT(VkCommandBuffer commandBuffer, VkBool32 depthWriteEnable) {
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_DEPTH_WRITE_ENABLE, &depthWriteEnable, sizeof(depthWriteEnable));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetDepthCompareOpEXT(VkCommandBuffer commandBuffer, VkCompareOp depthCompareOp) {
    uint32_t op = (uint32_t)depthCompareOp;
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_DEPTH_COMPARE_OP, &op, sizeof(op));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetDepthBoundsTestEnableEXT(VkCommandBuffer commandBuffer, VkBool32 depthBoundsTestEnable) {
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_DEPTH_BOUNDS_TEST_ENABLE, &depthBoundsTestEnable, sizeof(depthBoundsTestEnable));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetStencilTestEnableEXT(VkCommandBuffer commandBuffer, VkBool32 stencilTestEnable) {
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_STENCIL_TEST_ENABLE, &stencilTestEnable, sizeof(stencilTestEnable));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetStencilOpEXT(
    VkCommandBuffer commandBuffer,
    VkStencilFaceFlags faceMask,
    VkStencilOp failOp,
    VkStencilOp passOp,
    VkStencilOp depthFailOp,
    VkCompareOp compareOp
) {
    uint32_t v[5] = { faceMask, (uint32_t)failOp, (uint32_t)passOp, (uint32_t)depthFailOp, (uint32_t)compareOp };
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_STENCIL_OP, v, sizeof(v));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdDraw(
    VkCommandBuffer commandBuffer,
    uint32_t vertexCount,
    uint32_t instanceCount,
    uint32_t firstVertex,
    uint32_t firstInstance
) {
    uint32_t v[4] = { vertexCount, instanceCount, firstVertex, firstInstance };
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_DRAW, v, sizeof(v));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdDrawIndexed(
    VkCommandBuffer commandBuffer,
    uint32_t indexCount,
    uint32_t instanceCount,
    uint32_t firstIndex,
    int32_t vertexOffset,
    uint32_t firstInstance
) {
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &indexCount, sizeof(uint32_t));
    plx_bb_append(&bb, &instanceCount, sizeof(uint32_t));
    plx_bb_append(&bb, &firstIndex, sizeof(uint32_t));
    plx_bb_append(&bb, &vertexOffset, sizeof(int32_t));
    plx_bb_append(&bb, &firstInstance, sizeof(uint32_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_DRAW_INDEXED, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdDrawIndirect(
    VkCommandBuffer commandBuffer,
    VkBuffer buffer,
    VkDeviceSize offset,
    uint32_t drawCount,
    uint32_t stride
) {
    PlxByteBuf bb = { 0 };
    uint64_t bh = (uint64_t)(uintptr_t)buffer;
    plx_bb_append(&bb, &bh, sizeof(uint64_t));
    plx_bb_append(&bb, &offset, sizeof(uint64_t));
    plx_bb_append(&bb, &drawCount, sizeof(uint32_t));
    plx_bb_append(&bb, &stride, sizeof(uint32_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_DRAW_INDIRECT, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdDrawIndexedIndirect(
    VkCommandBuffer commandBuffer,
    VkBuffer buffer,
    VkDeviceSize offset,
    uint32_t drawCount,
    uint32_t stride
) {
    PlxByteBuf bb = { 0 };
    uint64_t bh = (uint64_t)(uintptr_t)buffer;
    plx_bb_append(&bb, &bh, sizeof(uint64_t));
    plx_bb_append(&bb, &offset, sizeof(uint64_t));
    plx_bb_append(&bb, &drawCount, sizeof(uint32_t));
    plx_bb_append(&bb, &stride, sizeof(uint32_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_DRAW_INDEXED_INDIRECT, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdDispatch(
    VkCommandBuffer commandBuffer,
    uint32_t groupCountX,
    uint32_t groupCountY,
    uint32_t groupCountZ
) {
    uint32_t v[3] = { groupCountX, groupCountY, groupCountZ };
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_DISPATCH, v, sizeof(v));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdDispatchIndirect(
    VkCommandBuffer commandBuffer,
    VkBuffer buffer,
    VkDeviceSize offset
) {
    uint64_t v[2] = { (uint64_t)(uintptr_t)buffer, offset };
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_DISPATCH_INDIRECT, v, sizeof(v));
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdCopyBuffer(
    VkCommandBuffer commandBuffer,
    VkBuffer srcBuffer,
    VkBuffer dstBuffer,
    uint32_t regionCount,
    const VkBufferCopy* pRegions
) {
    PlxByteBuf bb = { 0 };
    uint64_t sb = (uint64_t)(uintptr_t)srcBuffer;
    uint64_t db = (uint64_t)(uintptr_t)dstBuffer;
    plx_bb_append(&bb, &sb, sizeof(uint64_t));
    plx_bb_append(&bb, &db, sizeof(uint64_t));
    plx_bb_append(&bb, &regionCount, sizeof(uint32_t));
    if (regionCount > 0 && pRegions) plx_bb_append(&bb, pRegions, regionCount * sizeof(VkBufferCopy));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_COPY_BUFFER, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdCopyImage(
    VkCommandBuffer commandBuffer,
    VkImage srcImage,
    VkImageLayout srcImageLayout,
    VkImage dstImage,
    VkImageLayout dstImageLayout,
    uint32_t regionCount,
    const VkImageCopy* pRegions
) {
    PlxByteBuf bb = { 0 };
    uint64_t si = (uint64_t)(uintptr_t)srcImage;
    uint64_t di = (uint64_t)(uintptr_t)dstImage;
    uint32_t sl = (uint32_t)srcImageLayout;
    uint32_t dl = (uint32_t)dstImageLayout;
    plx_bb_append(&bb, &si, sizeof(uint64_t));
    plx_bb_append(&bb, &sl, sizeof(uint32_t));
    plx_bb_append(&bb, &di, sizeof(uint64_t));
    plx_bb_append(&bb, &dl, sizeof(uint32_t));
    plx_bb_append(&bb, &regionCount, sizeof(uint32_t));
    if (regionCount > 0 && pRegions) plx_bb_append(&bb, pRegions, regionCount * sizeof(VkImageCopy));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_COPY_IMAGE, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdCopyBufferToImage(
    VkCommandBuffer commandBuffer,
    VkBuffer srcBuffer,
    VkImage dstImage,
    VkImageLayout dstImageLayout,
    uint32_t regionCount,
    const VkBufferImageCopy* pRegions
) {
    PlxByteBuf bb = { 0 };
    uint64_t sb = (uint64_t)(uintptr_t)srcBuffer;
    uint64_t di = (uint64_t)(uintptr_t)dstImage;
    uint32_t dl = (uint32_t)dstImageLayout;
    plx_bb_append(&bb, &sb, sizeof(uint64_t));
    plx_bb_append(&bb, &di, sizeof(uint64_t));
    plx_bb_append(&bb, &dl, sizeof(uint32_t));
    plx_bb_append(&bb, &regionCount, sizeof(uint32_t));
    if (regionCount > 0 && pRegions) plx_bb_append(&bb, pRegions, regionCount * sizeof(VkBufferImageCopy));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_COPY_BUFFER_TO_IMAGE, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdCopyImageToBuffer(
    VkCommandBuffer commandBuffer,
    VkImage srcImage,
    VkImageLayout srcImageLayout,
    VkBuffer dstBuffer,
    uint32_t regionCount,
    const VkBufferImageCopy* pRegions
) {
    PlxByteBuf bb = { 0 };
    uint64_t si = (uint64_t)(uintptr_t)srcImage;
    uint64_t db = (uint64_t)(uintptr_t)dstBuffer;
    uint32_t sl = (uint32_t)srcImageLayout;
    plx_bb_append(&bb, &si, sizeof(uint64_t));
    plx_bb_append(&bb, &db, sizeof(uint64_t));
    plx_bb_append(&bb, &sl, sizeof(uint32_t));
    plx_bb_append(&bb, &regionCount, sizeof(uint32_t));
    if (regionCount > 0 && pRegions) plx_bb_append(&bb, pRegions, regionCount * sizeof(VkBufferImageCopy));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_COPY_IMAGE_TO_BUFFER, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdBlitImage(
    VkCommandBuffer commandBuffer,
    VkImage srcImage,
    VkImageLayout srcImageLayout,
    VkImage dstImage,
    VkImageLayout dstImageLayout,
    uint32_t regionCount,
    const VkImageBlit* pRegions,
    VkFilter filter
) {
    PlxByteBuf bb = { 0 };
    uint64_t si = (uint64_t)(uintptr_t)srcImage;
    uint64_t di = (uint64_t)(uintptr_t)dstImage;
    uint32_t sl = (uint32_t)srcImageLayout;
    uint32_t dl = (uint32_t)dstImageLayout;
    uint32_t fl = (uint32_t)filter;
    plx_bb_append(&bb, &si, sizeof(uint64_t));
    plx_bb_append(&bb, &sl, sizeof(uint32_t));
    plx_bb_append(&bb, &di, sizeof(uint64_t));
    plx_bb_append(&bb, &dl, sizeof(uint32_t));
    plx_bb_append(&bb, &regionCount, sizeof(uint32_t));
    plx_bb_append(&bb, &fl, sizeof(uint32_t));
    if (regionCount > 0 && pRegions) plx_bb_append(&bb, pRegions, regionCount * sizeof(VkImageBlit));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_BLIT_IMAGE, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdResolveImage(
    VkCommandBuffer commandBuffer,
    VkImage srcImage,
    VkImageLayout srcImageLayout,
    VkImage dstImage,
    VkImageLayout dstImageLayout,
    uint32_t regionCount,
    const VkImageResolve* pRegions
) {
    PlxByteBuf bb = { 0 };
    uint64_t si = (uint64_t)(uintptr_t)srcImage;
    uint64_t di = (uint64_t)(uintptr_t)dstImage;
    uint32_t sl = (uint32_t)srcImageLayout;
    uint32_t dl = (uint32_t)dstImageLayout;
    plx_bb_append(&bb, &si, sizeof(uint64_t));
    plx_bb_append(&bb, &sl, sizeof(uint32_t));
    plx_bb_append(&bb, &di, sizeof(uint64_t));
    plx_bb_append(&bb, &dl, sizeof(uint32_t));
    plx_bb_append(&bb, &regionCount, sizeof(uint32_t));
    if (regionCount > 0 && pRegions) plx_bb_append(&bb, pRegions, regionCount * sizeof(VkImageResolve));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_RESOLVE_IMAGE, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdClearColorImage(
    VkCommandBuffer commandBuffer,
    VkImage image,
    VkImageLayout imageLayout,
    const VkClearColorValue* pColor,
    uint32_t rangeCount,
    const VkImageSubresourceRange* pRanges
) {
    PlxByteBuf bb = { 0 };
    uint64_t im = (uint64_t)(uintptr_t)image;
    uint32_t lay = (uint32_t)imageLayout;
    plx_bb_append(&bb, &im, sizeof(uint64_t));
    plx_bb_append(&bb, &lay, sizeof(uint32_t));
    plx_bb_append(&bb, pColor, sizeof(VkClearColorValue));
    plx_bb_append(&bb, &rangeCount, sizeof(uint32_t));
    if (rangeCount > 0 && pRanges) plx_bb_append(&bb, pRanges, rangeCount * sizeof(VkImageSubresourceRange));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_CLEAR_COLOR_IMAGE, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdClearDepthStencilImage(
    VkCommandBuffer commandBuffer,
    VkImage image,
    VkImageLayout imageLayout,
    const VkClearDepthStencilValue* pDepthStencil,
    uint32_t rangeCount,
    const VkImageSubresourceRange* pRanges
) {
    PlxByteBuf bb = { 0 };
    uint64_t im = (uint64_t)(uintptr_t)image;
    uint32_t lay = (uint32_t)imageLayout;
    plx_bb_append(&bb, &im, sizeof(uint64_t));
    plx_bb_append(&bb, &lay, sizeof(uint32_t));
    plx_bb_append(&bb, pDepthStencil, sizeof(VkClearDepthStencilValue));
    plx_bb_append(&bb, &rangeCount, sizeof(uint32_t));
    if (rangeCount > 0 && pRanges) plx_bb_append(&bb, pRanges, rangeCount * sizeof(VkImageSubresourceRange));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_CLEAR_DEPTH_STENCIL_IMAGE, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdClearAttachments(
    VkCommandBuffer commandBuffer,
    uint32_t attachmentCount,
    const VkClearAttachment* pAttachments,
    uint32_t rectCount,
    const VkClearRect* pRects
) {
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &attachmentCount, sizeof(uint32_t));
    plx_bb_append(&bb, &rectCount, sizeof(uint32_t));
    if (attachmentCount > 0 && pAttachments) plx_bb_append(&bb, pAttachments, attachmentCount * sizeof(VkClearAttachment));
    if (rectCount > 0 && pRects) plx_bb_append(&bb, pRects, rectCount * sizeof(VkClearRect));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_CLEAR_ATTACHMENTS, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdFillBuffer(
    VkCommandBuffer commandBuffer,
    VkBuffer dstBuffer,
    VkDeviceSize dstOffset,
    VkDeviceSize size,
    uint32_t data
) {
    PlxByteBuf bb = { 0 };
    uint64_t bh = (uint64_t)(uintptr_t)dstBuffer;
    plx_bb_append(&bb, &bh, sizeof(uint64_t));
    plx_bb_append(&bb, &dstOffset, sizeof(uint64_t));
    plx_bb_append(&bb, &size, sizeof(uint64_t));
    plx_bb_append(&bb, &data, sizeof(uint32_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_FILL_BUFFER, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdUpdateBuffer(
    VkCommandBuffer commandBuffer,
    VkBuffer dstBuffer,
    VkDeviceSize dstOffset,
    VkDeviceSize dataSize,
    const void* pData
) {
    PlxByteBuf bb = { 0 };
    uint64_t db = (uint64_t)(uintptr_t)dstBuffer;
    plx_bb_append(&bb, &db, sizeof(uint64_t));
    plx_bb_append(&bb, &dstOffset, sizeof(uint64_t));
    plx_bb_append(&bb, &dataSize, sizeof(uint64_t));
    if (dataSize > 0 && pData) plx_bb_append(&bb, pData, (size_t)dataSize);
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_UPDATE_BUFFER, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdPipelineBarrier(
    VkCommandBuffer commandBuffer,
    VkPipelineStageFlags srcStageMask,
    VkPipelineStageFlags dstStageMask,
    VkDependencyFlags dependencyFlags,
    uint32_t memoryBarrierCount,
    const VkMemoryBarrier* pMemoryBarriers,
    uint32_t bufferMemoryBarrierCount,
    const VkBufferMemoryBarrier* pBufferMemoryBarriers,
    uint32_t imageMemoryBarrierCount,
    const VkImageMemoryBarrier* pImageMemoryBarriers
) {
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &srcStageMask, sizeof(uint32_t));
    plx_bb_append(&bb, &dstStageMask, sizeof(uint32_t));
    plx_bb_append(&bb, &dependencyFlags, sizeof(uint32_t));
    plx_bb_append(&bb, &memoryBarrierCount, sizeof(uint32_t));
    plx_bb_append(&bb, &bufferMemoryBarrierCount, sizeof(uint32_t));
    plx_bb_append(&bb, &imageMemoryBarrierCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < memoryBarrierCount; ++i) {
        plx_bb_append(&bb, &pMemoryBarriers[i].srcAccessMask, sizeof(uint32_t));
        plx_bb_append(&bb, &pMemoryBarriers[i].dstAccessMask, sizeof(uint32_t));
    }
    for (uint32_t i = 0; i < bufferMemoryBarrierCount; ++i) {
        uint64_t bh = (uint64_t)(uintptr_t)pBufferMemoryBarriers[i].buffer;
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].srcAccessMask, sizeof(uint32_t));
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].dstAccessMask, sizeof(uint32_t));
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].srcQueueFamilyIndex, sizeof(uint32_t));
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].dstQueueFamilyIndex, sizeof(uint32_t));
        plx_bb_append(&bb, &bh, sizeof(uint64_t));
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].offset, sizeof(uint64_t));
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].size, sizeof(uint64_t));
    }
    for (uint32_t i = 0; i < imageMemoryBarrierCount; ++i) {
        uint64_t ih = (uint64_t)(uintptr_t)pImageMemoryBarriers[i].image;
        plx_bb_append(&bb, &pImageMemoryBarriers[i].srcAccessMask, sizeof(uint32_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].dstAccessMask, sizeof(uint32_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].oldLayout, sizeof(uint32_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].newLayout, sizeof(uint32_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].srcQueueFamilyIndex, sizeof(uint32_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].dstQueueFamilyIndex, sizeof(uint32_t));
        plx_bb_append(&bb, &ih, sizeof(uint64_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].subresourceRange, sizeof(VkImageSubresourceRange));
    }
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_PIPELINE_BARRIER, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdSetEvent(
    VkCommandBuffer commandBuffer,
    VkEvent event,
    VkPipelineStageFlags stageMask
) {
    PlxByteBuf bb = { 0 };
    uint64_t eh = (uint64_t)(uintptr_t)event;
    plx_bb_append(&bb, &eh, sizeof(eh));
    plx_bb_append(&bb, &stageMask, sizeof(stageMask));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_SET_EVENT, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdResetEvent(
    VkCommandBuffer commandBuffer,
    VkEvent event,
    VkPipelineStageFlags stageMask
) {
    PlxByteBuf bb = { 0 };
    uint64_t eh = (uint64_t)(uintptr_t)event;
    plx_bb_append(&bb, &eh, sizeof(eh));
    plx_bb_append(&bb, &stageMask, sizeof(stageMask));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_RESET_EVENT, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdWaitEvents(
    VkCommandBuffer commandBuffer,
    uint32_t eventCount,
    const VkEvent* pEvents,
    VkPipelineStageFlags srcStageMask,
    VkPipelineStageFlags dstStageMask,
    uint32_t memoryBarrierCount,
    const VkMemoryBarrier* pMemoryBarriers,
    uint32_t bufferMemoryBarrierCount,
    const VkBufferMemoryBarrier* pBufferMemoryBarriers,
    uint32_t imageMemoryBarrierCount,
    const VkImageMemoryBarrier* pImageMemoryBarriers
) {
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &eventCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < eventCount; ++i) {
        uint64_t eh = pEvents ? (uint64_t)(uintptr_t)pEvents[i] : 0ULL;
        plx_bb_append(&bb, &eh, sizeof(uint64_t));
    }
    plx_bb_append(&bb, &srcStageMask, sizeof(uint32_t));
    plx_bb_append(&bb, &dstStageMask, sizeof(uint32_t));
    plx_bb_append(&bb, &memoryBarrierCount, sizeof(uint32_t));
    plx_bb_append(&bb, &bufferMemoryBarrierCount, sizeof(uint32_t));
    plx_bb_append(&bb, &imageMemoryBarrierCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < memoryBarrierCount; ++i) {
        plx_bb_append(&bb, &pMemoryBarriers[i].srcAccessMask, sizeof(uint32_t));
        plx_bb_append(&bb, &pMemoryBarriers[i].dstAccessMask, sizeof(uint32_t));
    }
    for (uint32_t i = 0; i < bufferMemoryBarrierCount; ++i) {
        uint64_t bh = (uint64_t)(uintptr_t)pBufferMemoryBarriers[i].buffer;
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].srcAccessMask, sizeof(uint32_t));
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].dstAccessMask, sizeof(uint32_t));
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].srcQueueFamilyIndex, sizeof(uint32_t));
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].dstQueueFamilyIndex, sizeof(uint32_t));
        plx_bb_append(&bb, &bh, sizeof(uint64_t));
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].offset, sizeof(uint64_t));
        plx_bb_append(&bb, &pBufferMemoryBarriers[i].size, sizeof(uint64_t));
    }
    for (uint32_t i = 0; i < imageMemoryBarrierCount; ++i) {
        uint64_t ih = (uint64_t)(uintptr_t)pImageMemoryBarriers[i].image;
        plx_bb_append(&bb, &pImageMemoryBarriers[i].srcAccessMask, sizeof(uint32_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].dstAccessMask, sizeof(uint32_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].oldLayout, sizeof(uint32_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].newLayout, sizeof(uint32_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].srcQueueFamilyIndex, sizeof(uint32_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].dstQueueFamilyIndex, sizeof(uint32_t));
        plx_bb_append(&bb, &ih, sizeof(uint64_t));
        plx_bb_append(&bb, &pImageMemoryBarriers[i].subresourceRange, sizeof(VkImageSubresourceRange));
    }
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_WAIT_EVENTS, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdBeginQuery(
    VkCommandBuffer commandBuffer,
    VkQueryPool queryPool,
    uint32_t query,
    VkQueryControlFlags flags
) {
    PlxByteBuf bb = { 0 };
    uint64_t qp = (uint64_t)(uintptr_t)queryPool;
    plx_bb_append(&bb, &qp, sizeof(uint64_t));
    plx_bb_append(&bb, &query, sizeof(uint32_t));
    plx_bb_append(&bb, &flags, sizeof(uint32_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_BEGIN_QUERY, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdEndQuery(
    VkCommandBuffer commandBuffer,
    VkQueryPool queryPool,
    uint32_t query
) {
    PlxByteBuf bb = { 0 };
    uint64_t qp = (uint64_t)(uintptr_t)queryPool;
    plx_bb_append(&bb, &qp, sizeof(uint64_t));
    plx_bb_append(&bb, &query, sizeof(uint32_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_END_QUERY, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdResetQueryPool(
    VkCommandBuffer commandBuffer,
    VkQueryPool queryPool,
    uint32_t firstQuery,
    uint32_t queryCount
) {
    PlxByteBuf bb = { 0 };
    uint64_t qp = (uint64_t)(uintptr_t)queryPool;
    plx_bb_append(&bb, &qp, sizeof(uint64_t));
    plx_bb_append(&bb, &firstQuery, sizeof(uint32_t));
    plx_bb_append(&bb, &queryCount, sizeof(uint32_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_RESET_QUERY_POOL, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdWriteTimestamp(
    VkCommandBuffer commandBuffer,
    VkPipelineStageFlagBits pipelineStage,
    VkQueryPool queryPool,
    uint32_t query
) {
    PlxByteBuf bb = { 0 };
    uint32_t st = (uint32_t)pipelineStage;
    uint64_t qp = (uint64_t)(uintptr_t)queryPool;
    plx_bb_append(&bb, &st, sizeof(uint32_t));
    plx_bb_append(&bb, &qp, sizeof(uint64_t));
    plx_bb_append(&bb, &query, sizeof(uint32_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_WRITE_TIMESTAMP, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdCopyQueryPoolResults(
    VkCommandBuffer commandBuffer,
    VkQueryPool queryPool,
    uint32_t firstQuery,
    uint32_t queryCount,
    VkBuffer dstBuffer,
    VkDeviceSize dstOffset,
    VkDeviceSize stride,
    VkQueryResultFlags flags
) {
    PlxByteBuf bb = { 0 };
    uint64_t qp = (uint64_t)(uintptr_t)queryPool;
    uint64_t db = (uint64_t)(uintptr_t)dstBuffer;
    plx_bb_append(&bb, &qp, sizeof(uint64_t));
    plx_bb_append(&bb, &firstQuery, sizeof(uint32_t));
    plx_bb_append(&bb, &queryCount, sizeof(uint32_t));
    plx_bb_append(&bb, &db, sizeof(uint64_t));
    plx_bb_append(&bb, &dstOffset, sizeof(uint64_t));
    plx_bb_append(&bb, &stride, sizeof(uint64_t));
    plx_bb_append(&bb, &flags, sizeof(uint32_t));
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_COPY_QUERY_POOL_RESULTS, bb.data, bb.size);
    free(bb.data);
}

static VKAPI_ATTR void VKAPI_CALL plx_vkCmdExecuteCommands(
    VkCommandBuffer commandBuffer,
    uint32_t commandBufferCount,
    const VkCommandBuffer* pCommandBuffers
) {
    if (!pCommandBuffers || commandBufferCount == 0) return;
    PlxByteBuf bb = { 0 };
    plx_bb_append(&bb, &commandBufferCount, sizeof(uint32_t));
    for (uint32_t i = 0; i < commandBufferCount; ++i) {
        PocketLxCommandBuffer* sub = (PocketLxCommandBuffer*)pCommandBuffers[i];
        uint64_t id = sub ? sub->handle_id : 0ULL;
        uint32_t sbytes = (sub && sub->stream.data) ? (uint32_t)sub->stream.size : 0u;
        plx_bb_append(&bb, &id, sizeof(uint64_t));
        plx_bb_append(&bb, &sbytes, sizeof(uint32_t));
        if (sbytes > 0) {
            plx_bb_append(&bb, sub->stream.data, sbytes);
        }
    }
    plx_cmd_emit((PocketLxCommandBuffer*)commandBuffer, CMD_EXECUTE_COMMANDS, bb.data, bb.size);
    free(bb.data);
}

/* =========================================================================
 * WSI: Wayland, XCB, Xlib, Swapchain
 * ========================================================================= */
static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateWaylandSurfaceKHR(
    VkInstance instance,
    const VkWaylandSurfaceCreateInfoKHR* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkSurfaceKHR* pSurface
) {
    (void)instance; (void)pAllocator;
    if (!pCreateInfo || !pSurface || !pCreateInfo->display || !pCreateInfo->surface) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    if (!plx_ensure_wayland_api()) return VK_ERROR_INITIALIZATION_FAILED;

    PocketLxSurface* surf = (PocketLxSurface*)calloc(1, sizeof(PocketLxSurface));
    if (!surf) return VK_ERROR_OUT_OF_HOST_MEMORY;
    surf->type = PLX_SURFACE_WAYLAND;
    surf->wl_display = pCreateInfo->display;
    surf->wl_surface = pCreateInfo->surface;
    surf->expected_nonce = plx_next_nonce();

    surf->wl_queue = g_wl.display_create_queue(surf->wl_display);
    surf->wl_display_wrapper = (struct wl_display*)g_wl.proxy_create_wrapper(surf->wl_display);
    if (!surf->wl_queue || !surf->wl_display_wrapper) {
        if (surf->wl_display_wrapper) g_wl.proxy_wrapper_destroy(surf->wl_display_wrapper);
        if (surf->wl_queue) g_wl.event_queue_destroy(surf->wl_queue);
        free(surf);
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    g_wl.proxy_set_queue((struct wl_proxy*)surf->wl_display_wrapper, surf->wl_queue);

    surf->wl_registry = g_wl.proxy_marshal_constructor(
        (struct wl_proxy*)surf->wl_display_wrapper, 1, g_wl.wl_registry_interface, NULL);
    if (!surf->wl_registry) {
        g_wl.proxy_wrapper_destroy(surf->wl_display_wrapper);
        g_wl.event_queue_destroy(surf->wl_queue);
        free(surf);
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    g_wl.proxy_add_listener(surf->wl_registry, g_wl_registry_listener, surf);
    g_wl.display_roundtrip_queue(surf->wl_display, surf->wl_queue);

    if (surf->wl_gpu) {
        uint32_t nonce_lo = (uint32_t)(surf->expected_nonce & 0xFFFFFFFFu);
        uint32_t nonce_hi = (uint32_t)(surf->expected_nonce >> 32);
        g_wl.proxy_marshal(surf->wl_gpu, ZWP_POCKETLX_GPU_V1_REQ_REGISTER_SURFACE,
                           surf->wl_surface, nonce_lo, nonce_hi);
        g_wl.display_roundtrip_queue(surf->wl_display, surf->wl_queue);
    }

    if (!surf->registered || surf->surface_token == 0) {
        if (surf->wl_gpu) g_wl.proxy_destroy(surf->wl_gpu);
        if (surf->wl_registry) g_wl.proxy_destroy(surf->wl_registry);
        g_wl.proxy_wrapper_destroy(surf->wl_display_wrapper);
        g_wl.event_queue_destroy(surf->wl_queue);
        free(surf);
        return VK_ERROR_SURFACE_LOST_KHR;
    }

    *pSurface = (VkSurfaceKHR)(uintptr_t)surf;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkBool32 VKAPI_CALL plx_vkGetPhysicalDeviceWaylandPresentationSupportKHR(
    VkPhysicalDevice physicalDevice,
    uint32_t queueFamilyIndex,
    struct wl_display* display
) {
    (void)queueFamilyIndex;
    return (physicalDevice != VK_NULL_HANDLE && display != NULL) ? VK_TRUE : VK_FALSE;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateXcbSurfaceKHR(
    VkInstance instance,
    const VkXcbSurfaceCreateInfoKHR* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkSurfaceKHR* pSurface
) {
    (void)instance; (void)pAllocator;
    if (!pCreateInfo || !pSurface || !pCreateInfo->connection || pCreateInfo->window == 0) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    PocketLxSurface* surf = (PocketLxSurface*)calloc(1, sizeof(PocketLxSurface));
    if (!surf) return VK_ERROR_OUT_OF_HOST_MEMORY;
    surf->type = PLX_SURFACE_XCB;
    surf->xcb_conn = pCreateInfo->connection;
    surf->xcb_window = pCreateInfo->window;
    *pSurface = (VkSurfaceKHR)(uintptr_t)surf;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkBool32 VKAPI_CALL plx_vkGetPhysicalDeviceXcbPresentationSupportKHR(
    VkPhysicalDevice physicalDevice,
    uint32_t queueFamilyIndex,
    xcb_connection_t* connection,
    xcb_visualid_t visual_id
) {
    (void)physicalDevice; (void)queueFamilyIndex; (void)visual_id;
    return (connection != NULL) ? VK_TRUE : VK_FALSE;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateXlibSurfaceKHR(
    VkInstance instance,
    const VkXlibSurfaceCreateInfoKHR* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkSurfaceKHR* pSurface
) {
    (void)instance; (void)pAllocator;
    if (!pCreateInfo || !pSurface || !pCreateInfo->dpy || pCreateInfo->window == 0) {
        return VK_ERROR_INITIALIZATION_FAILED;
    }
    PocketLxSurface* surf = (PocketLxSurface*)calloc(1, sizeof(PocketLxSurface));
    if (!surf) return VK_ERROR_OUT_OF_HOST_MEMORY;
    surf->type = PLX_SURFACE_XLIB;
    surf->xlib_dpy = pCreateInfo->dpy;
    surf->xlib_window = pCreateInfo->window;
    if (plx_ensure_xcb_api() && g_xcb.xget_xcb_connection) {
        surf->xcb_conn = g_xcb.xget_xcb_connection(pCreateInfo->dpy);
        surf->xcb_window = (xcb_window_t)pCreateInfo->window;
    }
    *pSurface = (VkSurfaceKHR)(uintptr_t)surf;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkBool32 VKAPI_CALL plx_vkGetPhysicalDeviceXlibPresentationSupportKHR(
    VkPhysicalDevice physicalDevice,
    uint32_t queueFamilyIndex,
    Display* dpy,
    VisualID visualID
) {
    (void)physicalDevice; (void)queueFamilyIndex; (void)visualID;
    return (dpy != NULL) ? VK_TRUE : VK_FALSE;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroySurfaceKHR(
    VkInstance instance,
    VkSurfaceKHR surface,
    const VkAllocationCallbacks* pAllocator
) {
    (void)instance; (void)pAllocator;
    PocketLxSurface* surf = (PocketLxSurface*)(uintptr_t)surface;
    if (!surf) return;
    if (surf->type == PLX_SURFACE_WAYLAND && g_wl.loaded) {
        if (surf->wl_gpu) g_wl.proxy_destroy(surf->wl_gpu);
        if (surf->wl_registry) g_wl.proxy_destroy(surf->wl_registry);
        if (surf->wl_display_wrapper) g_wl.proxy_wrapper_destroy(surf->wl_display_wrapper);
        if (surf->wl_queue) g_wl.event_queue_destroy(surf->wl_queue);
    }
    free(surf);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetPhysicalDeviceSurfaceSupportKHR(
    VkPhysicalDevice physicalDevice,
    uint32_t queueFamilyIndex,
    VkSurfaceKHR surface,
    VkBool32* pSupported
) {
    (void)physicalDevice; (void)queueFamilyIndex; (void)surface;
    if (pSupported) *pSupported = VK_TRUE;
    return VK_SUCCESS;
}

static void plx_query_surface_extent(PocketLxSurface* surf, uint32_t* w, uint32_t* h) {
    *w = 1280;
    *h = 720;
    if (!surf) return;
    if ((surf->type == PLX_SURFACE_XCB || surf->type == PLX_SURFACE_XLIB) &&
        surf->xcb_conn && surf->xcb_window && plx_ensure_xcb_api()) {
        plx_xcb_void_cookie ck = g_xcb.get_geometry(surf->xcb_conn, surf->xcb_window);
        plx_xcb_get_geometry_reply* rep = g_xcb.get_geometry_reply(surf->xcb_conn, ck, NULL);
        if (rep) {
            if (rep->width > 0) *w = rep->width;
            if (rep->height > 0) *h = rep->height;
            if (rep->depth > 0) surf->xcb_depth = rep->depth;
            free(rep);
        }
    }
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetPhysicalDeviceSurfaceCapabilitiesKHR(
    VkPhysicalDevice physicalDevice,
    VkSurfaceKHR surface,
    VkSurfaceCapabilitiesKHR* pSurfaceCapabilities
) {
    (void)physicalDevice;
    if (!pSurfaceCapabilities) return VK_ERROR_OUT_OF_HOST_MEMORY;
    PocketLxSurface* surf = (PocketLxSurface*)(uintptr_t)surface;
    uint32_t w = 1280, h = 720;
    plx_query_surface_extent(surf, &w, &h);

    pSurfaceCapabilities->minImageCount = 2;
    pSurfaceCapabilities->maxImageCount = PLX_MAX_SWAPCHAIN_IMAGES;
    pSurfaceCapabilities->currentExtent = (VkExtent2D){ w, h };
    pSurfaceCapabilities->minImageExtent = (VkExtent2D){ 1, 1 };
    pSurfaceCapabilities->maxImageExtent = (VkExtent2D){ 8192, 8192 };
    pSurfaceCapabilities->maxImageArrayLayers = 1;
    pSurfaceCapabilities->supportedTransforms = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    pSurfaceCapabilities->currentTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    pSurfaceCapabilities->supportedCompositeAlpha =
        VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR |
        VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR |
        VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
    pSurfaceCapabilities->supportedUsageFlags =
        VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT |
        VK_IMAGE_USAGE_TRANSFER_SRC_BIT |
        VK_IMAGE_USAGE_TRANSFER_DST_BIT |
        VK_IMAGE_USAGE_SAMPLED_BIT;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetPhysicalDeviceSurfaceCapabilities2KHR(
    VkPhysicalDevice physicalDevice,
    const VkPhysicalDeviceSurfaceInfo2KHR* pSurfaceInfo,
    VkSurfaceCapabilities2KHR* pSurfaceCapabilities
) {
    if (!pSurfaceInfo || !pSurfaceCapabilities) return VK_ERROR_OUT_OF_HOST_MEMORY;
    return plx_vkGetPhysicalDeviceSurfaceCapabilitiesKHR(
        physicalDevice, pSurfaceInfo->surface, &pSurfaceCapabilities->surfaceCapabilities);
}

static const VkSurfaceFormatKHR g_surface_formats[] = {
    { VK_FORMAT_R8G8B8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
    { VK_FORMAT_B8G8R8A8_UNORM, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
    { VK_FORMAT_R8G8B8A8_SRGB, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
    { VK_FORMAT_B8G8R8A8_SRGB, VK_COLOR_SPACE_SRGB_NONLINEAR_KHR },
};

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetPhysicalDeviceSurfaceFormatsKHR(
    VkPhysicalDevice physicalDevice,
    VkSurfaceKHR surface,
    uint32_t* pSurfaceFormatCount,
    VkSurfaceFormatKHR* pSurfaceFormats
) {
    (void)physicalDevice; (void)surface;
    if (!pSurfaceFormatCount) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t total = (uint32_t)(sizeof(g_surface_formats) / sizeof(g_surface_formats[0]));
    if (!pSurfaceFormats) {
        *pSurfaceFormatCount = total;
        return VK_SUCCESS;
    }
    uint32_t n = *pSurfaceFormatCount < total ? *pSurfaceFormatCount : total;
    memcpy(pSurfaceFormats, g_surface_formats, n * sizeof(VkSurfaceFormatKHR));
    *pSurfaceFormatCount = n;
    return (n < total) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetPhysicalDeviceSurfaceFormats2KHR(
    VkPhysicalDevice physicalDevice,
    const VkPhysicalDeviceSurfaceInfo2KHR* pSurfaceInfo,
    uint32_t* pSurfaceFormatCount,
    VkSurfaceFormat2KHR* pSurfaceFormats
) {
    (void)physicalDevice; (void)pSurfaceInfo;
    if (!pSurfaceFormatCount) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t total = (uint32_t)(sizeof(g_surface_formats) / sizeof(g_surface_formats[0]));
    if (!pSurfaceFormats) {
        *pSurfaceFormatCount = total;
        return VK_SUCCESS;
    }
    uint32_t n = *pSurfaceFormatCount < total ? *pSurfaceFormatCount : total;
    for (uint32_t i = 0; i < n; ++i) {
        pSurfaceFormats[i].sType = VK_STRUCTURE_TYPE_SURFACE_FORMAT_2_KHR;
        pSurfaceFormats[i].surfaceFormat = g_surface_formats[i];
    }
    *pSurfaceFormatCount = n;
    return (n < total) ? VK_INCOMPLETE : VK_SUCCESS;
}

static const VkPresentModeKHR g_present_modes[] = {
    VK_PRESENT_MODE_FIFO_KHR,
    VK_PRESENT_MODE_MAILBOX_KHR,
    VK_PRESENT_MODE_IMMEDIATE_KHR,
};

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetPhysicalDeviceSurfacePresentModesKHR(
    VkPhysicalDevice physicalDevice,
    VkSurfaceKHR surface,
    uint32_t* pPresentModeCount,
    VkPresentModeKHR* pPresentModes
) {
    (void)physicalDevice; (void)surface;
    if (!pPresentModeCount) return VK_ERROR_OUT_OF_HOST_MEMORY;
    uint32_t total = (uint32_t)(sizeof(g_present_modes) / sizeof(g_present_modes[0]));
    if (!pPresentModes) {
        *pPresentModeCount = total;
        return VK_SUCCESS;
    }
    uint32_t n = *pPresentModeCount < total ? *pPresentModeCount : total;
    memcpy(pPresentModes, g_present_modes, n * sizeof(VkPresentModeKHR));
    *pPresentModeCount = n;
    return (n < total) ? VK_INCOMPLETE : VK_SUCCESS;
}

static void plx_init_x11_staging(PocketLxDevice* dev, PocketLxSwapchain* sc) {
    size_t sz = (size_t)sc->width * sc->height * 4u;
    if (sz == 0) return;

    VkBufferCreateInfo bci = {
        .sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO,
        .size = sz,
        .usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT,
        .sharingMode = VK_SHARING_MODE_EXCLUSIVE,
    };
    VkBuffer stage_buf = VK_NULL_HANDLE;
    if (plx_vkCreateBuffer((VkDevice)dev, &bci, NULL, &stage_buf) != VK_SUCCESS) return;

    plx_ensure_pd_mem_props(dev->phys_dev);
    uint32_t host_mti = 0;
    for (uint32_t i = 0; i < dev->phys_dev->mem_props.memoryTypeCount; ++i) {
        if (dev->phys_dev->mem_props.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) {
            host_mti = i;
            break;
        }
    }
    VkMemoryAllocateInfo mai = {
        .sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO,
        .allocationSize = sz,
        .memoryTypeIndex = host_mti,
    };
    VkDeviceMemory dmem = VK_NULL_HANDLE;
    if (plx_vkAllocateMemory((VkDevice)dev, &mai, NULL, &dmem) != VK_SUCCESS) {
        plx_vkDestroyBuffer((VkDevice)dev, stage_buf, NULL);
        return;
    }
    plx_vkBindBufferMemory((VkDevice)dev, stage_buf, dmem, 0);
    void* mapped = NULL;
    plx_vkMapMemory((VkDevice)dev, dmem, 0, sz, 0, &mapped);
    if (dmem != VK_NULL_HANDLE) {
        ((PocketLxMemory*)(uintptr_t)dmem)->is_internal_readback = true;
    }

    VkCommandPool cp = VK_NULL_HANDLE;
    VkCommandPoolCreateInfo cpci = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO,
        .flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT,
        .queueFamilyIndex = 0,
    };
    plx_vkCreateCommandPool((VkDevice)dev, &cpci, NULL, &cp);

    VkCommandBuffer cb = VK_NULL_HANDLE;
    if (cp != VK_NULL_HANDLE) {
        VkCommandBufferAllocateInfo cbai = {
            .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO,
            .commandPool = cp,
            .level = VK_COMMAND_BUFFER_LEVEL_PRIMARY,
            .commandBufferCount = 1,
        };
        plx_vkAllocateCommandBuffers((VkDevice)dev, &cbai, &cb);
    }

    VkFence fn = VK_NULL_HANDLE;
    VkFenceCreateInfo fci = { .sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO };
    plx_vkCreateFence((VkDevice)dev, &fci, NULL, &fn);

    sc->x11_stage_buf = (uint64_t)(uintptr_t)stage_buf;
    sc->x11_stage_mem = (PocketLxMemory*)(uintptr_t)dmem;
    sc->x11_stage_ptr = mapped;
    sc->x11_stage_size = sz;
    sc->x11_cmd_pool = (uint64_t)(uintptr_t)cp;
    sc->x11_cmd_buf = (PocketLxCommandBuffer*)cb;
    sc->x11_fence = (uint64_t)(uintptr_t)fn;
    sc->x11_bgra_tmp = (uint8_t*)malloc(sz);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkCreateSwapchainKHR(
    VkDevice device,
    const VkSwapchainCreateInfoKHR* pCreateInfo,
    const VkAllocationCallbacks* pAllocator,
    VkSwapchainKHR* pSwapchain
) {
    (void)pAllocator;
    PocketLxDevice* dev = (PocketLxDevice*)device;
    if (!dev || !pCreateInfo || !pSwapchain) return VK_ERROR_INITIALIZATION_FAILED;
    PocketLxSurface* surf = (PocketLxSurface*)(uintptr_t)pCreateInfo->surface;
    if (!surf) return VK_ERROR_SURFACE_LOST_KHR;

    bool is_x11 = (surf->type == PLX_SURFACE_XCB || surf->type == PLX_SURFACE_XLIB);
    uint32_t w = pCreateInfo->imageExtent.width ? pCreateInfo->imageExtent.width : 1280u;
    uint32_t h = pCreateInfo->imageExtent.height ? pCreateInfo->imageExtent.height : 720u;

    GpuCreateSwapchainReq req = {
        .device_handle = dev->handle_id,
        .surface_token = is_x11 ? 0ULL : surf->surface_token,
        .min_image_count = pCreateInfo->minImageCount ? pCreateInfo->minImageCount : 2u,
        .image_format = (uint32_t)pCreateInfo->imageFormat,
        .width = w,
        .height = h,
        .image_usage = pCreateInfo->imageUsage | (is_x11 ? VK_IMAGE_USAGE_TRANSFER_SRC_BIT : 0u),
        .present_mode = (uint32_t)pCreateInfo->presentMode,
    };
    GpuCreateSwapchainResp resp;
    memset(&resp, 0, sizeof(resp));
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_CREATE_SWAPCHAIN, &req, sizeof(req), &resp, sizeof(resp), &rb);
    if (res != VK_SUCCESS || resp.swapchain_handle == 0 || resp.image_count == 0) {
        return (res != VK_SUCCESS) ? res : VK_ERROR_INITIALIZATION_FAILED;
    }

    uint32_t icnt = resp.image_count > PLX_MAX_SWAPCHAIN_IMAGES ? PLX_MAX_SWAPCHAIN_IMAGES : resp.image_count;
    uint8_t img_resp[sizeof(uint32_t) + PLX_MAX_SWAPCHAIN_IMAGES * sizeof(GpuSwapchainImageInfo)];
    uint32_t irb = 0;
    res = plx_gpu_rpc(OP_GET_SWAPCHAIN_IMAGES, &resp.swapchain_handle, sizeof(resp.swapchain_handle),
                      img_resp, sizeof(img_resp), &irb);
    if (res != VK_SUCCESS || irb < sizeof(uint32_t) + sizeof(GpuSwapchainImageInfo)) {
        plx_gpu_rpc(OP_DESTROY_SWAPCHAIN, &resp.swapchain_handle, sizeof(resp.swapchain_handle), NULL, 0, NULL);
        return (res != VK_SUCCESS) ? res : VK_ERROR_INITIALIZATION_FAILED;
    }

    PocketLxSwapchain* sc = (PocketLxSwapchain*)calloc(1, sizeof(PocketLxSwapchain));
    if (!sc) {
        plx_gpu_rpc(OP_DESTROY_SWAPCHAIN, &resp.swapchain_handle, sizeof(resp.swapchain_handle), NULL, 0, NULL);
        return VK_ERROR_OUT_OF_HOST_MEMORY;
    }
    sc->handle_id = resp.swapchain_handle;
    sc->surface = surf;
    sc->width = resp.width ? resp.width : w;
    sc->height = resp.height ? resp.height : h;
    sc->format = (rb >= sizeof(resp) && resp.image_format != 0)
        ? (VkFormat)resp.image_format
        : pCreateInfo->imageFormat;
    sc->image_count = icnt;

    const GpuSwapchainImageInfo* infos = (const GpuSwapchainImageInfo*)(img_resp + sizeof(uint32_t));
    for (uint32_t i = 0; i < icnt; ++i) {
        sc->image_handles[i] = infos[i].image_handle;
        sc->buffer_tokens[i] = infos[i].buffer_token;
    }

    sc->xcb_shm_fd = -1;
    if (is_x11 && surf->xcb_conn && surf->xcb_window && plx_ensure_xcb_api()) {
        if (surf->xcb_depth == 0) {
            uint32_t qw = sc->width, qh = sc->height;
            plx_query_surface_extent(surf, &qw, &qh);
        }
        uint8_t depth = surf->xcb_depth ? surf->xcb_depth : 24u;
        sc->xcb_gc = g_xcb.generate_id(surf->xcb_conn);
        g_xcb.create_gc(surf->xcb_conn, sc->xcb_gc, surf->xcb_window, 0, NULL);

        size_t shm_sz = (size_t)sc->width * (size_t)sc->height * 4u;
        if (shm_sz > 0 && g_xcb.shm_attach_fd_checked && g_xcb.shm_detach &&
            g_xcb.shm_put_image && g_xcb.request_check) {
            int sfd = plx_memfd_create("plx-x11-shm", MFD_CLOEXEC);
            if (sfd >= 0) {
                if (ftruncate(sfd, (off_t)shm_sz) == 0) {
                    uint8_t* sptr = (uint8_t*)mmap(NULL, shm_sz, PROT_READ | PROT_WRITE, MAP_SHARED, sfd, 0);
                    if (sptr != MAP_FAILED) {
                        int dup_fd = fcntl(sfd, F_DUPFD_CLOEXEC, 0);
                        if (dup_fd >= 0) {
                            uint32_t seg = g_xcb.generate_id(surf->xcb_conn);
                            plx_xcb_void_cookie ck = g_xcb.shm_attach_fd_checked(surf->xcb_conn, seg, dup_fd, 1);
                            plx_xcb_generic_error* err = g_xcb.request_check(surf->xcb_conn, ck);
                            if (!err) {
                                sc->xcb_shm_seg = seg;
                                sc->xcb_shm_fd = sfd;
                                sc->xcb_shm_ptr = sptr;
                                sc->xcb_shm_size = shm_sz;
                                sc->xcb_shm_ok = true;
                                sfd = -1;
                            } else {
                                free(err);
                                munmap(sptr, shm_sz);
                            }
                        } else {
                            munmap(sptr, shm_sz);
                        }
                    }
                }
                if (sfd >= 0) close(sfd);
            }
        }
        if (!sc->xcb_shm_ok && g_xcb.create_pixmap && g_xcb.free_pixmap && g_xcb.copy_area) {
            sc->xcb_pixmap = g_xcb.generate_id(surf->xcb_conn);
            g_xcb.create_pixmap(surf->xcb_conn, depth, sc->xcb_pixmap, surf->xcb_window,
                                (uint16_t)sc->width, (uint16_t)sc->height);
        }
        g_xcb.flush(surf->xcb_conn);
        plx_init_x11_staging(dev, sc);
    }

    *pSwapchain = (VkSwapchainKHR)(uintptr_t)sc;
    return VK_SUCCESS;
}

static VKAPI_ATTR void VKAPI_CALL plx_vkDestroySwapchainKHR(
    VkDevice device,
    VkSwapchainKHR swapchain,
    const VkAllocationCallbacks* pAllocator
) {
    (void)pAllocator;
    PocketLxDevice* dev = (PocketLxDevice*)device;
    PocketLxSwapchain* sc = (PocketLxSwapchain*)(uintptr_t)swapchain;
    if (!dev || !sc) return;

    if (sc->x11_fence) plx_vkDestroyFence(device, (VkFence)(uintptr_t)sc->x11_fence, NULL);
    if (sc->x11_cmd_buf && sc->x11_cmd_pool) {
        VkCommandBuffer cb = (VkCommandBuffer)sc->x11_cmd_buf;
        plx_vkFreeCommandBuffers(device, (VkCommandPool)(uintptr_t)sc->x11_cmd_pool, 1, &cb);
    }
    if (sc->x11_cmd_pool) plx_vkDestroyCommandPool(device, (VkCommandPool)(uintptr_t)sc->x11_cmd_pool, NULL);
    if (sc->x11_stage_buf) plx_vkDestroyBuffer(device, (VkBuffer)(uintptr_t)sc->x11_stage_buf, NULL);
    if (sc->x11_stage_mem) plx_vkFreeMemory(device, (VkDeviceMemory)(uintptr_t)sc->x11_stage_mem, NULL);
    free(sc->x11_bgra_tmp);

    plx_gpu_rpc(OP_DESTROY_SWAPCHAIN, &sc->handle_id, sizeof(sc->handle_id), NULL, 0, NULL);

    if (sc->surface && sc->surface->type == PLX_SURFACE_WAYLAND && g_wl.loaded) {
        for (uint32_t i = 0; i < PLX_MAX_SWAPCHAIN_IMAGES; ++i) {
            if (sc->wl_buffers[i]) {
                g_wl.proxy_marshal(sc->wl_buffers[i], 0);
                g_wl.proxy_destroy(sc->wl_buffers[i]);
                sc->wl_buffers[i] = NULL;
            }
        }
    }
    if (sc->surface && sc->surface->xcb_conn && g_xcb.loaded) {
        if (sc->xcb_shm_ok) {
            if (g_xcb.shm_detach && sc->xcb_shm_seg) {
                g_xcb.shm_detach(sc->surface->xcb_conn, sc->xcb_shm_seg);
            }
            if (sc->xcb_shm_ptr && sc->xcb_shm_size > 0) {
                munmap(sc->xcb_shm_ptr, sc->xcb_shm_size);
                sc->xcb_shm_ptr = NULL;
            }
            if (sc->xcb_shm_fd >= 0) {
                close(sc->xcb_shm_fd);
                sc->xcb_shm_fd = -1;
            }
            sc->xcb_shm_ok = false;
        }
        if (sc->xcb_pixmap && g_xcb.free_pixmap) {
            g_xcb.free_pixmap(sc->surface->xcb_conn, sc->xcb_pixmap);
            sc->xcb_pixmap = 0;
        }
        if (sc->xcb_gc) {
            g_xcb.free_gc(sc->surface->xcb_conn, sc->xcb_gc);
        }
        g_xcb.flush(sc->surface->xcb_conn);
    }
    free(sc);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetSwapchainImagesKHR(
    VkDevice device,
    VkSwapchainKHR swapchain,
    uint32_t* pSwapchainImageCount,
    VkImage* pSwapchainImages
) {
    (void)device;
    PocketLxSwapchain* sc = (PocketLxSwapchain*)(uintptr_t)swapchain;
    if (!sc || !pSwapchainImageCount) return VK_ERROR_SURFACE_LOST_KHR;
    if (!pSwapchainImages) {
        *pSwapchainImageCount = sc->image_count;
        return VK_SUCCESS;
    }
    uint32_t n = *pSwapchainImageCount < sc->image_count ? *pSwapchainImageCount : sc->image_count;
    for (uint32_t i = 0; i < n; ++i) {
        pSwapchainImages[i] = (VkImage)(uintptr_t)sc->image_handles[i];
    }
    *pSwapchainImageCount = n;
    return (n < sc->image_count) ? VK_INCOMPLETE : VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkAcquireNextImageKHR(
    VkDevice device,
    VkSwapchainKHR swapchain,
    uint64_t timeout,
    VkSemaphore semaphore,
    VkFence fence,
    uint32_t* pImageIndex
) {
    PocketLxDevice* dev = (PocketLxDevice*)device;
    PocketLxSwapchain* sc = (PocketLxSwapchain*)(uintptr_t)swapchain;
    if (!dev || !sc || !pImageIndex) return VK_ERROR_SURFACE_LOST_KHR;

    GpuAcquireNextImageReq req = {
        .device_handle = dev->handle_id,
        .swapchain_handle = sc->handle_id,
        .timeout_ns = timeout,
        .semaphore_handle = (uint64_t)(uintptr_t)semaphore,
        .fence_handle = (uint64_t)(uintptr_t)fence,
    };
    GpuAcquireNextImageResp resp;
    memset(&resp, 0, sizeof(resp));
    uint32_t rb = 0;
    VkResult res = plx_gpu_rpc(OP_ACQUIRE_NEXT_IMAGE, &req, sizeof(req), &resp, sizeof(resp), &rb);
    if (res == VK_SUCCESS || res == VK_SUBOPTIMAL_KHR) {
        *pImageIndex = resp.image_index < sc->image_count ? resp.image_index : 0u;
    }
    return res;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkAcquireNextImage2KHR(
    VkDevice device,
    const VkAcquireNextImageInfoKHR* pAcquireInfo,
    uint32_t* pImageIndex
) {
    if (!pAcquireInfo) return VK_ERROR_SURFACE_LOST_KHR;
    return plx_vkAcquireNextImageKHR(
        device, pAcquireInfo->swapchain, pAcquireInfo->timeout,
        pAcquireInfo->semaphore, pAcquireInfo->fence, pImageIndex);
}

static void plx_present_x11_blit(PocketLxQueue* q, PocketLxSwapchain* sc, uint32_t img_idx, uint32_t w, uint32_t h) {
    PocketLxSurface* surf = sc->surface;
    if (!surf || !surf->xcb_conn || !surf->xcb_window || !sc->xcb_gc ||
        !sc->x11_stage_buf || !sc->x11_stage_ptr || !sc->x11_cmd_buf || !sc->x11_fence ||
        img_idx >= sc->image_count || !plx_ensure_xcb_api()) {
        return;
    }

    VkCommandBuffer cb = (VkCommandBuffer)sc->x11_cmd_buf;
    VkCommandBufferBeginInfo bi = {
        .sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO,
        .flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT,
    };
    plx_vkBeginCommandBuffer(cb, &bi);

    VkImage img = (VkImage)(uintptr_t)sc->image_handles[img_idx];
    VkImageMemoryBarrier to_src = {
        .sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER,
        .srcAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
        .dstAccessMask = VK_ACCESS_TRANSFER_READ_BIT,
        .oldLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
        .newLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        .srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED,
        .image = img,
        .subresourceRange = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1 },
    };
    plx_vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                             0, 0, NULL, 0, NULL, 1, &to_src);

    VkBufferImageCopy reg = {
        .bufferOffset = 0,
        .bufferRowLength = w,
        .bufferImageHeight = h,
        .imageSubresource = { VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1 },
        .imageOffset = { 0, 0, 0 },
        .imageExtent = { w, h, 1 },
    };
    plx_vkCmdCopyImageToBuffer(cb, img, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                               (VkBuffer)(uintptr_t)sc->x11_stage_buf, 1, &reg);

    VkImageMemoryBarrier to_pres = to_src;
    to_pres.srcAccessMask = VK_ACCESS_TRANSFER_READ_BIT;
    to_pres.dstAccessMask = VK_ACCESS_MEMORY_READ_BIT;
    to_pres.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    to_pres.newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
    plx_vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                             0, 0, NULL, 0, NULL, 1, &to_pres);
    plx_vkEndCommandBuffer(cb);

    VkFence fn = (VkFence)(uintptr_t)sc->x11_fence;
    plx_vkResetFences((VkDevice)q->device, 1, &fn);
    VkSubmitInfo si = {
        .sType = VK_STRUCTURE_TYPE_SUBMIT_INFO,
        .commandBufferCount = 1,
        .pCommandBuffers = &cb,
    };
    if (plx_queue_submit_internal((VkQueue)q, 1, &si, fn, false) != VK_SUCCESS) return;
    if (plx_vkWaitForFences((VkDevice)q->device, 1, &fn, VK_TRUE, UINT64_MAX) != VK_SUCCESS) return;

    if (surf->xcb_depth == 0) {
        uint32_t qw = w, qh = h;
        plx_query_surface_extent(surf, &qw, &qh);
    }
    uint8_t depth = surf->xcb_depth ? surf->xcb_depth : 24u;
    bool keep_alpha = (depth == 32u);
    size_t px_count = (size_t)w * h;
    size_t total_bytes = px_count * 4u;
    bool is_bgra = (sc->format == VK_FORMAT_B8G8R8A8_UNORM || sc->format == VK_FORMAT_B8G8R8A8_SRGB);
    const uint8_t* src = (const uint8_t*)sc->x11_stage_ptr;

    if (sc->xcb_shm_ok && sc->xcb_shm_ptr && g_xcb.shm_put_image &&
        w == sc->width && h == sc->height && sc->xcb_shm_size >= total_bytes) {
        uint8_t* dst = sc->xcb_shm_ptr;
        if (is_bgra && keep_alpha) {
            memcpy(dst, src, total_bytes);
        } else if (is_bgra) {
            for (size_t i = 0; i < px_count; ++i) {
                dst[i * 4 + 0] = src[i * 4 + 0];
                dst[i * 4 + 1] = src[i * 4 + 1];
                dst[i * 4 + 2] = src[i * 4 + 2];
                dst[i * 4 + 3] = 0xFF;
            }
        } else if (keep_alpha) {
            for (size_t i = 0; i < px_count; ++i) {
                dst[i * 4 + 0] = src[i * 4 + 2];
                dst[i * 4 + 1] = src[i * 4 + 1];
                dst[i * 4 + 2] = src[i * 4 + 0];
                dst[i * 4 + 3] = src[i * 4 + 3];
            }
        } else {
            for (size_t i = 0; i < px_count; ++i) {
                dst[i * 4 + 0] = src[i * 4 + 2];
                dst[i * 4 + 1] = src[i * 4 + 1];
                dst[i * 4 + 2] = src[i * 4 + 0];
                dst[i * 4 + 3] = 0xFF;
            }
        }
        g_xcb.shm_put_image(
            surf->xcb_conn, surf->xcb_window, sc->xcb_gc,
            (uint16_t)w, (uint16_t)h, 0, 0, (uint16_t)w, (uint16_t)h,
            0, 0, depth, 2, 0, sc->xcb_shm_seg, 0);
        g_xcb.flush(surf->xcb_conn);
        if (g_xcb.get_input_focus && g_xcb.get_input_focus_reply) {
            plx_xcb_void_cookie fck = g_xcb.get_input_focus(surf->xcb_conn);
            void* frep = g_xcb.get_input_focus_reply(surf->xcb_conn, fck, NULL);
            free(frep);
        }
        return;
    }

    uint8_t* dst = sc->x11_bgra_tmp ? sc->x11_bgra_tmp : (uint8_t*)sc->x11_stage_ptr;
    if (sc->x11_bgra_tmp) {
        if (is_bgra && keep_alpha) {
            memcpy(dst, src, total_bytes);
        } else if (is_bgra) {
            for (size_t i = 0; i < px_count; ++i) {
                dst[i * 4 + 0] = src[i * 4 + 0];
                dst[i * 4 + 1] = src[i * 4 + 1];
                dst[i * 4 + 2] = src[i * 4 + 2];
                dst[i * 4 + 3] = 0xFF;
            }
        } else if (keep_alpha) {
            for (size_t i = 0; i < px_count; ++i) {
                dst[i * 4 + 0] = src[i * 4 + 2];
                dst[i * 4 + 1] = src[i * 4 + 1];
                dst[i * 4 + 2] = src[i * 4 + 0];
                dst[i * 4 + 3] = src[i * 4 + 3];
            }
        } else {
            for (size_t i = 0; i < px_count; ++i) {
                dst[i * 4 + 0] = src[i * 4 + 2];
                dst[i * 4 + 1] = src[i * 4 + 1];
                dst[i * 4 + 2] = src[i * 4 + 0];
                dst[i * 4 + 3] = 0xFF;
            }
        }
    }

    uint32_t row_bytes = w * 4u;
    uint32_t max_strip = 512u * 1024u;
    if (g_xcb.get_max_request_length) {
        uint32_t xmax = g_xcb.get_max_request_length(surf->xcb_conn) * 4u;
        if (xmax > 4096u && xmax - 1024u < max_strip) max_strip = xmax - 1024u;
    }
    uint32_t strip_rows = max_strip / row_bytes;
    if (strip_rows == 0) strip_rows = 1;
    if (strip_rows > h) strip_rows = h;

    uint32_t target = (sc->xcb_pixmap && g_xcb.copy_area && w == sc->width && h == sc->height)
        ? sc->xcb_pixmap
        : surf->xcb_window;
    for (uint32_t y = 0; y < h; y += strip_rows) {
        uint32_t rows = (y + strip_rows <= h) ? strip_rows : (h - y);
        g_xcb.put_image(
            surf->xcb_conn, 2, target, sc->xcb_gc,
            (uint16_t)w, (uint16_t)rows, 0, (int16_t)y, 0, depth,
            rows * row_bytes, dst + (size_t)y * row_bytes);
    }
    if (target == sc->xcb_pixmap) {
        g_xcb.copy_area(
            surf->xcb_conn, sc->xcb_pixmap, surf->xcb_window, sc->xcb_gc,
            0, 0, 0, 0, (uint16_t)w, (uint16_t)h);
    }
    g_xcb.flush(surf->xcb_conn);
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkQueuePresentKHR(
    VkQueue queue,
    const VkPresentInfoKHR* pPresentInfo
) {
    PocketLxQueue* q = (PocketLxQueue*)queue;
    if (!q || !q->device || !pPresentInfo) return VK_ERROR_DEVICE_LOST;

    VkResult overall = VK_SUCCESS;
    for (uint32_t i = 0; i < pPresentInfo->swapchainCount; ++i) {
        PocketLxSwapchain* sc = (PocketLxSwapchain*)(uintptr_t)pPresentInfo->pSwapchains[i];
        uint32_t img_idx = pPresentInfo->pImageIndices ? pPresentInfo->pImageIndices[i] : 0u;
        if (!sc || !sc->surface) {
            if (pPresentInfo->pResults) pPresentInfo->pResults[i] = VK_ERROR_SURFACE_LOST_KHR;
            overall = VK_ERROR_SURFACE_LOST_KHR;
            continue;
        }

        PlxByteBuf bb = { 0 };
        GpuQueuePresentReq preq = {
            .queue_handle = q->handle_id,
            .swapchain_handle = sc->handle_id,
            .image_index = img_idx,
            .wait_semaphore_count = pPresentInfo->waitSemaphoreCount,
        };
        plx_bb_append(&bb, &preq, sizeof(preq));
        for (uint32_t s = 0; s < pPresentInfo->waitSemaphoreCount; ++s) {
            uint64_t sh = (uint64_t)(uintptr_t)pPresentInfo->pWaitSemaphores[s];
            plx_bb_append(&bb, &sh, sizeof(uint64_t));
        }

        GpuQueuePresentResp presp;
        memset(&presp, 0, sizeof(presp));
        uint32_t rb = 0;
        VkResult res = plx_gpu_rpc(OP_QUEUE_PRESENT, bb.data, (uint32_t)bb.size, &presp, sizeof(presp), &rb);
        free(bb.data);

        if (res != VK_SUCCESS && res != VK_SUBOPTIMAL_KHR) {
            if (pPresentInfo->pResults) pPresentInfo->pResults[i] = res;
            overall = res;
            continue;
        }

        uint32_t pw = presp.width ? presp.width : sc->width;
        uint32_t ph = presp.height ? presp.height : sc->height;
        uint64_t btok = presp.buffer_token ? presp.buffer_token :
                        (img_idx < PLX_MAX_SWAPCHAIN_IMAGES ? sc->buffer_tokens[img_idx] : 0ULL);

        if (sc->surface->type == PLX_SURFACE_WAYLAND && g_wl.loaded &&
            sc->surface->wl_gpu && sc->surface->wl_surface && btok != 0) {
            struct wl_proxy* wl_buf = NULL;
            if (img_idx < PLX_MAX_SWAPCHAIN_IMAGES) {
                if (sc->wl_buffers[img_idx] && sc->buffer_tokens[img_idx] == btok) {
                    wl_buf = sc->wl_buffers[img_idx];
                } else {
                    if (sc->wl_buffers[img_idx]) {
                        g_wl.proxy_marshal(sc->wl_buffers[img_idx], 0);
                        g_wl.proxy_destroy(sc->wl_buffers[img_idx]);
                    }
                    uint32_t t_lo = (uint32_t)(btok & 0xFFFFFFFFu);
                    uint32_t t_hi = (uint32_t)(btok >> 32);
                    wl_buf = g_wl.proxy_marshal_constructor(
                        sc->surface->wl_gpu,
                        ZWP_POCKETLX_GPU_V1_REQ_CREATE_BUFFER,
                        g_wl.wl_buffer_interface,
                        NULL, t_lo, t_hi, pw, ph);
                    sc->wl_buffers[img_idx] = wl_buf;
                    sc->buffer_tokens[img_idx] = btok;
                }
            }
            if (wl_buf) {
                g_wl.proxy_marshal((struct wl_proxy*)sc->surface->wl_surface, 1, wl_buf, 0, 0);
                g_wl.proxy_marshal((struct wl_proxy*)sc->surface->wl_surface, 2, 0, 0, (int32_t)pw, (int32_t)ph);
                g_wl.proxy_marshal((struct wl_proxy*)sc->surface->wl_surface, 6);
                g_wl.display_flush(sc->surface->wl_display);
            }
        } else if (sc->surface->type == PLX_SURFACE_XCB || sc->surface->type == PLX_SURFACE_XLIB) {
            plx_present_x11_blit(q, sc, img_idx, pw, ph);
        }

        if (pPresentInfo->pResults) pPresentInfo->pResults[i] = res;
    }

    return overall;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetDeviceGroupPresentCapabilitiesKHR(
    VkDevice device,
    VkDeviceGroupPresentCapabilitiesKHR* pDeviceGroupPresentCapabilities
) {
    (void)device;
    if (!pDeviceGroupPresentCapabilities) return VK_ERROR_OUT_OF_HOST_MEMORY;
    memset(pDeviceGroupPresentCapabilities, 0, sizeof(*pDeviceGroupPresentCapabilities));
    pDeviceGroupPresentCapabilities->sType = VK_STRUCTURE_TYPE_DEVICE_GROUP_PRESENT_CAPABILITIES_KHR;
    pDeviceGroupPresentCapabilities->presentMask[0] = 1;
    pDeviceGroupPresentCapabilities->modes = VK_DEVICE_GROUP_PRESENT_MODE_LOCAL_BIT_KHR;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetDeviceGroupSurfacePresentModesKHR(
    VkDevice device,
    VkSurfaceKHR surface,
    VkDeviceGroupPresentModeFlagsKHR* pModes
) {
    (void)device; (void)surface;
    if (pModes) *pModes = VK_DEVICE_GROUP_PRESENT_MODE_LOCAL_BIT_KHR;
    return VK_SUCCESS;
}

static VKAPI_ATTR VkResult VKAPI_CALL plx_vkGetPhysicalDevicePresentRectanglesKHR(
    VkPhysicalDevice physicalDevice,
    VkSurfaceKHR surface,
    uint32_t* pRectCount,
    VkRect2D* pRects
) {
    (void)physicalDevice;
    if (!pRectCount) return VK_ERROR_OUT_OF_HOST_MEMORY;
    if (!pRects) {
        *pRectCount = 1;
        return VK_SUCCESS;
    }
    if (*pRectCount == 0) return VK_INCOMPLETE;
    uint32_t w = 1280, h = 720;
    plx_query_surface_extent((PocketLxSurface*)(uintptr_t)surface, &w, &h);
    pRects[0] = (VkRect2D){ { 0, 0 }, { w, h } };
    *pRectCount = 1;
    return VK_SUCCESS;
}

/* =========================================================================
 * Proc Address Tables & Khronos ICD Entrypoints
 * ========================================================================= */
typedef struct PlxProcEntry {
    const char* name;
    PFN_vkVoidFunction fn;
} PlxProcEntry;

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL plx_vkGetDeviceProcAddr(VkDevice device, const char* pName);
static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL plx_vkGetInstanceProcAddr(VkInstance instance, const char* pName);

static const PlxProcEntry g_device_procs[] = {
    { "vkGetDeviceProcAddr", (PFN_vkVoidFunction)plx_vkGetDeviceProcAddr },
    { "vkDestroyDevice", (PFN_vkVoidFunction)plx_vkDestroyDevice },
    { "vkGetDeviceQueue", (PFN_vkVoidFunction)plx_vkGetDeviceQueue },
    { "vkGetDeviceQueue2", (PFN_vkVoidFunction)plx_vkGetDeviceQueue2 },
    { "vkQueueSubmit", (PFN_vkVoidFunction)plx_vkQueueSubmit },
    { "vkQueueWaitIdle", (PFN_vkVoidFunction)plx_vkQueueWaitIdle },
    { "vkDeviceWaitIdle", (PFN_vkVoidFunction)plx_vkDeviceWaitIdle },
    { "vkQueueBindSparse", (PFN_vkVoidFunction)plx_vkQueueBindSparse },
    { "vkAllocateMemory", (PFN_vkVoidFunction)plx_vkAllocateMemory },
    { "vkFreeMemory", (PFN_vkVoidFunction)plx_vkFreeMemory },
    { "vkMapMemory", (PFN_vkVoidFunction)plx_vkMapMemory },
    { "vkUnmapMemory", (PFN_vkVoidFunction)plx_vkUnmapMemory },
    { "vkFlushMappedMemoryRanges", (PFN_vkVoidFunction)plx_vkFlushMappedMemoryRanges },
    { "vkInvalidateMappedMemoryRanges", (PFN_vkVoidFunction)plx_vkInvalidateMappedMemoryRanges },
    { "vkGetDeviceMemoryCommitment", (PFN_vkVoidFunction)plx_vkGetDeviceMemoryCommitment },
    { "vkGetMemoryFdKHR", (PFN_vkVoidFunction)plx_vkGetMemoryFdKHR },
    { "vkGetMemoryFdPropertiesKHR", (PFN_vkVoidFunction)plx_vkGetMemoryFdPropertiesKHR },
    { "vkCreateBuffer", (PFN_vkVoidFunction)plx_vkCreateBuffer },
    { "vkDestroyBuffer", (PFN_vkVoidFunction)plx_vkDestroyBuffer },
    { "vkGetBufferMemoryRequirements", (PFN_vkVoidFunction)plx_vkGetBufferMemoryRequirements },
    { "vkGetBufferMemoryRequirements2", (PFN_vkVoidFunction)plx_vkGetBufferMemoryRequirements2 },
    { "vkGetBufferMemoryRequirements2KHR", (PFN_vkVoidFunction)plx_vkGetBufferMemoryRequirements2 },
    { "vkBindBufferMemory", (PFN_vkVoidFunction)plx_vkBindBufferMemory },
    { "vkBindBufferMemory2", (PFN_vkVoidFunction)plx_vkBindBufferMemory2 },
    { "vkBindBufferMemory2KHR", (PFN_vkVoidFunction)plx_vkBindBufferMemory2 },
    { "vkCreateBufferView", (PFN_vkVoidFunction)plx_vkCreateBufferView },
    { "vkDestroyBufferView", (PFN_vkVoidFunction)plx_vkDestroyBufferView },
    { "vkCreateImage", (PFN_vkVoidFunction)plx_vkCreateImage },
    { "vkDestroyImage", (PFN_vkVoidFunction)plx_vkDestroyImage },
    { "vkGetImageMemoryRequirements", (PFN_vkVoidFunction)plx_vkGetImageMemoryRequirements },
    { "vkGetImageMemoryRequirements2", (PFN_vkVoidFunction)plx_vkGetImageMemoryRequirements2 },
    { "vkGetImageMemoryRequirements2KHR", (PFN_vkVoidFunction)plx_vkGetImageMemoryRequirements2 },
    { "vkBindImageMemory", (PFN_vkVoidFunction)plx_vkBindImageMemory },
    { "vkBindImageMemory2", (PFN_vkVoidFunction)plx_vkBindImageMemory2 },
    { "vkBindImageMemory2KHR", (PFN_vkVoidFunction)plx_vkBindImageMemory2 },
    { "vkGetImageSubresourceLayout", (PFN_vkVoidFunction)plx_vkGetImageSubresourceLayout },
    { "vkCreateImageView", (PFN_vkVoidFunction)plx_vkCreateImageView },
    { "vkDestroyImageView", (PFN_vkVoidFunction)plx_vkDestroyImageView },
    { "vkCreateSampler", (PFN_vkVoidFunction)plx_vkCreateSampler },
    { "vkDestroySampler", (PFN_vkVoidFunction)plx_vkDestroySampler },
    { "vkCreateSamplerYcbcrConversion", (PFN_vkVoidFunction)plx_vkCreateSamplerYcbcrConversion },
    { "vkCreateSamplerYcbcrConversionKHR", (PFN_vkVoidFunction)plx_vkCreateSamplerYcbcrConversion },
    { "vkDestroySamplerYcbcrConversion", (PFN_vkVoidFunction)plx_vkDestroySamplerYcbcrConversion },
    { "vkDestroySamplerYcbcrConversionKHR", (PFN_vkVoidFunction)plx_vkDestroySamplerYcbcrConversion },
    { "vkCreateShaderModule", (PFN_vkVoidFunction)plx_vkCreateShaderModule },
    { "vkDestroyShaderModule", (PFN_vkVoidFunction)plx_vkDestroyShaderModule },
    { "vkCreatePipelineCache", (PFN_vkVoidFunction)plx_vkCreatePipelineCache },
    { "vkDestroyPipelineCache", (PFN_vkVoidFunction)plx_vkDestroyPipelineCache },
    { "vkGetPipelineCacheData", (PFN_vkVoidFunction)plx_vkGetPipelineCacheData },
    { "vkMergePipelineCaches", (PFN_vkVoidFunction)plx_vkMergePipelineCaches },
    { "vkCreateGraphicsPipelines", (PFN_vkVoidFunction)plx_vkCreateGraphicsPipelines },
    { "vkCreateComputePipelines", (PFN_vkVoidFunction)plx_vkCreateComputePipelines },
    { "vkDestroyPipeline", (PFN_vkVoidFunction)plx_vkDestroyPipeline },
    { "vkCreatePipelineLayout", (PFN_vkVoidFunction)plx_vkCreatePipelineLayout },
    { "vkDestroyPipelineLayout", (PFN_vkVoidFunction)plx_vkDestroyPipelineLayout },
    { "vkCreateRenderPass", (PFN_vkVoidFunction)plx_vkCreateRenderPass },
    { "vkCreateRenderPass2", (PFN_vkVoidFunction)plx_vkCreateRenderPass2 },
    { "vkCreateRenderPass2KHR", (PFN_vkVoidFunction)plx_vkCreateRenderPass2 },
    { "vkDestroyRenderPass", (PFN_vkVoidFunction)plx_vkDestroyRenderPass },
    { "vkGetRenderAreaGranularity", (PFN_vkVoidFunction)plx_vkGetRenderAreaGranularity },
    { "vkGetRenderingAreaGranularity", (PFN_vkVoidFunction)plx_vkGetRenderingAreaGranularity },
    { "vkGetRenderingAreaGranularityKHR", (PFN_vkVoidFunction)plx_vkGetRenderingAreaGranularity },
    { "vkCreateFramebuffer", (PFN_vkVoidFunction)plx_vkCreateFramebuffer },
    { "vkDestroyFramebuffer", (PFN_vkVoidFunction)plx_vkDestroyFramebuffer },
    { "vkCreateDescriptorSetLayout", (PFN_vkVoidFunction)plx_vkCreateDescriptorSetLayout },
    { "vkDestroyDescriptorSetLayout", (PFN_vkVoidFunction)plx_vkDestroyDescriptorSetLayout },
    { "vkGetDescriptorSetLayoutSupport", (PFN_vkVoidFunction)plx_vkGetDescriptorSetLayoutSupport },
    { "vkGetDescriptorSetLayoutSupportKHR", (PFN_vkVoidFunction)plx_vkGetDescriptorSetLayoutSupport },
    { "vkCreateDescriptorPool", (PFN_vkVoidFunction)plx_vkCreateDescriptorPool },
    { "vkDestroyDescriptorPool", (PFN_vkVoidFunction)plx_vkDestroyDescriptorPool },
    { "vkResetDescriptorPool", (PFN_vkVoidFunction)plx_vkResetDescriptorPool },
    { "vkAllocateDescriptorSets", (PFN_vkVoidFunction)plx_vkAllocateDescriptorSets },
    { "vkFreeDescriptorSets", (PFN_vkVoidFunction)plx_vkFreeDescriptorSets },
    { "vkUpdateDescriptorSets", (PFN_vkVoidFunction)plx_vkUpdateDescriptorSets },
    { "vkCreateDescriptorUpdateTemplate", (PFN_vkVoidFunction)plx_vkCreateDescriptorUpdateTemplate },
    { "vkCreateDescriptorUpdateTemplateKHR", (PFN_vkVoidFunction)plx_vkCreateDescriptorUpdateTemplate },
    { "vkDestroyDescriptorUpdateTemplate", (PFN_vkVoidFunction)plx_vkDestroyDescriptorUpdateTemplate },
    { "vkDestroyDescriptorUpdateTemplateKHR", (PFN_vkVoidFunction)plx_vkDestroyDescriptorUpdateTemplate },
    { "vkUpdateDescriptorSetWithTemplate", (PFN_vkVoidFunction)plx_vkUpdateDescriptorSetWithTemplate },
    { "vkUpdateDescriptorSetWithTemplateKHR", (PFN_vkVoidFunction)plx_vkUpdateDescriptorSetWithTemplate },
    { "vkCreateFence", (PFN_vkVoidFunction)plx_vkCreateFence },
    { "vkDestroyFence", (PFN_vkVoidFunction)plx_vkDestroyFence },
    { "vkResetFences", (PFN_vkVoidFunction)plx_vkResetFences },
    { "vkGetFenceStatus", (PFN_vkVoidFunction)plx_vkGetFenceStatus },
    { "vkWaitForFences", (PFN_vkVoidFunction)plx_vkWaitForFences },
    { "vkCreateSemaphore", (PFN_vkVoidFunction)plx_vkCreateSemaphore },
    { "vkDestroySemaphore", (PFN_vkVoidFunction)plx_vkDestroySemaphore },
    { "vkGetSemaphoreCounterValue", (PFN_vkVoidFunction)plx_vkGetSemaphoreCounterValue },
    { "vkGetSemaphoreCounterValueKHR", (PFN_vkVoidFunction)plx_vkGetSemaphoreCounterValue },
    { "vkWaitSemaphores", (PFN_vkVoidFunction)plx_vkWaitSemaphores },
    { "vkWaitSemaphoresKHR", (PFN_vkVoidFunction)plx_vkWaitSemaphores },
    { "vkSignalSemaphore", (PFN_vkVoidFunction)plx_vkSignalSemaphore },
    { "vkSignalSemaphoreKHR", (PFN_vkVoidFunction)plx_vkSignalSemaphore },
    { "vkCreateEvent", (PFN_vkVoidFunction)plx_vkCreateEvent },
    { "vkDestroyEvent", (PFN_vkVoidFunction)plx_vkDestroyEvent },
    { "vkGetEventStatus", (PFN_vkVoidFunction)plx_vkGetEventStatus },
    { "vkSetEvent", (PFN_vkVoidFunction)plx_vkSetEvent },
    { "vkResetEvent", (PFN_vkVoidFunction)plx_vkResetEvent },
    { "vkCreateQueryPool", (PFN_vkVoidFunction)plx_vkCreateQueryPool },
    { "vkDestroyQueryPool", (PFN_vkVoidFunction)plx_vkDestroyQueryPool },
    { "vkGetQueryPoolResults", (PFN_vkVoidFunction)plx_vkGetQueryPoolResults },
    { "vkResetQueryPool", (PFN_vkVoidFunction)plx_vkResetQueryPool },
    { "vkResetQueryPoolEXT", (PFN_vkVoidFunction)plx_vkResetQueryPool },
    { "vkCreateCommandPool", (PFN_vkVoidFunction)plx_vkCreateCommandPool },
    { "vkDestroyCommandPool", (PFN_vkVoidFunction)plx_vkDestroyCommandPool },
    { "vkResetCommandPool", (PFN_vkVoidFunction)plx_vkResetCommandPool },
    { "vkTrimCommandPool", (PFN_vkVoidFunction)plx_vkTrimCommandPool },
    { "vkTrimCommandPoolKHR", (PFN_vkVoidFunction)plx_vkTrimCommandPool },
    { "vkAllocateCommandBuffers", (PFN_vkVoidFunction)plx_vkAllocateCommandBuffers },
    { "vkFreeCommandBuffers", (PFN_vkVoidFunction)plx_vkFreeCommandBuffers },
    { "vkBeginCommandBuffer", (PFN_vkVoidFunction)plx_vkBeginCommandBuffer },
    { "vkEndCommandBuffer", (PFN_vkVoidFunction)plx_vkEndCommandBuffer },
    { "vkResetCommandBuffer", (PFN_vkVoidFunction)plx_vkResetCommandBuffer },
    { "vkCmdBeginRenderPass", (PFN_vkVoidFunction)plx_vkCmdBeginRenderPass },
    { "vkCmdBeginRenderPass2", (PFN_vkVoidFunction)plx_vkCmdBeginRenderPass2 },
    { "vkCmdBeginRenderPass2KHR", (PFN_vkVoidFunction)plx_vkCmdBeginRenderPass2 },
    { "vkCmdNextSubpass", (PFN_vkVoidFunction)plx_vkCmdNextSubpass },
    { "vkCmdNextSubpass2", (PFN_vkVoidFunction)plx_vkCmdNextSubpass2 },
    { "vkCmdNextSubpass2KHR", (PFN_vkVoidFunction)plx_vkCmdNextSubpass2 },
    { "vkCmdEndRenderPass", (PFN_vkVoidFunction)plx_vkCmdEndRenderPass },
    { "vkCmdEndRenderPass2", (PFN_vkVoidFunction)plx_vkCmdEndRenderPass2 },
    { "vkCmdEndRenderPass2KHR", (PFN_vkVoidFunction)plx_vkCmdEndRenderPass2 },
    { "vkCmdBeginRendering", (PFN_vkVoidFunction)plx_vkCmdBeginRendering },
    { "vkCmdBeginRenderingKHR", (PFN_vkVoidFunction)plx_vkCmdBeginRendering },
    { "vkCmdEndRendering", (PFN_vkVoidFunction)plx_vkCmdEndRendering },
    { "vkCmdEndRenderingKHR", (PFN_vkVoidFunction)plx_vkCmdEndRendering },
    { "vkCmdBindPipeline", (PFN_vkVoidFunction)plx_vkCmdBindPipeline },
    { "vkCmdBindDescriptorSets", (PFN_vkVoidFunction)plx_vkCmdBindDescriptorSets },
    { "vkCmdBindVertexBuffers", (PFN_vkVoidFunction)plx_vkCmdBindVertexBuffers },
    { "vkCmdBindVertexBuffers2", (PFN_vkVoidFunction)plx_vkCmdBindVertexBuffers2EXT },
    { "vkCmdBindVertexBuffers2EXT", (PFN_vkVoidFunction)plx_vkCmdBindVertexBuffers2EXT },
    { "vkCmdBindIndexBuffer", (PFN_vkVoidFunction)plx_vkCmdBindIndexBuffer },
    { "vkCmdPushConstants", (PFN_vkVoidFunction)plx_vkCmdPushConstants },
    { "vkCmdSetViewport", (PFN_vkVoidFunction)plx_vkCmdSetViewport },
    { "vkCmdSetViewportWithCount", (PFN_vkVoidFunction)plx_vkCmdSetViewportWithCountEXT },
    { "vkCmdSetViewportWithCountEXT", (PFN_vkVoidFunction)plx_vkCmdSetViewportWithCountEXT },
    { "vkCmdSetScissor", (PFN_vkVoidFunction)plx_vkCmdSetScissor },
    { "vkCmdSetScissorWithCount", (PFN_vkVoidFunction)plx_vkCmdSetScissorWithCountEXT },
    { "vkCmdSetScissorWithCountEXT", (PFN_vkVoidFunction)plx_vkCmdSetScissorWithCountEXT },
    { "vkCmdSetLineWidth", (PFN_vkVoidFunction)plx_vkCmdSetLineWidth },
    { "vkCmdSetDepthBias", (PFN_vkVoidFunction)plx_vkCmdSetDepthBias },
    { "vkCmdSetBlendConstants", (PFN_vkVoidFunction)plx_vkCmdSetBlendConstants },
    { "vkCmdSetDepthBounds", (PFN_vkVoidFunction)plx_vkCmdSetDepthBounds },
    { "vkCmdSetStencilCompareMask", (PFN_vkVoidFunction)plx_vkCmdSetStencilCompareMask },
    { "vkCmdSetStencilWriteMask", (PFN_vkVoidFunction)plx_vkCmdSetStencilWriteMask },
    { "vkCmdSetStencilReference", (PFN_vkVoidFunction)plx_vkCmdSetStencilReference },
    { "vkCmdSetCullMode", (PFN_vkVoidFunction)plx_vkCmdSetCullModeEXT },
    { "vkCmdSetCullModeEXT", (PFN_vkVoidFunction)plx_vkCmdSetCullModeEXT },
    { "vkCmdSetFrontFace", (PFN_vkVoidFunction)plx_vkCmdSetFrontFaceEXT },
    { "vkCmdSetFrontFaceEXT", (PFN_vkVoidFunction)plx_vkCmdSetFrontFaceEXT },
    { "vkCmdSetPrimitiveTopology", (PFN_vkVoidFunction)plx_vkCmdSetPrimitiveTopologyEXT },
    { "vkCmdSetPrimitiveTopologyEXT", (PFN_vkVoidFunction)plx_vkCmdSetPrimitiveTopologyEXT },
    { "vkCmdSetDepthTestEnable", (PFN_vkVoidFunction)plx_vkCmdSetDepthTestEnableEXT },
    { "vkCmdSetDepthTestEnableEXT", (PFN_vkVoidFunction)plx_vkCmdSetDepthTestEnableEXT },
    { "vkCmdSetDepthWriteEnable", (PFN_vkVoidFunction)plx_vkCmdSetDepthWriteEnableEXT },
    { "vkCmdSetDepthWriteEnableEXT", (PFN_vkVoidFunction)plx_vkCmdSetDepthWriteEnableEXT },
    { "vkCmdSetDepthCompareOp", (PFN_vkVoidFunction)plx_vkCmdSetDepthCompareOpEXT },
    { "vkCmdSetDepthCompareOpEXT", (PFN_vkVoidFunction)plx_vkCmdSetDepthCompareOpEXT },
    { "vkCmdSetDepthBoundsTestEnable", (PFN_vkVoidFunction)plx_vkCmdSetDepthBoundsTestEnableEXT },
    { "vkCmdSetDepthBoundsTestEnableEXT", (PFN_vkVoidFunction)plx_vkCmdSetDepthBoundsTestEnableEXT },
    { "vkCmdSetStencilTestEnable", (PFN_vkVoidFunction)plx_vkCmdSetStencilTestEnableEXT },
    { "vkCmdSetStencilTestEnableEXT", (PFN_vkVoidFunction)plx_vkCmdSetStencilTestEnableEXT },
    { "vkCmdSetStencilOp", (PFN_vkVoidFunction)plx_vkCmdSetStencilOpEXT },
    { "vkCmdSetStencilOpEXT", (PFN_vkVoidFunction)plx_vkCmdSetStencilOpEXT },
    { "vkCmdDraw", (PFN_vkVoidFunction)plx_vkCmdDraw },
    { "vkCmdDrawIndexed", (PFN_vkVoidFunction)plx_vkCmdDrawIndexed },
    { "vkCmdDrawIndirect", (PFN_vkVoidFunction)plx_vkCmdDrawIndirect },
    { "vkCmdDrawIndexedIndirect", (PFN_vkVoidFunction)plx_vkCmdDrawIndexedIndirect },
    { "vkCmdDispatch", (PFN_vkVoidFunction)plx_vkCmdDispatch },
    { "vkCmdDispatchIndirect", (PFN_vkVoidFunction)plx_vkCmdDispatchIndirect },
    { "vkCmdCopyBuffer", (PFN_vkVoidFunction)plx_vkCmdCopyBuffer },
    { "vkCmdCopyImage", (PFN_vkVoidFunction)plx_vkCmdCopyImage },
    { "vkCmdCopyBufferToImage", (PFN_vkVoidFunction)plx_vkCmdCopyBufferToImage },
    { "vkCmdCopyImageToBuffer", (PFN_vkVoidFunction)plx_vkCmdCopyImageToBuffer },
    { "vkCmdBlitImage", (PFN_vkVoidFunction)plx_vkCmdBlitImage },
    { "vkCmdResolveImage", (PFN_vkVoidFunction)plx_vkCmdResolveImage },
    { "vkCmdClearColorImage", (PFN_vkVoidFunction)plx_vkCmdClearColorImage },
    { "vkCmdClearDepthStencilImage", (PFN_vkVoidFunction)plx_vkCmdClearDepthStencilImage },
    { "vkCmdClearAttachments", (PFN_vkVoidFunction)plx_vkCmdClearAttachments },
    { "vkCmdFillBuffer", (PFN_vkVoidFunction)plx_vkCmdFillBuffer },
    { "vkCmdUpdateBuffer", (PFN_vkVoidFunction)plx_vkCmdUpdateBuffer },
    { "vkCmdPipelineBarrier", (PFN_vkVoidFunction)plx_vkCmdPipelineBarrier },
    { "vkCmdSetEvent", (PFN_vkVoidFunction)plx_vkCmdSetEvent },
    { "vkCmdResetEvent", (PFN_vkVoidFunction)plx_vkCmdResetEvent },
    { "vkCmdWaitEvents", (PFN_vkVoidFunction)plx_vkCmdWaitEvents },
    { "vkCmdBeginQuery", (PFN_vkVoidFunction)plx_vkCmdBeginQuery },
    { "vkCmdEndQuery", (PFN_vkVoidFunction)plx_vkCmdEndQuery },
    { "vkCmdResetQueryPool", (PFN_vkVoidFunction)plx_vkCmdResetQueryPool },
    { "vkCmdWriteTimestamp", (PFN_vkVoidFunction)plx_vkCmdWriteTimestamp },
    { "vkCmdCopyQueryPoolResults", (PFN_vkVoidFunction)plx_vkCmdCopyQueryPoolResults },
    { "vkCmdExecuteCommands", (PFN_vkVoidFunction)plx_vkCmdExecuteCommands },
    { "vkCreateSwapchainKHR", (PFN_vkVoidFunction)plx_vkCreateSwapchainKHR },
    { "vkDestroySwapchainKHR", (PFN_vkVoidFunction)plx_vkDestroySwapchainKHR },
    { "vkGetSwapchainImagesKHR", (PFN_vkVoidFunction)plx_vkGetSwapchainImagesKHR },
    { "vkAcquireNextImageKHR", (PFN_vkVoidFunction)plx_vkAcquireNextImageKHR },
    { "vkAcquireNextImage2KHR", (PFN_vkVoidFunction)plx_vkAcquireNextImage2KHR },
    { "vkQueuePresentKHR", (PFN_vkVoidFunction)plx_vkQueuePresentKHR },
    { "vkGetDeviceGroupPresentCapabilitiesKHR", (PFN_vkVoidFunction)plx_vkGetDeviceGroupPresentCapabilitiesKHR },
    { "vkGetDeviceGroupSurfacePresentModesKHR", (PFN_vkVoidFunction)plx_vkGetDeviceGroupSurfacePresentModesKHR },
};

static const PlxProcEntry g_physdev_procs[] = {
    { "vkGetPhysicalDeviceProperties", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceProperties },
    { "vkGetPhysicalDeviceProperties2", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceProperties2 },
    { "vkGetPhysicalDeviceProperties2KHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceProperties2 },
    { "vkGetPhysicalDeviceFeatures", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceFeatures },
    { "vkGetPhysicalDeviceFeatures2", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceFeatures2 },
    { "vkGetPhysicalDeviceFeatures2KHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceFeatures2 },
    { "vkGetPhysicalDeviceFormatProperties", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceFormatProperties },
    { "vkGetPhysicalDeviceFormatProperties2", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceFormatProperties2 },
    { "vkGetPhysicalDeviceFormatProperties2KHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceFormatProperties2 },
    { "vkGetPhysicalDeviceImageFormatProperties", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceImageFormatProperties },
    { "vkGetPhysicalDeviceImageFormatProperties2", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceImageFormatProperties2 },
    { "vkGetPhysicalDeviceImageFormatProperties2KHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceImageFormatProperties2 },
    { "vkGetPhysicalDeviceQueueFamilyProperties", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceQueueFamilyProperties },
    { "vkGetPhysicalDeviceQueueFamilyProperties2", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceQueueFamilyProperties2 },
    { "vkGetPhysicalDeviceQueueFamilyProperties2KHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceQueueFamilyProperties2 },
    { "vkGetPhysicalDeviceMemoryProperties", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceMemoryProperties },
    { "vkGetPhysicalDeviceMemoryProperties2", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceMemoryProperties2 },
    { "vkGetPhysicalDeviceMemoryProperties2KHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceMemoryProperties2 },
    { "vkGetPhysicalDeviceSparseImageFormatProperties", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceSparseImageFormatProperties },
    { "vkGetPhysicalDeviceSparseImageFormatProperties2", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceSparseImageFormatProperties2 },
    { "vkGetPhysicalDeviceSparseImageFormatProperties2KHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceSparseImageFormatProperties2 },
    { "vkGetPhysicalDeviceExternalBufferProperties", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceExternalBufferProperties },
    { "vkGetPhysicalDeviceExternalBufferPropertiesKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceExternalBufferProperties },
    { "vkGetPhysicalDeviceExternalSemaphoreProperties", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceExternalSemaphoreProperties },
    { "vkGetPhysicalDeviceExternalSemaphorePropertiesKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceExternalSemaphoreProperties },
    { "vkGetPhysicalDeviceExternalFenceProperties", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceExternalFenceProperties },
    { "vkGetPhysicalDeviceExternalFencePropertiesKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceExternalFenceProperties },
    { "vkEnumerateDeviceExtensionProperties", (PFN_vkVoidFunction)plx_vkEnumerateDeviceExtensionProperties },
    { "vkEnumerateDeviceLayerProperties", (PFN_vkVoidFunction)plx_vkEnumerateDeviceLayerProperties },
    { "vkCreateDevice", (PFN_vkVoidFunction)plx_vkCreateDevice },
    { "vkGetPhysicalDeviceSurfaceSupportKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceSurfaceSupportKHR },
    { "vkGetPhysicalDeviceSurfaceCapabilitiesKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceSurfaceCapabilitiesKHR },
    { "vkGetPhysicalDeviceSurfaceCapabilities2KHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceSurfaceCapabilities2KHR },
    { "vkGetPhysicalDeviceSurfaceFormatsKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceSurfaceFormatsKHR },
    { "vkGetPhysicalDeviceSurfaceFormats2KHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceSurfaceFormats2KHR },
    { "vkGetPhysicalDeviceSurfacePresentModesKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceSurfacePresentModesKHR },
    { "vkGetPhysicalDeviceWaylandPresentationSupportKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceWaylandPresentationSupportKHR },
    { "vkGetPhysicalDeviceXcbPresentationSupportKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceXcbPresentationSupportKHR },
    { "vkGetPhysicalDeviceXlibPresentationSupportKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDeviceXlibPresentationSupportKHR },
    { "vkGetPhysicalDevicePresentRectanglesKHR", (PFN_vkVoidFunction)plx_vkGetPhysicalDevicePresentRectanglesKHR },
};

static const PlxProcEntry g_instance_procs[] = {
    { "vkGetInstanceProcAddr", (PFN_vkVoidFunction)plx_vkGetInstanceProcAddr },
    { "vkEnumerateInstanceVersion", (PFN_vkVoidFunction)plx_vkEnumerateInstanceVersion },
    { "vkEnumerateInstanceExtensionProperties", (PFN_vkVoidFunction)plx_vkEnumerateInstanceExtensionProperties },
    { "vkEnumerateInstanceLayerProperties", (PFN_vkVoidFunction)plx_vkEnumerateInstanceLayerProperties },
    { "vkCreateInstance", (PFN_vkVoidFunction)plx_vkCreateInstance },
    { "vkDestroyInstance", (PFN_vkVoidFunction)plx_vkDestroyInstance },
    { "vkEnumeratePhysicalDevices", (PFN_vkVoidFunction)plx_vkEnumeratePhysicalDevices },
    { "vkEnumeratePhysicalDeviceGroups", (PFN_vkVoidFunction)plx_vkEnumeratePhysicalDeviceGroups },
    { "vkEnumeratePhysicalDeviceGroupsKHR", (PFN_vkVoidFunction)plx_vkEnumeratePhysicalDeviceGroups },
    { "vkDestroySurfaceKHR", (PFN_vkVoidFunction)plx_vkDestroySurfaceKHR },
    { "vkCreateWaylandSurfaceKHR", (PFN_vkVoidFunction)plx_vkCreateWaylandSurfaceKHR },
    { "vkCreateXcbSurfaceKHR", (PFN_vkVoidFunction)plx_vkCreateXcbSurfaceKHR },
    { "vkCreateXlibSurfaceKHR", (PFN_vkVoidFunction)plx_vkCreateXlibSurfaceKHR },
};

static PFN_vkVoidFunction plx_lookup_proc(const PlxProcEntry* table, size_t count, const char* name) {
    if (!name) return NULL;
    for (size_t i = 0; i < count; ++i) {
        if (strcmp(table[i].name, name) == 0) return table[i].fn;
    }
    return NULL;
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL plx_vkGetDeviceProcAddr(VkDevice device, const char* pName) {
    (void)device;
    return plx_lookup_proc(g_device_procs, sizeof(g_device_procs) / sizeof(g_device_procs[0]), pName);
}

static VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL plx_vkGetInstanceProcAddr(VkInstance instance, const char* pName) {
    if (!pName) return NULL;
    if (!instance) {
        if (strcmp(pName, "vkEnumerateInstanceVersion") == 0) return (PFN_vkVoidFunction)plx_vkEnumerateInstanceVersion;
        if (strcmp(pName, "vkEnumerateInstanceExtensionProperties") == 0) return (PFN_vkVoidFunction)plx_vkEnumerateInstanceExtensionProperties;
        if (strcmp(pName, "vkEnumerateInstanceLayerProperties") == 0) return (PFN_vkVoidFunction)plx_vkEnumerateInstanceLayerProperties;
        if (strcmp(pName, "vkCreateInstance") == 0) return (PFN_vkVoidFunction)plx_vkCreateInstance;
        if (strcmp(pName, "vkGetInstanceProcAddr") == 0) return (PFN_vkVoidFunction)plx_vkGetInstanceProcAddr;
    }
    PFN_vkVoidFunction fn = plx_lookup_proc(g_instance_procs, sizeof(g_instance_procs) / sizeof(g_instance_procs[0]), pName);
    if (fn) return fn;
    fn = plx_lookup_proc(g_physdev_procs, sizeof(g_physdev_procs) / sizeof(g_physdev_procs[0]), pName);
    if (fn) return fn;
    fn = plx_lookup_proc(g_device_procs, sizeof(g_device_procs) / sizeof(g_device_procs[0]), pName);
    if (!fn && plx_trace_enabled()) {
        fprintf(stderr, "[pocketlx_icd] missing proc: %s (instance=%p)\n", pName, (void*)instance);
    }
    return fn;
}

PLX_EXPORT VKAPI_ATTR VkResult VKAPI_CALL vk_icdNegotiateLoaderICDInterfaceVersion(uint32_t* pSupportedVersion) {
    if (!pSupportedVersion) return VK_ERROR_INITIALIZATION_FAILED;
    if (*pSupportedVersion > 5u) *pSupportedVersion = 5u;
    return VK_SUCCESS;
}

PLX_EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetInstanceProcAddr(
    VkInstance instance,
    const char* pName
) {
    return plx_vkGetInstanceProcAddr(instance, pName);
}

PLX_EXPORT VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL vk_icdGetPhysicalDeviceProcAddr(
    VkInstance instance,
    const char* pName
) {
    (void)instance;
    return plx_lookup_proc(g_physdev_procs, sizeof(g_physdev_procs) / sizeof(g_physdev_procs[0]), pName);
}
