package com.prevalmam.pmsw.rdp;

import org.junit.Test;
import static org.junit.Assert.*;

public class GuideDangerZoneTest {
    @Test public void limitMatchesAdditionInAngularSpace() {
        assertEquals(Math.tan(Math.atan(.3) + Math.atan(.5)),
                GuideDangerZone.limit(.3,.5), 1e-12);
    }

    @Test public void centerWarningRespectsAngularBoundary() {
        double limit = .5;
        double boundary = Math.toDegrees(Math.atan(limit));
        assertFalse(GuideDangerZone.outside(PoseProjection.rotation(0,0,boundary - .001),limit,limit));
        assertTrue(GuideDangerZone.outside(PoseProjection.rotation(0,0,boundary + .001),limit,limit));
        assertTrue(GuideDangerZone.outside(PoseProjection.rotation(0,0,180),limit,limit));
    }

    @Test public void clippingAtIdentityMatchesSafeRectangle() {
        float[] vertices = new float[24];
        int n = new GuideDangerZone().outline(PoseProjection.rotation(0,0,0),.2,.1,1000,500,1000,vertices);
        assertEquals(4,n);
        float minX=Float.POSITIVE_INFINITY, minY=minX, maxX=Float.NEGATIVE_INFINITY, maxY=maxX;
        for (int i=0;i<n;i++) {
            minX=Math.min(minX,vertices[i*2]); maxX=Math.max(maxX,vertices[i*2]);
            minY=Math.min(minY,vertices[i*2+1]); maxY=Math.max(maxY,vertices[i*2+1]);
        }
        assertEquals(300,minX,1e-3); assertEquals(700,maxX,1e-3);
        assertEquals(150,minY,1e-3); assertEquals(350,maxY,1e-3);
    }

    @Test public void lookingBackClipsSafeAreaCompletely() {
        assertEquals(0,new GuideDangerZone().outline(PoseProjection.rotation(0,0,180),.2,.1,1000,500,1000,new float[24]));
    }
}
