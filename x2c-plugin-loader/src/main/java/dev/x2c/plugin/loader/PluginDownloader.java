package dev.x2c.plugin.loader;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

/**
 * Transport for plugin payload bytes. The default is {@link HttpPluginDownloader}; hosts may plug in
 * their own stack (for example OkHttp with the app's interceptors and DNS).
 *
 * <p>Implementations only move bytes. Resume bookkeeping, retries, deadlines, size limits, digest
 * and signature verification stay in {@link PluginRepository}, so a custom transport cannot weaken
 * them.</p>
 */
public interface PluginDownloader {
    /**
     * Opens the payload starting at {@link Request#offset}. Throw {@link HttpStatusException} for an
     * unexpected HTTP status so it is reported as {@code DOWNLOAD_HTTP}.
     */
    Response open(Request request) throws IOException;

    final class Request {
        public final String url;
        /** First byte wanted; 0 for a fresh download, otherwise a resume (HTTP Range). */
        public final long offset;
        public final int connectTimeoutMs;
        public final int readTimeoutMs;

        public Request(String url, long offset, int connectTimeoutMs, int readTimeoutMs) {
            this.url = Objects.requireNonNull(url, "url");
            if (offset < 0) throw new IllegalArgumentException("offset must not be negative");
            this.offset = offset;
            this.connectTimeoutMs = connectTimeoutMs;
            this.readTimeoutMs = readTimeoutMs;
        }
    }

    final class Response implements Closeable {
        public final InputStream body;
        /**
         * Offset of the first byte in {@link #body}: the requested offset when the server honored
         * the range, or 0 when it sent the whole payload.
         */
        public final long startOffset;
        /** Total payload length when known, otherwise -1. */
        public final long totalLength;
        private final Closeable onClose;

        public Response(InputStream body, long startOffset, long totalLength, Closeable onClose) {
            this.body = Objects.requireNonNull(body, "body");
            this.startOffset = startOffset;
            this.totalLength = totalLength;
            this.onClose = onClose;
        }

        @Override public void close() throws IOException {
            try {
                body.close();
            } finally {
                if (onClose != null) onClose.close();
            }
        }
    }

    /** Unexpected HTTP status; 4xx other than 408/429 are not retried. */
    final class HttpStatusException extends IOException {
        private static final long serialVersionUID = 1L;
        public final int status;

        public HttpStatusException(int status, String url) {
            super("Unexpected HTTP " + status + " for " + url);
            this.status = status;
        }

        boolean isRetryable() {
            return status >= 500 || status == 408 || status == 429;
        }
    }
}
