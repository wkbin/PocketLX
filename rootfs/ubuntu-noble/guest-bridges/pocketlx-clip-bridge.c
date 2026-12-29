/*
 * pocketlx-clip-bridge.c
 *
 * Guest X11 <-> Host Android bidirectional clipboard bridge.
 * Connects to X11 DISPLAY (via Xlib + XFixes) and /tmp/.pocketlx_clip
 * (AF_UNIX SOCK_STREAM using PlxClipHdr).
 *
 * - Watches XFixes CLIPBOARD owner changes on guest and forwards UTF-8 text
 *   to host (origin = PLX_CLIP_GUEST_TO_HOST) unless owned by this bridge or
 *   matching the last host-injected hash.
 * - Receives HOST_TO_GUEST payloads from host, claims X11 CLIPBOARD & PRIMARY
 *   ownership, and serves TARGETS / TIMESTAMP / UTF8_STRING / TEXT / STRING /
 *   text/plain;charset=utf-8 / text/plain SelectionRequests cleanly.
 */

#define _GNU_SOURCE
#include "pocketlx_bridge_proto.h"

#include <X11/Xatom.h>
#include <X11/Xlib.h>
#include <X11/extensions/Xfixes.h>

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
#include <time.h>
#include <unistd.h>

static volatile sig_atomic_t g_running = 1;

static void handle_sig(int sig) {
    (void)sig;
    g_running = 0;
}

static uint64_t fnv1a_64(const uint8_t *data, size_t len) {
    uint64_t h = 14695981039346656037ULL;
    for (size_t i = 0; i < len; i++) {
        h ^= data[i];
        h *= 1099511628211ULL;
    }
    return h;
}

static int x_error_handler(Display *dpy, XErrorEvent *err) {
    (void)dpy;
    if (err->error_code == BadWindow || err->error_code == BadAtom) {
        return 0;
    }
    fprintf(stderr, "pocketlx-clip-bridge: X11 error code=%d req=%d minor=%d\n",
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

static bool write_all_fd(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    size_t off = 0;
    int retries = 0;
    while (off < len) {
        ssize_t n = send(fd, p + off, len - off, MSG_NOSIGNAL);
        if (n > 0) {
            off += (size_t)n;
            retries = 0;
            continue;
        }
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            if (++retries > 200) return false;
            struct pollfd pfd = { .fd = fd, .events = POLLOUT };
            poll(&pfd, 1, 10);
            continue;
        }
        return false;
    }
    return true;
}

typedef struct ClipBridge {
    Display *dpy;
    Window root;
    Window owner_win;

    int xfixes_event_base;
    int xfixes_error_base;
    bool has_xfixes;

    Atom xa_clipboard;
    Atom xa_primary;
    Atom xa_targets;
    Atom xa_timestamp;
    Atom xa_multiple;
    Atom xa_incr;
    Atom xa_utf8_string;
    Atom xa_text;
    Atom xa_string;
    Atom xa_text_plain_utf8;
    Atom xa_text_plain;
    Atom xa_prop_recv;
    Atom xa_atom_pair;

    /* Current clipboard text owned/provided for host->guest */
    char *host_text;
    size_t host_text_len;
    Time claim_time;

    /* Echo-loop prevention */
    bool has_last_host_hash;
    uint64_t last_host_hash;
    bool has_last_guest_hash;
    uint64_t last_guest_hash;

    /* Pending guest->host conversion state */
    Atom pending_target;
    bool incr_in_progress;
    char *incr_buf;
    size_t incr_len;
    size_t incr_cap;

    /* Unix socket state */
    int sock_fd;
    uint8_t *rx_buf;
    size_t rx_len;
    size_t rx_cap;
} ClipBridge;

static void send_clip_to_host(ClipBridge *cb, const char *data, size_t len) {
    if (cb->sock_fd < 0 || !data || len == 0 || len > PLX_MAX_PAYLOAD_BYTES) {
        return;
    }
    uint64_t h = fnv1a_64((const uint8_t *)data, len);
    if (cb->has_last_host_hash && h == cb->last_host_hash) {
        return;
    }
    if (cb->has_last_guest_hash && h == cb->last_guest_hash) {
        return;
    }

    PlxClipHdr hdr;
    hdr.magic = PLX_CLIP_MAGIC;
    hdr.origin = PLX_CLIP_GUEST_TO_HOST;
    hdr.len = (uint32_t)len;
    hdr.reserved = 0;

    if (write_all_fd(cb->sock_fd, &hdr, sizeof(hdr)) &&
        write_all_fd(cb->sock_fd, data, len)) {
        cb->last_guest_hash = h;
        cb->has_last_guest_hash = true;
    } else {
        close(cb->sock_fd);
        cb->sock_fd = -1;
        cb->rx_len = 0;
    }
}

static void apply_host_clipboard(ClipBridge *cb, const char *data, size_t len) {
    uint64_t h = fnv1a_64((const uint8_t *)data, len);
    if (cb->has_last_host_hash && h == cb->last_host_hash &&
        XGetSelectionOwner(cb->dpy, cb->xa_clipboard) == cb->owner_win) {
        return;
    }

    char *copy = (char *)malloc(len + 1);
    if (!copy) return;
    if (len > 0) memcpy(copy, data, len);
    copy[len] = '\0';

    free(cb->host_text);
    cb->host_text = copy;
    cb->host_text_len = len;
    cb->last_host_hash = h;
    cb->has_last_host_hash = true;
    cb->last_guest_hash = h;
    cb->has_last_guest_hash = true;

    cb->claim_time = CurrentTime;
    XSetSelectionOwner(cb->dpy, cb->xa_clipboard, cb->owner_win, CurrentTime);
    XSetSelectionOwner(cb->dpy, cb->xa_primary, cb->owner_win, CurrentTime);
    XFlush(cb->dpy);
}

static bool fill_selection_property(ClipBridge *cb, Window requestor, Atom property, Atom target) {
    if (target == cb->xa_targets) {
        Atom targets[] = {
            cb->xa_targets,
            cb->xa_timestamp,
            cb->xa_multiple,
            cb->xa_utf8_string,
            cb->xa_text_plain_utf8,
            cb->xa_text,
            cb->xa_string,
            cb->xa_text_plain,
        };
        XChangeProperty(cb->dpy, requestor, property, XA_ATOM, 32, PropModeReplace,
                        (unsigned char *)targets, (int)(sizeof(targets) / sizeof(targets[0])));
        return true;
    }

    if (target == cb->xa_timestamp) {
        unsigned long ts = (unsigned long)cb->claim_time;
        XChangeProperty(cb->dpy, requestor, property, XA_INTEGER, 32, PropModeReplace,
                        (unsigned char *)&ts, 1);
        return true;
    }

    if (target == cb->xa_utf8_string || target == cb->xa_text_plain_utf8 ||
        target == cb->xa_text || target == cb->xa_string || target == cb->xa_text_plain) {
        Atom prop_type = (target == cb->xa_string) ? XA_STRING : cb->xa_utf8_string;
        if (target == cb->xa_text_plain_utf8) prop_type = cb->xa_text_plain_utf8;
        if (target == cb->xa_text_plain) prop_type = cb->xa_text_plain;
        const unsigned char *bytes = (const unsigned char *)(cb->host_text ? cb->host_text : "");
        XChangeProperty(cb->dpy, requestor, property, prop_type, 8, PropModeReplace,
                        bytes, (int)cb->host_text_len);
        return true;
    }

    return false;
}

static void handle_selection_request(ClipBridge *cb, const XSelectionRequestEvent *req) {
    XSelectionEvent resp;
    memset(&resp, 0, sizeof(resp));
    resp.type = SelectionNotify;
    resp.display = req->display;
    resp.requestor = req->requestor;
    resp.selection = req->selection;
    resp.target = req->target;
    resp.time = req->time;
    resp.property = None;

    Atom prop = (req->property != None) ? req->property : req->target;
    if (!cb->host_text && req->target != cb->xa_targets && req->target != cb->xa_timestamp) {
        XSendEvent(cb->dpy, req->requestor, False, 0, (XEvent *)&resp);
        XFlush(cb->dpy);
        return;
    }

    if (req->target == cb->xa_multiple && req->property != None) {
        Atom actual_type = None;
        int actual_fmt = 0;
        unsigned long nitems = 0;
        unsigned long bytes_after = 0;
        unsigned char *data = NULL;
        if (XGetWindowProperty(cb->dpy, req->requestor, req->property, 0, 1024, False,
                               AnyPropertyType, &actual_type, &actual_fmt,
                               &nitems, &bytes_after, &data) == Success &&
            data && actual_fmt == 32 && (nitems % 2) == 0) {
            Atom *pairs = (Atom *)data;
            for (unsigned long i = 0; i < nitems; i += 2) {
                if (!fill_selection_property(cb, req->requestor, pairs[i + 1], pairs[i])) {
                    pairs[i + 1] = None;
                }
            }
            XChangeProperty(cb->dpy, req->requestor, req->property, cb->xa_atom_pair, 32,
                            PropModeReplace, data, (int)nitems);
            resp.property = req->property;
        }
        if (data) XFree(data);
    } else if (fill_selection_property(cb, req->requestor, prop, req->target)) {
        resp.property = prop;
    }

    XSendEvent(cb->dpy, req->requestor, False, 0, (XEvent *)&resp);
    XFlush(cb->dpy);
}

static void request_guest_clipboard(ClipBridge *cb, Atom target) {
    cb->incr_in_progress = false;
    cb->incr_len = 0;
    cb->pending_target = target;
    XDeleteProperty(cb->dpy, cb->owner_win, cb->xa_prop_recv);
    XConvertSelection(cb->dpy, cb->xa_clipboard, target, cb->xa_prop_recv,
                      cb->owner_win, CurrentTime);
    XFlush(cb->dpy);
}

static void append_incr_chunk(ClipBridge *cb, const unsigned char *data, size_t len) {
    if (len == 0) return;
    if (cb->incr_len + len > PLX_MAX_PAYLOAD_BYTES) {
        cb->incr_in_progress = false;
        cb->incr_len = 0;
        return;
    }
    if (cb->incr_len + len > cb->incr_cap) {
        size_t new_cap = cb->incr_cap ? cb->incr_cap * 2 : 4096;
        while (new_cap < cb->incr_len + len) new_cap *= 2;
        char *nb = (char *)realloc(cb->incr_buf, new_cap);
        if (!nb) return;
        cb->incr_buf = nb;
        cb->incr_cap = new_cap;
    }
    memcpy(cb->incr_buf + cb->incr_len, data, len);
    cb->incr_len += len;
}

static void read_selection_property(ClipBridge *cb) {
    Atom actual_type = None;
    int actual_fmt = 0;
    unsigned long nitems = 0;
    unsigned long bytes_after = 0;
    unsigned char *data = NULL;

    if (XGetWindowProperty(cb->dpy, cb->owner_win, cb->xa_prop_recv, 0,
                           (long)(PLX_MAX_PAYLOAD_BYTES / 4), True,
                           AnyPropertyType, &actual_type, &actual_fmt,
                           &nitems, &bytes_after, &data) != Success) {
        if (data) XFree(data);
        return;
    }

    if (actual_type == cb->xa_incr) {
        cb->incr_in_progress = true;
        cb->incr_len = 0;
        if (data) XFree(data);
        return;
    }

    if (cb->incr_in_progress) {
        if (nitems == 0) {
            cb->incr_in_progress = false;
            if (cb->incr_len > 0) {
                send_clip_to_host(cb, cb->incr_buf, cb->incr_len);
            }
            cb->incr_len = 0;
        } else if (data && actual_fmt == 8) {
            append_incr_chunk(cb, data, (size_t)nitems);
        }
        if (data) XFree(data);
        return;
    }

    if (data && actual_fmt == 8 && nitems > 0) {
        send_clip_to_host(cb, (const char *)data, (size_t)nitems);
    }
    if (data) XFree(data);
}

static void handle_xevent(ClipBridge *cb, const XEvent *ev) {
    if (cb->has_xfixes && ev->type == cb->xfixes_event_base + XFixesSelectionNotify) {
        const XFixesSelectionNotifyEvent *xfe = (const XFixesSelectionNotifyEvent *)ev;
        if (xfe->selection == cb->xa_clipboard &&
            xfe->owner != None &&
            xfe->owner != cb->owner_win) {
            request_guest_clipboard(cb, cb->xa_utf8_string);
        }
        return;
    }

    switch (ev->type) {
    case SelectionRequest:
        handle_selection_request(cb, &ev->xselectionrequest);
        break;

    case SelectionClear:
        /* Another X11 app claimed clipboard; wait for XFixesSelectionNotify or convert */
        break;

    case SelectionNotify: {
        const XSelectionEvent *se = &ev->xselection;
        if (se->property == None) {
            if (cb->pending_target == cb->xa_utf8_string) {
                request_guest_clipboard(cb, cb->xa_string);
            }
        } else if (se->property == cb->xa_prop_recv) {
            read_selection_property(cb);
        }
        break;
    }

    case PropertyNotify: {
        const XPropertyEvent *pe = &ev->xproperty;
        if (cb->incr_in_progress &&
            pe->window == cb->owner_win &&
            pe->atom == cb->xa_prop_recv &&
            pe->state == PropertyNewValue) {
            read_selection_property(cb);
        }
        break;
    }

    default:
        break;
    }
}

static void process_socket_rx(ClipBridge *cb) {
    uint8_t tmp[16384];
    for (;;) {
        ssize_t n = recv(cb->sock_fd, tmp, sizeof(tmp), 0);
        if (n > 0) {
            if (cb->rx_len + (size_t)n > cb->rx_cap) {
                size_t new_cap = cb->rx_cap ? cb->rx_cap * 2 : 32768;
                while (new_cap < cb->rx_len + (size_t)n) {
                    if (new_cap > PLX_MAX_PAYLOAD_BYTES + sizeof(PlxClipHdr)) {
                        cb->rx_len = 0;
                        return;
                    }
                    new_cap *= 2;
                }
                uint8_t *nb = (uint8_t *)realloc(cb->rx_buf, new_cap);
                if (!nb) {
                    cb->rx_len = 0;
                    return;
                }
                cb->rx_buf = nb;
                cb->rx_cap = new_cap;
            }
            memcpy(cb->rx_buf + cb->rx_len, tmp, (size_t)n);
            cb->rx_len += (size_t)n;
        } else if (n == 0) {
            close(cb->sock_fd);
            cb->sock_fd = -1;
            cb->rx_len = 0;
            return;
        } else {
            if (errno == EINTR) continue;
            if (errno == EAGAIN || errno == EWOULDBLOCK) break;
            close(cb->sock_fd);
            cb->sock_fd = -1;
            cb->rx_len = 0;
            return;
        }
    }

    size_t consumed = 0;
    while (cb->rx_len - consumed >= sizeof(PlxClipHdr)) {
        PlxClipHdr hdr;
        memcpy(&hdr, cb->rx_buf + consumed, sizeof(hdr));
        if (hdr.magic != PLX_CLIP_MAGIC || hdr.len > PLX_MAX_PAYLOAD_BYTES) {
            fprintf(stderr, "pocketlx-clip-bridge: invalid header magic=0x%08x len=%u\n",
                    hdr.magic, hdr.len);
            cb->rx_len = 0;
            return;
        }
        size_t total = sizeof(hdr) + (size_t)hdr.len;
        if (cb->rx_len - consumed < total) {
            break;
        }
        const char *payload = (const char *)(cb->rx_buf + consumed + sizeof(hdr));
        if (hdr.origin == PLX_CLIP_HOST_TO_GUEST) {
            apply_host_clipboard(cb, payload, hdr.len);
        }
        consumed += total;
    }

    if (consumed > 0) {
        size_t rem = cb->rx_len - consumed;
        if (rem > 0) memmove(cb->rx_buf, cb->rx_buf + consumed, rem);
        cb->rx_len = rem;
    }
}

int main(void) {
    signal(SIGPIPE, SIG_IGN);
    signal(SIGINT, handle_sig);
    signal(SIGTERM, handle_sig);
    XSetErrorHandler(x_error_handler);

    ClipBridge cb;
    memset(&cb, 0, sizeof(cb));
    cb.sock_fd = -1;

    for (int i = 0; i < 100 && g_running; i++) {
        cb.dpy = XOpenDisplay(NULL);
        if (cb.dpy) break;
        usleep(100000);
    }
    if (!cb.dpy) {
        fprintf(stderr, "pocketlx-clip-bridge: XOpenDisplay failed\n");
        return 1;
    }

    cb.root = DefaultRootWindow(cb.dpy);
    cb.owner_win = XCreateSimpleWindow(cb.dpy, cb.root, -10, -10, 1, 1, 0, 0, 0);
    XSelectInput(cb.dpy, cb.owner_win, PropertyChangeMask);

    cb.xa_clipboard = XInternAtom(cb.dpy, "CLIPBOARD", False);
    cb.xa_primary = XA_PRIMARY;
    cb.xa_targets = XInternAtom(cb.dpy, "TARGETS", False);
    cb.xa_timestamp = XInternAtom(cb.dpy, "TIMESTAMP", False);
    cb.xa_multiple = XInternAtom(cb.dpy, "MULTIPLE", False);
    cb.xa_incr = XInternAtom(cb.dpy, "INCR", False);
    cb.xa_utf8_string = XInternAtom(cb.dpy, "UTF8_STRING", False);
    cb.xa_text = XInternAtom(cb.dpy, "TEXT", False);
    cb.xa_string = XA_STRING;
    cb.xa_text_plain_utf8 = XInternAtom(cb.dpy, "text/plain;charset=utf-8", False);
    cb.xa_text_plain = XInternAtom(cb.dpy, "text/plain", False);
    cb.xa_prop_recv = XInternAtom(cb.dpy, "POCKETLX_CLIP_PROP", False);
    cb.xa_atom_pair = XInternAtom(cb.dpy, "ATOM_PAIR", False);

    cb.has_xfixes = XFixesQueryExtension(cb.dpy, &cb.xfixes_event_base, &cb.xfixes_error_base) != 0;
    if (cb.has_xfixes) {
        XFixesSelectSelectionInput(cb.dpy, cb.root, cb.xa_clipboard,
                                   XFixesSetSelectionOwnerNotifyMask);
    } else {
        fprintf(stderr, "pocketlx-clip-bridge: WARNING XFixes extension unavailable\n");
    }
    XFlush(cb.dpy);

    int x_fd = ConnectionNumber(cb.dpy);
    Window last_polled_owner = None;

    while (g_running) {
        if (cb.sock_fd < 0) {
            cb.sock_fd = connect_unix_socket(PLX_CLIP_SOCK_PATH);
        }

        while (XPending(cb.dpy) > 0) {
            XEvent ev;
            XNextEvent(cb.dpy, &ev);
            handle_xevent(&cb, &ev);
        }
        XFlush(cb.dpy);

        struct pollfd pfds[2];
        nfds_t nfds = 0;
        pfds[nfds].fd = x_fd;
        pfds[nfds].events = POLLIN;
        nfds++;
        if (cb.sock_fd >= 0) {
            pfds[nfds].fd = cb.sock_fd;
            pfds[nfds].events = POLLIN;
            nfds++;
        }

        int timeout_ms = (cb.sock_fd < 0) ? 250 : (cb.has_xfixes ? 1000 : 250);
        int rc = poll(pfds, nfds, timeout_ms);
        if (rc < 0) {
            if (errno == EINTR) continue;
            break;
        }

        if (cb.sock_fd >= 0 && nfds == 2 && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            process_socket_rx(&cb);
        }

        if (!cb.has_xfixes) {
            Window cur_owner = XGetSelectionOwner(cb.dpy, cb.xa_clipboard);
            if (cur_owner != None && cur_owner != cb.owner_win && cur_owner != last_polled_owner) {
                last_polled_owner = cur_owner;
                request_guest_clipboard(&cb, cb.xa_utf8_string);
            }
        }
    }

    if (cb.sock_fd >= 0) close(cb.sock_fd);
    free(cb.host_text);
    free(cb.incr_buf);
    free(cb.rx_buf);
    XDestroyWindow(cb.dpy, cb.owner_win);
    XCloseDisplay(cb.dpy);
    return 0;
}
