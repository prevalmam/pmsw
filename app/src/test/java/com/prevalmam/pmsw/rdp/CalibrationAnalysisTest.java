package com.prevalmam.pmsw.rdp;

import org.junit.Test;
import static org.junit.Assert.*;

public class CalibrationAnalysisTest {
    private static CalibrationAnalysis series(double slope, boolean movement, boolean nonlinear, boolean gap) {
        CalibrationAnalysis a = new CalibrationAnalysis();
        // A 20 Hz, 35-second sequence crossing the -180/180 degree boundary.
        for (int i = 0; i <= 700; i++) {
            double t = i / 20.0;
            if (gap && t >= 25 && t <= 26) continue;
            double yaw = Math.IEEEremainder(179.0 + slope * t +
                    (nonlinear && t == 27 ? 0.4 : 0.0), 360.0);
            a.add(t, movement && t >= 28 ? 0.4 : 0.0, 0.0, yaw);
        }
        return a;
    }

    @Test public void recoversLinearDriftAcrossWrap() {
        CalibrationAnalysis.Result r = series(0.065, false, false, false).finish();
        assertTrue(r.ok());
        assertEquals(0.065, r.slope, 1e-9);
        assertEquals(301, r.count);
    }

    @Test public void rejectsNoDataAndMalformedSampling() {
        assertEquals(CalibrationAnalysis.Failure.NO_DATA, new CalibrationAnalysis().finish().reason);
        assertEquals(CalibrationAnalysis.Failure.DATA_QUALITY, series(0, false, false, true).finish().reason);
        CalibrationAnalysis a = series(0, false, false, false);
        a.add(30, Double.NaN, 0, 0);
        assertEquals(CalibrationAnalysis.Failure.DATA_QUALITY, a.finish().reason);
    }

    @Test public void rejectsMotionExcessDriftAndNonlinearData() {
        assertEquals(CalibrationAnalysis.Failure.MOVEMENT, series(0.065, true, false, false).finish().reason);
        assertEquals(CalibrationAnalysis.Failure.EXCESS_DRIFT, series(0.20, false, false, false).finish().reason);
        assertEquals(CalibrationAnalysis.Failure.NONLINEAR, series(0.065, false, true, false).finish().reason);
    }

    @Test public void settleMovementIsNotIncluded() {
        CalibrationAnalysis a = new CalibrationAnalysis();
        for (int i = 0; i <= 700; i++) {
            double t = i / 20.0;
            a.add(t, t < 20 ? Math.sin(t) * 10 : 0, 0, 0);
        }
        assertTrue(a.finish().ok());
    }
}
