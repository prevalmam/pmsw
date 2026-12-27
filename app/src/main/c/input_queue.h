#ifndef PMSW_INPUT_QUEUE_H
#define PMSW_INPUT_QUEUE_H

#include <stdbool.h>
#include <stdint.h>
#include <string.h>

enum { KEY_QUEUE_CAP = 256, KEY_SCAN_LIMIT = 512 };

typedef struct {
    bool mouse;
    bool motion; /* Position-only, never a button transition or scroll. */
    uint32_t code;
    bool down, repeat;
    uint16_t x, y;
    unsigned buttons;
    int wheel;
    bool horizontal;
} QueuedInput;

typedef struct {
    QueuedInput items[KEY_QUEUE_CAP];
    unsigned count;
    unsigned buttons; /* Last accepted button mask, including drained events. */
    bool release_keys, release_mouse;
} InputQueue;

static inline void queue_remove(InputQueue* q, unsigned i) {
    memmove(q->items + i, q->items + i + 1, (q->count - i - 1) * sizeof(*q->items));
    --q->count;
}

/* Serialize calls with the caller's lock. Never let pointer movement evict
 * keys, button transitions, or scroll events. Only adjacent position updates
 * are normally coalesced, so input order at a transition is preserved.
 */
static inline bool queue_push(InputQueue* q, QueuedInput item) {
    item.motion = item.mouse && item.wheel == 0 && item.buttons == q->buttons;
    if (item.motion && q->count && q->items[q->count - 1].motion) {
        q->items[q->count - 1] = item;
        return true;
    }
    if (q->count == KEY_QUEUE_CAP) {
        unsigned i = 0;
        while (i < q->count && !q->items[i].motion) ++i;
        if (i < q->count) queue_remove(q, i);
        else if (item.motion) return false; /* Preserve all critical events. */
        else {
            /* If even critical events saturate the hard bound, recover
             * safely rather than leaving a remote key or button stuck.
             */
            q->count = 0;
            q->buttons = 0;
            q->release_keys = q->release_mouse = true;
        }
    }
    q->items[q->count++] = item;
    if (item.mouse) q->buttons = item.buttons;
    return true;
}

static inline void queue_release(InputQueue* q, bool mouse) {
    unsigned next = 0;
    for (unsigned i = 0; i < q->count; ++i) {
        if (q->items[i].mouse != mouse) q->items[next++] = q->items[i];
    }
    q->count = next;
    if (mouse) {
        q->buttons = 0;
        q->release_mouse = true;
    } else q->release_keys = true;
}

static inline unsigned queue_take(InputQueue* q, QueuedInput* dest,
                                  bool* release_keys, bool* release_mouse) {
    const unsigned count = q->count;
    memcpy(dest, q->items, count * sizeof(*dest));
    *release_keys = q->release_keys;
    *release_mouse = q->release_mouse;
    q->count = 0;
    q->release_keys = q->release_mouse = false;
    return count;
}

#endif
