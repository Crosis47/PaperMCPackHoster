package crosis47.minecraft.papermcpackhoster;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

final class PackHttpServer {
    private static final int MAX_DOWNLOADS = 16;
    private static final int MAX_EXCHANGES = 20;
    private static final int ACCEPT_BACKLOG = 32;
    private static final Duration EXCHANGE_TIMEOUT = Duration.ofMinutes(2);

    private final HttpServer server;
    private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("Pack host deadlines").factory());
    private final Semaphore exchangeSlots;
    private final Semaphore downloadSlots;
    private final Duration exchangeTimeout;
    private final ArchiveWriter archiveWriter;

    PackHttpServer(InetSocketAddress bind) throws IOException {
        this(bind, MAX_EXCHANGES, MAX_DOWNLOADS, EXCHANGE_TIMEOUT, Files::copy);
    }

    PackHttpServer(InetSocketAddress bind, int maxExchanges, int maxDownloads, Duration exchangeTimeout,
                   ArchiveWriter archiveWriter) throws IOException {
        server = HttpServer.create(bind, ACCEPT_BACKLOG);
        this.exchangeSlots = new Semaphore(maxExchanges);
        this.downloadSlots = new Semaphore(maxDownloads);
        this.exchangeTimeout = exchangeTimeout;
        this.archiveWriter = archiveWriter;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    void start(String prefix, Function<String, PackCatalog.HostedPack> route) {
        server.setExecutor(this::dispatch);
        server.createContext(prefix, exchange -> serve(exchange, route));
        server.start();
    }

    InetSocketAddress address() {
        return server.getAddress();
    }

    private void dispatch(Runnable exchange) {
        if (!exchangeSlots.tryAcquire()) {
            // The JDK catches executor rejection and closes the socket. At this point it has no parsed request.
            throw new RejectedExecutionException("Pack HTTP listener is busy");
        }
        try {
            requests.execute(() -> {
                try {
                    // One cancellable timer per admitted exchange, including header parsing. Each task has
                    // its own virtual thread, so a racing interrupt cannot affect a subsequent exchange.
                    var worker = Thread.currentThread();
                    var deadline = deadlines.schedule(worker::interrupt, exchangeTimeout.toMillis(), TimeUnit.MILLISECONDS);
                    try {
                        exchange.run();
                    } finally {
                        deadline.cancel(false);
                    }
                } finally {
                    exchangeSlots.release();
                }
            });
        } catch (RejectedExecutionException e) {
            exchangeSlots.release();
            throw e;
        }
    }

    private void serve(HttpExchange exchange, Function<String, PackCatalog.HostedPack> route) throws IOException {
        boolean downloading = false;
        try (exchange) {
            var pack = route.apply(exchange.getRequestURI().getRawPath());
            if (pack == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            var method = exchange.getRequestMethod();
            var headers = exchange.getResponseHeaders();
            if (!method.equals("GET") && !method.equals("HEAD")) {
                headers.set("Allow", "GET, HEAD");
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            if (method.equals("GET")) {
                downloading = downloadSlots.tryAcquire();
                if (!downloading) {
                    headers.set("Retry-After", "1");
                    headers.set("Connection", "close");
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
            }
            headers.set("Content-Type", "application/zip");
            headers.set("Cache-Control", "public, max-age=31536000, immutable");
            if (downloading) {
                exchange.sendResponseHeaders(200, pack.length());
                archiveWriter.write(pack.snapshot(), exchange.getResponseBody());
            } else {
                headers.set("Content-Length", Long.toString(pack.length()));
                exchange.sendResponseHeaders(200, -1);
            }
        } finally {
            if (downloading) {
                downloadSlots.release();
            }
        }
    }

    boolean stop(Runnable releaseSnapshots) {
        server.stop(0);
        requests.shutdownNow();
        deadlines.shutdownNow();
        try {
            if (requests.awaitTermination(2, TimeUnit.SECONDS)) {
                releaseSnapshots.run();
                return true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // A filesystem operation can outlive socket shutdown. Keep the snapshots until that worker exits.
        Thread.ofVirtual().name("Pack host snapshot cleanup").start(() -> {
            requests.close();
            releaseSnapshots.run();
        });
        return false;
    }

    @FunctionalInterface
    interface ArchiveWriter {
        void write(Path snapshot, OutputStream response) throws IOException;
    }
}
