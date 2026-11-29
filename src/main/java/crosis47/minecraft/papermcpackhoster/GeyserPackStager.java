package crosis47.minecraft.papermcpackhoster;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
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
    private Path snapshots;
    private List<StagedPack> packs;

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
        if (!host.isEnabled()) {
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
                var source = candidate.path();
                boolean bedrockCandidate = candidate.folder()
                        ? hasManifest(source)
                        : candidate.hasExtension(".mcpack") || (candidate.hasExtension(".zip") && hasManifestInZip(source));
                if (bedrockCandidate) {
                    stage(candidate, staged);
                }
            } catch (IOException | RuntimeException e) {
                host.getLogger().log(Level.WARNING, "Could not stage Bedrock pack " + candidate.label() + ".", e);
            }
        }
        return staged;
    }

    private void stage(PackCatalog.PackSource candidate, List<StagedPack> staged) throws IOException {
        var source = candidate.path();
        var snapshot = Files.createTempFile(snapshots, "pack-", ".mcpack");
        if (candidate.folder()) {
            try (var output = Files.newOutputStream(snapshot)) {
                PackCatalog.zipFolder(source, output);
            }
        } else {
            Files.copy(source, snapshot, StandardCopyOption.REPLACE_EXISTING);
            var key = contentKey(source);
            if (Files.isRegularFile(key, LinkOption.NOFOLLOW_LINKS)) {
                Files.copy(key, contentKey(snapshot));
            }
        }
        var pack = ResourcePack.create(PackCodec.path(snapshot));
        if (pack.manifest().modules().stream().anyMatch(module -> "resources".equals(module.type()))) {
            staged.add(new StagedPack(candidate.label(), pack));
        }
    }

    private static Path contentKey(Path archive) {
        return archive.resolveSibling(archive.getFileName() + ".key");
    }

    private static boolean hasManifest(Path directory) {
        return Files.isRegularFile(directory.resolve("manifest.json"), LinkOption.NOFOLLOW_LINKS)
                || Files.isRegularFile(directory.resolve("pack_manifest.json"), LinkOption.NOFOLLOW_LINKS);
    }

    private static boolean hasManifestInZip(Path path) throws IOException {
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
        geyser.eventBus().unregisterAll(registrar);
        if (snapshots != null) {
            PackCatalog.deleteSnapshots(snapshots);
        }
    }

    private record StagedPack(String label, ResourcePack pack) {
    }
}
