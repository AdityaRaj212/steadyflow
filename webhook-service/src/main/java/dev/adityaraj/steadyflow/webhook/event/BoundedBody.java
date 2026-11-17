package dev.adityaraj.steadyflow.webhook.event;

import java.io.IOException;
import java.io.InputStream;

/** Reads a request body into memory without ever buffering more than the limit plus one byte. */
public final class BoundedBody {

    private BoundedBody() {
    }

    /**
     * @param declaredLength the Content-Length, or -1 if unknown (chunked); a declared length over the
     *                       limit is rejected before anything is read
     */
    public static byte[] read(InputStream in, long declaredLength, int maxBytes) throws IOException {
        if (declaredLength > maxBytes) {
            throw new PayloadTooLargeException(maxBytes);
        }
        // Reading one byte past the limit is how we tell "exactly at the limit" from "over it".
        byte[] body = in.readNBytes(maxBytes + 1);
        if (body.length > maxBytes) {
            throw new PayloadTooLargeException(maxBytes);
        }
        return body;
    }
}
