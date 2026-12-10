package crosis47.minecraft.papermcpackhoster;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.bukkit.plugin.Plugin;

final class PackCatalog implements AutoCloseable {
    private static final LocalDateTime PACK_ENTRY_TIME = LocalDateTime.of(2000, 1, 1, 0, 0);
    private static final long MAX_DOWNLOAD_BYTES = 250L * 1024 * 1024;
    private static final int MAX_METADATA_BYTES = 1024 * 1024;
    private static final int MAX_REMOTE_URLS = 8;
    private static final int MAX_DEMAND_JOBS = 2;
    private static final int MAX_DEMAND_MIRRORS = 16;
    private static final long MAX_DEMAND_BYTES = 64L * 1024 * 1024;
    static final long DEMAND_TIMEOUT_MS = 2000;
    private static final Duration IMPORT_BUDGET = Duration.ofSeconds(12);
    private static final Duration HEADER_TIMEOUT = Duration.ofSeconds(4);
    private final Path snapshots;
    private final Logger logger;
    private final String prefix;
    private final boolean onDemand;
    private final Set<URI> demandUrls;
    private final Set<URI> pinnedDemandUrls = new HashSet<>();
    private final Set<Thread> importers = new HashSet<>();
    private final Map<MirrorKey, CompletableFuture<Void>> demandJobs = new HashMap<>();
    private final LinkedHashMap<MirrorKey, Long> recentFailures = new LinkedHashMap<>();
    private Set<URI> startupUrls = Set.of();
    private int demandMirrors;
    private volatile HostedIndex index = new HostedIndex(Map.of(), Map.of(), Map.of());
    private volatile boolean stopping;
    private boolean closeRequested;

    PackCatalog(Logger logger, String prefix, boolean onDemand, List<String> demandUrls) throws IOException {
        this.logger = logger;
        this.prefix = prefix;
        this.onDemand = onDemand;
        var trusted = new HashSet<URI>();
        for (var value : demandUrls) {
            var url = packUrl(value);
            if (url != null && url.getRawQuery() == null && value.length() <= 8192) {
                trusted.add(url);
            } else {
                logger.warning("Ignoring an on-demand-url-only-packs entry without a direct HTTP(S) URL free of queries.");
            }
        }
        this.demandUrls = Set.copyOf(trusted);
        snapshots = Files.createTempDirectory("papermc-pack-hoster-");
    }

    void publishLocal(List<HostedPack> packs, List<HostedPack> stack) {
        var routes = new LinkedHashMap<String, HostedPack>();
        packs.forEach(pack -> routes.put(prefix + pack.downloadPath(), pack));
        var hashes = new LinkedHashMap<String, HostedPack>();
        stack.forEach(pack -> hashes.put(pack.sha1(), pack));
        index = new HostedIndex(Map.copyOf(routes), Map.copyOf(hashes), Map.of());
    }

    HostedPack route(String rawPath) {
        return index.routes().get(rawPath);
    }

    HostedPack match(String originalUrl, String hash) {
        if (stopping) {
            return null;
        }
        if (!hash.isEmpty()) {
            if (!demandUrls.isEmpty() && originalUrl.length() <= 8192) {
                var url = packUrl(originalUrl);
                if (url != null && demandUrls.contains(url)) {
                    rememberPinnedUrl(url);
                }
            }
            return index.hashes().get(hash);
        }
        var current = index;
        if (!current.urls().isEmpty()) {
            var url = packUrl(originalUrl);
            if (url != null) {
                return current.urls().get(url);
            }
        }
        return null;
    }

    private synchronized void rememberPinnedUrl(URI url) {
        if (startupUrls.contains(url) || !pinnedDemandUrls.add(url) || !index.urls().containsKey(url)) {
            return;
        }
        // Revoke the URL-only answer while leaving its immutable download route and hash intact.
        var urls = new LinkedHashMap<>(index.urls());
        urls.remove(url);
        index = new HostedIndex(index.routes(), index.hashes(), Map.copyOf(urls));
    }

    List<HostedPack> discover(Plugin host) {
        var packs = new ArrayList<HostedPack>();
        var retained = new HashMap<String, List<Path>>();
        for (var candidate : sources(host)) {
            var source = candidate.path();
            try {
                var content = candidate.content();
                boolean javaCandidate = candidate.folder()
                        ? isPackFile(content.resolve("pack.mcmeta"))
                        : candidate.hasExtension(".zip") && hasJavaMetadata(content);
                if (javaCandidate) {
                    packs.add(capture(candidate, retained));
                    logger.info("Discovered " + candidate.label() + ".");
                }
            } catch (ZipException | JsonParseException e) {
                logger.warning("Rejected Java pack " + source + " (" + e.getMessage() + ").");
            } catch (IOException e) {
                logger.warning("Could not read Java pack " + source + " (" + e.getMessage() + ").");
            }
        }
        return List.copyOf(packs);
    }

    Map<URI, String> remoteUrls(String serverUrl, String serverHash, List<String> configuredUrls) {
        var urls = new LinkedHashMap<URI, String>();
        if (serverUrl != null) {
            var url = packUrl(serverUrl);
            if (url != null) {
                urls.put(url, serverHash == null ? "" : serverHash.toLowerCase(Locale.ROOT));
            }
        }
        for (var configuredUrl : configuredUrls) {
            var url = packUrl(configuredUrl);
            if (url == null) {
                logger.warning("Ignoring a remote-packs entry without a valid HTTP(S) URL.");
            } else {
                if (urls.size() == MAX_REMOTE_URLS && !urls.containsKey(url)) {
                    logger.warning("Java mirrors are limited to the first " + MAX_REMOTE_URLS + " distinct URLs.");
                    break;
                }
                urls.putIfAbsent(url, "");
            }
        }
        return Collections.unmodifiableMap(urls);
    }

    synchronized void startImports(Map<URI, String> urls) {
        startupUrls = Set.copyOf(urls.keySet());
        if (!stopping && !urls.isEmpty()) {
            startWorker("Java pack mirrors", () -> importPacks(urls));
        }
    }

    synchronized CompletableFuture<Void> mirrorOnDemand(String originalUrl, String originalHash) {
        if (!onDemand || stopping || originalUrl.length() > 8192) {
            return null;
        }
        var hash = originalHash.toLowerCase(Locale.ROOT);
        if ((!hash.isEmpty() && !hash.matches("[0-9a-f]{40}")) || match(originalUrl, hash) != null) {
            return null;
        }
        var url = packUrl(originalUrl);
        if (url == null || startupUrls.contains(url)
                || (hash.isEmpty() && (!demandUrls.contains(url) || pinnedDemandUrls.contains(url)))) {
            return null;
        }
        var key = new MirrorKey(url, hash);
        var current = demandJobs.get(key);
        if (current != null) {
            return current;
        }
        var failure = recentFailures.get(key);
        if ((failure != null && !expired(failure)) || demandJobs.size() == MAX_DEMAND_JOBS
                || demandMirrors + demandJobs.size() >= MAX_DEMAND_MIRRORS) {
            return null;
        }
        var done = new CompletableFuture<Void>();
        demandJobs.put(key, done);
        startWorker("On-demand Java pack mirror", () -> runDemandMirror(key, done));
        return done;
    }

    private void startWorker(String name, Runnable action) {
        var worker = Thread.ofVirtual().name(name).unstarted(() -> {
            try {
                action.run();
            } finally {
                finishImports();
            }
        });
        importers.add(worker);
        worker.start();
    }

    private void runDemandMirror(MirrorKey key, CompletableFuture<Void> result) {
        var done = new CountDownLatch(1);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(DEMAND_TIMEOUT_MS);
        boolean published = false;
        try {
            interruptAtDeadline(done, deadline);
            var client = mirrorClient();
            try {
                published = importPack(client, key.url(), key.hash(), deadline, true);
            } finally {
                client.shutdownNow();
            }
        } finally {
            done.countDown();
            synchronized (this) {
                demandJobs.remove(key);
                if (published) {
                    demandMirrors++;
                } else if (!stopping) {
                    if (recentFailures.size() >= 32) {
                        recentFailures.pollFirstEntry();
                    }
                    recentFailures.put(key, System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
                }
            }
            result.complete(null);
        }
    }

    private static HttpClient mirrorClient() {
        return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    private static void interruptAtDeadline(CountDownLatch done, long deadline) {
        var worker = Thread.currentThread();
        Thread.ofVirtual().name("Java pack mirror deadline").start(() -> {
            try {
                if (!done.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                    worker.interrupt();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void importPacks(Map<URI, String> urls) {
        var done = new CountDownLatch(1);
        var worker = Thread.currentThread();
        long deadline = System.nanoTime() + IMPORT_BUDGET.toNanos();
        try {
            if (worker.isInterrupted()) {
                return;
            }
            interruptAtDeadline(done, deadline);
            var client = mirrorClient();
            try {
                for (var entry : urls.entrySet()) {
                    if (worker.isInterrupted() || expired(deadline)) {
                        break;
                    }
                    importPack(client, entry.getKey(), entry.getValue(), deadline, false);
                }
            } finally {
                client.shutdownNow();
            }
            if (expired(deadline)) {
                logger.warning("Java mirror startup budget expired. Unresolved offers will use their original URLs.");
            }
        } catch (RuntimeException e) {
            logger.warning("Could not run Java mirror initialization (" + e.getClass().getSimpleName() + ").");
        } finally {
            done.countDown();
        }
    }

    private boolean importPack(HttpClient client, URI url, String hash, long deadline, boolean demand) {
        HostedPack downloaded = null;
        try {
            if (index.hashes().containsKey(hash)) {
                // A known pin can use the existing route without making any claim about the URL.
                return false;
            }
            downloaded = download(client, url, hash, deadline, demand);
            var canonical = publishMirror(hash.isEmpty() ? url : null, downloaded, deadline, demand);
            if (canonical != null) {
                if (canonical == downloaded) {
                    downloaded = null; // The listener now owns this snapshot until shutdown.
                }
                logger.info("Mirroring Java pack from " + url.getHost() + ".");
                return true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            if (!Thread.currentThread().isInterrupted() && !expired(deadline)) {
                logger.warning("Could not mirror Java pack from " + url.getHost() + " ("
                        + e.getClass().getSimpleName() + "). Unresolved offers will use the original URL.");
            }
        } finally {
            if (downloaded != null) {
                try {
                    Files.deleteIfExists(downloaded.snapshot());
                } catch (IOException e) {
                    logger.log(Level.WARNING, "Could not remove an unused mirror snapshot.", e);
                }
            }
        }
        return false;
    }

    private HostedPack publishMirror(URI url, HostedPack pack, long deadline, boolean demand) throws IOException {
        var compared = pack;
        while (true) {
            HostedPack canonical;
            synchronized (this) {
                if (mirrorCancelled(deadline) || (demand && url != null && pinnedDemandUrls.contains(url))) {
                    return null;
                }
                var current = index;
                canonical = current.hashes().getOrDefault(pack.sha1(), pack);
                if (canonical == compared) {
                    var routes = current.routes();
                    var hashes = current.hashes();
                    var urls = current.urls();
                    if (canonical == pack) {
                        var newRoutes = new LinkedHashMap<>(routes);
                        newRoutes.put(prefix + pack.downloadPath(), pack);
                        routes = Map.copyOf(newRoutes);
                        var newHashes = new LinkedHashMap<>(hashes);
                        newHashes.put(pack.sha1(), pack);
                        hashes = Map.copyOf(newHashes);
                    }
                    if (url != null && !urls.containsKey(url)) {
                        var newUrls = new LinkedHashMap<>(urls);
                        newUrls.put(url, canonical);
                        urls = Map.copyOf(newUrls);
                    }
                    if (mirrorCancelled(deadline)) {
                        return null;
                    }
                    index = new HostedIndex(routes, hashes, urls);
                    return canonical;
                }
            }
            // A worker may have installed this hash while we downloaded. Compare outside the lock.
            if (Files.mismatch(canonical.snapshot(), pack.snapshot()) != -1) {
                throw new IOException("A hosted archive with the same SHA-1 contains different bytes.");
            }
            compared = canonical;
        }
    }

    private boolean mirrorCancelled(long deadline) {
        return stopping || Thread.currentThread().isInterrupted() || expired(deadline);
    }

    private static boolean expired(long deadline) {
        return System.nanoTime() - deadline >= 0;
    }

    static URI packUrl(String value) {
        try {
            var uri = URI.create(value.strip());
            if (("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null && uri.getRawFragment() == null) {
                return uri;
            }
        } catch (IllegalArgumentException ignored) {
            // Only direct HTTP(S) URLs can identify an imported pack.
        }
        return null;
    }

    private HostedPack download(HttpClient client, URI url, String expectedHash, long deadline, boolean demand)
            throws IOException, InterruptedException {
        var snapshot = Files.createTempFile(snapshots, "remote-", ".zip");
        var fingerprint = sha1();
        boolean captured = false;
        try {
            copyDownload(client, url, snapshot, fingerprint, deadline, demand ? MAX_DEMAND_BYTES : MAX_DOWNLOAD_BYTES,
                    demand && expectedHash.isEmpty());
            var hash = HexFormat.of().formatHex(fingerprint.digest());
            if ((!expectedHash.isEmpty() && !hash.equals(expectedHash)) || !isJavaPack(snapshot)) {
                throw new IOException("The pack hash or metadata did not match.");
            }
            var key = PaperMCPackHoster.LEGACY_NAME + ":url:" + url.toASCIIString();
            var id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
            var pack = new HostedPack(id, hash, null, snapshot, Files.size(snapshot));
            captured = true;
            return pack;
        } finally {
            if (!captured) {
                Files.deleteIfExists(snapshot);
            }
        }
    }

    private static void copyDownload(HttpClient client, URI url, Path snapshot, MessageDigest fingerprint,
                                     long deadline, long maxBytes, boolean urlOnlyDemand)
            throws IOException, InterruptedException {
        long started = System.nanoTime();
        long timeout = Math.min(HEADER_TIMEOUT.toNanos(), deadline - started);
        if (timeout <= 0) {
            throw new IOException("The Java mirror startup budget expired.");
        }
        var request = HttpRequest.newBuilder(url).header("Accept-Encoding", "identity").build();
        // Asynchronous dispatch keeps the worker's wait bounded even during address resolution.
        var pending = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
        HttpResponse<InputStream> response;
        try {
            response = pending.get(Math.max(0, started + timeout - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException | TimeoutException e) {
            if (!pending.cancel(true)) {
                // Headers can arrive concurrently with cancellation. Close any unclaimed response body.
                pending.thenAccept(unclaimed -> {
                    try {
                        unclaimed.body().close();
                    } catch (IOException ignored) {
                        // The response is being discarded.
                    }
                });
            }
            if (e instanceof InterruptedException interrupted) {
                throw interrupted;
            }
            throw new HttpTimeoutException("Timed out waiting for mirror response headers.");
        } catch (ExecutionException e) {
            throw new IOException("Could not receive mirror response headers.", e.getCause());
        }
        // Java 25's streaming body closes its subscription when a blocked read is interrupted.
        try (var input = response.body()) {
            if (response.statusCode() != 200
                    || response.headers().firstValueAsLong("Content-Length").orElse(-1) > maxBytes
                    || (urlOnlyDemand && variesByRequest(response))) {
                throw new IOException("The pack URL did not return an acceptable download.");
            }
            try (var output = new DigestOutputStream(Files.newOutputStream(snapshot), fingerprint)) {
                var buffer = new byte[64 * 1024];
                long remaining = maxBytes;
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    remaining -= count;
                    if (remaining < 0 || Thread.currentThread().isInterrupted() || expired(deadline)) {
                        throw new IOException("The pack download exceeded its size or time limit.");
                    }
                    output.write(buffer, 0, count);
                }
            }
        }
    }

    private static boolean variesByRequest(HttpResponse<?> response) {
        var headers = response.headers();
        if (headers.firstValue("Vary").isPresent() || headers.firstValue("Set-Cookie").isPresent()) {
            return true;
        }
        return headers.allValues("Cache-Control").stream().flatMap(value -> Arrays.stream(value.split(",")))
                .map(directive -> directive.split("=", 2)[0].strip().toLowerCase(Locale.ROOT))
                .anyMatch(directive -> directive.equals("private") || directive.equals("no-store")
                        || directive.equals("no-cache"));
    }

    static List<PackSource> sources(Plugin host) {
        var sources = new ArrayList<PackSource>();
        var plugins = host.getServer().getPluginManager().getPlugins();
        Arrays.sort(plugins, Comparator.comparing(Plugin::getName, String.CASE_INSENSITIVE_ORDER));
        for (var plugin : plugins) {
            if (plugin != host && plugin.isEnabled()) {
                collect(plugin, "resource-packs", false, sources, host.getLogger());
            }
        }
        collect(host, "packs", true, sources, host.getLogger());
        return sources;
    }

    private static void collect(Plugin plugin, String name, boolean localPack, List<PackSource> sources,
                                Logger logger) {
        var data = plugin.getDataFolder().toPath();
        var sourceRoot = data.resolve(name);
        try {
            Path resolvedData;
            try {
                resolvedData = data.toRealPath();
            } catch (NoSuchFileException e) {
                if (Files.exists(data, LinkOption.NOFOLLOW_LINKS)) {
                    throw e;
                }
                if (!localPack) {
                    return;
                }
                resolvedData = Files.createDirectories(data).toRealPath();
            }
            var directory = resolvedData.resolve(name);
            var attributes = packAttributes(directory);
            if (attributes == null && !Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
                if (!localPack) {
                    return;
                }
                Files.createDirectory(directory);
            } else if (attributes == null || !attributes.isDirectory()) {
                logger.warning("Ignoring resource pack directory " + sourceRoot + " (expected a direct directory).");
                return;
            }
            for (var content : list(directory).stream().sorted().toList()) {
                var source = sourceRoot.resolve(content.getFileName());
                try {
                    var entry = directAttributes(content);
                    if (entry != null) {
                        sources.add(new PackSource(plugin.getName(), source, content, localPack, entry.isDirectory()));
                    }
                } catch (IOException e) {
                    logger.warning("Could not inspect pack source " + source + " (" + e.getMessage() + ").");
                }
            }
        } catch (IOException e) {
            logger.warning("Could not inspect resource packs in " + sourceRoot + " (" + e.getMessage() + ").");
        }
    }

    private HostedPack capture(PackSource candidate, Map<String, List<Path>> retained) throws IOException {
        var source = candidate.path();
        var fingerprint = sha1();
        // Keep pack IDs stable across the host plugin rename.
        var namespace = PaperMCPackHoster.LEGACY_NAME;
        var key = namespace + ":" + (candidate.localPack() ? namespace : candidate.owner()) + "/" + source.getFileName();
        var id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        var snapshot = Files.createTempFile(snapshots, "pack-", ".zip");
        boolean captured = false;
        try {
            try (var output = new DigestOutputStream(Files.newOutputStream(snapshot), fingerprint)) {
                if (candidate.folder()) {
                    zipFolder(candidate.content(), output);
                } else {
                    copyPackFile(candidate.content(), output);
                }
            }
            if (!isJavaPack(snapshot)) {
                throw new JsonParseException("snapshot has no root pack.mcmeta");
            }
            var hash = HexFormat.of().formatHex(fingerprint.digest());
            var length = Files.size(snapshot);
            var matches = retained.computeIfAbsent(hash, ignored -> new ArrayList<>());
            for (var existing : matches) {
                if (Files.mismatch(existing, snapshot) == -1) {
                    return new HostedPack(id, hash, source.toAbsolutePath().normalize(), existing, length);
                }
            }
            matches.add(snapshot);
            captured = true;
            return new HostedPack(id, hash, source.toAbsolutePath().normalize(), snapshot, length);
        } finally {
            if (!captured) {
                try {
                    Files.deleteIfExists(snapshot);
                } catch (IOException e) {
                    logger.log(Level.WARNING, "Could not remove the unused snapshot for " + candidate.label() + ".", e);
                }
            }
        }
    }

    private static boolean hasJavaMetadata(Path file) throws IOException {
        requirePackFile(file);
        try (var zip = new ZipFile(file.toFile())) {
            return javaMetadata(zip) != null;
        }
    }

    private static ZipEntry javaMetadata(ZipFile zip) {
        var metadata = zip.getEntry("pack.mcmeta");
        return metadata == null || metadata.isDirectory() ? null : metadata;
    }

    private static boolean isJavaPack(Path file) throws IOException {
        try (var zip = new ZipFile(file.toFile())) {
            var metadata = javaMetadata(zip);
            if (metadata == null) {
                return false;
            }
            try (var input = zip.getInputStream(metadata)) {
                var content = input.readNBytes(MAX_METADATA_BYTES + 1);
                if (content.length > MAX_METADATA_BYTES
                        || !(JsonParser.parseString(new String(content, StandardCharsets.UTF_8)) instanceof JsonObject root)
                        || !(root.get("pack") instanceof JsonObject)) {
                    throw new JsonParseException("pack.mcmeta is too large or has no pack section");
                }
            }
            return true;
        }
    }

    // Finish and release the ZIP writer while leaving the destination owned by its caller.
    static void zipFolder(Path root, OutputStream destination) throws IOException {
        var files = packTree(root).stream().filter(entry -> !entry.folder()).map(PackEntry::path).sorted().toList();
        try (var output = new ZipOutputStream(new FilterOutputStream(destination) {
            @Override
            public void write(byte[] bytes, int offset, int length) throws IOException {
                out.write(bytes, offset, length);
            }

            @Override
            public void close() {
                // The caller closes the destination.
            }
        })) {
            for (var file : files) {
                var name = root.relativize(file).toString().replace(root.getFileSystem().getSeparator(), "/");
                var entry = new ZipEntry(name);
                entry.setTimeLocal(PACK_ENTRY_TIME);
                output.putNextEntry(entry);
                copyPackFile(file, output);
                output.closeEntry();
            }
        }
    }

    static List<PackEntry> packTree(Path root) throws IOException {
        var attributes = directAttributes(root);
        if (attributes == null || !attributes.isDirectory()) {
            throw new IOException("Pack directory is no longer a direct directory: " + root);
        }
        var entries = new ArrayList<PackEntry>();
        entries.add(new PackEntry(root, true));
        for (int index = 0; index < entries.size(); index++) {
            var entry = entries.get(index);
            if (entry.folder()) {
                for (var child : list(entry.path())) {
                    var childAttributes = directAttributes(child);
                    if (childAttributes != null) {
                        entries.add(new PackEntry(child, childAttributes.isDirectory()));
                    }
                }
            }
        }
        return entries;
    }

    private static List<Path> list(Path directory) throws IOException {
        try (var entries = Files.list(directory)) {
            return entries.toList();
        } catch (UncheckedIOException e) {
            throw new IOException("Could not list " + directory, e);
        }
    }

    // Inspect each entry under an already-resolved data directory. The real-path check
    // also catches redirects that providers report as ordinary directories or files.
    private static BasicFileAttributes directAttributes(Path path) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if ((!attributes.isDirectory() && !attributes.isRegularFile()) || attributes.isSymbolicLink()
                || !path.equals(path.toRealPath())) {
            return null;
        }
        return attributes;
    }

    static BasicFileAttributes packAttributes(Path path) throws IOException {
        try {
            return directAttributes(path);
        } catch (NoSuchFileException e) {
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                throw e;
            }
            return null;
        }
    }

    static boolean isPackFile(Path path) throws IOException {
        var attributes = packAttributes(path);
        return attributes != null && attributes.isRegularFile();
    }

    static void requirePackFile(Path path) throws IOException {
        var attributes = directAttributes(path);
        if (attributes == null || !attributes.isRegularFile()) {
            throw new IOException("Expected a direct pack file: " + path);
        }
    }

    static void copyPackFile(Path source, OutputStream output) throws IOException {
        requirePackFile(source);
        try (var input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS)) {
            input.transferTo(output);
        }
    }

    private static MessageDigest sha1() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-1 is unavailable.", e);
        }
    }

    @Override
    public void close() throws IOException {
        List<Thread> workers;
        synchronized (this) {
            if (closeRequested) {
                return;
            }
            closeRequested = true;
            cancelImports();
            workers = List.copyOf(importers);
        }
        if (workers.isEmpty()) {
            deleteSnapshots(snapshots);
            return;
        }
        // HTTP has stopped. Give a cancelled importer time to remove the files before server exit.
        // If it is still unwinding a disk operation, it retains ownership of cleanup.
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            for (var worker : workers) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    break;
                }
                worker.join(Duration.ofNanos(remaining));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    synchronized void cancelImports() {
        if (!stopping) {
            stopping = true;
            importers.forEach(Thread::interrupt);
        }
    }

    private void finishImports() {
        synchronized (this) {
            importers.remove(Thread.currentThread());
            if (!closeRequested || !importers.isEmpty()) {
                return;
            }
        }
        try {
            deleteSnapshots(snapshots);
        } catch (IOException e) {
            logger.log(Level.WARNING, "Could not remove the temporary resource pack files.", e);
        }
    }

    static void deleteSnapshots(Path snapshots) throws IOException {
        deleteSnapshots(snapshots, Set.of());
    }

    static void deleteSnapshots(Path snapshots, Set<Path> inUse) throws IOException {
        var failures = new IOException("Could not fully clean temporary pack directory " + snapshots);
        try (var entries = Files.newDirectoryStream(snapshots)) {
            for (var file : entries) {
                if (!inUse.contains(file)) {
                    deleteSnapshotFile(file, failures);
                }
            }
        } catch (NoSuchFileException e) {
            return;
        } catch (DirectoryIteratorException e) {
            failures.addSuppressed(e.getCause());
        } catch (IOException e) {
            failures.addSuppressed(e);
        }
        if (inUse.isEmpty()) {
            deleteSnapshotFile(snapshots, failures);
        }
        if (failures.getSuppressed().length != 0) {
            throw failures;
        }
    }

    static void deleteSnapshotFiles(Path... files) throws IOException {
        var failures = new IOException("Could not remove temporary pack files");
        for (var file : files) {
            deleteSnapshotFile(file, failures);
        }
        if (failures.getSuppressed().length != 0) {
            throw failures;
        }
    }

    private static void deleteSnapshotFile(Path file, IOException failures) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            failures.addSuppressed(e);
        }
    }

    record PackEntry(Path path, boolean folder) {
    }

    record PackSource(String owner, Path path, Path content, boolean localPack, boolean folder) {
        boolean hasExtension(String extension) {
            return path.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(extension);
        }

        String label() {
            return owner + "/" + path.getFileName();
        }
    }

    record HostedPack(UUID id, String sha1, Path source, Path snapshot, long length) {
        String downloadPath() {
            return id + "/" + sha1 + ".zip";
        }
    }

    private record HostedIndex(Map<String, HostedPack> routes, Map<String, HostedPack> hashes,
                               Map<URI, HostedPack> urls) {
    }

    private record MirrorKey(URI url, String hash) {
    }
}
