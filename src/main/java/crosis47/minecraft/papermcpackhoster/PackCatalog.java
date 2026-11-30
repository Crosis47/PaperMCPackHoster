package crosis47.minecraft.papermcpackhoster;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.bukkit.packs.ResourcePack;
import org.bukkit.plugin.Plugin;

final class PackCatalog implements AutoCloseable {
    private static final LocalDateTime PACK_ENTRY_TIME = LocalDateTime.of(2000, 1, 1, 0, 0);
    private static final long MAX_DOWNLOAD_BYTES = 250L * 1024 * 1024;
    private static final int MAX_METADATA_BYTES = 1024 * 1024;
    private final Path snapshots;
    private final Logger logger;

    PackCatalog(Logger logger) throws IOException {
        this.logger = logger;
        snapshots = Files.createTempDirectory("papermc-pack-hoster-");
    }

    List<HostedPack> discover(Plugin host) throws IOException {
        var packs = new ArrayList<HostedPack>();
        for (var candidate : sources(host)) {
            var source = candidate.path();
            if (candidate.owner().equals("CustomMCMMOAnvils")
                    && source.getFileName().toString().equalsIgnoreCase("combined-java.zip")) {
                continue;
            }
            boolean javaCandidate = candidate.folder()
                    ? Files.isRegularFile(source.resolve("pack.mcmeta"), LinkOption.NOFOLLOW_LINKS)
                    : candidate.hasExtension(".zip");
            if (javaCandidate) {
                try {
                    capture(candidate, packs);
                } catch (IOException | JsonParseException e) {
                    logger.log(Level.WARNING, "Could not read Java pack " + source + ".", e);
                }
            }
        }
        return List.copyOf(packs);
    }

    Map<URI, HostedPack> importPacks(List<HostedPack> local, ResourcePack serverPack, List<String> configuredUrls) {
        var urls = new LinkedHashMap<URI, String>();
        if (serverPack != null) {
            var url = packUrl(serverPack.getUrl());
            if (url != null) {
                var hash = serverPack.getHash();
                urls.put(url, hash == null ? "" : hash.toLowerCase(Locale.ROOT));
            }
        }
        for (var configuredUrl : configuredUrls) {
            var url = packUrl(configuredUrl);
            if (url == null) {
                logger.warning("Ignoring a remote-packs entry without a valid HTTP(S) URL.");
            } else {
                urls.putIfAbsent(url, "");
            }
        }

        var byHash = new LinkedHashMap<String, HostedPack>();
        local.forEach(pack -> byHash.put(pack.sha1(), pack));
        var imports = new LinkedHashMap<URI, HostedPack>();
        for (var entry : urls.entrySet()) {
            var url = entry.getKey();
            var hash = entry.getValue();
            try {
                var pack = byHash.get(hash);
                if (pack == null) {
                    var downloaded = download(url, hash);
                    pack = byHash.putIfAbsent(downloaded.sha1(), downloaded);
                    if (pack == null) {
                        pack = downloaded;
                    } else {
                        Files.deleteIfExists(downloaded.snapshot());
                    }
                }
                imports.put(url, pack);
                logger.info("Mirroring Java pack from " + url.getHost() + ".");
            } catch (IOException | RuntimeException e) {
                logger.warning("Could not mirror Java pack from " + url.getHost() + " ("
                        + e.getClass().getSimpleName() + "). Its offers will use the original URL.");
            }
        }
        return Map.copyOf(imports);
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

    private HostedPack download(URI url, String expectedHash) throws IOException {
        var snapshot = Files.createTempFile(snapshots, "remote-", ".zip");
        var fingerprint = sha1();
        boolean captured = false;
        try {
            copyDownload(url, snapshot, fingerprint);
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

    private static void copyDownload(URI url, Path snapshot, MessageDigest fingerprint) throws IOException {
        var connection = (HttpURLConnection) url.toURL().openConnection();
        connection.setInstanceFollowRedirects(false);
        connection.setConnectTimeout(3_000);
        connection.setReadTimeout(5_000);
        connection.setRequestProperty("Accept-Encoding", "identity");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        try {
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK
                    || connection.getContentLengthLong() > MAX_DOWNLOAD_BYTES) {
                throw new IOException("The pack URL did not return an acceptable download.");
            }
            try (var input = connection.getInputStream();
                 var output = new DigestOutputStream(Files.newOutputStream(snapshot), fingerprint)) {
                var buffer = new byte[64 * 1024];
                long remaining = MAX_DOWNLOAD_BYTES;
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    remaining -= count;
                    if (remaining < 0 || System.nanoTime() - deadline >= 0) {
                        throw new IOException("The pack download exceeded its size or time limit.");
                    }
                    output.write(buffer, 0, count);
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    static List<PackSource> sources(Plugin host) throws IOException {
        var sources = new ArrayList<PackSource>();
        var plugins = host.getServer().getPluginManager().getPlugins();
        Arrays.sort(plugins, Comparator.comparing(Plugin::getName, String.CASE_INSENSITIVE_ORDER));
        for (var plugin : plugins) {
            if (plugin != host && plugin.isEnabled()) {
                var exports = plugin.getDataFolder().toPath().resolve("resource-packs");
                collect(plugin.getName(), exports, false, sources, host.getLogger());
            }
        }
        var userPacks = host.getDataFolder().toPath().resolve("packs");
        Files.createDirectories(userPacks);
        collect(host.getName(), userPacks, true, sources, host.getLogger());
        return sources;
    }

    private static void collect(String owner, Path directory, boolean localPack, List<PackSource> sources,
                                Logger logger) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var candidates = Files.list(directory)) {
            for (var source : candidates.sorted().toList()) {
                boolean folder = Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS);
                if (Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || folder) {
                    sources.add(new PackSource(owner, source, localPack, folder));
                }
            }
        } catch (IOException e) {
            logger.log(Level.WARNING, "Could not inspect resource packs in " + directory + ".", e);
        }
    }

    private void capture(PackSource candidate, List<HostedPack> packs) throws IOException {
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
                    zipFolder(source, output);
                } else {
                    Files.copy(source, output);
                }
            }
            if (!isJavaPack(snapshot)) {
                return;
            }
            var hash = HexFormat.of().formatHex(fingerprint.digest());
            packs.add(new HostedPack(id, hash, source.toAbsolutePath().normalize(), snapshot, Files.size(snapshot)));
            captured = true;
            logger.info("Discovered " + candidate.label() + ".");
        } finally {
            if (!captured) {
                Files.deleteIfExists(snapshot);
            }
        }
    }

    private static boolean isJavaPack(Path file) throws IOException {
        try (var zip = new ZipFile(file.toFile())) {
            var metadata = zip.getEntry("pack.mcmeta");
            if (metadata == null || metadata.isDirectory()) {
                return false;
            }
            try (var input = zip.getInputStream(metadata)) {
                var content = input.readNBytes(MAX_METADATA_BYTES + 1);
                if (content.length > MAX_METADATA_BYTES
                        || !(JsonParser.parseString(new String(content, StandardCharsets.UTF_8)) instanceof JsonObject root)
                        || !(root.get("pack") instanceof JsonObject)) {
                    throw new IOException("pack.mcmeta has no pack section.");
                }
            }
            return true;
        }
    }

    static void zipFolder(Path root, OutputStream destination) throws IOException {
        try (var output = new ZipOutputStream(destination); var files = Files.walk(root)) {
            for (var file : files.filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)).sorted().toList()) {
                var name = root.relativize(file).toString().replace(root.getFileSystem().getSeparator(), "/");
                var entry = new ZipEntry(name);
                entry.setTimeLocal(PACK_ENTRY_TIME);
                output.putNextEntry(entry);
                Files.copy(file, output);
                output.closeEntry();
            }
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
        deleteSnapshots(snapshots);
    }

    static void deleteSnapshots(Path snapshots) throws IOException {
        List<Path> files;
        try (var entries = Files.list(snapshots)) {
            files = entries.toList();
        }
        for (var file : files) {
            Files.deleteIfExists(file);
        }
        Files.deleteIfExists(snapshots);
    }

    record PackSource(String owner, Path path, boolean localPack, boolean folder) {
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
}
