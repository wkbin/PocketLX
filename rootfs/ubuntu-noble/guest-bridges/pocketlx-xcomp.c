/*
 * PocketLX lightweight X11 XComposite + XDamage + XFixes + XRender compositor.
 *
 * Used in KDE Plasma 5.27 sessions where KWin runs with KWIN_COMPOSE=N (since
 * KWin 5.27 removed XRender compositing and Xwayland OpenGL/TFP compositing
 * crashes or flickers on mobile GPUs). Without an X11 compositing manager
 * owning _NET_WM_CM_S0, 32-bit ARGB windows (WeChat, QQ, VS Code, GTK3/4 CSD,
 * Plasma popups, rounded Aurorae themes) render transparent shadow/corner
 * regions as solid black borders.
 *
 * Zero OpenGL dependency: links only against libX11 + libdl + libc and dlopens
 * libXcomposite.so.1, libXdamage.so.1, libXfixes.so.3, libXrender.so.1, and
 * optionally libXext.so.6 at runtime.
 */

#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif

#include <dlfcn.h>
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include <X11/Xatom.h>
#include <X11/Xlib.h>
#include <X11/Xutil.h>

/* --- Minimal LP64-exact X11 extension ABI declarations --- */
typedef unsigned long XserverRegion;
typedef unsigned long Damage;
typedef unsigned long Picture;
typedef unsigned long PictFormat;

#define PLX_CompositeRedirectManual 1
/* X.Org damagewire.h: 0=RawRectangles, 1=DeltaRectangles, 2=BoundingBox, 3=NonEmpty */
#define PLX_XDamageReportNonEmpty   3

#define PLX_ShapeBounding           0
#define PLX_ShapeInput              2
#define PLX_ShapeNotifyMask         (1L << 0)
#define PLX_ShapeNotify             0

#define PLX_CPSubwindowMode         (1 << 8)
#define PLX_PictOpSrc               1
#define PLX_PictOpOver              3
#define PLX_PictStandardARGB32      0
#define PLX_PictStandardRGB24       1

typedef struct {
    short red;
    short redMask;
    short green;
    short greenMask;
    short blue;
    short blueMask;
    short alpha;
    short alphaMask;
} PlxRenderDirectFormat;

typedef struct {
    PictFormat id;
    int type;
    int depth;
    PlxRenderDirectFormat direct;
    Colormap colormap;
} PlxRenderPictFormat;

typedef struct {
    int repeat;
    Picture alpha_map;
    int alpha_x_origin;
    int alpha_y_origin;
    int clip_x_origin;
    int clip_y_origin;
    Pixmap clip_mask;
    Bool graphics_exposures;
    int subwindow_mode;
    int poly_edge;
    int poly_mode;
    Atom dither;
    Bool component_alpha;
} PlxRenderPictureAttributes;

typedef struct {
    unsigned short red;
    unsigned short green;
    unsigned short blue;
    unsigned short alpha;
} PlxRenderColor;

typedef struct {
    int type;
    unsigned long serial;
    Bool send_event;
    Display *display;
    Drawable drawable;
    Damage damage;
    int level;
    Bool more;
    XRectangle area;
    XRectangle geometry;
} PlxDamageNotifyEvent;

typedef struct {
    int type;
    unsigned long serial;
    Bool send_event;
    Display *display;
    Window window;
    int kind;
    int x, y;
    unsigned width, height;
    Time time;
    Bool shaped;
} PlxShapeEvent;

/* --- Dynamically loaded extension function pointers --- */
typedef struct {
    void *lib_comp;
    void *lib_dmg;
    void *lib_fixes;
    void *lib_render;
    void *lib_ext;

    Bool (*comp_query_ext)(Display *, int *, int *);
    void (*comp_redirect_sub)(Display *, Window, int);
    void (*comp_unredirect_sub)(Display *, Window, int);
    Window (*comp_get_overlay)(Display *, Window);
    void (*comp_release_overlay)(Display *, Window);
    Pixmap (*comp_name_pixmap)(Display *, Window);

    Bool (*dmg_query_ext)(Display *, int *, int *);
    Damage (*dmg_create)(Display *, Drawable, int);
    void (*dmg_destroy)(Display *, Damage);
    void (*dmg_subtract)(Display *, Damage, XserverRegion, XserverRegion);

    Bool (*fixes_query_ext)(Display *, int *, int *);
    XserverRegion (*fixes_create_region)(Display *, XRectangle *, int);
    XserverRegion (*fixes_create_region_from_win)(Display *, Window, int);
    void (*fixes_destroy_region)(Display *, XserverRegion);
    void (*fixes_union_region)(Display *, XserverRegion, XserverRegion, XserverRegion);
    void (*fixes_intersect_region)(Display *, XserverRegion, XserverRegion, XserverRegion);
    void (*fixes_translate_region)(Display *, XserverRegion, int, int);
    void (*fixes_set_picture_clip)(Display *, Picture, int, int, XserverRegion);
    void (*fixes_set_win_shape)(Display *, Window, int, int, int, XserverRegion);
    XRectangle *(*fixes_fetch_region)(Display *, XserverRegion, int *);

    Bool (*render_query_ext)(Display *, int *, int *);
    PlxRenderPictFormat *(*render_find_visual_fmt)(Display *, const Visual *);
    PlxRenderPictFormat *(*render_find_std_fmt)(Display *, int);
    Picture (*render_create_pic)(Display *, Drawable, const PlxRenderPictFormat *,
                                 unsigned long, const PlxRenderPictureAttributes *);
    void (*render_free_pic)(Display *, Picture);
    void (*render_composite)(Display *, int, Picture, Picture, Picture,
                             int, int, int, int, int, int, unsigned int, unsigned int);
    void (*render_fill_rect)(Display *, int, Picture, const PlxRenderColor *,
                             int, int, unsigned int, unsigned int);
    Picture (*render_create_solid)(Display *, const PlxRenderColor *);

    Bool (*shape_query_ext)(Display *, int *, int *);
    void (*shape_select_input)(Display *, Window, unsigned long);
} XExtApi;

typedef struct CompWin {
    struct CompWin *next; /* bottom -> top stacking order */
    Window id;
    XWindowAttributes attr;
    bool input_only;
    bool damaged;
    bool has_alpha;
    uint32_t opacity;
    Pixmap pixmap;
    Picture picture;
    Damage damage;
    XserverRegion extents;
    XserverRegion shape_region;
    bool shape_dirty;
} CompWin;

static volatile sig_atomic_t g_running = 1;
static Display *g_dpy = NULL;
static int g_scr = 0;
static Window g_root = None;
static Window g_cm_win = None;
static Window g_overlay = None;
static int g_root_w = 0;
static int g_root_h = 0;

static XExtApi g_api;
static int g_dmg_event_base = 0;
static int g_shape_event_base = -1;
static bool g_has_shape = false;

static Atom g_atom_cm = None;
static Atom g_atom_net_wm_name = None;
static Atom g_atom_utf8 = None;
static Atom g_atom_opacity = None;

static Picture g_overlay_pic = None;
static Pixmap g_back_pixmap = None;
static Picture g_back_pic = None;
static PlxRenderPictFormat *g_root_fmt = NULL;
static PlxRenderPictFormat *g_argb32_fmt = NULL;

static CompWin *g_wins_head = NULL; /* bottom */
static CompWin *g_wins_tail = NULL; /* top */
static XserverRegion g_all_damage = None;
static bool g_need_paint = false;

static void log_info(const char *msg) {
    fprintf(stderr, "[pocketlx-xcomp] %s\n", msg);
    fflush(stderr);
}

static void on_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static int x_error_handler(Display *dpy, XErrorEvent *ev) {
    (void)dpy;
    (void)ev;
    /* Ignore transient BadWindow/BadMatch/BadDrawable/BadPicture/BadRegion/BadDamage */
    return 0;
}

static uint64_t monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000L);
}

#define LOAD_SYM(lib, dst, sym) do { \
    *(void **)&(dst) = dlsym((lib), (sym)); \
    if (!(dst)) { \
        fprintf(stderr, "[pocketlx-xcomp] missing symbol: %s\n", (sym)); \
        return false; \
    } \
} while (0)

static bool load_x_ext_api(void) {
    memset(&g_api, 0, sizeof(g_api));
    g_api.lib_comp = dlopen("libXcomposite.so.1", RTLD_LAZY | RTLD_LOCAL);
    g_api.lib_dmg = dlopen("libXdamage.so.1", RTLD_LAZY | RTLD_LOCAL);
    g_api.lib_fixes = dlopen("libXfixes.so.3", RTLD_LAZY | RTLD_LOCAL);
    g_api.lib_render = dlopen("libXrender.so.1", RTLD_LAZY | RTLD_LOCAL);
    g_api.lib_ext = dlopen("libXext.so.6", RTLD_LAZY | RTLD_LOCAL);

    if (!g_api.lib_comp || !g_api.lib_dmg || !g_api.lib_fixes || !g_api.lib_render) {
        log_info("missing required X11 extension shared library (Xcomposite/Xdamage/Xfixes/Xrender)");
        return false;
    }

    LOAD_SYM(g_api.lib_comp, g_api.comp_query_ext, "XCompositeQueryExtension");
    LOAD_SYM(g_api.lib_comp, g_api.comp_redirect_sub, "XCompositeRedirectSubwindows");
    LOAD_SYM(g_api.lib_comp, g_api.comp_unredirect_sub, "XCompositeUnredirectSubwindows");
    LOAD_SYM(g_api.lib_comp, g_api.comp_get_overlay, "XCompositeGetOverlayWindow");
    LOAD_SYM(g_api.lib_comp, g_api.comp_release_overlay, "XCompositeReleaseOverlayWindow");
    LOAD_SYM(g_api.lib_comp, g_api.comp_name_pixmap, "XCompositeNameWindowPixmap");

    LOAD_SYM(g_api.lib_dmg, g_api.dmg_query_ext, "XDamageQueryExtension");
    LOAD_SYM(g_api.lib_dmg, g_api.dmg_create, "XDamageCreate");
    LOAD_SYM(g_api.lib_dmg, g_api.dmg_destroy, "XDamageDestroy");
    LOAD_SYM(g_api.lib_dmg, g_api.dmg_subtract, "XDamageSubtract");

    LOAD_SYM(g_api.lib_fixes, g_api.fixes_query_ext, "XFixesQueryExtension");
    LOAD_SYM(g_api.lib_fixes, g_api.fixes_create_region, "XFixesCreateRegion");
    LOAD_SYM(g_api.lib_fixes, g_api.fixes_create_region_from_win, "XFixesCreateRegionFromWindow");
    LOAD_SYM(g_api.lib_fixes, g_api.fixes_destroy_region, "XFixesDestroyRegion");
    LOAD_SYM(g_api.lib_fixes, g_api.fixes_union_region, "XFixesUnionRegion");
    LOAD_SYM(g_api.lib_fixes, g_api.fixes_intersect_region, "XFixesIntersectRegion");
    LOAD_SYM(g_api.lib_fixes, g_api.fixes_translate_region, "XFixesTranslateRegion");
    LOAD_SYM(g_api.lib_fixes, g_api.fixes_set_picture_clip, "XFixesSetPictureClipRegion");
    LOAD_SYM(g_api.lib_fixes, g_api.fixes_set_win_shape, "XFixesSetWindowShapeRegion");
    LOAD_SYM(g_api.lib_fixes, g_api.fixes_fetch_region, "XFixesFetchRegion");

    LOAD_SYM(g_api.lib_render, g_api.render_query_ext, "XRenderQueryExtension");
    LOAD_SYM(g_api.lib_render, g_api.render_find_visual_fmt, "XRenderFindVisualFormat");
    LOAD_SYM(g_api.lib_render, g_api.render_find_std_fmt, "XRenderFindStandardFormat");
    LOAD_SYM(g_api.lib_render, g_api.render_create_pic, "XRenderCreatePicture");
    LOAD_SYM(g_api.lib_render, g_api.render_free_pic, "XRenderFreePicture");
    LOAD_SYM(g_api.lib_render, g_api.render_composite, "XRenderComposite");
    LOAD_SYM(g_api.lib_render, g_api.render_fill_rect, "XRenderFillRectangle");
    LOAD_SYM(g_api.lib_render, g_api.render_create_solid, "XRenderCreateSolidFill");

    if (g_api.lib_ext) {
        *(void **)&g_api.shape_query_ext = dlsym(g_api.lib_ext, "XShapeQueryExtension");
        *(void **)&g_api.shape_select_input = dlsym(g_api.lib_ext, "XShapeSelectInput");
    }
    return true;
}

static void add_damage(XserverRegion reg) {
    if (!reg) return;
    if (!g_all_damage) {
        g_all_damage = g_api.fixes_create_region(g_dpy, NULL, 0);
    }
    g_api.fixes_union_region(g_dpy, g_all_damage, g_all_damage, reg);
    g_need_paint = true;
}

static void add_damage_rect(int x, int y, int w, int h) {
    if (w <= 0 || h <= 0) return;
    if (x < 0) { w += x; x = 0; }
    if (y < 0) { h += y; y = 0; }
    if (x + w > g_root_w) w = g_root_w - x;
    if (y + h > g_root_h) h = g_root_h - y;
    if (w <= 0 || h <= 0) return;
    XRectangle r;
    r.x = (short)x;
    r.y = (short)y;
    r.width = (unsigned short)w;
    r.height = (unsigned short)h;
    XserverRegion reg = g_api.fixes_create_region(g_dpy, &r, 1);
    add_damage(reg);
    g_api.fixes_destroy_region(g_dpy, reg);
}

static void damage_screen(void) {
    add_damage_rect(0, 0, g_root_w, g_root_h);
}

static CompWin *find_win(Window id) {
    for (CompWin *w = g_wins_head; w; w = w->next) {
        if (w->id == id) return w;
    }
    return NULL;
}

static CompWin *find_win_by_damage(Damage dmg) {
    for (CompWin *w = g_wins_head; w; w = w->next) {
        if (w->damage == dmg) return w;
    }
    return NULL;
}

static void free_win_pixmap(CompWin *w) {
    if (!w) return;
    if (w->picture) {
        g_api.render_free_pic(g_dpy, w->picture);
        w->picture = None;
    }
    if (w->pixmap) {
        XFreePixmap(g_dpy, w->pixmap);
        w->pixmap = None;
    }
}

static void free_win_regions(CompWin *w) {
    if (!w) return;
    if (w->extents) {
        g_api.fixes_destroy_region(g_dpy, w->extents);
        w->extents = None;
    }
    if (w->shape_region) {
        g_api.fixes_destroy_region(g_dpy, w->shape_region);
        w->shape_region = None;
    }
}

static void update_win_extents(CompWin *w) {
    if (!w) return;
    if (w->extents) {
        add_damage(w->extents);
        g_api.fixes_destroy_region(g_dpy, w->extents);
        w->extents = None;
    }
    int x = w->attr.x;
    int y = w->attr.y;
    int ww = w->attr.width + w->attr.border_width * 2;
    int hh = w->attr.height + w->attr.border_width * 2;
    if (ww > 0 && hh > 0) {
        XRectangle r;
        r.x = (short)x;
        r.y = (short)y;
        r.width = (unsigned short)ww;
        r.height = (unsigned short)hh;
        w->extents = g_api.fixes_create_region(g_dpy, &r, 1);
        if (w->attr.map_state == IsViewable) {
            add_damage(w->extents);
        }
    }
}

static uint32_t read_window_opacity(Window id) {
    Atom actual_type = None;
    int actual_fmt = 0;
    unsigned long nitems = 0, bytes_after = 0;
    unsigned char *data = NULL;
    uint32_t op = 0xFFFFFFFFu;
    if (XGetWindowProperty(g_dpy, id, g_atom_opacity, 0, 1, False, XA_CARDINAL,
                           &actual_type, &actual_fmt, &nitems, &bytes_after, &data) == Success) {
        if (data && nitems >= 1 && actual_fmt == 32) {
            op = (uint32_t)(*(unsigned long *)data);
        }
        if (data) XFree(data);
    }
    return op;
}

static void unlink_win(CompWin *w) {
    CompWin *prev = NULL;
    for (CompWin *cur = g_wins_head; cur; prev = cur, cur = cur->next) {
        if (cur == w) {
            if (prev) prev->next = cur->next;
            else g_wins_head = cur->next;
            if (g_wins_tail == cur) g_wins_tail = prev;
            cur->next = NULL;
            return;
        }
    }
}

static void append_win_top(CompWin *w) {
    w->next = NULL;
    if (g_wins_tail) {
        g_wins_tail->next = w;
        g_wins_tail = w;
    } else {
        g_wins_head = g_wins_tail = w;
    }
}

static void insert_win_above(CompWin *w, Window above) {
    unlink_win(w);
    if (above == None) {
        w->next = g_wins_head;
        g_wins_head = w;
        if (!g_wins_tail) g_wins_tail = w;
        return;
    }
    for (CompWin *cur = g_wins_head; cur; cur = cur->next) {
        if (cur->id == above) {
            w->next = cur->next;
            cur->next = w;
            if (g_wins_tail == cur) g_wins_tail = w;
            return;
        }
    }
    append_win_top(w);
}

static void add_win(Window id, Window prev_above, bool query_initial) {
    if (id == None || id == g_root || id == g_overlay || id == g_cm_win) return;
    if (find_win(id)) return;

    CompWin *w = (CompWin *)calloc(1, sizeof(CompWin));
    if (!w) return;
    w->id = id;
    w->opacity = 0xFFFFFFFFu;
    w->shape_dirty = true;

    if (!XGetWindowAttributes(g_dpy, id, &w->attr)) {
        free(w);
        return;
    }

    w->input_only = (w->attr.class == InputOnly);
    if (!w->input_only) {
        PlxRenderPictFormat *fmt = w->attr.visual
            ? g_api.render_find_visual_fmt(g_dpy, w->attr.visual)
            : NULL;
        if (w->attr.depth == 32 && (!fmt || fmt->direct.alphaMask == 0) && g_argb32_fmt) {
            fmt = g_argb32_fmt;
        }
        w->has_alpha = (w->attr.depth == 32) || (fmt && fmt->direct.alphaMask != 0);
        w->opacity = read_window_opacity(id);
        XSelectInput(g_dpy, id, PropertyChangeMask);
        if (g_has_shape && g_api.shape_select_input) {
            g_api.shape_select_input(g_dpy, id, PLX_ShapeNotifyMask);
        }
        if (w->attr.map_state == IsViewable) {
            w->damage = g_api.dmg_create(g_dpy, id, PLX_XDamageReportNonEmpty);
            w->damaged = true;
        }
    }

    if (query_initial) {
        append_win_top(w);
    } else if (prev_above != None) {
        insert_win_above(w, prev_above);
    } else {
        append_win_top(w);
    }
    if (!w->input_only && w->attr.map_state == IsViewable) {
        update_win_extents(w);
    }
}

static void destroy_win(Window id) {
    CompWin *w = find_win(id);
    if (!w) return;
    if (w->extents && w->attr.map_state == IsViewable) {
        add_damage(w->extents);
    }
    if (w->damage) {
        g_api.dmg_destroy(g_dpy, w->damage);
        w->damage = None;
    }
    free_win_pixmap(w);
    free_win_regions(w);
    unlink_win(w);
    free(w);
}

static void map_win(Window id) {
    CompWin *w = find_win(id);
    if (!w) {
        add_win(id, None, false);
        w = find_win(id);
        if (!w) return;
    }
    if (!XGetWindowAttributes(g_dpy, id, &w->attr)) return;
    w->input_only = (w->attr.class == InputOnly);
    free_win_pixmap(w);
    w->shape_dirty = true;
    if (!w->input_only) {
        PlxRenderPictFormat *fmt = w->attr.visual
            ? g_api.render_find_visual_fmt(g_dpy, w->attr.visual)
            : NULL;
        if (w->attr.depth == 32 && (!fmt || fmt->direct.alphaMask == 0) && g_argb32_fmt) {
            fmt = g_argb32_fmt;
        }
        w->has_alpha = (w->attr.depth == 32) || (fmt && fmt->direct.alphaMask != 0);
        w->opacity = read_window_opacity(id);
        if (!w->damage) {
            w->damage = g_api.dmg_create(g_dpy, id, PLX_XDamageReportNonEmpty);
        }
        w->damaged = true;
        update_win_extents(w);
    }
}

static void unmap_win(Window id) {
    CompWin *w = find_win(id);
    if (!w) return;
    if (w->extents) {
        add_damage(w->extents);
    }
    w->attr.map_state = IsUnmapped;
    w->damaged = false;
    if (w->damage) {
        g_api.dmg_destroy(g_dpy, w->damage);
        w->damage = None;
    }
    free_win_pixmap(w);
    free_win_regions(w);
}

static bool ensure_backbuffer(void) {
    if (g_root_w <= 0 || g_root_h <= 0) return false;
    if (g_back_pic) {
        g_api.render_free_pic(g_dpy, g_back_pic);
        g_back_pic = None;
    }
    if (g_back_pixmap) {
        XFreePixmap(g_dpy, g_back_pixmap);
        g_back_pixmap = None;
    }
    if (g_overlay_pic) {
        g_api.render_free_pic(g_dpy, g_overlay_pic);
        g_overlay_pic = None;
    }

    int depth = DefaultDepth(g_dpy, g_scr);
    g_back_pixmap = XCreatePixmap(g_dpy, g_root, (unsigned)g_root_w, (unsigned)g_root_h, (unsigned)depth);
    if (!g_back_pixmap) return false;

    PlxRenderPictureAttributes pa;
    memset(&pa, 0, sizeof(pa));
    pa.subwindow_mode = IncludeInferiors;

    g_back_pic = g_api.render_create_pic(g_dpy, g_back_pixmap, g_root_fmt, PLX_CPSubwindowMode, &pa);
    g_overlay_pic = g_api.render_create_pic(g_dpy, g_overlay, g_root_fmt, PLX_CPSubwindowMode, &pa);
    return (g_back_pic != None && g_overlay_pic != None);
}

static void configure_win(const XConfigureEvent *ev) {
    if (ev->window == g_root) {
        if (ev->width != g_root_w || ev->height != g_root_h) {
            g_root_w = ev->width;
            g_root_h = ev->height;
            ensure_backbuffer();
            damage_screen();
        }
        return;
    }
    if (ev->window == g_overlay || ev->window == g_cm_win) return;

    CompWin *w = find_win(ev->window);
    if (!w) {
        add_win(ev->window, ev->above, false);
        return;
    }

    bool size_changed = (w->attr.width != ev->width ||
                         w->attr.height != ev->height ||
                         w->attr.border_width != ev->border_width);
    if (w->extents && w->attr.map_state == IsViewable) {
        add_damage(w->extents);
    }
    w->attr.x = ev->x;
    w->attr.y = ev->y;
    w->attr.width = ev->width;
    w->attr.height = ev->height;
    w->attr.border_width = ev->border_width;
    if (size_changed) {
        free_win_pixmap(w);
        w->shape_dirty = true;
    }
    insert_win_above(w, ev->above);
    update_win_extents(w);
}

static void ensure_win_picture(CompWin *w) {
    if (!w || w->input_only || w->attr.map_state != IsViewable) return;
    if (w->picture) return;
    Pixmap pm = g_api.comp_name_pixmap(g_dpy, w->id);
    if (!pm) return;
    PlxRenderPictFormat *fmt = w->attr.visual
        ? g_api.render_find_visual_fmt(g_dpy, w->attr.visual)
        : g_root_fmt;
    if (w->attr.depth == 32 && (!fmt || fmt->direct.alphaMask == 0) && g_argb32_fmt) {
        fmt = g_argb32_fmt;
    }
    if (!fmt) {
        XFreePixmap(g_dpy, pm);
        return;
    }
    PlxRenderPictureAttributes pa;
    memset(&pa, 0, sizeof(pa));
    pa.subwindow_mode = IncludeInferiors;
    Picture pic = g_api.render_create_pic(g_dpy, pm, fmt, PLX_CPSubwindowMode, &pa);
    if (!pic) {
        XFreePixmap(g_dpy, pm);
        return;
    }
    w->pixmap = pm;
    w->picture = pic;
    w->has_alpha = (w->attr.depth == 32) || (fmt->direct.alphaMask != 0);
}

static void refresh_win_shape(CompWin *w) {
    if (!w || !w->shape_dirty) return;
    if (w->shape_region) {
        g_api.fixes_destroy_region(g_dpy, w->shape_region);
        w->shape_region = None;
    }
    w->shape_region = g_api.fixes_create_region_from_win(g_dpy, w->id, PLX_ShapeBounding);
    w->shape_dirty = false;
}

static void paint_all(void) {
    if (!g_all_damage || !g_back_pic || !g_overlay_pic) {
        g_need_paint = false;
        return;
    }

    XserverRegion dmg = g_all_damage;
    g_all_damage = None;
    g_need_paint = false;

    /* Clamp damage region to screen bounds */
    XRectangle screen_rect = { 0, 0, (unsigned short)g_root_w, (unsigned short)g_root_h };
    XserverRegion screen_reg = g_api.fixes_create_region(g_dpy, &screen_rect, 1);
    g_api.fixes_intersect_region(g_dpy, dmg, dmg, screen_reg);
    g_api.fixes_destroy_region(g_dpy, screen_reg);

    int nrects = 0;
    XRectangle *rects = g_api.fixes_fetch_region(g_dpy, dmg, &nrects);
    if (rects) XFree(rects);
    if (nrects <= 0) {
        g_api.fixes_destroy_region(g_dpy, dmg);
        return;
    }

    /* Clear damaged area on backbuffer to opaque dark desktop background */
    PlxRenderColor bg = { 0x0e00, 0x1100, 0x1800, 0xffff };
    g_api.fixes_set_picture_clip(g_dpy, g_back_pic, 0, 0, dmg);
    g_api.render_fill_rect(g_dpy, PLX_PictOpSrc, g_back_pic, &bg, 0, 0,
                           (unsigned)g_root_w, (unsigned)g_root_h);

    /* Composite mapped windows bottom -> top */
    for (CompWin *w = g_wins_head; w; w = w->next) {
        if (w->input_only || w->attr.map_state != IsViewable || !w->damaged) continue;
        if (w->id == g_overlay || w->id == g_cm_win) continue;

        int dst_x = w->attr.x;
        int dst_y = w->attr.y;
        int draw_w = w->attr.width + w->attr.border_width * 2;
        int draw_h = w->attr.height + w->attr.border_width * 2;
        if (draw_w <= 0 || draw_h <= 0) continue;

        /* Skip windows completely outside screen */
        if (dst_x + draw_w <= 0 || dst_y + draw_h <= 0 || dst_x >= g_root_w || dst_y >= g_root_h) {
            continue;
        }

        ensure_win_picture(w);
        if (!w->picture) continue;

        XserverRegion clip = None;
        if (g_has_shape) {
            refresh_win_shape(w);
            if (w->shape_region) {
                clip = g_api.fixes_create_region(g_dpy, NULL, 0);
                g_api.fixes_union_region(g_dpy, clip, w->shape_region, clip);
                g_api.fixes_translate_region(g_dpy, clip,
                                             dst_x + w->attr.border_width,
                                             dst_y + w->attr.border_width);
                g_api.fixes_intersect_region(g_dpy, clip, clip, dmg);
            }
        }
        g_api.fixes_set_picture_clip(g_dpy, g_back_pic, 0, 0, clip ? clip : dmg);

        bool translucent = w->has_alpha || (w->opacity < 0xFFFFFFFFu);
        Picture mask_pic = None;
        if (w->opacity < 0xFFFFFFFFu && g_argb32_fmt) {
            PlxRenderColor alpha_col;
            unsigned short a16 = (unsigned short)(((uint64_t)w->opacity * 0xFFFFULL) / 0xFFFFFFFFULL);
            alpha_col.red = 0;
            alpha_col.green = 0;
            alpha_col.blue = 0;
            alpha_col.alpha = a16;
            mask_pic = g_api.render_create_solid(g_dpy, &alpha_col);
        }

        g_api.render_composite(g_dpy,
                               translucent ? PLX_PictOpOver : PLX_PictOpSrc,
                               w->picture,
                               mask_pic,
                               g_back_pic,
                               0, 0,
                               0, 0,
                               dst_x, dst_y,
                               (unsigned)draw_w, (unsigned)draw_h);

        if (mask_pic) g_api.render_free_pic(g_dpy, mask_pic);
        if (clip) g_api.fixes_destroy_region(g_dpy, clip);
    }

    /* Blit damaged regions from backbuffer to overlay window */
    g_api.fixes_set_picture_clip(g_dpy, g_back_pic, 0, 0, None);
    g_api.fixes_set_picture_clip(g_dpy, g_overlay_pic, 0, 0, dmg);
    g_api.render_composite(g_dpy, PLX_PictOpSrc, g_back_pic, None, g_overlay_pic,
                           0, 0, 0, 0, 0, 0, (unsigned)g_root_w, (unsigned)g_root_h);
    g_api.fixes_set_picture_clip(g_dpy, g_overlay_pic, 0, 0, None);

    g_api.fixes_destroy_region(g_dpy, dmg);
    XFlush(g_dpy);
}

static void handle_event(const XEvent *ev) {
    switch (ev->type) {
        case CreateNotify:
            add_win(ev->xcreatewindow.window, None, false);
            break;
        case DestroyNotify:
            destroy_win(ev->xdestroywindow.window);
            break;
        case MapNotify:
            if (ev->xmap.window != g_overlay && ev->xmap.window != g_cm_win) {
                map_win(ev->xmap.window);
            }
            break;
        case UnmapNotify:
            if (ev->xunmap.window != g_overlay && ev->xunmap.window != g_cm_win) {
                unmap_win(ev->xunmap.window);
            }
            break;
        case ConfigureNotify:
            configure_win(&ev->xconfigure);
            break;
        case CirculateNotify: {
            CompWin *w = find_win(ev->xcirculate.window);
            if (w) {
                if (ev->xcirculate.place == PlaceOnTop) {
                    unlink_win(w);
                    append_win_top(w);
                } else {
                    insert_win_above(w, None);
                }
                if (w->extents && w->attr.map_state == IsViewable) {
                    add_damage(w->extents);
                }
            }
            break;
        }
        case ReparentNotify:
            if (ev->xreparent.parent == g_root) {
                add_win(ev->xreparent.window, None, false);
            } else {
                destroy_win(ev->xreparent.window);
            }
            break;
        case PropertyNotify:
            if (ev->xproperty.atom == g_atom_opacity) {
                CompWin *w = find_win(ev->xproperty.window);
                if (w && !w->input_only) {
                    w->opacity = read_window_opacity(w->id);
                    if (w->extents && w->attr.map_state == IsViewable) {
                        add_damage(w->extents);
                    }
                }
            }
            break;
        case Expose:
            if (ev->xexpose.window == g_root || ev->xexpose.window == g_overlay) {
                add_damage_rect(ev->xexpose.x, ev->xexpose.y,
                                ev->xexpose.width, ev->xexpose.height);
            }
            break;
        case SelectionClear:
            if (ev->xselectionclear.selection == g_atom_cm) {
                log_info("another compositing manager took _NET_WM_CM_S, exiting");
                g_running = 0;
            }
            break;
        default:
            if (ev->type == g_dmg_event_base + 0 /* XDamageNotify */) {
                const PlxDamageNotifyEvent *dev = (const PlxDamageNotifyEvent *)ev;
                CompWin *w = find_win_by_damage(dev->damage);
                if (w && w->damage) {
                    XserverRegion parts = g_api.fixes_create_region(g_dpy, NULL, 0);
                    g_api.dmg_subtract(g_dpy, w->damage, None, parts);
                    g_api.fixes_translate_region(g_dpy, parts,
                                                 w->attr.x + w->attr.border_width,
                                                 w->attr.y + w->attr.border_width);
                    add_damage(parts);
                    g_api.fixes_destroy_region(g_dpy, parts);
                    w->damaged = true;
                }
            } else if (g_has_shape && ev->type == g_shape_event_base + PLX_ShapeNotify) {
                const PlxShapeEvent *sev = (const PlxShapeEvent *)ev;
                if (sev->kind == PLX_ShapeBounding) {
                    CompWin *w = find_win(sev->window);
                    if (w) {
                        w->shape_dirty = true;
                        if (w->extents && w->attr.map_state == IsViewable) {
                            add_damage(w->extents);
                        }
                    }
                }
            }
            break;
    }
}

static void cleanup(void) {
    while (g_wins_head) {
        destroy_win(g_wins_head->id);
    }
    if (g_all_damage) {
        g_api.fixes_destroy_region(g_dpy, g_all_damage);
        g_all_damage = None;
    }
    if (g_back_pic) {
        g_api.render_free_pic(g_dpy, g_back_pic);
        g_back_pic = None;
    }
    if (g_back_pixmap) {
        XFreePixmap(g_dpy, g_back_pixmap);
        g_back_pixmap = None;
    }
    if (g_overlay_pic) {
        g_api.render_free_pic(g_dpy, g_overlay_pic);
        g_overlay_pic = None;
    }
    if (g_dpy) {
        if (g_root != None) {
            g_api.comp_unredirect_sub(g_dpy, g_root, PLX_CompositeRedirectManual);
            if (g_overlay != None) {
                g_api.comp_release_overlay(g_dpy, g_root);
                g_overlay = None;
            }
        }
        if (g_cm_win != None) {
            XDestroyWindow(g_dpy, g_cm_win);
            g_cm_win = None;
        }
        XSync(g_dpy, False);
        XCloseDisplay(g_dpy);
        g_dpy = NULL;
    }
}

int main(void) {
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);
    signal(SIGPIPE, SIG_IGN);

    if (!load_x_ext_api()) {
        return 1;
    }

    for (int i = 0; i < 30 && g_running; ++i) {
        g_dpy = XOpenDisplay(NULL);
        if (g_dpy) break;
        usleep(100000);
    }
    if (!g_dpy) {
        log_info("failed to open X display");
        return 1;
    }

    XSetErrorHandler(x_error_handler);
    g_scr = DefaultScreen(g_dpy);
    g_root = RootWindow(g_dpy, g_scr);
    g_root_w = DisplayWidth(g_dpy, g_scr);
    g_root_h = DisplayHeight(g_dpy, g_scr);

    int ev_base = 0, err_base = 0;
    if (!g_api.comp_query_ext(g_dpy, &ev_base, &err_base) ||
        !g_api.dmg_query_ext(g_dpy, &g_dmg_event_base, &err_base) ||
        !g_api.fixes_query_ext(g_dpy, &ev_base, &err_base) ||
        !g_api.render_query_ext(g_dpy, &ev_base, &err_base)) {
        log_info("X server lacks required extension (Composite/Damage/Fixes/Render)");
        XCloseDisplay(g_dpy);
        return 1;
    }
    if (g_api.shape_query_ext && g_api.shape_select_input) {
        g_has_shape = g_api.shape_query_ext(g_dpy, &g_shape_event_base, &err_base) != 0;
    }

    char cm_atom_name[64];
    snprintf(cm_atom_name, sizeof(cm_atom_name), "_NET_WM_CM_S%d", g_scr);
    g_atom_cm = XInternAtom(g_dpy, cm_atom_name, False);
    if (XGetSelectionOwner(g_dpy, g_atom_cm) != None) {
        log_info("compositing manager already active, exiting cleanly");
        XCloseDisplay(g_dpy);
        return 0;
    }

    g_atom_net_wm_name = XInternAtom(g_dpy, "_NET_WM_NAME", False);
    g_atom_utf8 = XInternAtom(g_dpy, "UTF8_STRING", False);
    g_atom_opacity = XInternAtom(g_dpy, "_NET_WM_WINDOW_OPACITY", False);

    /* Claim _NET_WM_CM_S<scr> with an unmapped InputOnly window */
    XSetWindowAttributes swa;
    swa.override_redirect = True;
    g_cm_win = XCreateWindow(g_dpy, g_root, -10, -10, 1, 1, 0, 0,
                             InputOnly, CopyFromParent, CWOverrideRedirect, &swa);
    const char *cm_name = "pocketlx-xcomp";
    XChangeProperty(g_dpy, g_cm_win, g_atom_net_wm_name, g_atom_utf8, 8,
                    PropModeReplace, (const unsigned char *)cm_name, (int)strlen(cm_name));
    XSetSelectionOwner(g_dpy, g_atom_cm, g_cm_win, CurrentTime);
    if (XGetSelectionOwner(g_dpy, g_atom_cm) != g_cm_win) {
        log_info("failed to acquire _NET_WM_CM_S selection");
        XDestroyWindow(g_dpy, g_cm_win);
        XCloseDisplay(g_dpy);
        return 0;
    }

    g_root_fmt = g_api.render_find_visual_fmt(g_dpy, DefaultVisual(g_dpy, g_scr));
    if (!g_root_fmt) g_root_fmt = g_api.render_find_std_fmt(g_dpy, PLX_PictStandardRGB24);
    g_argb32_fmt = g_api.render_find_std_fmt(g_dpy, PLX_PictStandardARGB32);
    if (!g_root_fmt) {
        log_info("failed to find root XRender pict format");
        cleanup();
        return 1;
    }

    g_overlay = g_api.comp_get_overlay(g_dpy, g_root);
    if (!g_overlay) {
        log_info("XCompositeGetOverlayWindow failed");
        cleanup();
        return 1;
    }

    /* Critical: empty ShapeInput region so mouse/touch events pass through overlay */
    XserverRegion empty_reg = g_api.fixes_create_region(g_dpy, NULL, 0);
    g_api.fixes_set_win_shape(g_dpy, g_overlay, PLX_ShapeInput, 0, 0, empty_reg);
    g_api.fixes_set_win_shape(g_dpy, g_overlay, PLX_ShapeBounding, 0, 0, None);
    g_api.fixes_destroy_region(g_dpy, empty_reg);
    XSelectInput(g_dpy, g_overlay, ExposureMask);

    if (!ensure_backbuffer()) {
        log_info("failed to initialize double-buffered backbuffer");
        cleanup();
        return 1;
    }

    XGrabServer(g_dpy);
    XSelectInput(g_dpy, g_root, SubstructureNotifyMask | StructureNotifyMask | ExposureMask);
    g_api.comp_redirect_sub(g_dpy, g_root, PLX_CompositeRedirectManual);

    Window root_ret = None, parent_ret = None, *children = NULL;
    unsigned int nchildren = 0;
    if (XQueryTree(g_dpy, g_root, &root_ret, &parent_ret, &children, &nchildren) && children) {
        for (unsigned int i = 0; i < nchildren; ++i) {
            add_win(children[i], None, true);
        }
        XFree(children);
    }
    XUngrabServer(g_dpy);
    XSync(g_dpy, False);

    damage_screen();
    paint_all();
    log_info("started XRender compositor on root window");

    int xfd = ConnectionNumber(g_dpy);
    uint64_t paint_deadline_ms = 0;

    while (g_running) {
        while (XPending(g_dpy) > 0) {
            XEvent ev;
            XNextEvent(g_dpy, &ev);
            handle_event(&ev);
        }

        if (g_need_paint) {
            uint64_t now = monotonic_ms();
            if (paint_deadline_ms == 0) {
                paint_deadline_ms = now + 8ULL;
            }
            if (now >= paint_deadline_ms) {
                paint_all();
                paint_deadline_ms = 0;
                continue;
            }
            int timeout_ms = (int)(paint_deadline_ms - now);
            struct pollfd pfd = { xfd, POLLIN, 0 };
            poll(&pfd, 1, timeout_ms > 0 ? timeout_ms : 1);
        } else {
            paint_deadline_ms = 0;
            XFlush(g_dpy);
            struct pollfd pfd = { xfd, POLLIN, 0 };
            poll(&pfd, 1, -1);
        }
    }

    cleanup();
    log_info("stopped cleanly");
    return 0;
}
