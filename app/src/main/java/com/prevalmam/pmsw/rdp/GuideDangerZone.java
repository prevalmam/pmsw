package com.prevalmam.pmsw.rdp;

/** A reference-locked angular play area. The exact same half-space inequalities
 * define the warning and the visible safe polygon; no screen-edge overlay. */
final class GuideDangerZone {
    private final float[] a=new float[24],b=new float[24];

    // tan(atan(panelHalf)+atan(viewHalf)), where each half is in tangent-plane units.
    static double limit(double panelHalf,double viewHalf) {
        return (panelHalf+viewHalf)/(1-panelHalf*viewHalf);
    }

    static boolean outside(double[] r,double lx,double ly) {
        return r[8]<=0 || Math.abs(r[6])>lx*r[8] || Math.abs(r[7])>ly*r[8];
    }

    /** The visible intersection of the reference angular zone and the live viewport.
     * Pixel-space polygon clipping against the projected frustum's five planes. */
    int outline(double[] r,double lx,double ly,float w,float h,float f,float[] out) {
        a[0]=0;a[1]=0;a[2]=w;a[3]=0;a[4]=w;a[5]=h;a[6]=0;a[7]=h;
        int n=4;
        float[] src=a,dst=b;
        for(int plane=0;plane<5 && n>0;plane++){
            double px,py,pz;
            if(plane==0){px=0;py=0;pz=1;}
            else if(plane==1){px=-1;py=0;pz=lx;}
            else if(plane==2){px=1;py=0;pz=lx;}
            else if(plane==3){px=0;py=-1;pz=ly;}
            else{px=0;py=1;pz=ly;}
            double vx=r[0]*px+r[1]*py+r[2]*pz;
            double vy=r[3]*px+r[4]*py+r[5]*pz;
            double vz=r[6]*px+r[7]*py+r[8]*pz;
            int m=0;
            int prev=n-1;
            for(int next=0;next<n;next++){
                float x0=src[2*prev],y0=src[2*prev+1];
                float x1=src[2*next],y1=src[2*next+1];
                double d0=vx*(x0-w/2f)/f+vy*(y0-h/2f)/f+vz;
                double d1=vx*(x1-w/2f)/f+vy*(y1-h/2f)/f+vz;
                if((d0>=0)!=(d1>=0)){
                    double t=d0/(d0-d1);
                    dst[2*m]=(float)(x0+(x1-x0)*t);
                    dst[2*m+1]=(float)(y0+(y1-y0)*t);
                    m++;
                }
                if(d1>=0){dst[2*m]=x1;dst[2*m+1]=y1;m++;}
                prev=next;
            }
            float[] tmp=src;src=dst;dst=tmp;n=m;
        }
        System.arraycopy(src,0,out,0,n*2);
        return n;
    }
}