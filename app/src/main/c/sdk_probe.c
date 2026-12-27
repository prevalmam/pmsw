#include <jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stdio.h>
#include <time.h>
#include <unistd.h>
#include <pthread.h>
#include "viture_device.h"
#include "viture_protocol_public.h"

#define LOG(...) __android_log_print(ANDROID_LOG_INFO,"PMSW",__VA_ARGS__)
static pthread_mutex_t guard=PTHREAD_MUTEX_INITIALIZER;
#include <math.h>
#include "tap_detector.h"
static TapDetector tap_detector;
static int tap_enabled;
static float tap_threshold=.03f;
/* The live graph is an opt-in, bounded, in-memory trace for the sensitivity check only. */
#define TAP_TRACE_CAP 2048
typedef struct { int64_t ns; float score, threshold, detected; } TapTrace;
static TapTrace tap_trace[TAP_TRACE_CAP];
static int tap_trace_enabled, tap_trace_head, tap_trace_count;
static void tap_trace_clear(void) { tap_trace_head=0;tap_trace_count=0; }
static void tap_trace_add(int64_t ns,float score,float detected) {
    tap_trace[tap_trace_head]=(TapTrace){ns,score,tap_threshold,detected};
    tap_trace_head=(tap_trace_head+1)%TAP_TRACE_CAP;
    if(tap_trace_count<TAP_TRACE_CAP)tap_trace_count++;
}
static float live_angles[3];
static int64_t live_ns;
static int live_active;
static int64_t mono_ns(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC,&t);
    return (int64_t)t.tv_sec*1000000000+t.tv_nsec;
}
static void live_cb(float *v,uint64_t stamp) {
    (void)stamp;
    if(!v || !isfinite(v[0]) || !isfinite(v[1]) || !isfinite(v[2])) return;
    pthread_mutex_lock(&guard);
    if(live_active) {
        for(int i=0;i<3;i++) live_angles[i]=v[i];
        live_ns=mono_ns();
        if(tap_enabled) {
            int was_pending=tap_detector.pending;
            float score=tap_sample(&tap_detector,v,live_ns,tap_threshold);
            if(tap_trace_enabled && score>=0.f && isfinite(score))
                tap_trace_add(live_ns,score,(was_pending && !tap_detector.pending && tap_detector.ready)?1.f:0.f);
        }
    }
    pthread_mutex_unlock(&guard);
}
JNIEXPORT void JNICALL Java_com_prevalmam_pmsw_rdp_LivePose_setTapTraceEnabled(
        JNIEnv *env,jobject self,jboolean enabled) {
    (void)env;(void)self;
    pthread_mutex_lock(&guard);
    tap_trace_enabled=enabled==JNI_TRUE;
    tap_trace_clear();
    pthread_mutex_unlock(&guard);
}
JNIEXPORT jint JNICALL Java_com_prevalmam_pmsw_rdp_LivePose_readTapTrace(
        JNIEnv *env,jobject self,jfloatArray dst) {
    (void)self;
    if(!dst)return 0;
    int cap=(*env)->GetArrayLength(env,dst)/4;
    if(cap>TAP_TRACE_CAP)cap=TAP_TRACE_CAP;
    float out[TAP_TRACE_CAP*4];
    pthread_mutex_lock(&guard);
    int64_t newest=live_ns;
    int count=tap_trace_count<cap?tap_trace_count:cap;
    int n=0;
    for(int i=0;i<count;i++) {
        TapTrace *s=&tap_trace[(tap_trace_head-count+i+TAP_TRACE_CAP)%TAP_TRACE_CAP];
        int64_t dt=s->ns-newest;
        if(dt < -5000000000LL)continue;
        out[n*4]=(float)((double)dt/1e9);
        out[n*4+1]=s->score;
        out[n*4+2]=s->threshold;
        out[n*4+3]=s->detected;
        n++;
    }
    pthread_mutex_unlock(&guard);
    if(n)(*env)->SetFloatArrayRegion(env,dst,0,n*4,out);
    return n;
}
JNIEXPORT void JNICALL Java_com_prevalmam_pmsw_rdp_LivePose_setTapSensitivity(
        JNIEnv *env,jobject self,jint level) {
    (void)env;(void)self;
    static const float levels[]={.18257419f,.100f,.05477226f,.030f,.01643168f,.009f,.00492950f};
    if(level<1 || level>(jint)(sizeof(levels)/sizeof(levels[0])))return;
    pthread_mutex_lock(&guard);
    tap_threshold=levels[level-1];
    tap_reset(&tap_detector);
    pthread_mutex_unlock(&guard);
}
JNIEXPORT void JNICALL Java_com_prevalmam_pmsw_rdp_LivePose_setTapDetection(
        JNIEnv *env,jobject self,jboolean enabled) {
    (void)env;(void)self;
    pthread_mutex_lock(&guard);
    tap_enabled=enabled==JNI_TRUE;
    tap_reset(&tap_detector);
    pthread_mutex_unlock(&guard);
}
JNIEXPORT jboolean JNICALL Java_com_prevalmam_pmsw_rdp_LivePose_takeTapRecenter(
        JNIEnv *env,jobject self) {
    (void)env;(void)self;
    pthread_mutex_lock(&guard);
    int ready=live_active && tap_enabled && tap_detector.ready;
    tap_detector.ready=0;
    pthread_mutex_unlock(&guard);
    return ready?JNI_TRUE:JNI_FALSE;
}
/* Atomically return the pose and its monotonic arrival timestamp for a real
 * measurement. A caller can reject duplicate and stale samples. */
JNIEXPORT jlong JNICALL Java_com_prevalmam_pmsw_rdp_LivePose_latestStamped(
        JNIEnv *env,jobject self,jfloatArray angles) {
    (void)self;
    if(!angles || (*env)->GetArrayLength(env,angles)<3) return 0;
    jfloat snapshot[3];
    pthread_mutex_lock(&guard);
    int64_t stamp=live_ns;
    int valid=live_active && stamp && mono_ns()-stamp<250000000;
    for(int i=0;i<3;i++) snapshot[i]=live_angles[i];
    pthread_mutex_unlock(&guard);
    if(!valid) return 0;
    (*env)->SetFloatArrayRegion(env,angles,0,3,snapshot);
    return (jlong)stamp;
}
JNIEXPORT jint JNICALL Java_com_prevalmam_pmsw_rdp_LivePose_observe(
        JNIEnv *env,jobject self,jint pid,jint fd) {
    if(pid!=0x1301 || fd<0) return -1;
    jclass cls=(*env)->GetObjectClass(env,self);
    jfieldID stop=(*env)->GetStaticFieldID(env,cls,"stopped","Z");
    if(!stop) return -6;
    XRDeviceProviderHandle h=xr_device_provider_create(pid,fd);
    if(!h) return -4;
    xr_device_provider_register_imu_pose_callback(h,live_cb);
    int rc=xr_device_provider_initialize(h,NULL,NULL);
    if(rc) goto done;
    rc=xr_device_provider_start(h);
    if(rc) goto shut;
    pthread_mutex_lock(&guard);
    live_ns=0; live_active=1; tap_reset(&tap_detector);
    pthread_mutex_unlock(&guard);
    rc=xr_device_provider_open_imu(h,VITURE_IMU_MODE_POSE,VITURE_IMU_FREQUENCY_MEDIUM_HIGH);
    LOG("LIVE open rc=%d",rc);
    if(!rc) {
        struct timespec delay={0,20000000};
        while(!(*env)->GetStaticBooleanField(env,cls,stop)) nanosleep(&delay,NULL);
    }
    pthread_mutex_lock(&guard);
    live_active=0; live_ns=0; tap_reset(&tap_detector);
    pthread_mutex_unlock(&guard);
    if(!rc) xr_device_provider_close_imu(h,VITURE_IMU_MODE_POSE);
    xr_device_provider_stop(h);
shut:
    xr_device_provider_shutdown(h);
done:
    xr_device_provider_destroy(h);
    return rc;
}
