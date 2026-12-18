package com.ztraqto.openxross.api.shard;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorShardReservationTest {
    @Test void reservationIsAtomicAndDoesNotClearAnIndependentFailoverDrain() {
        var work = new XrossShardWorkTracker();
        work.drain(0);
        assertNull(work.reserveForSupervisor(List.of(0, 1)));
        try (var ticket = work.begin(1)) { assertNotNull(ticket); }
        work.resume(0);
        var reservation = work.reserveForSupervisor(List.of(0, 1));
        assertNotNull(reservation);
        assertTrue(reservation.isExclusive());
        assertNull(work.begin(0));
        assertNull(work.beginSupervisorCore(1));
        work.drain(0);
        assertFalse(reservation.isExclusive());
        reservation.close();
        assertTrue(work.isDraining(0));
        assertFalse(work.isDraining(1));
        assertNull(work.begin(0));
        try (var ticket = work.beginSupervisorCore(0)) { assertNotNull(ticket); }
        work.resume(0);
        assertFalse(work.isDraining(0));
        reservation.close();
    }

    @Test void rejectsMalformedShardSetsAndPreventsOverlappingReservations() {
        var work = new XrossShardWorkTracker();
        assertThrows(IllegalArgumentException.class, () -> work.reserveForSupervisor(List.of()));
        assertThrows(IllegalArgumentException.class, () -> work.reserveForSupervisor(List.of(1, 1)));
        assertThrows(IllegalArgumentException.class, () -> work.reserveForSupervisor(List.of(-1)));
        try (var first = work.reserveForSupervisor(List.of(1, 2))) {
            assertNull(work.reserveForSupervisor(List.of(2, 3)));
            try (var ticket = work.begin(3)) { assertNotNull(ticket); }
        }
        try (var second = work.reserveForSupervisor(List.of(2, 3))) { assertNotNull(second); }
    }
}
