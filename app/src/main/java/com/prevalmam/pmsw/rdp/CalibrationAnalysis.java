package com.prevalmam.pmsw.rdp;

import java.util.ArrayList;
import java.util.List;

/** Independent, deterministic 35-second measurement with circular-angle unwrapping. */
final class CalibrationAnalysis {
    static final double SETTLE = 20.0, END = 35.0;
    static final class Point {
        final double seconds, roll, pitch, yaw;
        Point(double seconds, double roll, double pitch, double yaw) {
            this.seconds=seconds; this.roll=roll; this.pitch=pitch; this.yaw=yaw;
        }
    }
    enum Failure { NONE, NO_DATA, DATA_QUALITY, MOVEMENT, EXCESS_DRIFT, NONLINEAR, USB_UNAVAILABLE, SDK_FAILURE, CANCELLED, BUSY }
    static final class Result {
        final Failure reason;
        final double slope, intercept;
        final int count;
        Result(Failure reason, double slope, double intercept, int count) {
            this.reason=reason; this.slope=slope; this.intercept=intercept; this.count=count;
        }
        boolean ok() { return reason == Failure.NONE; }
        static Result failed(Failure failure, int count) {
            return new Result(failure, Double.NaN, Double.NaN, count);
        }
    }
    private final ArrayList<Point> points = new ArrayList<>();
    private final double[] prior = new double[3], position = new double[3];
    private double lastTime = -1;
    private boolean valid = true;
    void add(double time, double roll, double pitch, double yaw) {
        if(!Double.isFinite(time) || !Double.isFinite(roll) ||
           !Double.isFinite(pitch) || !Double.isFinite(yaw)) { valid=false; return; }
        if(time < 0 || time > END) return;
        if(time <= lastTime) return;
        double[] input = {roll, pitch, yaw};
        for(int axis=0; axis<3; axis++) {
            if(!points.isEmpty()) position[axis] += Math.IEEEremainder(input[axis]-prior[axis], 360.0);
            prior[axis]=input[axis];
        }
        points.add(new Point(time,position[0],position[1],position[2]));
        lastTime=time;
    }
    List<Point> snapshot() { return new ArrayList<>(points); }
    int size() { return points.size(); }
    Result finish() {
        ArrayList<Point> sample = new ArrayList<>();
        for(Point p:points) if(p.seconds >= SETTLE) sample.add(p);
        int n=sample.size();
        if(points.isEmpty()) return Result.failed(Failure.NO_DATA, n);
        if(!valid || n<150 || sample.get(0).seconds>SETTLE+.25 ||
                sample.get(n-1).seconds<END-.25) return Result.failed(Failure.DATA_QUALITY,n);
        double minR=Double.POSITIVE_INFINITY, maxR=Double.NEGATIVE_INFINITY;
        double minP=minR,maxP=maxR,mx=0,my=0;
        Point previous=null;
        for(Point p:sample) {
            if(previous != null && p.seconds-previous.seconds>.25) return Result.failed(Failure.DATA_QUALITY,n);
            previous=p;
            minR=Math.min(minR,p.roll); maxR=Math.max(maxR,p.roll);
            minP=Math.min(minP,p.pitch); maxP=Math.max(maxP,p.pitch);
            mx+=p.seconds; my+=p.yaw;
        }
        if(maxR-minR>.30 || maxP-minP>.30) return Result.failed(Failure.MOVEMENT,n);
        mx/=n;my/=n;
        double cov=0,var=0;
        for(Point p:sample) {
            double x=p.seconds-mx;
            cov+=x*(p.yaw-my);var+=x*x;
        }
        double slope=cov/var, intercept=my-slope*mx;
        if(!Double.isFinite(slope) || Math.abs(slope)>.15) return Result.failed(Failure.EXCESS_DRIFT,n);
        for(Point p:sample) if(Math.abs(p.yaw-slope*p.seconds-intercept)>.18)
            return Result.failed(Failure.NONLINEAR,n);
        return new Result(Failure.NONE,slope,intercept,n);
    }
}