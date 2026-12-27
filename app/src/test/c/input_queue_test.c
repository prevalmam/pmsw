#include <assert.h>
#include <stdio.h>
#include "../../main/c/input_queue.h"

static QueuedInput move(unsigned x, unsigned buttons, int wheel) {
    return (QueuedInput){.mouse=true,.x=(uint16_t)x,.buttons=buttons,.wheel=wheel};
}

static QueuedInput key(unsigned code, bool down) {
    return (QueuedInput){.code=code,.down=down};
}

static void pointer_flood(void) {
    InputQueue q={0};
    for(unsigned i=0;i<10000;i++) assert(queue_push(&q,move(i,0,0)));
    assert(q.count==1 && q.items[0].x==9999 && q.items[0].motion);
    assert(queue_push(&q,move(10,1,0)));
    for(unsigned i=0;i<10000;i++) assert(queue_push(&q,move(i,1,0)));
    assert(queue_push(&q,move(9999,0,0)));
    assert(queue_push(&q,key(30,true)));
    assert(queue_push(&q,move(9999,0,-120)));
    assert(queue_push(&q,key(30,false)));
    assert(q.count==7 && !q.release_keys && !q.release_mouse);
    assert(q.items[1].buttons==1 && !q.items[1].motion);
    assert(q.items[2].x==9999 && q.items[2].motion && q.items[2].buttons==1);
    assert(q.items[3].buttons==0 && !q.items[3].motion);
    assert(q.items[4].code==30 && q.items[4].down);
    assert(q.items[5].wheel==-120 && !q.items[5].motion);
    assert(q.items[6].code==30 && !q.items[6].down);
}

static void preserve_critical_on_capacity(void) {
    InputQueue q={0};
    for(unsigned i=0;i<KEY_QUEUE_CAP/2;i++) {
        assert(queue_push(&q,move(i,0,0)));
        assert(queue_push(&q,key(i+1,true)));
    }
    assert(q.count==KEY_QUEUE_CAP);
    assert(queue_push(&q,move(999,1,0)));
    assert(queue_push(&q,move(999,0,0)));
    assert(queue_push(&q,move(999,0,120)));
    assert(!q.release_keys && !q.release_mouse);
    unsigned keys=0;
    for(unsigned i=0;i<q.count;i++)
        if(!q.items[i].mouse) assert(q.items[i].code==++keys);
    assert(keys==KEY_QUEUE_CAP/2);
    assert(q.items[q.count-3].buttons==1 && !q.items[q.count-3].motion);
    assert(q.items[q.count-2].buttons==0 && !q.items[q.count-2].motion);
    assert(q.items[q.count-1].wheel==120);
}

static void preserve_full_critical_queue(void) {
    InputQueue q={0};
    for(unsigned i=0;i<KEY_QUEUE_CAP;i++) assert(queue_push(&q,key(i+1,true)));
    assert(!queue_push(&q,move(1,0,0)));
    assert(q.count==KEY_QUEUE_CAP && !q.release_keys && !q.release_mouse);
    assert(queue_push(&q,key(1,false)));
    assert(q.count==1 && q.release_keys && q.release_mouse);
    assert(q.items[0].code==1 && !q.items[0].down);
}

static void release_and_drain(void) {
    InputQueue q={0};
    QueuedInput dest[KEY_QUEUE_CAP];
    bool release_keys,release_mouse;
    assert(queue_push(&q,move(1,1,0)));
    assert(queue_take(&q,dest,&release_keys,&release_mouse)==1);
    assert(!release_keys && !release_mouse && q.buttons==1);
    assert(queue_push(&q,move(2,1,0)) && q.items[0].motion);
    assert(queue_push(&q,key(30,true)));
    queue_release(&q,true);
    assert(q.count==1 && !q.items[0].mouse && q.buttons==0);
    assert(queue_push(&q,move(3,1,0)) && !q.items[1].motion);
    queue_release(&q,false);
    assert(queue_take(&q,dest,&release_keys,&release_mouse)==1);
    assert(release_keys && release_mouse);
    assert(dest[0].mouse && !dest[0].motion && dest[0].buttons==1);
    assert(!q.release_keys && !q.release_mouse && q.buttons==1);
}

int main(void) {
    pointer_flood();
    preserve_critical_on_capacity();
    preserve_full_critical_queue();
    release_and_drain();
    puts("Native input queue tests passed");
    return 0;
}
