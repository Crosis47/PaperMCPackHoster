package crosis47.minecraft.papermcpackhoster;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.resource.ResourcePackCallback;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.resource.ResourcePackStatus;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class PaperMCPackHoster extends JavaPlugin implements Listener {
    static final String LEGACY_NAME = "ServerPackHost";
    private PackCatalog catalog;
    private GeyserPackStager geyserPacks;
    private PackOfferInterceptor packOffers;
    private PackHttpServer http;
    private List<PackCatalog.HostedPack> packs = List.of();
    private List<PackCatalog.HostedPack> packStack = List.of();
    private final Map<Player, Set<UUID>> joinOffers = new HashMap<>();
    private PackDownloadUrls downloadUrls;
    private boolean required;
    private boolean warnedMissingHost;

    @Override
    public void onEnable() {
        try {
            copyLegacyData();
        } catch (IOException e) {
            getLogger().log(Level.SEVERE, "Could not import the previous " + LEGACY_NAME + " data.", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        saveDefaultConfig();
        getServer().getPluginManager().registerEvents(this, this);
        var geyser = getServer().getPluginManager().getPlugin("Geyser-Spigot");
        if (geyser != null && geyser.isEnabled()) {
            try {
                geyserPacks = new GeyserPackStager(this);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                getLogger().log(Level.WARNING, "Could not enable Geyser resource pack staging.", e);
            }
        }
    }

    private void copyLegacyData() throws IOException {
        var data = getDataFolder().toPath();
        var legacy = data.resolveSibling(LEGACY_NAME);
        if (Files.exists(data) || !Files.isDirectory(legacy)) {
            return;
        }

        var staging = Files.createTempDirectory(data.getParent(), ".papermc-pack-hoster-");
        try {
            var config = legacy.resolve("config.yml");
            if (Files.isRegularFile(config)) {
                Files.copy(config, staging.resolve("config.yml"));
            }
            var oldPacks = legacy.toRealPath().resolve("packs");
            var attributes = PackCatalog.packAttributes(oldPacks);
            if (attributes != null && attributes.isDirectory()) {
                for (var entry : PackCatalog.packTree(oldPacks)) {
                    var target = staging.resolve("packs").resolve(oldPacks.relativize(entry.path()));
                    if (entry.folder()) {
                        Files.createDirectories(target);
                    } else {
                        try (var output = Files.newOutputStream(target)) {
                            PackCatalog.copyPackFile(entry.path(), output);
                        }
                    }
                }
            }
            Files.move(staging, data);
            getLogger().info("Imported settings and local packs from " + LEGACY_NAME + ".");
        } finally {
            if (Files.exists(staging)) {
                try (var files = Files.walk(staging)) {
                    for (var path : files.sorted(Comparator.reverseOrder()).toList()) {
                        Files.deleteIfExists(path);
                    }
                }
            }
        }
    }

    @EventHandler
    public void onServerLoad(ServerLoadEvent event) {
        if (http != null) {
            return;
        }
        try {
            startHosting();
        } catch (IOException | RuntimeException e) {
            getLogger().log(Level.SEVERE, "Could not start the resource pack host.", e);
            stopHosting();
        }
    }

    private void startHosting() throws IOException {
        var config = getConfig();
        var port = config.getInt("port", 31651);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be between 1 and 65535.");
        }
        required = config.getBoolean("required", true);
        downloadUrls = new PackDownloadUrls(port, config.getString("public-url", ""));

        var prefix = downloadUrls.prefix();
        boolean onDemand = config.getBoolean("mirror-on-demand", false);
        catalog = new PackCatalog(getLogger(), prefix, onDemand, config.getStringList("on-demand-url-only-packs"));
        packs = catalog.discover(this);
        var byHash = new LinkedHashMap<String, PackCatalog.HostedPack>();
        for (var pack : packs) {
            byHash.putLast(pack.sha1(), pack);
        }
        packStack = List.copyOf(byHash.values());
        var serverPack = getServer().getServerResourcePack();
        var imports = catalog.remoteUrls(serverPack == null ? null : serverPack.getUrl(),
                serverPack == null ? null : serverPack.getHash(), config.getStringList("remote-packs"));
        if (packs.isEmpty() && imports.isEmpty() && !onDemand) {
            getLogger().info("No Java resource packs found.");
            stopHosting();
            return;
        }

        var address = config.getString("bind-address", "").strip();
        if (address.isEmpty()) {
            address = getServer().getIp();
        }
        var bind = address.isEmpty() ? new InetSocketAddress(port) : new InetSocketAddress(address, port);
        catalog.publishLocal(packs, packStack);
        http = new PackHttpServer(bind);
        http.start(prefix, catalog::route);
        getLogger().info("Serving " + packs.size() + " local Java resource pack(s) over HTTP on TCP port " + port + ".");
        catalog.startImports(imports);
        try {
            packOffers = new PackOfferInterceptor(this, catalog, this::hostedUrl, byHash.keySet(), required);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            getLogger().log(Level.WARNING, "Could not intercept Java resource pack offers. The pack host is still running.", e);
        }
    }

    /**
     * Checks whether this host is serving a snapshot of the given pack source.
     * Other plugins should query this after the host handles ServerLoadEvent.
     */
    public boolean isHostingPack(Path source) {
        var path = source.toAbsolutePath().normalize();
        return http != null && packs.stream().anyMatch(pack -> path.equals(pack.source()));
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        var player = event.getPlayer();
        // Allow plugins that schedule their own next-tick join offer to send it first.
        getServer().getScheduler().runTaskLater(this, () -> {
            if (!player.isOnline() || BedrockPlayerDetector.isBedrockPlayer(player)) {
                return;
            }
            if (packOffers == null) {
                offerPacks(player);
            } else {
                packOffers.finishJoin(player, () -> offerPacks(player));
            }
        }, 2L);
    }

    private void offerPacks(Player player) {
        if (packStack.isEmpty() || !player.isOnline()) {
            return;
        }
        var base = downloadUrls.baseUrl(player.getConnection().getVirtualHost());
        if (base == null) {
            if (!warnedMissingHost) {
                warnedMissingHost = true;
                getLogger().warning("Could not infer the pack hostname. Set public-url in config.yml.");
            }
            return;
        }
        var infos = packStack.stream()
                .map(pack -> ResourcePackInfo.resourcePackInfo(pack.id(),
                        downloadUrls.downloadUrl(base, pack.downloadPath()), pack.sha1()))
                .toList();
        if (infos.isEmpty()) {
            return;
        }
        var offered = new HashSet<UUID>();
        infos.forEach(info -> offered.add(info.id()));
        joinOffers.put(player, offered);
        player.sendResourcePacks(ResourcePackRequest.resourcePackRequest()
                .packs(infos).replace(false).required(required)
                .prompt(Component.text("Load the server resource packs?"))
                .callback(new JoinPackCallback(player, offered)).build());
    }

    final class JoinPackCallback implements ResourcePackCallback {
        private final Player player;
        private final Set<UUID> offered;

        JoinPackCallback(Player player, Set<UUID> offered) {
            this.player = player;
            this.offered = offered;
        }

        @Override
        public void packEventReceived(UUID id, ResourcePackStatus status, Audience audience) {
            if (offered.contains(id)) {
                onPackStatus(player, status);
            }
        }

        void covered(UUID id) {
            offered.remove(id);
        }
    }

    void removeDuplicateJoinOffer(Player player, UUID packId) {
        var offered = joinOffers.get(player);
        if (player.isOnline() && offered != null && offered.remove(packId)) {
            player.removeResourcePacks(packId);
        }
    }

    void forgetJoinOffer(Player player, UUID packId) {
        if (packId == null) {
            joinOffers.remove(player);
        } else {
            var offered = joinOffers.get(player);
            if (offered != null) {
                offered.remove(packId);
            }
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        joinOffers.remove(event.getPlayer());
    }

    void onPackStatus(Player player, ResourcePackStatus status) {
        if (!required || !player.isOnline()) {
            return;
        }
        switch (status) {
            case DECLINED -> player.kick(
                    Component.text("The server resource packs are required. Enable server resource packs and reconnect."));
            case FAILED_DOWNLOAD, INVALID_URL -> player.kick(
                    Component.text("The required server resource packs could not be downloaded. Try reconnecting."));
            case FAILED_RELOAD -> player.kick(
                    Component.text("The required server resource packs could not be applied. Try reconnecting."));
            default -> { }
        }
    }

    private URI hostedUrl(InetSocketAddress host, PackCatalog.HostedPack pack) {
        var base = downloadUrls.baseUrl(host);
        return base == null ? null : downloadUrls.downloadUrl(base, pack.downloadPath());
    }

    @Override
    public void onDisable() {
        stopHosting();
        if (geyserPacks != null) {
            try {
                geyserPacks.close();
            } catch (IOException | RuntimeException e) {
                getLogger().log(Level.WARNING, "Could not clean up Geyser resource pack staging.", e);
            }
            geyserPacks = null;
        }
    }

    private void stopHosting() {
        if (catalog != null) {
            catalog.cancelImports();
        }
        if (packOffers != null) {
            packOffers.close();
            packOffers = null;
        }
        packs = List.of();
        packStack = List.of();
        joinOffers.clear();
        var listener = http;
        var snapshots = catalog;
        http = null;
        catalog = null;
        if (listener == null) {
            releaseSnapshots(snapshots);
        } else if (!listener.stop(() -> releaseSnapshots(snapshots))) {
            getLogger().warning("Pack HTTP workers are still stopping. Temporary files will be removed when they exit.");
        }
    }

    private void releaseSnapshots(PackCatalog snapshots) {
        if (snapshots != null) {
            try {
                snapshots.close();
            } catch (IOException e) {
                getLogger().log(Level.WARNING, "Could not remove the temporary resource pack files.", e);
            }
        }
    }
}
