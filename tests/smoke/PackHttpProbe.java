package crosis47.minecraft.papermcpackhoster;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

public final class PackHttpProbe {
    private static final InetSocketAddress LOOPBACK = new InetSocketAddress("127.0.0.1", 0);
    private static final PackDownloadUrls URLS = new PackDownloadUrls(31651, "https://[::1]/cdn/Pack_assets~/");
    private static final Duration TEST_TIMEOUT = Duration.ofSeconds(15);

    public static void main(String[] args) throws Exception {
        var snapshot = Path.of(args[0]);
        var pack = pack(snapshot);
        if (args.length > 1) {
            checkJdkLimits(pack);
            return;
        }
        checkUrls(pack);
        checkAdmission(pack);
        checkDisconnectAndDeadline(pack);
        checkShutdownAndRebind(pack);
    }

    private static PackCatalog.HostedPack pack(Path path) throws IOException {
        return new PackCatalog.HostedPack(new UUID(0, 1), "a".repeat(40), path, path, Files.size(path));
    }

    private static void checkUrls(PackCatalog.HostedPack pack) {
        var virtualHost = InetSocketAddress.createUnresolved("join.example.test", 25565);
        var advertised = URLS.downloadUrl(URLS.baseUrl(virtualHost), pack.downloadPath());
        require(advertised.toString().equals("https://[::1]/cdn/Pack_assets~/packs/" + pack.downloadPath()),
                "wrong raw HTTPS override URL: " + advertised);
        var inferred = new PackDownloadUrls(31651, "");
        require(inferred.downloadUrl(inferred.baseUrl(virtualHost), pack.downloadPath()).toString()
                .equals("http://join.example.test:31651/packs/" + pack.downloadPath()), "virtual host was not used");
        require(inferred.baseUrl(InetSocketAddress.createUnresolved("::1", 25565)).toString()
                .equals("http://[::1]:31651"), "inferred IPv6 URL");
        var explicit = new PackDownloadUrls(31651, "http://[::1]:8080/");
        require(explicit.downloadUrl(explicit.baseUrl(null), pack.downloadPath()).toString()
                .equals("http://[::1]:8080/packs/" + pack.downloadPath()), "explicit IPv6 port");
        for (var invalid : List.of("https://example.test:70000", "https://example.test:0", "https://example.test:",
                "https://example.test/cdn%2Fpacks", "https://example.test/cdn%20packs",
                "https://example.test/cdn/../packs", "https://example.test/cdn//packs")) {
            try {
                new PackDownloadUrls(31651, invalid);
                throw new AssertionError("accepted invalid public-url " + invalid);
            } catch (IllegalArgumentException expected) {
                // Validation runs before Paper creates snapshots or binds the listener.
            }
        }
        System.out.println("PASS advertised raw URL, IPv6, virtual host, explicit ports and prefix rejection");
    }

    private static void checkAdmission(PackCatalog.HostedPack pack) throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var server = start(LOOPBACK, pack, 3, 2, TEST_TIMEOUT, (snapshot, output) -> {
            entered.countDown();
            try {
                await(release, "let admitted GETs proceed");
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            Files.copy(snapshot, output);
        });
        var url = localUrl(server, pack);
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            var first = client.sendAsync(request(url, "GET"), HttpResponse.BodyHandlers.ofByteArray());
            var second = client.sendAsync(request(url, "GET"), HttpResponse.BodyHandlers.ofByteArray());
            try {
                await(entered, "both GETs admitted");
                var busy = response(client, url, "GET");
                require(busy.statusCode() == 503 && busy.body().length == 0
                        && header(busy, "Retry-After").equals("1") && header(busy, "Connection").equals("close"),
                        "overload must return an empty 503 and close the connection");
                var head = response(client, url, "HEAD");
                require(head.statusCode() == 200 && head.body().length == 0, "HEAD failed while GET slots were full");
                checkArchiveHeaders(head, pack);
                var method = response(client, url, "POST");
                require(method.statusCode() == 405 && header(method, "Allow").equals("GET, HEAD"), "wrong 405");
                require(response(client, URI.create(url + ".missing"), "GET").statusCode() == 404, "unknown route was served");
                require(response(client, URI.create(url.toString().replace("Pack_", "Pack%5F")), "GET")
                        .statusCode() == 404, "encoded alias matched the raw route");
            } finally {
                release.countDown();
            }
            for (var get : List.of(first, second)) {
                var result = get.get(5, SECONDS);
                require(result.statusCode() == 200 && Arrays.equals(result.body(), Files.readAllBytes(pack.snapshot())),
                        "concurrent GET returned wrong archive");
                checkArchiveHeaders(result, pack);
            }
        } finally {
            server.stop(() -> {});
        }
        System.out.println("PASS concurrent GET, empty 503, HEAD, 405, and exact raw-path 404");
    }

    private static void checkDisconnectAndDeadline(PackCatalog.HostedPack small) throws Exception {
        var path = small.snapshot().resolveSibling("large.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(path))) {
            zip.setLevel(0);
            zip.putNextEntry(new ZipEntry("fixture.bin"));
            zip.write(new byte[4 * 1024 * 1024]);
        }
        var large = pack(path);
        var copying = new CountDownLatch(1);
        var copyFailures = new CountDownLatch(2);
        var server = start(LOOPBACK, large, 1, 1, Duration.ofSeconds(2), (snapshot, output) -> {
            copying.countDown();
            try {
                Files.copy(snapshot, output);
            } catch (IOException e) {
                copyFailures.countDown();
                throw e;
            }
        });
        try (var early = connect(server, true)) {
            writeGet(early, route(large));
            await(copying, "large GET entered the writer");
            try (var excess = connect(server, false)) {
                writeGet(excess, route(large));
                expectClosed(excess, "exchange cap");
            }
            early.setSoLinger(true, 0);
        } catch (Exception | AssertionError e) {
            server.stop(() -> {});
            throw e;
        }
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            var url = localUrl(server, large);
            awaitHead(client, url);
            require(copyFailures.getCount() == 1, "early close did not interrupt the disk-to-socket copy");
            try (var stalled = connect(server, true)) {
                writeGet(stalled, route(large));
                // Keep the receive window small and leave it unread until the response write is interrupted.
                await(copyFailures, "stalled response hit the worker deadline");
                awaitHead(client, url);
            }
            var retry = response(client, url, "GET");
            require(retry.statusCode() == 200 && Arrays.equals(retry.body(), Files.readAllBytes(path)),
                    "GET retry after aborts did not return the complete archive");
        } finally {
            server.stop(() -> {});
            Files.delete(path);
        }
        System.out.println("PASS exchange cap, early disconnect, blocked-write deadline and GET retry");
    }

    private static void checkShutdownAndRebind(PackCatalog.HostedPack pack) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var cleaned = new CountDownLatch(1);
        var server = start(LOOPBACK, pack, 2, 1, TEST_TIMEOUT, (snapshot, output) -> {
            output.flush();
            entered.countDown();
            // Model a file operation that cannot return immediately on interruption.
            while (release.getCount() != 0) {
                try {
                    release.await();
                } catch (InterruptedException ignored) {
                }
            }
        });
        var bind = server.address();
        boolean stopped = false;
        try (var held = connect(server, false)) {
            writeGet(held, route(pack));
            await(entered, "held transfer started");
            var reader = new BufferedReader(new InputStreamReader(held.getInputStream(), US_ASCII));
            require(reader.readLine().startsWith("HTTP/1.1 200 "), "held transfer did not start its response");
            for (String line; (line = reader.readLine()) != null && !line.isEmpty(); ) {
                // Read only the response headers. The writer remains held.
            }
            var start = System.nanoTime();
            var synchronousCleanup = server.stop(cleaned::countDown);
            stopped = true;
            require(!synchronousCleanup, "cleanup ran before the held worker finished");
            require(System.nanoTime() - start < SECONDS.toNanos(4), "listener shutdown exceeded the worker wait");
            require(cleaned.getCount() == 1, "snapshots released while the worker was held");
            expectClosed(held, "shutdown of the held client socket");
        } finally {
            release.countDown();
            if (!stopped) {
                server.stop(() -> {});
            }
        }
        await(cleaned, "deferred snapshot cleanup");
        var reopened = start(bind, pack, 2, 1, TEST_TIMEOUT, Files::copy);
        try (var client = HttpClient.newHttpClient()) {
            require(response(client, localUrl(reopened, pack), "GET").statusCode() == 200, "restart failed");
        } finally {
            require(reopened.stop(() -> {}), "restart did not stop cleanly");
        }
        System.out.println("PASS bounded shutdown, deferred snapshot cleanup and same-port restart");
    }

    private static void checkJdkLimits(PackCatalog.HostedPack pack) throws Exception {
        var server = start(LOOPBACK, pack, 4, 2, TEST_TIMEOUT, Files::copy);
        var other = start(LOOPBACK, pack, 4, 2, TEST_TIMEOUT, Files::copy);
        try (var silent = connect(server, false); var partial = connect(server, false);
             var client = HttpClient.newHttpClient()) {
            partial.getOutputStream().write(("GET " + route(pack) + " HTTP/1.1\r\nHost: localhost\r\n").getBytes(US_ASCII));
            try (var excess = connect(server, false)) {
                writeGet(excess, route(pack));
                expectClosed(excess, "JDK accept cap");
            }
            require(response(client, localUrl(other, pack), "GET").statusCode() == 200, "JDK cap crossed listeners");
            expectClosed(partial, "JDK partial header deadline");
            silent.setSoTimeout(12_000); // Silent sockets are checked by the JDK's default 10-second idle sweep.
            expectClosed(silent, "JDK silent connection deadline");
            require(response(client, localUrl(server, pack), "GET").statusCode() == 200, "JDK did not release connections");
        } finally {
            server.stop(() -> {});
            other.stop(() -> {});
        }
        System.out.println("PASS Java 25 startup properties cap accepted sockets per listener and expire partial and silent requests");
    }

    private static PackHttpServer start(InetSocketAddress bind, PackCatalog.HostedPack pack,
                                        int exchanges, int downloads, Duration timeout, PackHttpServer.ArchiveWriter writer)
            throws IOException {
        var server = new PackHttpServer(bind, exchanges, downloads, timeout, writer);
        server.start(URLS.prefix(), Map.of(route(pack), pack)::get);
        return server;
    }

    private static URI localUrl(PackHttpServer server, PackCatalog.HostedPack pack) {
        return URI.create("http://127.0.0.1:" + server.address().getPort() + route(pack));
    }

    private static String route(PackCatalog.HostedPack pack) {
        return URLS.prefix() + pack.downloadPath();
    }

    private static Socket connect(PackHttpServer server, boolean smallWindow) throws IOException {
        var socket = new Socket();
        if (smallWindow) {
            socket.setReceiveBufferSize(1024);
        }
        socket.connect(server.address(), 2_000);
        socket.setSoTimeout(5_000);
        return socket;
    }

    private static void writeGet(Socket socket, String route) throws IOException {
        try {
            socket.getOutputStream().write(("GET " + route + " HTTP/1.1\r\nHost: localhost\r\n\r\n").getBytes(US_ASCII));
        } catch (SocketException e) {
            // A socket rejected on accept can already be reset by the time the client writes.
        }
    }

    private static void expectClosed(Socket socket, String message) throws IOException {
        try {
            require(socket.getInputStream().read() == -1, message + " returned unexpected response data");
        } catch (SocketException expected) {
            // The peer can close with either EOF or a reset.
        }
    }

    private static void awaitHead(HttpClient client, URI url) throws Exception {
        var until = System.nanoTime() + SECONDS.toNanos(1);
        do {
            try {
                require(response(client, url, "HEAD").statusCode() == 200, "HEAD after abort");
                return;
            } catch (IOException e) {
                if (System.nanoTime() >= until) {
                    throw e;
                }
                Thread.sleep(20);
            }
        } while (true);
    }

    private static void checkArchiveHeaders(HttpResponse<?> response, PackCatalog.HostedPack pack) {
        require(header(response, "Content-Length").equals(Long.toString(pack.length())), "wrong Content-Length");
        require(header(response, "Content-Type").equals("application/zip"), "wrong Content-Type");
        require(header(response, "Cache-Control").equals("public, max-age=31536000, immutable"), "wrong Cache-Control");
    }

    private static HttpRequest request(URI url, String method) {
        return HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(4))
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
    }

    private static HttpResponse<byte[]> response(HttpClient client, URI url, String method)
            throws IOException, InterruptedException {
        return client.send(request(url, method), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse("");
    }

    private static void await(CountDownLatch latch, String action) throws InterruptedException {
        require(latch.await(5, SECONDS), "timed out waiting for " + action);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
