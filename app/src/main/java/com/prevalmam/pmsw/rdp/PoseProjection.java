package com.prevalmam.pmsw.rdp;
final class PoseProjection {
    private PoseProjection() {}
    // Camera right/down/forward. SDK yaw is positive to the left (NWU).
    static double[] viaSdk(double roll,double pitch,double yaw,boolean flipYaw,boolean flipRoll) {
        // Pitch direction verified by fitting behavior with the actual glasses.
        return rotation(flipRoll ? -roll : roll, -pitch, flipYaw ? -yaw : yaw);
    }
    static double[] rotation(double roll, double pitch, double yaw) {
        double r=Math.toRadians(roll), p=Math.toRadians(pitch), y=Math.toRadians(-yaw);
        double cr=Math.cos(r), sr=Math.sin(r), cp=Math.cos(p), sp=Math.sin(p);
        double cy=Math.cos(y), sy=Math.sin(y);
        return new double[] {cy*cr+sy*sp*sr, -cy*sr+sy*sp*cr, sy*cp,
            cp*sr, cp*cr, -sp, -sy*cr+cy*sp*sr, sy*sr+cy*sp*cr, cy*cp};
    }
    static double[] relative(double[] current, double[] anchor) {
        double[] a = new double[9];
        for(int r=0;r<3;r++) for(int c=0;c<3;c++)
            for(int k=0;k<3;k++) a[r*3+c]+=current[k*3+r]*anchor[k*3+c];
        return a;
    }
    /** The same corner projection as the tutorial renderer. A conservative bounds test avoids
     * recentering while any portion of the grid might remain visible. */
    static boolean centerRay(double[] r,float width,float height,float f,float[] out) {
        if(!(r[8]>.15))return false;
        out[0]=width/2f+(float)(f*r[6]/r[8]);
        out[1]=height/2f+(float)(f*r[7]/r[8]);
        return Float.isFinite(out[0]) && Float.isFinite(out[1]);
    }
    static boolean frameOutside(double[] r,double w,double h,float width,float height,float f,float[] a) {
        float cx=width/2,cy=height/2;
        if(!project(r,-w,-h,cx,cy,f,a,0) || !project(r,w,-h,cx,cy,f,a,2) ||
           !project(r,w,h,cx,cy,f,a,4) || !project(r,-w,h,cx,cy,f,a,6)) return true;
        float minX=a[0],maxX=a[0],minY=a[1],maxY=a[1];
        for(int i=2;i<8;i+=2){
            minX=Math.min(minX,a[i]);maxX=Math.max(maxX,a[i]);
            minY=Math.min(minY,a[i+1]);maxY=Math.max(maxY,a[i+1]);
        }
        return maxX<0 || minX>width || maxY<0 || minY>height;
    }
    /** Bits identify the edge strip containing the last visible part of a projected frame. */
    static int edgeProximity(float[] a,float width,float height,float bandFraction) {
        float minX=a[0],maxX=a[0],minY=a[1],maxY=a[1];
        for(int i=2;i<8;i+=2){
            minX=Math.min(minX,a[i]);maxX=Math.max(maxX,a[i]);
            minY=Math.min(minY,a[i+1]);maxY=Math.max(maxY,a[i+1]);
        }
        int edges=0;
        if(maxX>=0 && maxX<=width*bandFraction)edges|=1;
        if(minX<=width && minX>=width*(1-bandFraction))edges|=2;
        if(maxY>=0 && maxY<=height*bandFraction)edges|=4;
        if(minY<=height && minY>=height*(1-bandFraction))edges|=8;
        return edges;
    }
    static boolean project(double[] r,double x,double y,float cx,float cy,float f,float[] a,int i) {
        double z=r[6]*x+r[7]*y+r[8];
        if (!(z>.15)) return false;
        a[i]=cx+(float)(f*(r[0]*x+r[1]*y+r[2])/z);
        a[i+1]=cy+(float)(f*(r[3]*x+r[4]*y+r[5])/z);
        return true;
    }
}
