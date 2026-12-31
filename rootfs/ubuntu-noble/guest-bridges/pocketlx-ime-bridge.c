/*
 * pocketlx-ime-bridge.c
 *
 * Guest X11 XIM Server (@im=pocketlx) + XTest UTF-8 Fallback.
 * Connects to X11 DISPLAY=:0 and /tmp/.pocketlx_ime (AF_UNIX SOCK_STREAM
 * using PlxImeHdr).
 *
 * - Registers @server=pocketlx in XIM_SERVERS and handles full XIM protocol
 *   over X11 ClientMessage/property transport (XIM_CONNECT, XIM_OPEN,
 *   XIM_ENCODING_NEGOTIATION, XIM_QUERY_EXTENSION, XIM_GET_IM_VALUES,
 *   XIM_CREATE_IC, XIM_DESTROY_IC, XIM_SET_IC_VALUES, XIM_GET_IC_VALUES,
 *   XIM_SET_IC_FOCUS, XIM_UNSET_IC_FOCUS, XIM_RESET_IC, XIM_SYNC).
 * - Dispatches PLX_IME_PREEDIT -> XIM_PREEDIT_START / DRAW / DONE.
 * - Dispatches PLX_IME_COMMIT  -> XIM_COMMIT (Compound Text UTF-8 \e%G...\e%@)
 *   for XIM clients (GTK3/Qt5/xterm), or XChangeKeyboardMapping+XTest Unicode
 *   keysym injection when no XIM IC is focused.
 * - Dispatches PLX_IME_KEY_ACTION -> XTestFakeKeyEvent(linux_keycode + 8).
 */

#define _GNU_SOURCE
#include "pocketlx_bridge_proto.h"

#include <X11/Xatom.h>
#include <X11/XKBlib.h>
#include <X11/Xlib.h>
#include <X11/extensions/XTest.h>
#include <X11/keysym.h>

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

/* XIM Major Opcodes (X Consortium XIM Protocol) */
#define XIM_CONNECT                  1
#define XIM_CONNECT_REPLY            2
#define XIM_DISCONNECT               3
#define XIM_DISCONNECT_REPLY         4
#define XIM_ERROR                    20
#define XIM_OPEN                     30
#define XIM_OPEN_REPLY               31
#define XIM_CLOSE                    32
#define XIM_CLOSE_REPLY              33
#define XIM_REGISTER_TRIGGERKEYS     34
#define XIM_SET_EVENT_MASK           36
#define XIM_ENCODING_NEGOTIATION     38
#define XIM_ENCODING_NEGOTIATION_REPLY 39
#define XIM_QUERY_EXTENSION          40
#define XIM_QUERY_EXTENSION_REPLY    41
#define XIM_GET_IM_VALUES            44
#define XIM_GET_IM_VALUES_REPLY      45
#define XIM_CREATE_IC                50
#define XIM_CREATE_IC_REPLY          51
#define XIM_DESTROY_IC               52
#define XIM_DESTROY_IC_REPLY         53
#define XIM_SET_IC_VALUES            54
#define XIM_SET_IC_VALUES_REPLY      55
#define XIM_GET_IC_VALUES            56
#define XIM_GET_IC_VALUES_REPLY      57
#define XIM_SET_IC_FOCUS             58
#define XIM_UNSET_IC_FOCUS           59
#define XIM_FORWARD_EVENT            60
#define XIM_SYNC                     61
#define XIM_SYNC_REPLY               62
#define XIM_COMMIT                   63
#define XIM_RESET_IC                 64
#define XIM_RESET_IC_REPLY           65
#define XIM_PREEDIT_START            73
#define XIM_PREEDIT_START_REPLY      74
#define XIM_PREEDIT_DRAW             75
#define XIM_PREEDIT_DONE             78

/* XIM Value Types */
#define XIM_TYPE_SEP_NESTED          0
#define XIM_TYPE_CARD8               1
#define XIM_TYPE_CARD16              2
#define XIM_TYPE_CARD32              3
#define XIM_TYPE_STRING8             4
#define XIM_TYPE_WINDOW              5
#define XIM_TYPE_XIMSTYLES           10
#define XIM_TYPE_XRECTANGLE          11
#define XIM_TYPE_XPOINT              12
#define XIM_TYPE_XFONTSET            13

/* XIM Commit / Preedit flags */
#define XIM_LOOKUP_CHARS             0x0002u
#define XIM_PREEDIT_NO_STRING        0x00000001u
#define XIM_PREEDIT_NO_FEEDBACK      0x00000002u
#define XIM_FEEDBACK_UNDERLINE       0x00000002u

/* XIM Styles */
#define XIM_STYLE_PREEDIT_CALLBACKS  0x0002u
#define XIM_STYLE_PREEDIT_POSITION   0x0004u
#define XIM_STYLE_PREEDIT_NOTHING    0x0008u
#define XIM_STYLE_PREEDIT_NONE       0x0010u
#define XIM_STYLE_STATUS_CALLBACKS   0x0200u
#define XIM_STYLE_STATUS_NOTHING     0x0400u
#define XIM_STYLE_STATUS_NONE        0x0800u

/* IC Attribute IDs advertised in XIM_OPEN_REPLY */
enum {
    IC_ATTR_INPUT_STYLE = 0,
    IC_ATTR_CLIENT_WINDOW = 1,
    IC_ATTR_FOCUS_WINDOW = 2,
    IC_ATTR_PREEDIT_ATTRS = 3,
    IC_ATTR_STATUS_ATTRS = 4,
    IC_ATTR_AREA = 5,
    IC_ATTR_SPOT_LOCATION = 6,
    IC_ATTR_FILTER_EVENTS = 7,
    IC_ATTR_FONT_SET = 8,
    IC_ATTR_FOREGROUND = 9,
    IC_ATTR_BACKGROUND = 10,
    IC_ATTR_LINE_SPACE = 11
};

#define IM_ATTR_QUERY_INPUT_STYLE 0

#define MAX_XIM_CLIENTS 64
#define MAX_ICS_PER_CLIENT 64
#define MAX_SPARE_KEYCODES 64

static volatile sig_atomic_t g_running = 1;

static void handle_sig(int sig) {
    (void)sig;
    g_running = 0;
}

static int x_error_handler(Display *dpy, XErrorEvent *err) {
    (void)dpy;
    if (err->error_code == BadWindow || err->error_code == BadDrawable ||
        err->error_code == BadAtom) {
        return 0;
    }
    fprintf(stderr, "pocketlx-ime-bridge: X11 error code=%d req=%d minor=%d\n",
            err->error_code, err->request_code, err->minor_code);
    return 0;
}

static int set_nonblock(int fd) {
    int flags = fcntl(fd, F_GETFL, 0);
    if (flags < 0) return -1;
    return fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}

static int connect_unix_socket(const char *path) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof(addr.sun_path)) {
        close(fd);
        errno = ENAMETOOLONG;
        return -1;
    }
    strcpy(addr.sun_path, path);

    if (connect(fd, (struct sockaddr *)&addr, sizeof(addr)) != 0) {
        close(fd);
        return -1;
    }
    set_nonblock(fd);
    return fd;
}

static size_t pad4(size_t n) {
    return (4u - (n & 3u)) & 3u;
}

typedef struct XimBuf {
    uint8_t *data;
    size_t len;
    size_t cap;
} XimBuf;

static bool xim_buf_reserve(XimBuf *b, size_t add) {
    if (b->len + add <= b->cap) return true;
    size_t new_cap = b->cap ? b->cap * 2 : 256;
    while (new_cap < b->len + add) new_cap *= 2;
    uint8_t *nb = (uint8_t *)realloc(b->data, new_cap);
    if (!nb) return false;
    b->data = nb;
    b->cap = new_cap;
    return true;
}

static void xim_buf_free(XimBuf *b) {
    free(b->data);
    b->data = NULL;
    b->len = 0;
    b->cap = 0;
}

static void xim_w_u8(XimBuf *b, uint8_t v) {
    if (xim_buf_reserve(b, 1)) b->data[b->len++] = v;
}

static void xim_w_u16(XimBuf *b, uint16_t v) {
    if (xim_buf_reserve(b, 2)) {
        memcpy(b->data + b->len, &v, 2);
        b->len += 2;
    }
}

static void xim_w_u32(XimBuf *b, uint32_t v) {
    if (xim_buf_reserve(b, 4)) {
        memcpy(b->data + b->len, &v, 4);
        b->len += 4;
    }
}

static void xim_w_i32(XimBuf *b, int32_t v) {
    if (xim_buf_reserve(b, 4)) {
        memcpy(b->data + b->len, &v, 4);
        b->len += 4;
    }
}

static void xim_w_bytes(XimBuf *b, const void *src, size_t n) {
    if (n > 0 && xim_buf_reserve(b, n)) {
        memcpy(b->data + b->len, src, n);
        b->len += n;
    }
}

static void xim_w_pad4(XimBuf *b, size_t count_to_align) {
    size_t p = pad4(count_to_align);
    for (size_t i = 0; i < p; i++) xim_w_u8(b, 0);
}

static uint16_t rd_u16(const uint8_t *p) {
    uint16_t v;
    memcpy(&v, p, 2);
    return v;
}

static uint32_t rd_u32(const uint8_t *p) {
    uint32_t v;
    memcpy(&v, p, 4);
    return v;
}

typedef struct XimIC {
    bool active;
    uint16_t ic_id;
    uint32_t input_style;
    Window client_win;
    Window focus_win;
    bool focused;
    bool preedit_active;
    int32_t preedit_chars;
} XimIC;

typedef struct XimClient {
    bool active;
    Window client_win;
    Window server_win;
    uint16_t im_id;
    XimIC ics[MAX_ICS_PER_CLIENT];
    uint16_t next_ic_id;
    uint32_t prop_seq;

    /* Partial _XIM_MOREDATA accumulation */
    uint8_t *more_buf;
    size_t more_len;
    size_t more_cap;
} XimClient;

typedef struct ImeBridge {
    Display *dpy;
    Window root;
    Window comm_win;
    bool has_xtest;
    KeyCode  spare_kcs[MAX_SPARE_KEYCODES];
    KeySym   spare_syms[MAX_SPARE_KEYCODES];
    uint64_t spare_last_used[MAX_SPARE_KEYCODES];
    uint64_t spare_use_seq;
    int      spare_count;

    Atom xa_xim_servers;
    Atom xa_locales;
    Atom xa_transport;
    Atom xa_server_pocketlx;
    Atom xa_xim_xconnect;
    Atom xa_xim_protocol;
    Atom xa_xim_moredata;
    Atom xa_prop_atoms[16];

    XimClient clients[MAX_XIM_CLIENTS];
    uint16_t next_im_id;

    int focused_client_idx;
    uint16_t focused_ic_id;

    int sock_fd;
    uint8_t *rx_buf;
    size_t rx_len;
    size_t rx_cap;
} ImeBridge;

static size_t utf8_char_count(const char *s, size_t len) {
    size_t cnt = 0;
    for (size_t i = 0; i < len; i++) {
        if (((uint8_t)s[i] & 0xC0u) != 0x80u) cnt++;
    }
    return cnt;
}

/* Convert UTF-8 to X11 Compound Text (ASCII direct, non-ASCII wrapped in \e%G...\e%@) */
static uint8_t *utf8_to_ctext(const char *utf8, size_t len, size_t *out_len) {
    bool ascii_only = true;
    for (size_t i = 0; i < len; i++) {
        if ((uint8_t)utf8[i] >= 0x80u) {
            ascii_only = false;
            break;
        }
    }
    if (ascii_only) {
        uint8_t *buf = (uint8_t *)malloc(len ? len : 1);
        if (!buf) return NULL;
        if (len) memcpy(buf, utf8, len);
        *out_len = len;
        return buf;
    }

    size_t total = 3 + len + 3;
    uint8_t *buf = (uint8_t *)malloc(total);
    if (!buf) return NULL;
    buf[0] = 0x1Bu; buf[1] = '%'; buf[2] = 'G';
    if (len) memcpy(buf + 3, utf8, len);
    buf[3 + len] = 0x1Bu; buf[4 + len] = '%'; buf[5 + len] = '@';
    *out_len = total;
    return buf;
}

static void send_xim_packet(ImeBridge *ib, XimClient *cl, uint8_t major, uint8_t minor,
                            const uint8_t *body, size_t body_len) {
    size_t body_pad = pad4(body_len);
    size_t padded_body_len = body_len + body_pad;
    size_t total_len = 4 + padded_body_len;

    uint8_t *pkt = (uint8_t *)calloc(1, total_len);
    if (!pkt) return;
    pkt[0] = major;
    pkt[1] = minor;
    uint16_t words = (uint16_t)(padded_body_len / 4);
    memcpy(pkt + 2, &words, 2);
    if (body_len > 0) memcpy(pkt + 4, body, body_len);

    XEvent ev;
    memset(&ev, 0, sizeof(ev));
    ev.xclient.type = ClientMessage;
    ev.xclient.display = ib->dpy;
    ev.xclient.window = cl->client_win;
    ev.xclient.message_type = ib->xa_xim_protocol;

    if (total_len <= 20) {
        ev.xclient.format = 8;
        memcpy(ev.xclient.data.b, pkt, total_len);
        XSendEvent(ib->dpy, cl->client_win, False, NoEventMask, &ev);
    } else {
        Atom prop = ib->xa_prop_atoms[cl->prop_seq++ & 15u];
        XChangeProperty(ib->dpy, cl->client_win, prop, XA_STRING, 8,
                        PropModeReplace, pkt, (int)total_len);
        ev.xclient.format = 32;
        ev.xclient.data.l[0] = (long)total_len;
        ev.xclient.data.l[1] = (long)prop;
        XSendEvent(ib->dpy, cl->client_win, False, NoEventMask, &ev);
    }
    XFlush(ib->dpy);
    free(pkt);
}

static XimClient *find_client_by_server_win(ImeBridge *ib, Window win) {
    for (int i = 0; i < MAX_XIM_CLIENTS; i++) {
        if (ib->clients[i].active && ib->clients[i].server_win == win) {
            return &ib->clients[i];
        }
    }
    return NULL;
}

static XimIC *find_ic(XimClient *cl, uint16_t ic_id) {
    if (!cl) return NULL;
    for (int i = 0; i < MAX_ICS_PER_CLIENT; i++) {
        if (cl->ics[i].active && cl->ics[i].ic_id == ic_id) {
            return &cl->ics[i];
        }
    }
    return NULL;
}

static void clear_other_focus(ImeBridge *ib) {
    for (int c = 0; c < MAX_XIM_CLIENTS; c++) {
        if (!ib->clients[c].active) continue;
        for (int k = 0; k < MAX_ICS_PER_CLIENT; k++) {
            ib->clients[c].ics[k].focused = false;
        }
    }
    ib->focused_client_idx = -1;
    ib->focused_ic_id = 0;
}

static void destroy_client(ImeBridge *ib, XimClient *cl) {
    if (!cl || !cl->active) return;
    int idx = (int)(cl - ib->clients);
    if (ib->focused_client_idx == idx) {
        ib->focused_client_idx = -1;
        ib->focused_ic_id = 0;
    }
    if (cl->server_win != None) {
        XDestroyWindow(ib->dpy, cl->server_win);
    }
    free(cl->more_buf);
    memset(cl, 0, sizeof(*cl));
}

static void append_attr_def(XimBuf *b, uint16_t id, uint16_t type, const char *name) {
    uint16_t nlen = (uint16_t)strlen(name);
    xim_w_u16(b, id);
    xim_w_u16(b, type);
    xim_w_u16(b, nlen);
    xim_w_bytes(b, name, nlen);
    xim_w_pad4(b, 2u + nlen);
}

static void parse_ic_attributes(XimIC *ic, const uint8_t *data, size_t len) {
    size_t off = 0;
    while (off + 4 <= len) {
        uint16_t attr_id = rd_u16(data + off);
        uint16_t vlen = rd_u16(data + off + 2);
        off += 4;
        if (off + vlen > len) break;
        const uint8_t *val = data + off;

        switch (attr_id) {
        case IC_ATTR_INPUT_STYLE:
            if (vlen >= 4) ic->input_style = rd_u32(val);
            break;
        case IC_ATTR_CLIENT_WINDOW:
            if (vlen >= 4) ic->client_win = (Window)rd_u32(val);
            break;
        case IC_ATTR_FOCUS_WINDOW:
            if (vlen >= 4) ic->focus_win = (Window)rd_u32(val);
            break;
        case IC_ATTR_PREEDIT_ATTRS:
        case IC_ATTR_STATUS_ATTRS:
            parse_ic_attributes(ic, val, vlen);
            break;
        default:
            break;
        }
        off += vlen + pad4(vlen);
    }
}

static void send_xim_preedit_start(ImeBridge *ib, XimClient *cl, XimIC *ic) {
    XimBuf b = {0};
    xim_w_u16(&b, cl->im_id);
    xim_w_u16(&b, ic->ic_id);
    send_xim_packet(ib, cl, XIM_PREEDIT_START, 0, b.data, b.len);
    xim_buf_free(&b);
}

static void send_xim_preedit_done(ImeBridge *ib, XimClient *cl, XimIC *ic) {
    XimBuf b = {0};
    xim_w_u16(&b, cl->im_id);
    xim_w_u16(&b, ic->ic_id);
    send_xim_packet(ib, cl, XIM_PREEDIT_DONE, 0, b.data, b.len);
    xim_buf_free(&b);
}

static void send_xim_preedit_draw(ImeBridge *ib, XimClient *cl, XimIC *ic,
                                  int32_t caret, int32_t chg_first, int32_t chg_length,
                                  uint32_t status, const uint8_t *ctext, size_t ctext_len,
                                  size_t feedback_chars) {
    XimBuf b = {0};
    xim_w_u16(&b, cl->im_id);
    xim_w_u16(&b, ic->ic_id);
    xim_w_i32(&b, caret);
    xim_w_i32(&b, chg_first);
    xim_w_i32(&b, chg_length);
    xim_w_u32(&b, status);

    uint16_t slen = (uint16_t)ctext_len;
    xim_w_u16(&b, slen);
    if (slen > 0 && ctext) {
        xim_w_bytes(&b, ctext, slen);
    }
    xim_w_pad4(&b, 2u + slen);

    uint16_t fb_bytes = (uint16_t)(feedback_chars * 4u);
    xim_w_u16(&b, fb_bytes);
    xim_w_u16(&b, 0);
    for (size_t i = 0; i < feedback_chars; i++) {
        xim_w_u32(&b, XIM_FEEDBACK_UNDERLINE);
    }

    send_xim_packet(ib, cl, XIM_PREEDIT_DRAW, 0, b.data, b.len);
    xim_buf_free(&b);
}

static void send_xim_commit(ImeBridge *ib, XimClient *cl, XimIC *ic,
                            const uint8_t *ctext, size_t ctext_len) {
    XimBuf b = {0};
    xim_w_u16(&b, cl->im_id);
    xim_w_u16(&b, ic->ic_id);
    xim_w_u16(&b, XIM_LOOKUP_CHARS);
    xim_w_u16(&b, (uint16_t)ctext_len);
    if (ctext_len > 0 && ctext) {
        xim_w_bytes(&b, ctext, ctext_len);
    }
    xim_w_pad4(&b, ctext_len);
    send_xim_packet(ib, cl, XIM_COMMIT, 0, b.data, b.len);
    xim_buf_free(&b);
}

static void end_ic_preedit_if_active(ImeBridge *ib, XimClient *cl, XimIC *ic) {
    if (!ic || !ic->preedit_active) return;
    send_xim_preedit_draw(ib, cl, ic, 0, 0, ic->preedit_chars,
                          XIM_PREEDIT_NO_STRING | XIM_PREEDIT_NO_FEEDBACK,
                          NULL, 0, 0);
    send_xim_preedit_done(ib, cl, ic);
    ic->preedit_active = false;
    ic->preedit_chars = 0;
}

static void handle_xim_packet(ImeBridge *ib, XimClient *cl, const uint8_t *pkt, size_t len) {
    if (len < 4) return;
    uint8_t major = pkt[0];
    const uint8_t *body = pkt + 4;
    size_t body_len = len - 4;

    switch (major) {
    case XIM_CONNECT: {
        XimBuf b = {0};
        xim_w_u16(&b, 1); /* server major version */
        xim_w_u16(&b, 0); /* server minor version */
        send_xim_packet(ib, cl, XIM_CONNECT_REPLY, 0, b.data, b.len);
        xim_buf_free(&b);
        break;
    }

    case XIM_DISCONNECT: {
        send_xim_packet(ib, cl, XIM_DISCONNECT_REPLY, 0, NULL, 0);
        destroy_client(ib, cl);
        break;
    }

    case XIM_OPEN: {
        if (cl->im_id == 0) {
            cl->im_id = ++ib->next_im_id;
            if (cl->im_id == 0) cl->im_id = ++ib->next_im_id;
        }
        XimBuf im_attrs = {0};
        append_attr_def(&im_attrs, IM_ATTR_QUERY_INPUT_STYLE, XIM_TYPE_XIMSTYLES, "queryInputStyle");

        XimBuf ic_attrs = {0};
        append_attr_def(&ic_attrs, IC_ATTR_INPUT_STYLE, XIM_TYPE_CARD32, "inputStyle");
        append_attr_def(&ic_attrs, IC_ATTR_CLIENT_WINDOW, XIM_TYPE_WINDOW, "clientWindow");
        append_attr_def(&ic_attrs, IC_ATTR_FOCUS_WINDOW, XIM_TYPE_WINDOW, "focusWindow");
        append_attr_def(&ic_attrs, IC_ATTR_PREEDIT_ATTRS, XIM_TYPE_SEP_NESTED, "preeditAttributes");
        append_attr_def(&ic_attrs, IC_ATTR_STATUS_ATTRS, XIM_TYPE_SEP_NESTED, "statusAttributes");
        append_attr_def(&ic_attrs, IC_ATTR_AREA, XIM_TYPE_XRECTANGLE, "area");
        append_attr_def(&ic_attrs, IC_ATTR_SPOT_LOCATION, XIM_TYPE_XPOINT, "spotLocation");
        append_attr_def(&ic_attrs, IC_ATTR_FILTER_EVENTS, XIM_TYPE_CARD32, "filterEvents");
        append_attr_def(&ic_attrs, IC_ATTR_FONT_SET, XIM_TYPE_XFONTSET, "fontSet");
        append_attr_def(&ic_attrs, IC_ATTR_FOREGROUND, XIM_TYPE_CARD32, "foreground");
        append_attr_def(&ic_attrs, IC_ATTR_BACKGROUND, XIM_TYPE_CARD32, "background");
        append_attr_def(&ic_attrs, IC_ATTR_LINE_SPACE, XIM_TYPE_CARD32, "lineSpace");

        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, (uint16_t)im_attrs.len);
        xim_w_bytes(&b, im_attrs.data, im_attrs.len);
        xim_w_u16(&b, (uint16_t)ic_attrs.len);
        xim_w_u16(&b, 0);
        xim_w_bytes(&b, ic_attrs.data, ic_attrs.len);
        send_xim_packet(ib, cl, XIM_OPEN_REPLY, 0, b.data, b.len);

        xim_buf_free(&b);
        xim_buf_free(&im_attrs);
        xim_buf_free(&ic_attrs);
        break;
    }

    case XIM_CLOSE: {
        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, 0);
        send_xim_packet(ib, cl, XIM_CLOSE_REPLY, 0, b.data, b.len);
        xim_buf_free(&b);
        break;
    }

    case XIM_ENCODING_NEGOTIATION: {
        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, 0); /* category: encoding name */
        xim_w_u16(&b, 0); /* index 0 (COMPOUND_TEXT) */
        xim_w_u16(&b, 0);
        send_xim_packet(ib, cl, XIM_ENCODING_NEGOTIATION_REPLY, 0, b.data, b.len);
        xim_buf_free(&b);
        break;
    }

    case XIM_QUERY_EXTENSION: {
        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, 0); /* no extensions */
        send_xim_packet(ib, cl, XIM_QUERY_EXTENSION_REPLY, 0, b.data, b.len);
        xim_buf_free(&b);
        break;
    }

    case XIM_GET_IM_VALUES: {
        static const uint32_t kStyles[] = {
            XIM_STYLE_PREEDIT_CALLBACKS | XIM_STYLE_STATUS_NOTHING,
            XIM_STYLE_PREEDIT_NOTHING   | XIM_STYLE_STATUS_NOTHING,
            XIM_STYLE_PREEDIT_POSITION  | XIM_STYLE_STATUS_NOTHING,
            XIM_STYLE_PREEDIT_CALLBACKS | XIM_STYLE_STATUS_CALLBACKS,
            XIM_STYLE_PREEDIT_NONE      | XIM_STYLE_STATUS_NONE
        };
        XimBuf styles_val = {0};
        uint16_t nstyles = (uint16_t)(sizeof(kStyles) / sizeof(kStyles[0]));
        xim_w_u16(&styles_val, nstyles);
        xim_w_u16(&styles_val, 0);
        for (uint16_t i = 0; i < nstyles; i++) {
            xim_w_u32(&styles_val, kStyles[i]);
        }

        XimBuf attrs = {0};
        xim_w_u16(&attrs, IM_ATTR_QUERY_INPUT_STYLE);
        xim_w_u16(&attrs, (uint16_t)styles_val.len);
        xim_w_bytes(&attrs, styles_val.data, styles_val.len);
        xim_w_pad4(&attrs, styles_val.len);

        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, (uint16_t)attrs.len);
        xim_w_bytes(&b, attrs.data, attrs.len);
        send_xim_packet(ib, cl, XIM_GET_IM_VALUES_REPLY, 0, b.data, b.len);

        xim_buf_free(&b);
        xim_buf_free(&attrs);
        xim_buf_free(&styles_val);
        break;
    }

    case XIM_CREATE_IC: {
        if (body_len < 4) break;
        uint16_t attr_bytes = rd_u16(body + 2);
        XimIC *slot = NULL;
        for (int i = 0; i < MAX_ICS_PER_CLIENT; i++) {
            if (!cl->ics[i].active) {
                slot = &cl->ics[i];
                break;
            }
        }
        if (!slot) break;
        memset(slot, 0, sizeof(*slot));
        slot->active = true;
        slot->ic_id = ++cl->next_ic_id;
        if (slot->ic_id == 0) slot->ic_id = ++cl->next_ic_id;
        slot->input_style = XIM_STYLE_PREEDIT_NOTHING | XIM_STYLE_STATUS_NOTHING;

        if (4u + attr_bytes <= body_len) {
            parse_ic_attributes(slot, body + 4, attr_bytes);
        }

        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, slot->ic_id);
        send_xim_packet(ib, cl, XIM_CREATE_IC_REPLY, 0, b.data, b.len);
        xim_buf_free(&b);

        /* Set forward/sync masks to 0 so hardware X11 keys never suffer XIM roundtrips */
        XimBuf em = {0};
        xim_w_u16(&em, cl->im_id);
        xim_w_u16(&em, slot->ic_id);
        xim_w_u32(&em, 0u);
        xim_w_u32(&em, 0u);
        send_xim_packet(ib, cl, XIM_SET_EVENT_MASK, 0, em.data, em.len);
        xim_buf_free(&em);
        break;
    }

    case XIM_DESTROY_IC: {
        if (body_len < 4) break;
        uint16_t ic_id = rd_u16(body + 2);
        XimIC *ic = find_ic(cl, ic_id);
        if (ic) {
            if (ic->focused && ib->focused_client_idx == (int)(cl - ib->clients) &&
                ib->focused_ic_id == ic_id) {
                ib->focused_client_idx = -1;
                ib->focused_ic_id = 0;
            }
            memset(ic, 0, sizeof(*ic));
        }
        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, ic_id);
        send_xim_packet(ib, cl, XIM_DESTROY_IC_REPLY, 0, b.data, b.len);
        xim_buf_free(&b);
        break;
    }

    case XIM_SET_IC_VALUES: {
        if (body_len < 8) break;
        uint16_t ic_id = rd_u16(body + 2);
        uint16_t attr_bytes = rd_u16(body + 4);
        XimIC *ic = find_ic(cl, ic_id);
        if (ic && 8u + attr_bytes <= body_len) {
            parse_ic_attributes(ic, body + 8, attr_bytes);
        }
        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, ic_id);
        send_xim_packet(ib, cl, XIM_SET_IC_VALUES_REPLY, 0, b.data, b.len);
        xim_buf_free(&b);
        break;
    }

    case XIM_GET_IC_VALUES: {
        if (body_len < 6) break;
        uint16_t ic_id = rd_u16(body + 2);
        uint16_t id_bytes = rd_u16(body + 4);
        XimIC *ic = find_ic(cl, ic_id);

        XimBuf attrs = {0};
        size_t off = 6;
        size_t end = off + id_bytes;
        if (end > body_len) end = body_len;
        while (off + 2 <= end && ic) {
            uint16_t attr_id = rd_u16(body + off);
            off += 2;
            switch (attr_id) {
            case IC_ATTR_FILTER_EVENTS:
                xim_w_u16(&attrs, attr_id);
                xim_w_u16(&attrs, 4);
                xim_w_u32(&attrs, 0u);
                break;
            case IC_ATTR_INPUT_STYLE:
                xim_w_u16(&attrs, attr_id);
                xim_w_u16(&attrs, 4);
                xim_w_u32(&attrs, ic->input_style);
                break;
            case IC_ATTR_CLIENT_WINDOW:
                xim_w_u16(&attrs, attr_id);
                xim_w_u16(&attrs, 4);
                xim_w_u32(&attrs, (uint32_t)ic->client_win);
                break;
            case IC_ATTR_FOCUS_WINDOW:
                xim_w_u16(&attrs, attr_id);
                xim_w_u16(&attrs, 4);
                xim_w_u32(&attrs, (uint32_t)ic->focus_win);
                break;
            default:
                break;
            }
        }

        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, ic_id);
        xim_w_u16(&b, (uint16_t)attrs.len);
        xim_w_u16(&b, 0);
        xim_w_bytes(&b, attrs.data, attrs.len);
        send_xim_packet(ib, cl, XIM_GET_IC_VALUES_REPLY, 0, b.data, b.len);
        xim_buf_free(&b);
        xim_buf_free(&attrs);
        break;
    }

    case XIM_SET_IC_FOCUS: {
        if (body_len < 4) break;
        uint16_t ic_id = rd_u16(body + 2);
        XimIC *ic = find_ic(cl, ic_id);
        if (ic) {
            clear_other_focus(ib);
            ic->focused = true;
            ib->focused_client_idx = (int)(cl - ib->clients);
            ib->focused_ic_id = ic_id;
        }
        break;
    }

    case XIM_UNSET_IC_FOCUS: {
        if (body_len < 4) break;
        uint16_t ic_id = rd_u16(body + 2);
        XimIC *ic = find_ic(cl, ic_id);
        if (ic) {
            end_ic_preedit_if_active(ib, cl, ic);
            ic->focused = false;
            if (ib->focused_client_idx == (int)(cl - ib->clients) &&
                ib->focused_ic_id == ic_id) {
                ib->focused_client_idx = -1;
                ib->focused_ic_id = 0;
            }
        }
        break;
    }

    case XIM_SYNC: {
        if (body_len < 4) break;
        uint16_t ic_id = rd_u16(body + 2);
        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, ic_id);
        send_xim_packet(ib, cl, XIM_SYNC_REPLY, 0, b.data, b.len);
        xim_buf_free(&b);
        break;
    }

    case XIM_RESET_IC: {
        if (body_len < 4) break;
        uint16_t ic_id = rd_u16(body + 2);
        XimIC *ic = find_ic(cl, ic_id);
        if (ic) {
            end_ic_preedit_if_active(ib, cl, ic);
        }
        XimBuf b = {0};
        xim_w_u16(&b, cl->im_id);
        xim_w_u16(&b, ic_id);
        xim_w_u16(&b, 0); /* preedit string len = 0 */
        xim_w_u16(&b, 0);
        send_xim_packet(ib, cl, XIM_RESET_IC_REPLY, 0, b.data, b.len);
        xim_buf_free(&b);
        break;
    }

    case XIM_FORWARD_EVENT: {
        /* Echo forwarded event back to client if a client ever forwards one */
        if (body_len >= 4) {
            send_xim_packet(ib, cl, XIM_FORWARD_EVENT, 0, body, body_len);
        }
        break;
    }

    case XIM_SYNC_REPLY:
    case XIM_PREEDIT_START_REPLY:
        break;

    default:
        break;
    }
}

static XimIC *get_focused_ic(ImeBridge *ib, XimClient **out_cl) {
    if (ib->focused_client_idx < 0 || ib->focused_client_idx >= MAX_XIM_CLIENTS) {
        return NULL;
    }
    XimClient *cl = &ib->clients[ib->focused_client_idx];
    if (!cl->active) return NULL;
    XimIC *ic = find_ic(cl, ib->focused_ic_id);
    if (!ic || !ic->focused) return NULL;
    *out_cl = cl;
    return ic;
}

static uint32_t utf8_next_cp(const char *s, size_t len, size_t *pos) {
    size_t i = *pos;
    if (i >= len) return 0;
    uint8_t c0 = (uint8_t)s[i];
    if (c0 < 0x80u) {
        *pos = i + 1;
        return c0;
    }
    if ((c0 & 0xE0u) == 0xC0u && i + 1 < len) {
        *pos = i + 2;
        return ((uint32_t)(c0 & 0x1Fu) << 6) | (uint32_t)((uint8_t)s[i + 1] & 0x3Fu);
    }
    if ((c0 & 0xF0u) == 0xE0u && i + 2 < len) {
        *pos = i + 3;
        return ((uint32_t)(c0 & 0x0Fu) << 12) |
               ((uint32_t)((uint8_t)s[i + 1] & 0x3Fu) << 6) |
               (uint32_t)((uint8_t)s[i + 2] & 0x3Fu);
    }
    if ((c0 & 0xF8u) == 0xF0u && i + 3 < len) {
        *pos = i + 4;
        return ((uint32_t)(c0 & 0x07u) << 18) |
               ((uint32_t)((uint8_t)s[i + 1] & 0x3Fu) << 12) |
               ((uint32_t)((uint8_t)s[i + 2] & 0x3Fu) << 6) |
               (uint32_t)((uint8_t)s[i + 3] & 0x3Fu);
    }
    *pos = i + 1;
    return 0xFFFDu;
}

static void xtest_tap_keycode(Display *dpy, KeyCode kc, KeyCode mod_kc) {
    if (kc == 0) return;
    if (mod_kc != 0) XTestFakeKeyEvent(dpy, mod_kc, True, CurrentTime);
    XTestFakeKeyEvent(dpy, kc, True, CurrentTime);
    XTestFakeKeyEvent(dpy, kc, False, CurrentTime);
    if (mod_kc != 0) XTestFakeKeyEvent(dpy, mod_kc, False, CurrentTime);
}

static bool is_spare_keycode(const ImeBridge *ib, KeyCode kc) {
    for (int i = 0; i < ib->spare_count; i++) {
        if (ib->spare_kcs[i] == kc) return true;
    }
    return false;
}

static void xtest_commit_utf8(ImeBridge *ib, const char *utf8, size_t len) {
    if (!ib->has_xtest || !utf8 || len == 0) return;

    uint32_t stack_cps[256];
    uint32_t *cps = stack_cps;
    size_t cap = sizeof(stack_cps) / sizeof(stack_cps[0]);
    if (len > cap) {
        cps = (uint32_t *)malloc(len * sizeof(uint32_t));
        if (!cps) return;
        cap = len;
    }

    size_t count = 0;
    size_t pos = 0;
    while (pos < len) {
        uint32_t cp = utf8_next_cp(utf8, len, &pos);
        if (cp != 0 && count < cap) {
            cps[count++] = cp;
        }
    }
    if (count == 0) {
        if (cps != stack_cps) free(cps);
        return;
    }

    KeyCode shift_kc = XKeysymToKeycode(ib->dpy, XK_Shift_L);
    KeyCode ret_kc = XKeysymToKeycode(ib->dpy, XK_Return);
    KeyCode tab_kc = XKeysymToKeycode(ib->dpy, XK_Tab);

    size_t start = 0;
    while (start < count) {
        if (ib->spare_count <= 0) {
            /* No spare keycodes available: emit ASCII / whitespace only. */
            for (size_t i = start; i < count; i++) {
                uint32_t cp = cps[i];
                if (cp == '\n' || cp == '\r') {
                    xtest_tap_keycode(ib->dpy, ret_kc, 0);
                } else if (cp == '\t') {
                    xtest_tap_keycode(ib->dpy, tab_kc, 0);
                } else if (cp >= 0x20u && cp <= 0x7Eu) {
                    KeySym ks = (KeySym)cp;
                    KeyCode kc = XKeysymToKeycode(ib->dpy, ks);
                    if (kc != 0 && !is_spare_keycode(ib, kc)) {
                        bool need_shift = (XkbKeycodeToKeysym(ib->dpy, kc, 0, 0) != ks) &&
                                          (XkbKeycodeToKeysym(ib->dpy, kc, 0, 1) == ks);
                        xtest_tap_keycode(ib->dpy, kc, need_shift ? shift_kc : 0);
                    }
                }
            }
            XSync(ib->dpy, False);
            break;
        }

        bool pinned[MAX_SPARE_KEYCODES];
        bool dirty[MAX_SPARE_KEYCODES];
        memset(pinned, 0, sizeof(pinned));
        memset(dirty, 0, sizeof(dirty));
        int used_slots = 0;
        bool any_dirty = false;

        /* Advance end while distinct non-ASCII codepoints fit in spare_count. */
        size_t end = start;
        while (end < count) {
            uint32_t cp = cps[end];
            if (cp >= 0x80u) {
                KeySym ks = (KeySym)(0x01000000u | cp);
                /* Already mapped in spare pool? */
                int found = -1;
                for (int s = 0; s < ib->spare_count; s++) {
                    if (ib->spare_syms[s] == ks) {
                        found = s;
                        break;
                    }
                }
                if (found >= 0) {
                    if (!pinned[found]) {
                        pinned[found] = true;
                        used_slots++;
                    }
                    ib->spare_last_used[found] = ++ib->spare_use_seq;
                } else {
                    if (used_slots >= ib->spare_count) {
                        break; /* flush current chunk before evicting */
                    }
                    /* Pick unpinned slot with smallest spare_last_used (unused 0 first). */
                    int victim = -1;
                    for (int s = 0; s < ib->spare_count; s++) {
                        if (pinned[s]) continue;
                        if (victim < 0 || ib->spare_last_used[s] < ib->spare_last_used[victim]) {
                            victim = s;
                        }
                    }
                    if (victim < 0) {
                        break;
                    }
                    pinned[victim] = true;
                    dirty[victim] = true;
                    any_dirty = true;
                    ib->spare_syms[victim] = ks;
                    ib->spare_last_used[victim] = ++ib->spare_use_seq;
                    used_slots++;
                }
            }
            end++;
        }

        if (any_dirty) {
            for (int s = 0; s < ib->spare_count; s++) {
                if (!dirty[s]) continue;
                KeySym pair[2] = { ib->spare_syms[s], ib->spare_syms[s] };
                XChangeKeyboardMapping(ib->dpy, (int)ib->spare_kcs[s], 2, pair, 1);
            }
            XSync(ib->dpy, False);
            usleep(25000);
        }

        for (size_t i = start; i < end; i++) {
            uint32_t cp = cps[i];
            if (cp == '\n' || cp == '\r') {
                xtest_tap_keycode(ib->dpy, ret_kc, 0);
                continue;
            }
            if (cp == '\t') {
                xtest_tap_keycode(ib->dpy, tab_kc, 0);
                continue;
            }
            if (cp >= 0x20u && cp <= 0x7Eu) {
                KeySym ks = (KeySym)cp;
                KeyCode kc = XKeysymToKeycode(ib->dpy, ks);
                if (kc != 0 && !is_spare_keycode(ib, kc)) {
                    bool need_shift = (XkbKeycodeToKeysym(ib->dpy, kc, 0, 0) != ks) &&
                                      (XkbKeycodeToKeysym(ib->dpy, kc, 0, 1) == ks);
                    xtest_tap_keycode(ib->dpy, kc, need_shift ? shift_kc : 0);
                }
                continue;
            }
            if (cp >= 0x80u) {
                KeySym ks = (KeySym)(0x01000000u | cp);
                for (int s = 0; s < ib->spare_count; s++) {
                    if (ib->spare_syms[s] == ks) {
                        xtest_tap_keycode(ib->dpy, ib->spare_kcs[s], 0);
                        break;
                    }
                }
            }
        }

        XSync(ib->dpy, False);
        start = end;
        if (start < count) {
            usleep(25000);
        }
    }

    if (cps != stack_cps) free(cps);
}

static void xtest_key_action(ImeBridge *ib, int32_t linux_keycode, int32_t pressed, uint16_t flags) {
    if (!ib->has_xtest || linux_keycode <= 0) return;
    int x_kc = linux_keycode + 8;
    if (x_kc < 8 || x_kc > 255) return;

    struct ModBit { uint16_t bit; KeySym sym; };
    static const struct ModBit kMods[] = {
        { 1u << 0, XK_Shift_L },
        { 1u << 2, XK_Control_L },
        { 1u << 3, XK_Alt_L },
        { 1u << 6, XK_Super_L },
    };

    if (pressed == 2) {
        for (size_t i = 0; i < sizeof(kMods) / sizeof(kMods[0]); i++) {
            if (flags & kMods[i].bit) {
                KeyCode mkc = XKeysymToKeycode(ib->dpy, kMods[i].sym);
                if (mkc) XTestFakeKeyEvent(ib->dpy, mkc, True, CurrentTime);
            }
        }
        XTestFakeKeyEvent(ib->dpy, (KeyCode)x_kc, True, CurrentTime);
        XTestFakeKeyEvent(ib->dpy, (KeyCode)x_kc, False, CurrentTime);
        for (size_t i = 0; i < sizeof(kMods) / sizeof(kMods[0]); i++) {
            if (flags & kMods[i].bit) {
                KeyCode mkc = XKeysymToKeycode(ib->dpy, kMods[i].sym);
                if (mkc) XTestFakeKeyEvent(ib->dpy, mkc, False, CurrentTime);
            }
        }
    } else {
        XTestFakeKeyEvent(ib->dpy, (KeyCode)x_kc, pressed != 0, CurrentTime);
    }
    XFlush(ib->dpy);
}

static void handle_ime_message(ImeBridge *ib, const PlxImeHdr *hdr, const char *payload) {
    switch (hdr->type) {
    case PLX_IME_PREEDIT: {
        XimClient *cl = NULL;
        XimIC *ic = get_focused_ic(ib, &cl);
        if (!ic || !(ic->input_style & XIM_STYLE_PREEDIT_CALLBACKS)) {
            break;
        }
        if (hdr->len == 0) {
            end_ic_preedit_if_active(ib, cl, ic);
            break;
        }
        if (!ic->preedit_active) {
            send_xim_preedit_start(ib, cl, ic);
            ic->preedit_active = true;
            ic->preedit_chars = 0;
        }
        size_t nchars = utf8_char_count(payload, hdr->len);
        int32_t caret = hdr->cursor_begin;
        if (caret < 0) caret = (int32_t)nchars;
        if (caret > (int32_t)nchars) caret = (int32_t)nchars;

        size_t ctext_len = 0;
        uint8_t *ctext = utf8_to_ctext(payload, hdr->len, &ctext_len);
        if (ctext) {
            send_xim_preedit_draw(ib, cl, ic, caret, 0, ic->preedit_chars,
                                  0u, ctext, ctext_len, nchars);
            free(ctext);
            ic->preedit_chars = (int32_t)nchars;
        }
        break;
    }

    case PLX_IME_COMMIT: {
        if (hdr->len == 0) break;
        XimClient *cl = NULL;
        XimIC *ic = get_focused_ic(ib, &cl);
        if (ic) {
            end_ic_preedit_if_active(ib, cl, ic);
            size_t ctext_len = 0;
            uint8_t *ctext = utf8_to_ctext(payload, hdr->len, &ctext_len);
            if (ctext) {
                send_xim_commit(ib, cl, ic, ctext, ctext_len);
                free(ctext);
            }
        } else {
            xtest_commit_utf8(ib, payload, hdr->len);
        }
        break;
    }

    case PLX_IME_KEY_ACTION:
        xtest_key_action(ib, hdr->cursor_begin, hdr->cursor_end, hdr->flags);
        break;

    default:
        break;
    }
}

static void handle_selection_request(ImeBridge *ib, const XSelectionRequestEvent *req) {
    XSelectionEvent resp;
    memset(&resp, 0, sizeof(resp));
    resp.type = SelectionNotify;
    resp.display = req->display;
    resp.requestor = req->requestor;
    resp.selection = req->selection;
    resp.target = req->target;
    resp.time = req->time;
    resp.property = None;

    if (req->selection == ib->xa_server_pocketlx && req->property != None) {
        if (req->target == ib->xa_locales) {
            const char *locales =
                "@locale=zh_CN.UTF-8,zh_CN.utf8,zh_CN,zh_TW.UTF-8,zh_TW,"
                "en_US.UTF-8,en_US.utf8,en_US,C.UTF-8,C";
            XChangeProperty(ib->dpy, req->requestor, req->property, XA_STRING, 8,
                            PropModeReplace, (const unsigned char *)locales, (int)strlen(locales));
            resp.property = req->property;
        } else if (req->target == ib->xa_transport) {
            const char *transport = "@transport=X/";
            XChangeProperty(ib->dpy, req->requestor, req->property, XA_STRING, 8,
                            PropModeReplace, (const unsigned char *)transport, (int)strlen(transport));
            resp.property = req->property;
        }
    }

    XSendEvent(ib->dpy, req->requestor, False, 0, (XEvent *)&resp);
    XFlush(ib->dpy);
}

static void handle_xim_xconnect(ImeBridge *ib, const XClientMessageEvent *cm) {
    Window client_win = (Window)cm->data.l[0];
    if (client_win == None) return;

    XimClient *slot = NULL;
    for (int i = 0; i < MAX_XIM_CLIENTS; i++) {
        if (!ib->clients[i].active) {
            slot = &ib->clients[i];
            break;
        }
    }
    if (!slot) return;

    Window server_win = XCreateSimpleWindow(ib->dpy, ib->root, -10, -10, 1, 1, 0, 0, 0);
    XSelectInput(ib->dpy, server_win, PropertyChangeMask);
    XSelectInput(ib->dpy, client_win, StructureNotifyMask);

    memset(slot, 0, sizeof(*slot));
    slot->active = true;
    slot->client_win = client_win;
    slot->server_win = server_win;

    XEvent reply;
    memset(&reply, 0, sizeof(reply));
    reply.xclient.type = ClientMessage;
    reply.xclient.display = ib->dpy;
    reply.xclient.window = client_win;
    reply.xclient.message_type = ib->xa_xim_xconnect;
    reply.xclient.format = 32;
    reply.xclient.data.l[0] = (long)server_win;
    reply.xclient.data.l[1] = 0;
    reply.xclient.data.l[2] = 0;
    reply.xclient.data.l[3] = 0;
    XSendEvent(ib->dpy, client_win, False, NoEventMask, &reply);
    XFlush(ib->dpy);
}

static void append_more_data(XimClient *cl, const uint8_t *data, size_t len) {
    if (cl->more_len + len > 262144u) {
        cl->more_len = 0;
        return;
    }
    if (cl->more_len + len > cl->more_cap) {
        size_t nc = cl->more_cap ? cl->more_cap * 2 : 1024;
        while (nc < cl->more_len + len) nc *= 2;
        uint8_t *nb = (uint8_t *)realloc(cl->more_buf, nc);
        if (!nb) return;
        cl->more_buf = nb;
        cl->more_cap = nc;
    }
    memcpy(cl->more_buf + cl->more_len, data, len);
    cl->more_len += len;
}

static void handle_xim_protocol_cm(ImeBridge *ib, const XClientMessageEvent *cm, bool is_more) {
    XimClient *cl = find_client_by_server_win(ib, cm->window);
    if (!cl) return;

    const uint8_t *pkt = NULL;
    size_t pkt_len = 0;
    uint8_t *prop_data = NULL;

    if (cm->format == 8) {
        pkt = (const uint8_t *)cm->data.b;
        pkt_len = 20;
    } else if (cm->format == 32) {
        long byte_len = cm->data.l[0];
        Atom prop = (Atom)cm->data.l[1];
        if (byte_len <= 0 || byte_len > 262144L || prop == None) return;
        Atom actual_type = None;
        int actual_fmt = 0;
        unsigned long nitems = 0;
        unsigned long bytes_after = 0;
        if (XGetWindowProperty(ib->dpy, cl->server_win, prop, 0,
                               (byte_len + 3) / 4, True, AnyPropertyType,
                               &actual_type, &actual_fmt, &nitems, &bytes_after,
                               &prop_data) != Success || !prop_data) {
            if (prop_data) XFree(prop_data);
            return;
        }
        pkt = prop_data;
        pkt_len = (size_t)nitems * (size_t)(actual_fmt / 8);
    } else {
        return;
    }

    if (is_more) {
        append_more_data(cl, pkt, pkt_len);
        if (prop_data) XFree(prop_data);
        return;
    }

    if (cl->more_len > 0) {
        append_more_data(cl, pkt, pkt_len);
        if (cl->more_len >= 4) {
            uint16_t words = rd_u16(cl->more_buf + 2);
            size_t total = 4u + (size_t)words * 4u;
            if (total <= cl->more_len) {
                handle_xim_packet(ib, cl, cl->more_buf, total);
            }
        }
        cl->more_len = 0;
    } else if (pkt_len >= 4) {
        uint16_t words = rd_u16(pkt + 2);
        size_t total = 4u + (size_t)words * 4u;
        if (total <= pkt_len) {
            handle_xim_packet(ib, cl, pkt, total);
        }
    }

    if (prop_data) XFree(prop_data);
}

static void handle_xevent(ImeBridge *ib, const XEvent *ev) {
    switch (ev->type) {
    case SelectionRequest:
        handle_selection_request(ib, &ev->xselectionrequest);
        break;

    case ClientMessage: {
        const XClientMessageEvent *cm = &ev->xclient;
        if (cm->message_type == ib->xa_xim_xconnect && cm->window == ib->comm_win) {
            handle_xim_xconnect(ib, cm);
        } else if (cm->message_type == ib->xa_xim_protocol) {
            handle_xim_protocol_cm(ib, cm, false);
        } else if (cm->message_type == ib->xa_xim_moredata) {
            handle_xim_protocol_cm(ib, cm, true);
        }
        break;
    }

    case DestroyNotify: {
        Window dead = ev->xdestroywindow.window;
        for (int i = 0; i < MAX_XIM_CLIENTS; i++) {
            if (ib->clients[i].active && ib->clients[i].client_win == dead) {
                destroy_client(ib, &ib->clients[i]);
            }
        }
        break;
    }

    case MappingNotify:
        XRefreshKeyboardMapping((XMappingEvent *)&ev->xmapping);
        break;

    default:
        break;
    }
}

static void register_xim_server_atom(ImeBridge *ib) {
    XGrabServer(ib->dpy);

    Atom actual_type = None;
    int actual_fmt = 0;
    unsigned long nitems = 0;
    unsigned long bytes_after = 0;
    unsigned char *data = NULL;

    Atom list[32];
    int count = 0;
    list[count++] = ib->xa_server_pocketlx;

    if (XGetWindowProperty(ib->dpy, ib->root, ib->xa_xim_servers, 0, 31, False,
                           XA_ATOM, &actual_type, &actual_fmt, &nitems,
                           &bytes_after, &data) == Success &&
        data && actual_type == XA_ATOM && actual_fmt == 32) {
        Atom *existing = (Atom *)data;
        for (unsigned long i = 0; i < nitems && count < 32; i++) {
            if (existing[i] != ib->xa_server_pocketlx && existing[i] != None) {
                list[count++] = existing[i];
            }
        }
    }
    if (data) XFree(data);

    XChangeProperty(ib->dpy, ib->root, ib->xa_xim_servers, XA_ATOM, 32,
                    PropModeReplace, (unsigned char *)list, count);

    XUngrabServer(ib->dpy);
    XFlush(ib->dpy);
}

static void process_socket_rx(ImeBridge *ib) {
    uint8_t tmp[16384];
    for (;;) {
        ssize_t n = recv(ib->sock_fd, tmp, sizeof(tmp), 0);
        if (n > 0) {
            if (ib->rx_len + (size_t)n > ib->rx_cap) {
                size_t new_cap = ib->rx_cap ? ib->rx_cap * 2 : 32768;
                while (new_cap < ib->rx_len + (size_t)n) {
                    if (new_cap > PLX_MAX_PAYLOAD_BYTES + sizeof(PlxImeHdr)) {
                        ib->rx_len = 0;
                        return;
                    }
                    new_cap *= 2;
                }
                uint8_t *nb = (uint8_t *)realloc(ib->rx_buf, new_cap);
                if (!nb) {
                    ib->rx_len = 0;
                    return;
                }
                ib->rx_buf = nb;
                ib->rx_cap = new_cap;
            }
            memcpy(ib->rx_buf + ib->rx_len, tmp, (size_t)n);
            ib->rx_len += (size_t)n;
        } else if (n == 0) {
            close(ib->sock_fd);
            ib->sock_fd = -1;
            ib->rx_len = 0;
            return;
        } else {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            close(ib->sock_fd);
            ib->sock_fd = -1;
            ib->rx_len = 0;
            return;
        }
    }

    size_t consumed = 0;
    while (ib->rx_len - consumed >= sizeof(PlxImeHdr)) {
        PlxImeHdr hdr;
        memcpy(&hdr, ib->rx_buf + consumed, sizeof(hdr));
        if (hdr.magic != PLX_IME_MAGIC || hdr.len > PLX_MAX_PAYLOAD_BYTES) {
            fprintf(stderr, "pocketlx-ime-bridge: invalid header magic=0x%08x len=%u\n",
                    hdr.magic, hdr.len);
            ib->rx_len = 0;
            return;
        }
        size_t total = sizeof(hdr) + (size_t)hdr.len;
        if (ib->rx_len - consumed < total) break;
        const char *payload = (const char *)(ib->rx_buf + consumed + sizeof(hdr));
        handle_ime_message(ib, &hdr, payload);
        consumed += total;
    }

    if (consumed > 0) {
        size_t rem = ib->rx_len - consumed;
        if (rem > 0) memmove(ib->rx_buf, ib->rx_buf + consumed, rem);
        ib->rx_len = rem;
    }
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);
    signal(SIGINT, handle_sig);
    signal(SIGTERM, handle_sig);
    XSetErrorHandler(x_error_handler);

    ImeBridge ib;
    memset(&ib, 0, sizeof(ib));
    ib.sock_fd = -1;
    ib.focused_client_idx = -1;

    for (int i = 0; i < 100 && g_running; i++) {
        ib.dpy = XOpenDisplay(NULL);
        if (ib.dpy) break;
        usleep(100000);
    }
    if (!ib.dpy) {
        fprintf(stderr, "pocketlx-ime-bridge: XOpenDisplay failed\n");
        return 1;
    }

    int ev_base, err_base, maj, min;
    ib.has_xtest = XTestQueryExtension(ib.dpy, &ev_base, &err_base, &maj, &min) != 0;

    int min_kc = 0, max_kc = 0;
    XDisplayKeycodes(ib.dpy, &min_kc, &max_kc);
    ib.spare_count = 0;
    ib.spare_use_seq = 0;
    for (int kc = max_kc; kc >= min_kc && ib.spare_count < MAX_SPARE_KEYCODES; kc--) {
        if (XkbKeycodeToKeysym(ib.dpy, (KeyCode)kc, 0, 0) == NoSymbol &&
            XkbKeycodeToKeysym(ib.dpy, (KeyCode)kc, 0, 1) == NoSymbol) {
            int idx = ib.spare_count++;
            ib.spare_kcs[idx] = (KeyCode)kc;
            ib.spare_syms[idx] = NoSymbol;
            ib.spare_last_used[idx] = 0;
        }
    }

    ib.root = DefaultRootWindow(ib.dpy);
    ib.comm_win = XCreateSimpleWindow(ib.dpy, ib.root, -10, -10, 1, 1, 0, 0, 0);

    ib.xa_xim_servers = XInternAtom(ib.dpy, "XIM_SERVERS", False);
    ib.xa_locales = XInternAtom(ib.dpy, "LOCALES", False);
    ib.xa_transport = XInternAtom(ib.dpy, "TRANSPORT", False);
    ib.xa_server_pocketlx = XInternAtom(ib.dpy, "@server=pocketlx", False);
    ib.xa_xim_xconnect = XInternAtom(ib.dpy, "_XIM_XCONNECT", False);
    ib.xa_xim_protocol = XInternAtom(ib.dpy, "_XIM_PROTOCOL", False);
    ib.xa_xim_moredata = XInternAtom(ib.dpy, "_XIM_MOREDATA", False);
    for (int i = 0; i < 16; i++) {
        char name[32];
        snprintf(name, sizeof(name), "_PLX_XIM_%d", i);
        ib.xa_prop_atoms[i] = XInternAtom(ib.dpy, name, False);
    }

    XSetSelectionOwner(ib.dpy, ib.xa_server_pocketlx, ib.comm_win, CurrentTime);
    register_xim_server_atom(&ib);

    int x_fd = ConnectionNumber(ib.dpy);

    while (g_running) {
        if (ib.sock_fd < 0) {
            ib.sock_fd = connect_unix_socket(PLX_IME_SOCK_PATH);
        }

        while (XPending(ib.dpy) > 0) {
            XEvent ev;
            XNextEvent(ib.dpy, &ev);
            handle_xevent(&ib, &ev);
        }
        XFlush(ib.dpy);

        struct pollfd pfds[2];
        nfds_t nfds = 0;
        pfds[nfds].fd = x_fd;
        pfds[nfds].events = POLLIN;
        nfds++;
        if (ib.sock_fd >= 0) {
            pfds[nfds].fd = ib.sock_fd;
            pfds[nfds].events = POLLIN;
            nfds++;
        }

        int timeout_ms = (ib.sock_fd < 0) ? 250 : 1000;
        int rc = poll(pfds, nfds, timeout_ms);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }

        if (ib.sock_fd >= 0 && nfds == 2 && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            process_socket_rx(&ib);
        }
    }

    for (int i = 0; i < ib.spare_count; i++) {
        if (ib.spare_syms[i] != NoSymbol) {
            KeySym empty_pair[2] = { NoSymbol, NoSymbol };
            XChangeKeyboardMapping(ib.dpy, (int)ib.spare_kcs[i], 2, empty_pair, 1);
        }
    }
    for (int i = 0; i < MAX_XIM_CLIENTS; i++) {
        if (ib.clients[i].active) destroy_client(&ib, &ib.clients[i]);
    }
    if (ib.sock_fd >= 0) close(ib.sock_fd);
    free(ib.rx_buf);
    XDestroyWindow(ib.dpy, ib.comm_win);
    XCloseDisplay(ib.dpy);
    return 0;
}
