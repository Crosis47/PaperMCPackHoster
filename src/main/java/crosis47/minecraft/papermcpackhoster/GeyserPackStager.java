package crosis47.minecraft.papermcpackhoster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import org.bukkit.plugin.Plugin;
import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.event.EventBus;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.lifecycle.GeyserDefineResourcePacksEvent;
import org.geysermc.geyser.api.pack.PackCodec;
import org.geysermc.geyser.api.pack.ResourcePack;

final class GeyserPackStager implements AutoCloseable {
    private final Plugin host;
    private final GeyserApi geyser;
    private final EventRegistrar registrar;
    private final Set<Path> handedToGeyser = new HashSet<>();
    private Path snapshots;
    private List<StagedPack> packs;
    private boolean closed;

    GeyserPackStager(Plugin host) throws ReflectiveOperationException {
        this.host = host;
        geyser = GeyserApi.api();
        registrar = EventRegistrar.of(host);
        // Floodgate also bundles the event library. Resolve the subscription signature through Geyser's API.
        var eventBus = EventBus.class;
        var postOrder = eventBus.getClassLoader().loadClass("org.geysermc.event.PostOrder");
        var late = postOrder.getField("LATE").get(null);
        Consumer<GeyserDefineResourcePacksEvent> handler = this::register;
        eventBus.getMethod("subscribe", Object.class, Class.class, Consumer.class, postOrder)
                .invoke(geyser.eventBus(), registrar, GeyserDefineResourcePacksEvent.class, handler, late);
    }

    private synchronized void register(GeyserDefineResourcePacksEvent event) {
        if (closed || !host.isEnabled()) {
            return;
        }
        if (packs == null) {
            try {
                packs = stagePacks();
            } catch (IOException e) {
                host.getLogger().log(Level.WARNING, "Could not discover Bedrock resource packs.", e);
                return;
            }
        }

        var registered = new HashSet<UUID>();
        event.resourcePacks().forEach(pack -> registered.add(pack.uuid()));
        for (var staged : packs) {
            var pack = staged.pack();
            if (registered.contains(pack.uuid())) {
                host.getLogger().info("Skipping Bedrock pack " + staged.label() + " because Geyser already has "
                        + pack.uuid() + ".");
                continue;
            }
            try {
                // A failing registration may already have published the codec.
                handedToGeyser.add(staged.snapshot());
                handedToGeyser.add(contentKey(staged.snapshot()));
                event.register(pack);
                registered.add(pack.uuid());
                host.getLogger().info("Staged " + staged.label() + " for Geyser.");
            } catch (RuntimeException e) {
                host.getLogger().log(Level.WARNING, "Could not register Bedrock pack " + staged.label() + ".", e);
            }
        }
    }

    private List<StagedPack> stagePacks() throws IOException {
        var sources = PackCatalog.sources(host);
        if (snapshots == null) {
            snapshots = Files.createTempDirectory("papermc-pack-hoster-bedrock-");
        }
        var staged = new ArrayList<StagedPack>();
        for (var candidate : sources) {
            try {
                var source = candidate.content();
                boolean bedrockCandidate = candidate.folder()
                        ? hasManifest(source)
                        : candidate.hasExtension(".mcpack") || (candidate.hasExtension(".zip") && hasManifestInZip(source));
                if (bedrockCandidate) {
                    stage(candidate, staged);
                }
            } catch (ZipException e) {
                host.getLogger().warning("Rejected Bedrock pack " + candidate.label() + " (" + e.getMessage() + ").");
            } catch (IOException e) {
                host.getLogger().warning("Could not read Bedrock pack " + candidate.label() + " (" + e.getMessage() + ").");
            } catch (RuntimeException e) {
                host.getLogger().log(Level.WARNING, "Could not stage Bedrock pack " + candidate.label() + ".", e);
            }
        }
        return staged;
    }

    private void stage(PackCatalog.PackSource candidate, List<StagedPack> staged) throws IOException {
        var source = candidate.content();
        var snapshot = Files.createTempFile(snapshots, "pack-", ".mcpack");
        var snapshotKey = contentKey(snapshot);
        boolean retained = false;
        try {
            try (var output = Files.newOutputStream(snapshot)) {
                if (candidate.folder()) {
                    PackCatalog.zipFolder(source, output);
                } else {
                    PackCatalog.copyPackFile(source, output);
                }
            }
            if (!candidate.folder()) {
                var key = contentKey(source);
                if (PackCatalog.isPackFile(key)) {
                    try (var output = Files.newOutputStream(snapshotKey)) {
                        PackCatalog.copyPackFile(key, output);
                    }
                }
            }
            var pack = ResourcePack.create(PackCodec.path(snapshot));
            if (pack.uuid() == null) {
                throw new IllegalArgumentException("manifest has no pack UUID");
            }
            if (pack.manifest().modules().stream().noneMatch(module -> "resources".equals(module.type()))) {
                host.getLogger().info("Rejected Bedrock pack " + candidate.label() + " (no resources module).");
                return;
            }
            staged.add(new StagedPack(candidate.label(), snapshot, pack));
            retained = true;
        } catch (IllegalArgumentException e) {
            // Geyser wraps both malformed manifests/ZIPs and file reads in this exception.
            for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof IOException io) {
                    throw io;
                }
            }
            host.getLogger().warning("Rejected Bedrock pack " + candidate.label() + " (" + e.getMessage() + ").");
        } finally {
            if (!retained) {
                try {
                    PackCatalog.deleteSnapshotFiles(snapshot, snapshotKey);
                } catch (IOException e) {
                    host.getLogger().log(Level.WARNING, "Could not remove the unused snapshot for "
                            + candidate.label() + ".", e);
                }
            }
        }
    }

    private static Path contentKey(Path archive) {
        return archive.resolveSibling(archive.getFileName() + ".key");
    }

    private static boolean hasManifest(Path directory) throws IOException {
        return PackCatalog.isPackFile(directory.resolve("manifest.json"))
                || PackCatalog.isPackFile(directory.resolve("pack_manifest.json"));
    }

    private static boolean hasManifestInZip(Path path) throws IOException {
        PackCatalog.requirePackFile(path);
        try (var zip = new ZipFile(path.toFile())) {
            return zip.stream().filter(entry -> !entry.isDirectory()).anyMatch(entry -> {
                var name = entry.getName();
                var basename = name.substring(name.lastIndexOf('/') + 1);
                return basename.equals("manifest.json") || basename.equals("pack_manifest.json");
            });
        }
    }

    @Override
    public synchronized void close() throws IOException {
        closed = true;
        IOException failure = null;
        try {
            geyser.eventBus().unregisterAll(registrar);
        } catch (RuntimeException | LinkageError e) {
            failure = new IOException("Could not unregister Geyser pack staging.", e);
        }
        try {
            if (snapshots != null) {
                // Existing Geyser registries and sessions can still refer to the delivered codecs.
                var keep = failure == null && host.getServer().isStopping() ? Set.<Path>of() : handedToGeyser;
                PackCatalog.deleteSnapshots(snapshots, keep);
            }
        } catch (IOException e) {
            if (failure == null) {
                throw e;
            }
            failure.addSuppressed(e);
        }
        if (failure != null) {
            throw failure;
        }
    }

    private record StagedPack(String label, Path snapshot, ResourcePack pack) {
    }
}
