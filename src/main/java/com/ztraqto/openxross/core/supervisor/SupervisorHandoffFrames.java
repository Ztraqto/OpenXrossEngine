package com.ztraqto.openxross.core.supervisor;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Set;

/** Bounded binary framing for transferring a Supervisor handoff between processes. */
public final class SupervisorHandoffFrames {
    private static final int MAGIC = 0x58534631;
    public static final int MAX_CHUNK_BYTES = 1024 * 1024 - 128;
    private static final int MAX_TRANSFERS = 4096;
    private SupervisorHandoffFrames() { }

    public static void write(DataOutputStream output, long transferId, long generation, byte[] payload) throws IOException {
        if (output == null || payload == null) throw new NullPointerException();
        if (transferId <= 0 || generation <= 0) throw new IllegalArgumentException("Transfer and generation IDs must be positive");
        if (payload.length > SupervisorHandoff.MAX_TOTAL_BYTES) throw new IOException("Supervisor handoff exceeds 64 MiB");
        int chunks = chunkCount(payload.length);
        output.writeInt(MAGIC);
        output.writeLong(transferId);
        output.writeLong(generation);
        output.writeInt(payload.length);
        output.writeInt(chunks);
        output.write(hash(payload));
        for (int index = 0, offset = 0; index < chunks; index++) {
            int length = Math.min(MAX_CHUNK_BYTES, payload.length - offset);
            output.writeInt(index);
            output.writeInt(length);
            output.write(payload, offset, length);
            offset += length;
        }
        output.flush();
    }

    public static final class Receiver {
        private final long generation;
        private final long expectedTransfer;
        private final Set<Long> completed = new HashSet<>();
        public Receiver(long generation) {
            this(generation, 0);
        }
        public Receiver(long generation, long expectedTransfer) {
            if (generation <= 0) throw new IllegalArgumentException("Generation must be positive");
            if (expectedTransfer < 0) throw new IllegalArgumentException("Transfer ID must be nonnegative");
            this.generation = generation;
            this.expectedTransfer = expectedTransfer;
        }
        public synchronized byte[] read(DataInputStream input) throws IOException {
            if (input == null) throw new NullPointerException("input");
            if (input.readInt() != MAGIC) throw new IOException("Invalid Supervisor transfer magic");
            long id = input.readLong();
            long sourceGeneration = input.readLong();
            int total = input.readInt();
            int count = input.readInt();
            if (id <= 0 || (expectedTransfer != 0 && id != expectedTransfer) || sourceGeneration != generation || total < 0 || total > SupervisorHandoff.MAX_TOTAL_BYTES || count != chunkCount(total)) {
                throw new IOException("Invalid Supervisor transfer header");
            }
            if (completed.size() >= MAX_TRANSFERS || completed.contains(id)) throw new IOException("Supervisor transfer is duplicated or the transfer limit was reached");
            byte[] expected = input.readNBytes(32);
            if (expected.length != 32) throw new IOException("Truncated Supervisor transfer digest");
            byte[] result = new byte[total];
            int offset = 0;
            for (int index = 0; index < count; index++) {
                int actualIndex = input.readInt();
                int length = input.readInt();
                int required = Math.min(MAX_CHUNK_BYTES, total - offset);
                if (actualIndex != index || length != required) throw new IOException("Invalid Supervisor transfer chunk");
                input.readFully(result, offset, length);
                offset += length;
            }
            if (!MessageDigest.isEqual(expected, hash(result))) throw new IOException("Supervisor transfer digest mismatch");
            completed.add(id);
            return result;
        }
    }

    private static int chunkCount(int length) { return length == 0 ? 0 : (length - 1) / MAX_CHUNK_BYTES + 1; }
    private static byte[] hash(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
