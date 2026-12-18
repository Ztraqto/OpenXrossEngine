package com.ztraqto.openxross;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class XrossVersionTest {
    @Test
    void sourceVersionMatchesRelease() {
        assertEquals("2.0.0", XrossVersion.VERSION);
    }
}
