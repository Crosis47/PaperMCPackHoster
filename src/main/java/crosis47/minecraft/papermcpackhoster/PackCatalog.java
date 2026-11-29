package crosis47.minecraft.papermcpackhoster;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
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
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.bukkit.plugin.Plugin;

final class PackCatalog implements AutoCloseable {
    private static final LocalDateTime PACK_ENTRY_TIME = LocalDateTime.of(2000, 1, 1, 0, 0);
    private final Path snapshots;
    private final Logger logger;

    PackCatalog(Logger logger) throws IOException {
        this.logger = logger;
        snapshots = Files.createTempDirectory("papermc-pack-hoster-");
    }

    List<HostedPack> discover(Plugin host) throws IOException {
        var packs = new ArrayList<HostedPack>();
        var plugins = host.getServer().getPluginManager().getPlugins();
        Arrays.sort(plugins, Comparator.comparing(Plugin::getName, String.CASE_INSENSITIVE_ORDER));
        for (var plugin : plugins) {
            if (plugin != host && plugin.isEnabled()) {
                var exports = plugin.getDataFolder().toPath().resolve("resource-packs");
                collect(plugin.getName(), exports, false, packs);
            }
        }
        var userPacks = host.getDataFolder().toPath().resolve("packs");
        Files.createDirectories(userPacks);
        collect(host.getName(), userPacks, true, packs);
        return List.copyOf(packs);
    }

    private void collect(String owner, Path directory, boolean allowFolders, List<HostedPack> packs) {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var candidates = Files.list(directory)) {
            for (var source : candidates.sorted().toList()) {
                var filename = source.getFileName().toString();
                if (owner.equals("CustomMCMMOAnvils") && filename.equalsIgnoreCase("combined-java.zip")) {
                    continue;
                }
                boolean folder = allowFolders && Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)
                        && Files.isRegularFile(source.resolve("pack.mcmeta"), LinkOption.NOFOLLOW_LINKS);
                boolean zip = filename.toLowerCase(Locale.ROOT).endsWith(".zip")
                        && Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS);
                if (folder || zip) {
                    try {
                        capture(owner, source, folder, allowFolders, packs);
                    } catch (IOException | JsonParseException e) {
                        logger.log(Level.WARNING, "Could not read Java pack " + source + ".", e);
                    }
                }
            }
        } catch (IOException e) {
            logger.log(Level.WARNING, "Could not inspect resource packs in " + directory + ".", e);
        }
    }

    private void capture(String owner, Path source, boolean folder, boolean localPack,
                         List<HostedPack> packs) throws IOException {
        var fingerprint = sha1();
        // Keep pack IDs stable across the host plugin rename.
        var namespace = PaperMCPackHoster.LEGACY_NAME;
        var key = namespace + ":" + (localPack ? namespace : owner) + "/" + source.getFileName();
        var id = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8));
        var snapshot = Files.createTempFile(snapshots, "pack-", ".zip");
        boolean captured = false;
        try {
            try (var output = new DigestOutputStream(Files.newOutputStream(snapshot), fingerprint)) {
                if (folder) {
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
            logger.info("Discovered " + owner + "/" + source.getFileName() + ".");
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
            try (var reader = new InputStreamReader(zip.getInputStream(metadata), StandardCharsets.UTF_8)) {
                if (!(JsonParser.parseReader(reader) instanceof JsonObject root)
                        || !(root.get("pack") instanceof JsonObject)) {
                    throw new IOException("pack.mcmeta has no pack section.");
                }
            }
            return true;
        }
    }

    private static void zipFolder(Path root, OutputStream destination) throws IOException {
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
        List<Path> files;
        try (var entries = Files.list(snapshots)) {
            files = entries.toList();
        }
        for (var file : files) {
            Files.deleteIfExists(file);
        }
        Files.deleteIfExists(snapshots);
    }

    record HostedPack(UUID id, String sha1, Path source, Path snapshot, long length) {
        String downloadPath() {
            return id + "/" + sha1 + ".zip";
        }
    }
}
