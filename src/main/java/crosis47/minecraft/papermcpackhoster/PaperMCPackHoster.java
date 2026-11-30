package crosis47.minecraft.papermcpackhoster;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class PaperMCPackHoster extends JavaPlugin implements Listener {
    static final String LEGACY_NAME = "ServerPackHost";
    private PackCatalog catalog;
    private GeyserPackStager geyserPacks;
    private PackOfferInterceptor packOffers;
    private HttpServer http;
    private ExecutorService requests;
    private List<PackCatalog.HostedPack> packs = List.of();
    private List<PackCatalog.HostedPack> packStack = List.of();
    private URI publicUrl;
    private String downloadPrefix;
    private int port;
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
            var oldPacks = legacy.resolve("packs");
            if (Files.isDirectory(oldPacks, LinkOption.NOFOLLOW_LINKS)) {
                try (var files = Files.walk(oldPacks)) {
                    for (var file : files.toList()) {
                        var target = staging.resolve("packs").resolve(oldPacks.relativize(file));
                        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
                            Files.createDirectories(target);
                        } else if (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                            Files.copy(file, target);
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
        } catch (IOException | IllegalArgumentException e) {
            getLogger().log(Level.SEVERE, "Could not start the resource pack host.", e);
            stopHosting();
        }
    }

    private void startHosting() throws IOException {
        var config = getConfig();
        port = config.getInt("port", 31651);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be between 1 and 65535.");
        }
        required = config.getBoolean("required", true);
        var override = config.getString("public-url", "").strip();
        publicUrl = override.isEmpty() ? null : URI.create(override).normalize();
        if (publicUrl != null && (!("http".equalsIgnoreCase(publicUrl.getScheme())
                || "https".equalsIgnoreCase(publicUrl.getScheme())) || publicUrl.getHost() == null
                || publicUrl.getRawUserInfo() != null || publicUrl.getRawQuery() != null
                || publicUrl.getRawFragment() != null)) {
            throw new IllegalArgumentException("public-url must be an HTTP or HTTPS base URL.");
        }
        downloadPrefix = (publicUrl == null ? "" : publicUrl.getPath().replaceFirst("/+$", "")) + "/packs/";

        catalog = new PackCatalog(getLogger());
        packs = catalog.discover(this);
        var byHash = new LinkedHashMap<String, PackCatalog.HostedPack>();
        for (var pack : packs) {
            byHash.putLast(pack.sha1(), pack);
        }
        packStack = List.copyOf(byHash.values());
        var imports = catalog.importPacks(packStack, getServer().getServerResourcePack(), config.getStringList("remote-packs"));
        if (packs.isEmpty() && imports.isEmpty()) {
            getLogger().info("No Java resource packs found.");
            stopHosting();
            return;
        }

        var address = config.getString("bind-address", "").strip();
        if (address.isEmpty()) {
            address = getServer().getIp();
        }
        var bind = address.isEmpty() ? new InetSocketAddress(port) : new InetSocketAddress(address, port);
        var routes = Stream.concat(packs.stream(), imports.values().stream()).distinct().collect(Collectors.toUnmodifiableMap(
                pack -> downloadPrefix + pack.downloadPath(), Function.identity()));
        http = HttpServer.create(bind, 0);
        requests = Executors.newVirtualThreadPerTaskExecutor();
        http.setExecutor(requests);
        http.createContext(downloadPrefix, exchange -> serve(exchange, routes));
        http.start();
        getLogger().info("Serving " + routes.size() + " Java resource pack(s) over HTTP on TCP port " + port + ".");
        try {
            var hosted = new ArrayList<>(packStack);
            hosted.addAll(imports.values());
            packOffers = new PackOfferInterceptor(this, hosted, imports, this::hostedUrl);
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
        getServer().getScheduler().runTask(this, () -> offerPacks(player));
    }

    private void offerPacks(Player player) {
        if (packStack.isEmpty() || !player.isOnline() || BedrockPlayerDetector.isBedrockPlayer(player)) {
            return;
        }
        var base = baseUrl(player.getConnection().getVirtualHost());
        if (base == null) {
            if (!warnedMissingHost) {
                warnedMissingHost = true;
                getLogger().warning("Could not infer the pack hostname. Set public-url in config.yml.");
            }
            return;
        }
        var infos = packStack.stream().map(pack -> ResourcePackInfo.resourcePackInfo(
                pack.id(), downloadUrl(base, downloadPrefix + pack.downloadPath()), pack.sha1())).toList();
        player.sendResourcePacks(ResourcePackRequest.resourcePackRequest()
                .packs(infos).replace(false).required(required)
                .prompt(Component.text("Load the server resource packs?")).build());
    }

    @EventHandler
    public void onPackStatus(PlayerResourcePackStatusEvent event) {
        if (!required || packs.stream().noneMatch(pack -> pack.id().equals(event.getID()))) {
            return;
        }
        switch (event.getStatus()) {
            case DECLINED, FAILED_DOWNLOAD, INVALID_URL, FAILED_RELOAD -> event.getPlayer().kick(
                    Component.text("The server resource packs are required. Enable server resource packs and reconnect."));
            default -> { }
        }
    }

    private URI hostedUrl(InetSocketAddress host, PackCatalog.HostedPack pack) {
        var base = baseUrl(host);
        return base == null ? null : downloadUrl(base, downloadPrefix + pack.downloadPath());
    }

    private URI baseUrl(InetSocketAddress host) {
        if (publicUrl != null) {
            return publicUrl;
        }
        if (host == null) {
            return null;
        }
        try {
            return new URI("http", null, host.getHostString(), port, null, null, null);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static URI downloadUrl(URI base, String path) {
        try {
            return new URI(base.getScheme(), null, base.getHost(), base.getPort(), path, null, null);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Invalid resource pack download URL.", e);
        }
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
        if (packOffers != null) {
            packOffers.close();
            packOffers = null;
        }
        packs = List.of();
        packStack = List.of();
        if (http != null) {
            http.stop(0);
            http = null;
        }
        if (requests != null) {
            requests.shutdownNow();
            requests = null;
        }
        if (catalog != null) {
            try {
                catalog.close();
            } catch (IOException e) {
                getLogger().log(Level.WARNING, "Could not remove the temporary resource pack files.", e);
            }
            catalog = null;
        }
    }

    private static void serve(HttpExchange exchange, Map<String, PackCatalog.HostedPack> routes) throws IOException {
        try (exchange) {
            var pack = routes.get(exchange.getRequestURI().getPath());
            if (pack == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/zip");
            exchange.getResponseHeaders().set("Cache-Control", "public, max-age=31536000, immutable");
            switch (exchange.getRequestMethod()) {
                case "GET" -> {
                    exchange.sendResponseHeaders(200, pack.length());
                    Files.copy(pack.snapshot(), exchange.getResponseBody());
                }
                case "HEAD" -> {
                    exchange.getResponseHeaders().set("Content-Length", Long.toString(pack.length()));
                    exchange.sendResponseHeaders(200, -1);
                }
                default -> {
                    exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                    exchange.sendResponseHeaders(405, -1);
                }
            }
        }
    }
}
