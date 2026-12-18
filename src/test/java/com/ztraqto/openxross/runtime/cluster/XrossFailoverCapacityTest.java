package com.ztraqto.openxross.runtime.cluster;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class XrossFailoverCapacityTest {
    @Test void requiresHeapAndContainerHeadroomIncludingNativeReserve() {
        long mib=1024L*1024;
        assertTrue(XrossFailoverCapacity.allows(1024*mib,256*mib,512*mib,256));
        assertFalse(XrossFailoverCapacity.allows(512*mib,400*mib,1024*mib,256));
        assertFalse(XrossFailoverCapacity.allows(1024*mib,256*mib,300*mib,256));
        assertFalse(XrossFailoverCapacity.allows(1024*mib,256*mib,-1,256));
    }
}
