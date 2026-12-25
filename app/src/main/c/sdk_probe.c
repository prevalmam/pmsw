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
static FILE *sink;
static unsigned count;
static int active;

static void sample(int mode,const float *v,uint64_t stamp,uint64_t vsync,int len) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC,&t);
    pthread_mutex_lock(&guard);
    if(sink && mode==active && v) {
        fprintf(sink,"%d,%lld,%llu,%llu",mode,(long long)t.tv_sec*1000000000+t.tv_nsec,
                (unsigned long long)stamp,(unsigned long long)vsync);
        for(int i=0;i<len;i++) fprintf(sink,",%.9g",v[i]);
        for(int i=len;i<10;i++) fputs(",NA",sink);
        fputc(10,sink);
        if(count++%600==0) {
            fflush(sink);
            if(mode==1) LOG("SDK RAW n=%u mag=%g,%g,%g temp=%g",count,v[6],v[7],v[8],v[9]);
            else LOG("SDK POSE n=%u q=%g,%g,%g,%g",count,v[3],v[4],v[5],v[6]);
        }
    }
    pthread_mutex_unlock(&guard);
}
static void raw_cb(float *v,uint64_t t,uint64_t vsync) {sample(1,v,t,vsync,10);}
static void pose_cb(float *v,uint64_t t) {sample(2,v,t,0,7);}

JNIEXPORT jint JNICALL Java_com_prevalmam_pmsw_rdp_SdkProbe_measure(
        JNIEnv *env,jobject self,jint pid,jint fd,jint target,jint mode,jint seconds) {
    if(pid!=0x1301 || fd<0 || seconds<1 || seconds>600 || (mode!=1 && mode!=2)) return -1;
    jclass cls=(*env)->GetObjectClass(env,self);
    jfieldID cancel=(*env)->GetStaticFieldID(env,cls,"cancelled","Z");
    if(!cancel) return -6;
    int copy=dup(target);
    if(copy<0) return -2;
    FILE *file=fdopen(copy,"w");
    if(!file){close(copy);return -3;}
    int result=-4;
    XRDeviceProviderHandle h=xr_device_provider_create(pid,fd);
    if(!h) goto finish;
    if(mode==1) xr_device_provider_register_imu_raw_callback(h,raw_cb);
    else xr_device_provider_register_imu_pose_callback(h,pose_cb);
    int rc=xr_device_provider_initialize(h,NULL,NULL);
    LOG("SDK initialize=%d",rc);
    if(rc) goto destroy;
    rc=xr_device_provider_start(h);
    LOG("SDK start=%d",rc);
    if(rc) goto shutdown;
    pthread_mutex_lock(&guard);
    sink=file; count=0; active=mode;
    fputs("mode,host_ns,timestamp,vsync,d0,d1,d2,d3,d4,d5,d6,d7,d8,d9\n",sink);
    pthread_mutex_unlock(&guard);
    int imu=mode==1?VITURE_IMU_MODE_RAW:VITURE_IMU_MODE_POSE;
    rc=xr_device_provider_open_imu(h,imu,VITURE_IMU_FREQUENCY_MEDIUM_HIGH);
    LOG("SDK open mode=%d rc=%d",mode,rc);
    if(!rc) {
        struct timespec delay={0,100000000};
        for(int i=0;i<seconds*10;i++) {
            nanosleep(&delay,NULL);
            if((*env)->GetStaticBooleanField(env,cls,cancel)) break;
        }
        xr_device_provider_close_imu(h,imu);
    }
    pthread_mutex_lock(&guard);
    sink=NULL; result=rc?-5:(int)count;
    pthread_mutex_unlock(&guard);
    xr_device_provider_stop(h);
shutdown:
    xr_device_provider_shutdown(h);
destroy:
    xr_device_provider_destroy(h);
finish:
    fclose(file);
    LOG("SDK done mode=%d rows=%d",mode,result);
    return result;
}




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
/* Explicitly started, time-limited diagnostic capture. No continuous logging. */
static FILE *tap_sink;
static int64_t tap_start, tap_deadline;
static unsigned tap_rows;
static void tap_close_locked(void) {
    if(tap_sink) { fclose(tap_sink); tap_sink=NULL; }
}
static void tap_record_locked(int mode,const float *v,int length) {
    if(!tap_sink || !v) return;
    int64_t now=mono_ns();
    if(now>=tap_deadline) {tap_close_locked();return;}
    fprintf(tap_sink,"%d,%lld",mode,(long long)(now-tap_start));
    for(int i=0;i<length;i++) fprintf(tap_sink,",%.9g",v[i]);
    for(int i=length;i<7;i++) fputs(",NA",tap_sink);
    fputc(10,tap_sink);
    tap_rows++;
}
JNIEXPORT jboolean JNICALL Java_com_prevalmam_pmsw_rdp_LivePose_beginTapCapture(
        JNIEnv *env,jobject self,jint target,jint seconds) {
    (void)env;(void)self;
    if(target<0 || seconds<1 || seconds>30)return JNI_FALSE;
    int copy=dup(target);
    if(copy<0)return JNI_FALSE;
    FILE *f=fdopen(copy,"w");
    if(!f){close(copy);return JNI_FALSE;}
    pthread_mutex_lock(&guard);
    if(!live_active || tap_sink){pthread_mutex_unlock(&guard);fclose(f);return JNI_FALSE;}
    tap_sink=f;tap_start=mono_ns();tap_deadline=tap_start+(int64_t)seconds*1000000000;
    tap_rows=0;
    tap_reset(&tap_detector);
    fputs("mode,elapsed_ns,d0,d1,d2,d3,d4,d5,d6\n",tap_sink);
    pthread_mutex_unlock(&guard);
    return JNI_TRUE;
}
JNIEXPORT jint JNICALL Java_com_prevalmam_pmsw_rdp_LivePose_endTapCapture(
        JNIEnv *env,jobject self) {
    (void)env;(void)self;
    pthread_mutex_lock(&guard);
    tap_close_locked();
    tap_reset(&tap_detector);
    int rows=(int)tap_rows;
    pthread_mutex_unlock(&guard);
    return rows;
}
static void live_raw_cb(float *v,uint64_t stamp,uint64_t vsync) {
    (void)stamp;(void)vsync;
    pthread_mutex_lock(&guard);
    if(live_active) tap_record_locked(1,v,6);
    pthread_mutex_unlock(&guard);
}
static void live_cb(float *v,uint64_t stamp) {
    (void)stamp;
    if(!v || !isfinite(v[0]) || !isfinite(v[1]) || !isfinite(v[2])) return;
    pthread_mutex_lock(&guard);
    if(live_active) {
        for(int i=0;i<3;i++) live_angles[i]=v[i];
        live_ns=mono_ns();
        if(tap_sink) tap_record_locked(2,v,7);
        else if(tap_enabled) {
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
    int ready=live_active && tap_enabled && !tap_sink && tap_detector.ready;
    tap_detector.ready=0;
    pthread_mutex_unlock(&guard);
    return ready?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jboolean JNICALL Java_com_prevalmam_pmsw_rdp_LivePose_latest(
        JNIEnv *env,jobject self,jfloatArray angles) {
    (void)self;
    if(!angles || (*env)->GetArrayLength(env,angles)<3) return JNI_FALSE;
    jfloat snapshot[3];
    pthread_mutex_lock(&guard);
    int valid=live_active && live_ns && mono_ns()-live_ns<500000000;
    for(int i=0;i<3;i++) snapshot[i]=live_angles[i];
    pthread_mutex_unlock(&guard);
    if(!valid) return JNI_FALSE;
    (*env)->SetFloatArrayRegion(env,angles,0,3,snapshot);
    return JNI_TRUE;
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
    // Merely register an observer; leave the confirmed POSE transport unchanged.
    xr_device_provider_register_imu_raw_callback(h,live_raw_cb);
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
    tap_close_locked();
    pthread_mutex_unlock(&guard);
    if(!rc) xr_device_provider_close_imu(h,VITURE_IMU_MODE_POSE);
    xr_device_provider_stop(h);
shut:
    xr_device_provider_shutdown(h);
done:
    xr_device_provider_destroy(h);
    return rc;
}

/* Test modes are transient. Do not change the persistent power-on mode. */
JNIEXPORT jint JNICALL Java_com_prevalmam_pmsw_rdp_RefreshControl_select(
        JNIEnv *env,jobject self,jint pid,jint fd,jint hz) {
    (void)env; (void)self;
    if(pid!=0x1301 || fd<0 || (hz!=60 && hz!=90 && hz!=120)) return -1;
    XRDeviceProviderHandle h=xr_device_provider_create(pid,fd);
    if(!h)return -4;
    int rc=xr_device_provider_initialize(h,NULL,NULL);
    if(!rc) {
        rc=xr_device_provider_start(h);
        if(!rc) {
            int before=xr_device_provider_get_display_mode(h);
            int target=hz==120?VITURE_DISPLAY_MODE_1920_1080_120HZ:hz==90?
                VITURE_DISPLAY_MODE_1920_1080_90HZ:VITURE_DISPLAY_MODE_1920_1080_60HZ;
            rc=before==target?0:xr_device_provider_set_display_mode(h,target);
            int after=xr_device_provider_get_display_mode(h);
            LOG("REFRESH request=%d before=%d command=%d readback=%d",hz,before,rc,after);
            xr_device_provider_stop(h);
        }
        xr_device_provider_shutdown(h);
    }
    xr_device_provider_destroy(h);
    return rc;
}
