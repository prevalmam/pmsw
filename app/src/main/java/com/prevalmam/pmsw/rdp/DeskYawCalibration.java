package com.prevalmam.pmsw.rdp;

import java.util.ArrayList;

/** A user-confirmed desk measurement. Never learn while a user is wearing the glasses. */
final class DeskYawCalibration {
    static final double SETTLE=20.0, END=35.0;
    private final ArrayList<double[]> samples = new ArrayList<>();
    private double previousYaw, unwrappedYaw, lastTime=Double.NaN, largestGap;
    private boolean valid=true;

    void sample(double time, double roll, double pitch, double yaw) {
        if(time<SETTLE || time>END) return;
        if(!Double.isFinite(roll) || !Double.isFinite(pitch) || !Double.isFinite(yaw)) {
            valid=false; return;
        }
        if(!samples.isEmpty()) {
            if(time<=lastTime) { valid=false; return; }
            largestGap=Math.max(largestGap,time-lastTime);
            unwrappedYaw+=Math.IEEEremainder(yaw-previousYaw,360.0);
        } else unwrappedYaw=yaw;
        previousYaw=yaw; lastTime=time;
        samples.add(new double[]{time,roll,pitch,unwrappedYaw});
    }

    Double finish() {
        int n=samples.size();
        if(!valid || n<150 || largestGap>.25 || samples.get(0)[0]>SETTLE+.25 ||
            samples.get(n-1)[0]<END-.25) return null;
        double mx=0,my=0,minR=Double.POSITIVE_INFINITY,maxR=Double.NEGATIVE_INFINITY;
        double minP=minR,maxP=maxR;
        for(double[] s:samples) {
            mx+=s[0];my+=s[3];
            minR=Math.min(minR,s[1]);maxR=Math.max(maxR,s[1]);
            minP=Math.min(minP,s[2]);maxP=Math.max(maxP,s[2]);
        }
        if(maxR-minR>.30 || maxP-minP>.30) return null;
        mx/=n;my/=n;
        double cov=0,var=0;
        for(double[] s:samples) {
            double x=s[0]-mx;
            cov+=x*(s[3]-my);var+=x*x;
        }
        double slope=cov/var;
        if(!Double.isFinite(slope) || Math.abs(slope)>.15) return null;
        for(double[] s:samples) if(Math.abs(s[3]-my-slope*(s[0]-mx))>.18) return null;
        return slope;
    }
}
