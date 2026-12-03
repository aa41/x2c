package dev.x2c.fixture.consumer;

import android.content.res.AssetManager;
import dev.x2c.plugin.loader.PluginDownloader;
import java.io.IOException;
import java.io.InputStream;

/**
 * Fixture transport standing in for a CDN: payload URLs use {@code asset:///<path>}.
 *
 * <p>Demonstrates the replaceable {@link PluginDownloader} SPI. Production hosts keep the default
 * HTTPS downloader or plug in their own client; signature, digest, quota and retry policy stay in the
 * repository either way.</p>
 */
final class AssetPluginDownloader implements PluginDownloader {
    static final String SCHEME = "asset:///";
    private final AssetManager assets;

    AssetPluginDownloader(AssetManager assets) {
        this.assets = assets;
    }

    @Override public Response open(Request request) throws IOException {
        if (!request.url.startsWith(SCHEME)) {
            throw new IOException("Fixture downloader only serves " + SCHEME + " URLs: " + request.url);
        }
        InputStream input = assets.open(request.url.substring(SCHEME.length()));
        long skipped = 0L;
        while (skipped < request.offset) {
            long step = input.skip(request.offset - skipped);
            if (step <= 0) break;
            skipped += step;
        }
        if (skipped != request.offset) {
            input.close();
            // Restart from the beginning, like an HTTP server that ignores Range.
            return new Response(assets.open(request.url.substring(SCHEME.length())), 0L, -1L, null);
        }
        return new Response(input, request.offset, -1L, null);
    }
}
