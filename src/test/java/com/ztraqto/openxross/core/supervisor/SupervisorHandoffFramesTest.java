package com.ztraqto.openxross.core.supervisor;

import org.junit.jupiter.api.Test;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import static org.junit.jupiter.api.Assertions.*;

class SupervisorHandoffFramesTest {
    private static byte[] frame(long id, long generation, byte[] bytes) throws IOException {
        var buffer = new ByteArrayOutputStream();
        SupervisorHandoffFrames.write(new DataOutputStream(buffer), id, generation, bytes);
        return buffer.toByteArray();
    }
    private static DataInputStream input(byte[] bytes) { return new DataInputStream(new ByteArrayInputStream(bytes)); }

    @Test void transfersMultipleChunksAndRejectsRepeatedTransfer() throws Exception {
        byte[] payload = new byte[SupervisorHandoffFrames.MAX_CHUNK_BYTES + 307];
        new java.util.Random(123).nextBytes(payload);
        byte[] encoded = frame(7, 3, payload);
        var receiver = new SupervisorHandoffFrames.Receiver(3);
        assertArrayEquals(payload, receiver.read(input(encoded)));
        assertThrows(IOException.class, () -> receiver.read(input(encoded)));
        assertArrayEquals(new byte[0], receiver.read(input(frame(8, 3, new byte[0]))));
    }

    @Test void rejectsWrongGenerationCorruptionTruncationAndOversizeBeforeAllocation() throws Exception {
        byte[] encoded = frame(7, 3, new byte[]{1, 2, 3});
        assertThrows(IOException.class, () -> new SupervisorHandoffFrames.Receiver(4).read(input(encoded)));
        byte[] corrupted = encoded.clone(); corrupted[corrupted.length - 1] ^= 1;
        assertThrows(IOException.class, () -> new SupervisorHandoffFrames.Receiver(3).read(input(corrupted)));
        assertThrows(IOException.class, () -> new SupervisorHandoffFrames.Receiver(3).read(input(Arrays.copyOf(encoded, encoded.length - 1))));
        byte[] oversized = encoded.clone();
        java.nio.ByteBuffer.wrap(oversized).putInt(20, SupervisorHandoff.MAX_TOTAL_BYTES + 1);
        assertThrows(IOException.class, () -> new SupervisorHandoffFrames.Receiver(3).read(input(oversized)));
        byte[] wrongIndex = encoded.clone();
        java.nio.ByteBuffer.wrap(wrongIndex).putInt(60, 1);
        assertThrows(IOException.class, () -> new SupervisorHandoffFrames.Receiver(3).read(input(wrongIndex)));
    }
}
