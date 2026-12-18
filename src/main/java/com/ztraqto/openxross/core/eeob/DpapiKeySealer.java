package com.ztraqto.openxross.core.eeob;

import com.sun.jna.Library;
import com.sun.jna.Memory;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.Structure;
import com.sun.jna.WString;
import com.sun.jna.ptr.PointerByReference;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Windows DPAPI (CurrentUser scope). The sealed key can only be recovered by the
 * same Windows account on the same machine (or a roaming profile of that account).
 */
final class DpapiKeySealer implements EeobKeySealer {
    static final String ID = "dpapi";
    private static final String FILE_NAME = "master.dpapi";
    private static final int CRYPTPROTECT_UI_FORBIDDEN = 0x1;

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String protection() {
        return "Windows DPAPI (current user, this machine)";
    }

    @Override
    public boolean available() {
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows")) return false;
        try {
            return Api.CRYPT32 != null && Api.KERNEL32 != null;
        } catch (LinkageError unavailable) {
            // JNA missing, or Crypt32 could not be bound.
            return false;
        }
    }

    @Override
    public void seal(byte[] masterKey, Context context) throws IOException {
        byte[] sealed = protect(masterKey, entropy(context));
        EeobPaths.writeAtomically(context.storeDirectory().resolve(FILE_NAME), sealed);
    }

    @Override
    public byte[] unseal(Context context) throws IOException {
        Path file = context.storeDirectory().resolve(FILE_NAME);
        if (!Files.isRegularFile(file)) throw new EeobException("EEOB DPAPI key file is missing.");
        return unprotect(EeobPaths.readLimited(file, 64 * 1024), entropy(context));
    }

    @Override
    public void destroy(Context context) throws IOException {
        EeobPaths.secureDelete(context.storeDirectory().resolve(FILE_NAME));
    }

    private static byte[] entropy(Context context) {
        return ("OXE-EEOB/v1/" + context.storeIdHex()).getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] protect(byte[] data, byte[] entropy) throws EeobException {
        DataBlob input = new DataBlob(data);
        DataBlob entropyBlob = new DataBlob(entropy);
        DataBlob output = new DataBlob();
        if (!Api.CRYPT32.CryptProtectData(input, new WString("OpenXross EEOB"), entropyBlob,
                null, null, CRYPTPROTECT_UI_FORBIDDEN, output)) {
            input.wipe();
            throw new EeobException("DPAPI CryptProtectData failed (error " + Native.getLastError() + ").");
        }
        input.wipe();
        return output.takeAndFree();
    }

    private static byte[] unprotect(byte[] data, byte[] entropy) throws EeobException {
        DataBlob input = new DataBlob(data);
        DataBlob entropyBlob = new DataBlob(entropy);
        DataBlob output = new DataBlob();
        if (!Api.CRYPT32.CryptUnprotectData(input, null, entropyBlob,
                null, null, CRYPTPROTECT_UI_FORBIDDEN, output)) {
            throw new EeobException("DPAPI CryptUnprotectData failed (error " + Native.getLastError()
                    + "); the key belongs to another Windows user or machine.");
        }
        return output.takeAndFree();
    }

    /** Lazily bound so non-Windows hosts never load Crypt32. */
    private static final class Api {
        static final Crypt32 CRYPT32 = Native.loadLibrary("Crypt32", Crypt32.class);
        static final Kernel32 KERNEL32 = Native.loadLibrary("Kernel32", Kernel32.class);
    }

    interface Crypt32 extends Library {
        boolean CryptProtectData(DataBlob dataIn, WString description, DataBlob entropy, Pointer reserved,
                                 Pointer prompt, int flags, DataBlob dataOut);

        boolean CryptUnprotectData(DataBlob dataIn, PointerByReference description, DataBlob entropy,
                                   Pointer reserved, Pointer prompt, int flags, DataBlob dataOut);
    }

    interface Kernel32 extends Library {
        Pointer LocalFree(Pointer memory);
    }

    /** Win32 DATA_BLOB. */
    public static final class DataBlob extends Structure {
        public int cbData;
        public Pointer pbData;
        private Memory owned;

        public DataBlob() {
        }

        DataBlob(byte[] data) {
            owned = new Memory(Math.max(1, data.length));
            owned.write(0, data, 0, data.length);
            cbData = data.length;
            pbData = owned;
        }

        @Override
        protected List<String> getFieldOrder() {
            return Arrays.asList("cbData", "pbData");
        }

        void wipe() {
            if (owned != null) owned.clear();
        }

        /** Copies a system-allocated output buffer, zeroes it and releases it with LocalFree. */
        byte[] takeAndFree() {
            if (pbData == null) return new byte[0];
            try {
                return pbData.getByteArray(0, cbData);
            } finally {
                pbData.setMemory(0, cbData, (byte) 0);
                Api.KERNEL32.LocalFree(pbData);
                pbData = null;
            }
        }
    }
}
