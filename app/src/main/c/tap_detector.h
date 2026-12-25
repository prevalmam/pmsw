#ifndef PMSW_TAP_DETECTOR_H
#define PMSW_TAP_DETECTOR_H
#include <stdint.h>
#include <math.h>
#include <string.h>

/* Experimental 200 Hz pose-stream tap detector. Units: degrees/sample^3.
 * Threshold and interval chosen from one cued Pro 2 measurement, not universal calibration.
 * No raw sensor samples are retained. A >30 ms gap resets the detector.
 */
typedef struct {
    float prev[3], d[3], dd[3];
    int count, pending, ready;
    int64_t stamp, last_excursion, cooldown;
} TapDetector;

static inline void tap_reset(TapDetector *s) { memset(s,0,sizeof(*s)); }
static inline float tap_delta(float current,float previous) {
    float d=current-previous;
    while(d>180.f)d-=360.f;
    while(d< -180.f)d+=360.f;
    return d;
}
static inline float tap_sample(TapDetector *s,const float *v,int64_t now,float threshold) {
    if(s->stamp && (now<=s->stamp || now-s->stamp>30000000LL))tap_reset(s);
    s->stamp=now;
    float energy=0.f;
    for(int i=0;i<3;i++){
        float d=tap_delta(v[i],s->prev[i]);
        float dd=d-s->d[i];
        float ddd=dd-s->dd[i];
        s->prev[i]=v[i];s->d[i]=d;s->dd[i]=dd;
        energy+=ddd*ddd;
    }
    if(s->count<3){s->count++;return -1.f;}
    if(energy>threshold*threshold) {
        if((!s->last_excursion || now-s->last_excursion>80000000LL) &&
           now>s->cooldown && !s->pending) {
            s->pending=1;
        }
        s->last_excursion=now;
    }
    if(s->pending && now-s->last_excursion>100000000LL) {
        s->pending=0;s->ready=1;s->cooldown=now+700000000LL;
    }
    return sqrtf(energy);
}
#endif