package com.dev.nbl.render;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/*
 * Minimal HTTP server serving generated packs from the packs directory.
 */
public final class PackServer {
    private static final Pattern SAFE_NAME = Pattern.compile("[a-z0-9_-]+\\.zip");

    private final HttpServer server;
    private final ExecutorService executor;
    private final Path packDir;

    public PackServer(String bind, int port, Path packDir) throws IOException {
        this.packDir = packDir;
        this.server = HttpServer.create(new InetSocketAddress(bind, port), 32);
        this.executor = Executors.newFixedThreadPool(4, Thread.ofPlatform().name("nbl-pack-http-", 0).daemon().factory());

        server.createContext("/packs/", this::handle);
        server.setExecutor(executor);
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String name = exchange.getRequestURI().getPath().substring("/packs/".length());
            Path file = packDir.resolve(name);

            if (!SAFE_NAME.matcher(name).matches() || !Files.isRegularFile(file)) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }

            exchange.getResponseHeaders().set("Content-Type", "application/zip");
            exchange.sendResponseHeaders(200, Files.size(file));

            try (OutputStream out = exchange.getResponseBody()) {
                Files.copy(file, out);
            }
        }
    }

    public void stop() {
        server.stop(0);
        executor.shutdownNow();
    }
}
