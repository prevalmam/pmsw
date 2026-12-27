package com.prevalmam.pmsw.rdp;

import org.junit.Test;
import static org.junit.Assert.*;

public class PoseProjectionTest {
    private static final double[] ID = {1,0,0,0,1,0,0,0,1};

    @Test public void relativeOrientationCancelsAnchor() {
        double[] r = PoseProjection.viaSdk(25, -30, 45, false, false);
        assertArrayEquals(ID, PoseProjection.relative(r, r), 1e-12);
    }

    @Test public void centerAndViewportProjection() {
        float[] xy = new float[2];
        assertTrue(PoseProjection.centerRay(ID, 1920, 1080, 1000, xy));
        assertArrayEquals(new float[]{960,540}, xy, 1e-6f);
        float[] corners = new float[8];
        assertFalse(PoseProjection.frameOutside(ID, .2, .1, 1920, 1080, 1000, corners));
        assertTrue(PoseProjection.frameOutside(PoseProjection.rotation(0,0,180), .2,.1,1920,1080,1000,corners));
        assertFalse(PoseProjection.centerRay(PoseProjection.rotation(0,0,180),1920,1080,1000,xy));
    }

    @Test public void identifiesOnlyLastVisibleStrip() {
        assertEquals(1, PoseProjection.edgeProximity(new float[]{-30,100,10,100,10,200,-30,200}, 1000,500,.05f));
        assertEquals(2, PoseProjection.edgeProximity(new float[]{980,100,1030,100,1030,200,980,200}, 1000,500,.05f));
        assertEquals(4, PoseProjection.edgeProximity(new float[]{100,-20,200,-20,200,10,100,10}, 1000,500,.05f));
        assertEquals(8, PoseProjection.edgeProximity(new float[]{100,480,200,480,200,520,100,520}, 1000,500,.05f));
        assertEquals(0, PoseProjection.edgeProximity(new float[]{100,100,200,100,200,200,100,200}, 1000,500,.05f));
    }

    @Test public void positiveSdkYawMovesAnchoredPlaneRight() {
        double[] actual = PoseProjection.viaSdk(0,0,20,false,false);
        double[] relative = PoseProjection.relative(actual,ID);
        float[] corners = new float[8];
        assertTrue(PoseProjection.project(relative,0,0,960,540,1000,corners,0));
        assertTrue(corners[0]>960);
    }
}
