package com.prevalmam.pmsw.rdp

import org.junit.Assert.*
import org.junit.Test

class WorkTapSelectionTest {
    @Test fun validUserChangeUpdatesAndClamps() {
        assertEquals(7,workTapSelection(4,6,7,true,true,false,true))
        assertEquals(1,workTapSelection(4,-1,7,true,true,false,true))
        assertEquals(7,workTapSelection(4,10,7,true,true,false,true))
        assertEquals(2,workTapSelection(4,1,7,true,true,false,true))
    }
    @Test fun rejectsNonUserAndUnavailableSessionChanges() {
        assertEquals(4,workTapSelection(4,6,7,false,true,false,true))
        assertEquals(4,workTapSelection(4,6,7,true,false,false,true))
        assertEquals(4,workTapSelection(4,6,7,true,true,true,true))
        assertEquals(4,workTapSelection(4,6,7,true,true,false,false))
    }
}
