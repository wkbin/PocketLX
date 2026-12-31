#ifndef POCKETLX_BRIDGE_PROTO_H
#define POCKETLX_BRIDGE_PROTO_H

#include <stdint.h>

#define PLX_IME_MAGIC      0x504C5849u /* "PLXI" */
#define PLX_IME_PREEDIT    1u
#define PLX_IME_COMMIT     2u
#define PLX_IME_KEY_ACTION 3u

#define PLX_CLIP_MAGIC         0x504C5843u /* "PLXC" */
#define PLX_CLIP_HOST_TO_GUEST 1u
#define PLX_CLIP_GUEST_TO_HOST 2u

#define PLX_CLIP_MIME_TEXT 0u
#define PLX_CLIP_MIME_PNG  1u
#define PLX_CLIP_MIME_JPEG 2u
#define PLX_CLIP_MIME_WEBP 3u
#define PLX_CLIP_MIME_GIF  4u
#define PLX_CLIP_MIME_BMP  5u

#define PLX_IME_SOCK_PATH  "/tmp/.pocketlx_ime"
#define PLX_CLIP_SOCK_PATH "/tmp/.pocketlx_clip"

#define PLX_MAX_PAYLOAD_BYTES (16u * 1024u * 1024u)

#pragma pack(push, 1)
typedef struct PlxImeHdr {
    uint32_t magic;        /* 0x504C5849 */
    uint16_t type;         /* 1=PREEDIT, 2=COMMIT, 3=KEY_ACTION */
    uint16_t flags;        /* modifier bitmask for KEY_ACTION, 0 otherwise */
    int32_t  cursor_begin; /* PREEDIT cursor start, or KEY_ACTION linux_keycode */
    int32_t  cursor_end;   /* PREEDIT cursor end, or KEY_ACTION pressed (1/0/2) */
    uint32_t len;          /* UTF-8 byte count following header */
} PlxImeHdr;

typedef struct PlxClipHdr {
    uint32_t magic;    /* 0x504C5843 */
    uint32_t origin;   /* 1=HOST_TO_GUEST, 2=GUEST_TO_HOST */
    uint32_t len;      /* UTF-8 byte count following header */
    uint32_t reserved; /* 0 */
} PlxClipHdr;
#pragma pack(pop)

_Static_assert(sizeof(PlxImeHdr) == 20, "PlxImeHdr must be 20 bytes");
_Static_assert(sizeof(PlxClipHdr) == 16, "PlxClipHdr must be 16 bytes");

#endif /* POCKETLX_BRIDGE_PROTO_H */
