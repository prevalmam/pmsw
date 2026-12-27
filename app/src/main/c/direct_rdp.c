#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <stdatomic.h>
#include <pthread.h>
#include <stdint.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <freerdp/freerdp.h>
#include <freerdp/gdi/gdi.h>
#include <freerdp/input.h>
#include <freerdp/scancode.h>
#include <winpr/synch.h>
#include <openssl/pem.h>
#include <openssl/crypto.h>
#include "input_queue.h"

enum { RDP_WIDTH=1920, RDP_HEIGHT=1080, RDP_BYTES=RDP_WIDTH*RDP_HEIGHT*4 };
typedef struct {
    rdpContext context;
    uint8_t pin[32];
    int pin_rejected;
    int probe_only;
    int certificate_status; // 0: not examined, 1: valid, negative: validation error
    uint8_t observed[52]; // SHA-256 (32) + SHA-1 (20), latter for display only.
} DirectContext;

static pthread_mutex_t guard=PTHREAD_MUTEX_INITIALIZER;
static _Atomic int halted=0;
static _Atomic int running=0;
static rdpContext* abortable;
static uint8_t* frame;
static unsigned generation;

static pthread_mutex_t key_guard=PTHREAD_MUTEX_INITIALIZER;
static InputQueue queue;
static BOOL key_ready;
static HANDLE key_event;

static BOOL enqueue(QueuedInput item) {
    if(!queue_push(&queue,item)) return FALSE;
    (void)SetEvent(key_event);
    return TRUE;
}

JNIEXPORT jboolean JNICALL Java_com_prevalmam_pmsw_rdp_DirectRdp_sendKey(
        JNIEnv* e,jobject self,jint code,jboolean down,jboolean repeat) {
    (void)e;(void)self;
    if(code<=0 || code>=KEY_SCAN_LIMIT) return JNI_FALSE;
    pthread_mutex_lock(&key_guard);
    const BOOL ready=key_ready && enqueue((QueuedInput){.code=(UINT32)code,.down=down,.repeat=repeat});
    pthread_mutex_unlock(&key_guard);
    return ready?JNI_TRUE:JNI_FALSE;
}

JNIEXPORT jboolean JNICALL Java_com_prevalmam_pmsw_rdp_DirectRdp_sendMouse(
        JNIEnv* e,jobject self,jint x,jint y,jint buttons,jint wheel,jboolean horizontal) {
    (void)e;(void)self;
    if(x<0 || y<0 || x>=RDP_WIDTH || y>=RDP_HEIGHT || buttons<0 || buttons>31 ||
       wheel< -255 || wheel>255) return JNI_FALSE;
    pthread_mutex_lock(&key_guard);
    BOOL ready=key_ready;
    if(ready) {
        QueuedInput item={.mouse=TRUE,.x=(UINT16)x,.y=(UINT16)y,.buttons=(unsigned)buttons,
                          .wheel=wheel,.horizontal=horizontal};
        ready=enqueue(item);
    }
    pthread_mutex_unlock(&key_guard);
    return ready?JNI_TRUE:JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_prevalmam_pmsw_rdp_DirectRdp_releaseKeys(
        JNIEnv* e,jobject self) {
    (void)e;(void)self;
    pthread_mutex_lock(&key_guard);
    if(key_ready) {
        queue_release(&queue,false);
        (void)SetEvent(key_event);
    }
    pthread_mutex_unlock(&key_guard);
}

JNIEXPORT void JNICALL Java_com_prevalmam_pmsw_rdp_DirectRdp_releaseMouse(
        JNIEnv* e,jobject self) {
    (void)e;(void)self;
    pthread_mutex_lock(&key_guard);
    if(key_ready) {
        queue_release(&queue,true);
        (void)SetEvent(key_event);
    }
    pthread_mutex_unlock(&key_guard);
}

typedef struct {
    BOOL held[KEY_SCAN_LIMIT];
    unsigned buttons;
    UINT16 x,y;
} HeldInput;

static BOOL send_buttons(rdpInput* input,HeldInput* held,unsigned buttons) {
    const UINT16 flags[5]={PTR_FLAGS_BUTTON1,PTR_FLAGS_BUTTON2,PTR_FLAGS_BUTTON3,
                           PTR_XFLAGS_BUTTON1,PTR_XFLAGS_BUTTON2};
    for(unsigned i=0;i<5;i++) {
        unsigned mask=1u<<i;
        if(!((held->buttons^buttons)&mask))continue;
        const UINT16 flag=flags[i]|((buttons&mask)?PTR_FLAGS_DOWN:0);
        BOOL ok=i<3?freerdp_input_send_mouse_event(input,flag,held->x,held->y):
                    freerdp_input_send_extended_mouse_event(input,flag,held->x,held->y);
        __android_log_print(ANDROID_LOG_INFO,"PMSW","MOUSE rdp button=%u down=%u sent=%d",
                            i+1,(buttons&mask)?1u:0u,(int)ok);
        if(!ok)return FALSE;
        held->buttons=(held->buttons&~mask)|(buttons&mask);
    }
    return TRUE;
}

static BOOL send_queued_keys(rdpInput* input,HeldInput* held) {
    QueuedInput queued[KEY_QUEUE_CAP];
    pthread_mutex_lock(&key_guard);
    bool release, release_mouse;
    const unsigned count=queue_take(&queue,queued,&release,&release_mouse);
    pthread_mutex_unlock(&key_guard);
    if(release) for(UINT32 c=1;c<KEY_SCAN_LIMIT;c++) if(held->held[c]) {
        if(!freerdp_input_send_keyboard_event_ex(input,FALSE,FALSE,c)) return FALSE;
        held->held[c]=FALSE;
    }
    if(release_mouse && !send_buttons(input,held,0))return FALSE;
    for(unsigned i=0;i<count;i++) {
        const QueuedInput k=queued[i];
        if(k.mouse) {
            held->x=k.x;held->y=k.y;
            if(!freerdp_input_send_mouse_event(input,PTR_FLAGS_MOVE,k.x,k.y) ||
               !send_buttons(input,held,k.buttons))return FALSE;
            if(k.wheel) {
                const UINT16 flags=(k.horizontal?PTR_FLAGS_HWHEEL:PTR_FLAGS_WHEEL)|
                                    ((UINT16)k.wheel&0x01ff);
                if(!freerdp_input_send_mouse_event(input,flags,k.x,k.y))return FALSE;
            }
        } else {
            // Pause has a special E1-prefixed sequence and no corresponding
            // key-up packet. The FreeRDP helper emits the complete event.
            if(k.code==RDP_SCANCODE_PAUSE) {
                if(k.down && !k.repeat && !freerdp_input_send_keyboard_pause_event(input))
                    return FALSE;
                continue;
            }
            if(!held->held[k.code] && !k.down) continue;
            if(!freerdp_input_send_keyboard_event_ex(input,k.down,k.repeat && held->held[k.code],k.code))
                return FALSE;
            held->held[k.code]=k.down;
        }
    }
    return TRUE;
}

static int verify_pin(freerdp* instance,const BYTE* data,size_t len,const char* host,
                      UINT16 port,DWORD flags) {
    (void)host;(void)port;(void)flags;
    DirectContext* dc=(DirectContext*)instance->context;
    BIO* bio=len && len<=INT_MAX ? BIO_new_mem_buf(data,(int)len):NULL;
    X509* leaf=bio?PEM_read_bio_X509(bio,NULL,NULL,NULL):NULL;
    unsigned char got[EVP_MAX_MD_SIZE];
    unsigned int bytes=0;
    dc->certificate_status=-18; // malformed certificate or digest
    if(leaf) {
        const int before=X509_cmp_current_time(X509_get0_notBefore(leaf));
        const int after=X509_cmp_current_time(X509_get0_notAfter(leaf));
        if(before!=0 && after!=0) {
            if(after<0) dc->certificate_status=-16; // expired
            else if(before>0) dc->certificate_status=-17; // not yet valid
            else if(X509_digest(leaf,EVP_sha256(),got,&bytes)==1 && bytes==32) {
                memcpy(dc->observed,got,32);
                if(X509_digest(leaf,EVP_sha1(),got,&bytes)==1 && bytes==20) {
                    memcpy(dc->observed+32,got,20);
                    dc->certificate_status=1;
                }
            }
        }
    }
    // Discovery always rejects TLS before NLA; real credentials are never
    // supplied until the user has explicitly confirmed the displayed pin.
    const int ok=!dc->probe_only && dc->certificate_status==1 && CRYPTO_memcmp(dc->observed,dc->pin,32)==0;
    X509_free(leaf);
    BIO_free(bio);
    dc->pin_rejected=!ok;
    return ok?1:0;
}

static BOOL save_frame(rdpContext* ctx) {
    const rdpGdi* g=ctx->gdi;
    if(!g || !g->primary_buffer || g->width!=RDP_WIDTH || g->height!=RDP_HEIGHT ||
        g->stride<RDP_WIDTH*4) return TRUE;
    pthread_mutex_lock(&guard);
    if(frame) {
        for(unsigned y=0;y<RDP_HEIGHT;y++)
            memcpy(frame+y*RDP_WIDTH*4,g->primary_buffer+(size_t)y*g->stride,RDP_WIDTH*4);
        generation++;
    }
    pthread_mutex_unlock(&guard);
    return TRUE;
}

static BOOL post_connect(freerdp* instance) {
    if(((DirectContext*)instance->context)->probe_only) return FALSE;
    if(!gdi_init(instance,PIXEL_FORMAT_RGBX32)) return FALSE;
    instance->context->update->EndPaint=save_frame;
    return TRUE;
}

static void post_disconnect(freerdp* instance) { gdi_free(instance); }

static BOOL configure(rdpSettings* s,const char* host,UINT32 port,const char* user,const char* domain,
                      const char* password) {
    return freerdp_settings_set_string(s,FreeRDP_ServerHostname,host) &&
           freerdp_settings_set_string(s,FreeRDP_Username,user) &&
           freerdp_settings_set_string(s,FreeRDP_Domain,domain) &&
           freerdp_settings_set_string(s,FreeRDP_Password,password) &&
           freerdp_settings_set_uint32(s,FreeRDP_ServerPort,port) &&
           freerdp_settings_set_uint32(s,FreeRDP_DesktopWidth,RDP_WIDTH) &&
           freerdp_settings_set_uint32(s,FreeRDP_DesktopHeight,RDP_HEIGHT) &&
           freerdp_settings_set_uint32(s,FreeRDP_ColorDepth,32) &&
           freerdp_settings_set_bool(s,FreeRDP_ExternalCertificateManagement,TRUE) &&
           freerdp_settings_set_bool(s,FreeRDP_NlaSecurity,TRUE) &&
           freerdp_settings_set_bool(s,FreeRDP_TlsSecurity,TRUE) &&
           freerdp_settings_set_bool(s,FreeRDP_RdpSecurity,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_AutoReconnectionEnabled,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_SupportGraphicsPipeline,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_DesktopResize,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_RedirectClipboard,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_RedirectDrives,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_RedirectHomeDrive,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_RedirectPrinters,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_RedirectSmartCards,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_RedirectWebAuthN,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_RedirectSerialPorts,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_RedirectParallelPorts,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_DeviceRedirection,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_AudioPlayback,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_AudioCapture,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_RemoteConsoleAudio,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_SupportDynamicChannels,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_SupportVideoOptimized,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_GatewayEnabled,FALSE) &&
           freerdp_settings_set_uint32(s,FreeRDP_ProxyType,PROXY_TYPE_IGNORE) &&
           freerdp_settings_set_bool(s,FreeRDP_RemoteCredentialGuard,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_RestrictedAdminModeRequired,FALSE) &&
           freerdp_settings_set_bool(s,FreeRDP_SmartcardLogon,FALSE) &&
           // Normal Windows NLA password logon requires CredSSP to send
           // credentials to the independently pinned endpoint. Setting this
           // flag TRUE would send empty credentials, not provide a working
           // password login. No separate credential-redirection channel.
           freerdp_settings_set_bool(s,FreeRDP_DisableCredentialsDelegation,FALSE) &&
           freerdp_settings_set_uint32(s,FreeRDP_TcpConnectTimeout,15000) &&
           freerdp_settings_set_uint32(s,FreeRDP_TcpAckTimeout,15000) &&
           // Detect dead connections without disconnecting healthy idle sessions.
           freerdp_settings_set_bool(s,FreeRDP_TcpKeepAlive,TRUE) &&
           freerdp_settings_set_uint32(s,FreeRDP_TcpKeepAliveDelay,30) &&
           freerdp_settings_set_uint32(s,FreeRDP_TcpKeepAliveInterval,10) &&
           freerdp_settings_set_uint32(s,FreeRDP_TcpKeepAliveRetries,3);
}

typedef struct {
    rdpContext* context;
    HANDLE finished;
    _Atomic bool timed_out;
} ConnectDeadline;

static void* connect_watchdog(void* arg) {
    ConnectDeadline* deadline=arg;
    if(WaitForSingleObject(deadline->finished,45000)==WAIT_TIMEOUT) {
        atomic_store(&deadline->timed_out,true);
        (void)freerdp_abort_connect_context(deadline->context);
    }
    return NULL;
}

JNIEXPORT void JNICALL Java_com_prevalmam_pmsw_rdp_DirectRdp_abort(JNIEnv* e,jobject self) {
    (void)e;(void)self;
    atomic_store(&halted,1);
    pthread_mutex_lock(&guard);
    if(abortable) (void)freerdp_abort_connect_context(abortable);
    pthread_mutex_unlock(&guard);
}

JNIEXPORT jint JNICALL Java_com_prevalmam_pmsw_rdp_DirectRdp_copyFrame(
        JNIEnv* e,jobject self,jobject bitmap,jint latest) {
    (void)self;
    AndroidBitmapInfo bi;
    if(AndroidBitmap_getInfo(e,bitmap,&bi)!=0 || bi.width!=RDP_WIDTH || bi.height!=RDP_HEIGHT ||
       bi.format!=ANDROID_BITMAP_FORMAT_RGBA_8888 || bi.stride<RDP_WIDTH*4) return latest;
    pthread_mutex_lock(&guard);
    if(frame && generation!=(unsigned)latest && generation) {
        void* pixels=NULL;
        if(AndroidBitmap_lockPixels(e,bitmap,&pixels)==0) {
            for(unsigned y=0;y<RDP_HEIGHT;y++)
                memcpy((uint8_t*)pixels+y*bi.stride,frame+y*RDP_WIDTH*4,RDP_WIDTH*4);
            AndroidBitmap_unlockPixels(e,bitmap);
            latest=(jint)generation;
        }
    }
    pthread_mutex_unlock(&guard);
    return latest;
}

JNIEXPORT jint JNICALL Java_com_prevalmam_pmsw_rdp_DirectRdp_connect(
        JNIEnv* e,jobject self,jstring jhost,jint port,jstring juser,jstring jdomain,
        jbyteArray jpassword,jbyteArray jpin,jbyteArray jobserved) {
    (void)self;
    if(port<1 || port>65535) return -11;
    if(atomic_exchange(&running,1)) return -10;
    freerdp* instance=NULL;
    char pass[513]={0};
    const char *host=NULL,*user=NULL,*domain=NULL;
    int rc=-11,context_created=0;
    const jsize length=(*e)->GetArrayLength(e,jpassword);
    const jsize pin_length=(*e)->GetArrayLength(e,jpin);
    const int probe=pin_length==0;
    if((*e)->GetArrayLength(e,jobserved)!=52 ||
       (probe ? length!=0 : (length<1 || length>512 || pin_length!=32))) goto done;
    if(length) (*e)->GetByteArrayRegion(e,jpassword,0,length,(jbyte*)pass);
    if((*e)->ExceptionCheck(e) || memchr(pass,0,(size_t)length)) goto done;
    host=(*e)->GetStringUTFChars(e,jhost,NULL);
    user=(*e)->GetStringUTFChars(e,juser,NULL);
    domain=(*e)->GetStringUTFChars(e,jdomain,NULL);
    if(!host || !user || !domain) goto done;
    instance=freerdp_new();
    if(!instance) goto done;
    instance->ContextSize=sizeof(DirectContext);
    instance->VerifyX509Certificate=verify_pin;
    instance->PostConnect=post_connect;
    instance->PostDisconnect=post_disconnect;
    if(!freerdp_context_new(instance)) goto done;
    context_created=1;
    DirectContext* dc=(DirectContext*)instance->context;
    dc->probe_only=probe;
    if(!probe) (*e)->GetByteArrayRegion(e,jpin,0,32,(jbyte*)dc->pin);
    if((*e)->ExceptionCheck(e) || !configure(instance->context->settings,host,(UINT32)port,
        probe?"":user,probe?"":domain,pass)) goto done;
    if(probe && (!freerdp_settings_set_bool(instance->context->settings,FreeRDP_Authentication,FALSE) ||
        !freerdp_settings_set_bool(instance->context->settings,FreeRDP_DisableCredentialsDelegation,TRUE))) goto done;
    OPENSSL_cleanse(pass,sizeof(pass));
    pthread_mutex_lock(&guard);
    frame=malloc(RDP_BYTES);
    abortable=instance->context;
    generation=0;
    pthread_mutex_unlock(&guard);
    if(!frame || atomic_load(&halted)) goto done;
    // FreeRDP's TCP connect/ACK deadlines do not bound a silent TLS/NLA
    // handshake. Abort a stalled initial handshake, but retire the watchdog
    // immediately after connect; an established idle desktop is not an error.
    ConnectDeadline deadline={.context=instance->context};
    atomic_init(&deadline.timed_out,false);
    deadline.finished=CreateEvent(NULL,TRUE,FALSE,NULL);
    pthread_t watchdog;
    if(!deadline.finished) goto done;
    if(pthread_create(&watchdog,NULL,connect_watchdog,&deadline)!=0) {
        CloseHandle(deadline.finished);
        goto done;
    }
    const BOOL connected=freerdp_connect(instance);
    (void)SetEvent(deadline.finished);
    pthread_join(watchdog,NULL);
    CloseHandle(deadline.finished);
    if(!connected || atomic_load(&deadline.timed_out)) {
        if(connected) (void)freerdp_disconnect(instance);
        if(probe && dc->certificate_status==1 && dc->pin_rejected &&
           !atomic_load(&halted) && !atomic_load(&deadline.timed_out)) {
            (*e)->SetByteArrayRegion(e,jobserved,0,52,(const jbyte*)dc->observed);
            rc=(*e)->ExceptionCheck(e)?-11:-15;
        } else if(dc->pin_rejected && dc->certificate_status<0 && !atomic_load(&halted) &&
                  !atomic_load(&deadline.timed_out)) rc=dc->certificate_status;
        else rc=dc->pin_rejected?-12:-13;
        goto done;
    }
    if(probe) { (void)freerdp_disconnect(instance); goto done; }
    rc=0;
    HeldInput held={0};
    pthread_mutex_lock(&key_guard);
    queue=(InputQueue){0};
    key_event=CreateEvent(NULL,FALSE,FALSE,NULL);
    key_ready=key_event!=NULL;
    pthread_mutex_unlock(&key_guard);
    while(!atomic_load(&halted) && !freerdp_shall_disconnect_context(instance->context)) {
        HANDLE events[MAXIMUM_WAIT_OBJECTS];
        DWORD n=freerdp_get_event_handles(instance->context,events,MAXIMUM_WAIT_OBJECTS-1);
        if(!n) {rc=-14;break;}
        if(key_event) events[n++]=key_event;
        if(WaitForMultipleObjects(n,events,FALSE,100)==WAIT_FAILED ||
           !freerdp_check_event_handles(instance->context)) {rc=-14;break;}
        if(!atomic_load(&halted) && !send_queued_keys(instance->context->input,&held)) {rc=-14;break;}
    }
    pthread_mutex_lock(&key_guard);
    key_ready=FALSE;
    queue=(InputQueue){.release_keys=true,.release_mouse=true};
    if(key_event) { CloseHandle(key_event); key_event=NULL; }
    pthread_mutex_unlock(&key_guard);
    if(rc==0) (void)send_queued_keys(instance->context->input,&held);
    else {
        pthread_mutex_lock(&key_guard);
        queue=(InputQueue){0};
        pthread_mutex_unlock(&key_guard);
    }
    (void)freerdp_disconnect(instance);
done:
    OPENSSL_cleanse(pass,sizeof(pass));
    pthread_mutex_lock(&guard);
    free(frame);frame=NULL;generation=0;abortable=NULL;
    pthread_mutex_unlock(&guard);
    if(instance) {
        if(context_created) freerdp_context_free(instance);
        freerdp_free(instance);
    }
    if(host)(*e)->ReleaseStringUTFChars(e,jhost,host);
    if(user)(*e)->ReleaseStringUTFChars(e,juser,user);
    if(domain)(*e)->ReleaseStringUTFChars(e,jdomain,domain);
    atomic_store(&running,0);
    return rc;
}

JNIEXPORT jboolean JNICALL Java_com_prevalmam_pmsw_rdp_DirectRdp_initialize(
        JNIEnv* e,jobject self,jstring jhome) {
    (void)self;
    const char* home=(*e)->GetStringUTFChars(e,jhome,NULL);
    if(!home) return JNI_FALSE;
    const int ok=setenv("HOME",home,1)==0;
    (*e)->ReleaseStringUTFChars(e,jhome,home);
    if(!ok) return JNI_FALSE;
    freerdp* instance=freerdp_new();
    if(!instance) return JNI_FALSE;
    instance->ContextSize=sizeof(DirectContext);
    BOOL created=freerdp_context_new(instance);
    BOOL configured=created && configure(instance->context->settings,"localhost",3389,"probe","","probe");
    if(created) freerdp_context_free(instance);
    freerdp_free(instance);
    return configured?JNI_TRUE:JNI_FALSE;
}

JNIEXPORT void JNICALL Java_com_prevalmam_pmsw_rdp_DirectRdp_prepare(JNIEnv* e,jobject self) {
    (void)e;(void)self;
    if(!atomic_load(&running)) atomic_store(&halted,0);
}
