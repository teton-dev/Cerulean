package dev.lgpe.port;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * The stream reads Java 9 added (InputStream.readAllBytes, readNBytes, transferTo), which Android has from 13 on.
 * The app's minimum is Android 10, so these are the loops instead.
 */
final class Streams {
    private static final int CHUNK = 8192;

    private Streams() { }

    /** The stream's bytes, up to max of them: fewer only when the stream ends first. */
    static byte[] readUpTo(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[CHUNK];
        int left = max;
        while (left > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, left));
            if (n < 0) break;
            out.write(buf, 0, n);
            left -= n;
        }
        return out.toByteArray();
    }

    /** Every byte of in, written to out (neither stream is closed). */
    static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[CHUNK];
        int n;
        while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
    }
}
