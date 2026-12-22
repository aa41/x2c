package dev.x2c.plugin.loader;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Dependency-free {@link PluginDownloader} on {@link HttpURLConnection} with HTTP Range resume. */
public final class HttpPluginDownloader implements PluginDownloader {
    private static final Pattern CONTENT_RANGE =
            Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)", Pattern.CASE_INSENSITIVE);

    @Override public Response open(Request request) throws IOException {
        URL url = new URL(request.url);
        String protocol = url.getProtocol().toLowerCase(Locale.ROOT);
        if (!"https".equals(protocol) && !"http".equals(protocol)) {
            throw new IOException("HttpPluginDownloader only supports HTTP(S): " + request.url);
        }
        final HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(request.connectTimeoutMs);
        connection.setReadTimeout(request.readTimeoutMs);
        connection.setInstanceFollowRedirects(true);
        connection.setUseCaches(false);
        // A compressed transfer would make the byte offsets of a resumed range meaningless.
        connection.setRequestProperty("Accept-Encoding", "identity");
        if (request.offset > 0) {
            connection.setRequestProperty("Range", "bytes=" + request.offset + "-");
        }
        boolean opened = false;
        try {
            int status = connection.getResponseCode();
            long startOffset;
            long totalLength;
            if (status == HttpURLConnection.HTTP_PARTIAL && request.offset > 0) {
                Matcher range = CONTENT_RANGE.matcher(
                        String.valueOf(connection.getHeaderField("Content-Range")));
                if (!range.find() || parseRangeValue(range.group(1), request) != request.offset) {
                    throw new IOException("Server returned a mismatched Content-Range for "
                            + request.url);
                }
                startOffset = request.offset;
                totalLength = "*".equals(range.group(3))
                        ? -1L : parseRangeValue(range.group(3), request);
            } else if (status == HttpURLConnection.HTTP_OK) {
                startOffset = 0L;
                totalLength = contentLength(connection);
            } else {
                throw new HttpStatusException(status, request.url);
            }
            String encoding = connection.getContentEncoding();
            if (encoding != null && !"identity".equals(encoding.toLowerCase(Locale.ROOT))) {
                throw new IOException("Unsupported Content-Encoding " + encoding + " for "
                        + request.url);
            }
            Response response = new Response(
                    connection.getInputStream(), startOffset, totalLength,
                    connection::disconnect);
            opened = true;
            return response;
        } finally {
            if (!opened) connection.disconnect();
        }
    }

    /** getContentLengthLong() is API 24+; minSdk is 21. */
    private static long contentLength(HttpURLConnection connection) {
        String value = connection.getHeaderField("Content-Length");
        if (value == null) return -1L;
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return -1L;
        }
    }

    private static long parseRangeValue(String value, Request request) throws IOException {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException error) {
            throw new IOException("Server returned an invalid Content-Range for " + request.url,
                    error);
        }
    }
}
