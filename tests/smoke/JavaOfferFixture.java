import static java.nio.charset.StandardCharsets.UTF_8;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.resource.ResourcePackStatus;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundResourcePackPopPacket;
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket;
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.GameProtocols;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.plugin.java.JavaPlugin;

public class JavaOfferFixture extends JavaPlugin implements Listener {
    private static final String CHANNEL = "packtest:check";
    private static final String ORIGIN = "https://fixture.invalid/original.zip";
    private static final UUID OPENING = new UUID(0, 100);
    private static final UUID SECOND = new UUID(0, 101);
    private String hash;
    private String secondHash;
    private ResourcePackStatus callbackStatus;
    private final Map<Long, List<ResourcePackStatus>> callbackHistories = new LinkedHashMap<>();
    private final Map<UUID, List<PlayerResourcePackStatusEvent.Status>> packStatuses = new LinkedHashMap<>();
    private final Map<UUID, List<ResourcePackStatus>> joinStatuses = new LinkedHashMap<>();

    @Override
    public void onEnable() {
        try {
            var local = Path.of("plugins/PaperMCPackHoster/packs/java.zip");
            if (Files.exists(local)) {
                hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(local)));
            }
            var second = local.resolveSibling("second.zip");
            if (Files.exists(second)) {
                secondHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(second)));
            }
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getMessenger().registerIncomingPluginChannel(this, CHANNEL, this::request);
        getServer().getMessenger().registerOutgoingPluginChannel(this, CHANNEL);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onJoin(PlayerJoinEvent event) {
        packStatuses.clear();
        callbackHistories.clear();
        // Join offers run before the host's scheduled send. The probe withholds a result for this push.
        if (hash != null) {
            var player = event.getPlayer();
            if (secondHash != null) {
                setUpJoinHandoff(player);
                return;
            }
            switch (player.getName()) {
                case "JoinOwner", "JoinRemoved", "JoinWrapped" -> getServer().getScheduler().runTask(this, () -> {
                    if (player.getName().equals("JoinWrapped")) {
                        wrapChannel(player);
                    }
                    callbackStatus = null;
                    player.sendResourcePacks(ResourcePackRequest.resourcePackRequest()
                            .packs(ResourcePackInfo.resourcePackInfo(OPENING, URI.create(ORIGIN), hash))
                            .required(false).replace(false)
                            .prompt(net.kyori.adventure.text.Component.text("join owner"))
                            .callback((id, status, audience) -> callbackStatus = status).build());
                    if (player.getName().equals("JoinRemoved")) {
                        player.removeResourcePacks(OPENING);
                    }
                });
                default -> channel(player).writeAndFlush(push(OPENING, false, "join", "f".repeat(40)));
            }
        }
    }

    private void setUpJoinHandoff(Player player) {
        wrapChannel(player);
        joinStatuses.clear();
        switch (player.getName()) {
            case "JoinHostFirst" -> { }
            case "JoinProducers" -> getServer().getScheduler().runTask(this, () -> sendJoinProducers(player));
            case "JoinGap" -> beforeFallback(() -> {
                sendJoinProducers(player);
                drainWrites(player);
            });
            case "JoinGapLoaded" -> beforeFallback(() -> {
                sendAndWaitForTerminal(player);
                sendProducer(player, SECOND, secondHash);
                drainWrites(player);
            });
            case "JoinPopAfter", "JoinReplace" -> {
                getServer().getScheduler().runTask(this, () -> sendJoinProducers(player));
                beforeFallback(() -> {
                    if (player.getName().equals("JoinPopAfter")) {
                        player.removeResourcePack(OPENING);
                    } else {
                        sendProducer(player, OPENING, "f".repeat(40));
                    }
                    drainWrites(player);
                });
            }
            case "JoinEarly" -> getServer().getScheduler().runTask(this, () -> sendAndWaitForTerminal(player));
            default -> throw new AssertionError(player.getName());
        }
    }

    private void beforeFallback(Runnable action) {
        // Interpose at the first stack read on the server thread. In the baseline this is after
        // Netty selected coverage. Restore the real list before running the one-shot action.
        try {
            var host = getServer().getPluginManager().getPlugin("PaperMCPackHoster");
            var field = host.getClass().getDeclaredField("packStack");
            field.setAccessible(true);
            var stack = field.get(host);
            field.set(host, Proxy.newProxyInstance(List.class.getClassLoader(), new Class<?>[]{List.class},
                    (proxy, method, args) -> {
                        field.set(host, stack);
                        action.run();
                        return method.invoke(stack, args);
                    }));
        } catch (ReflectiveOperationException error) {
            throw new AssertionError(error);
        }
    }

    private void sendJoinProducers(Player player) {
        sendProducer(player, OPENING, hash);
        sendProducer(player, SECOND, secondHash);
    }

    private void sendProducer(Player player, UUID id, String sha1) {
        var statuses = new ArrayList<ResourcePackStatus>();
        joinStatuses.put(id, statuses);
        player.sendResourcePacks(ResourcePackRequest.resourcePackRequest()
                .packs(ResourcePackInfo.resourcePackInfo(id, URI.create(ORIGIN), sha1))
                .required(false).replace(false)
                .prompt(net.kyori.adventure.text.Component.text("join owner " + id.getLeastSignificantBits()))
                .callback((pack, status, audience) -> {
                    if (!getServer().isPrimaryThread() || !pack.equals(id) || !audience.equals(player)) {
                        throw new AssertionError("Producer callback did not keep its server thread, ID and audience");
                    }
                    statuses.add(status);
                    if (status == ResourcePackStatus.FAILED_DOWNLOAD) {
                        getLogger().info(player.getName() + " producer failure callback for " + pack);
                    }
                }).build());
    }

    private static void drainWrites(Player player) {
        var netty = channel(player);
        netty.eventLoop().submit(() -> { netty.flush(); }).syncUninterruptibly();
    }

    private void sendAndWaitForTerminal(Player player) {
        var netty = channel(player);
        var terminal = new CountDownLatch(1);
        netty.pipeline().addBefore("packet_handler", "fixture_early_terminal", new ChannelInboundHandlerAdapter() {
            @Override
            public void channelRead(ChannelHandlerContext context, Object message) {
                context.fireChannelRead(message);
                if (message instanceof ServerboundResourcePackPacket status && status.id().equals(OPENING)
                        && status.action().isTerminal()) {
                    context.pipeline().remove(this);
                    terminal.countDown();
                }
            }
        });
        sendProducer(player, OPENING, hash);
        drainWrites(player);
        try {
            if (!terminal.await(5, TimeUnit.SECONDS)) {
                throw new AssertionError("Probe did not send a terminal reply before the join handoff resumed");
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }

    private static void wrapChannel(Player player) {
        var connection = ((CraftPlayer) player).getHandle().connection.connection;
        var delegate = connection.channel;
        connection.channel = (Channel) Proxy.newProxyInstance(Channel.class.getClassLoader(), new Class<?>[]{Channel.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @EventHandler
    public void onPackStatus(PlayerResourcePackStatusEvent event) {
        packStatuses.computeIfAbsent(event.getID(), id -> new ArrayList<>()).add(event.getStatus());
    }

    private void request(String channel, Player player, byte[] data) {
        var command = new String(data, UTF_8).split(" ");
        var mode = command[0];
        var operation = command[1];
        if (operation.equals("disable")) {
            getServer().getPluginManager().disablePlugin(getServer().getPluginManager().getPlugin("PaperMCPackHoster"));
            mark(player, "disabled");
            return;
        }
        if (operation.equals("status")) {
            mark(player, String.valueOf(callbackStatus));
            return;
        }
        if (operation.equals("callback-history")) {
            mark(player, callbackHistories.getOrDefault(Long.parseLong(command[2]), List.of()).toString());
            return;
        }
        if (operation.equals("pack-statuses")) {
            mark(player, packStatuses.getOrDefault(UUID.fromString(command[2]), List.of()).toString());
            return;
        }
        if (operation.equals("mirror-race")) {
            raceMirrorPublication(player, command[2], command[3]);
            return;
        }
        if (operation.equals("join-producers")) {
            sendJoinProducers(player);
            mark(player, "ok");
            return;
        }
        if (operation.equals("join-statuses")) {
            mark(player, joinStatuses.toString());
            return;
        }
        if (operation.equals("pop-id")) {
            player.removeResourcePacks(UUID.fromString(command[2]));
            getServer().getScheduler().runTask(this, () -> mark(player, "ok"));
            return;
        }
        if (operation.equals("small-repeat-bound")) {
            var netty = channel(player);
            netty.eventLoop().submit(() -> {
                try {
                    var handler = netty.pipeline().get("papermcpackhoster_pack_offers");
                    var field = handler.getClass().getDeclaredField("repeats");
                    field.setAccessible(true);
                    var constructor = field.getType().getDeclaredConstructor(int.class);
                    constructor.setAccessible(true);
                    field.set(handler, constructor.newInstance(2));
                } catch (ReflectiveOperationException error) {
                    throw new AssertionError(error);
                }
            }).syncUninterruptibly();
            mark(player, "ok");
            return;
        }
        var id = operation.endsWith("-id") ? UUID.fromString(command[2]) : new UUID(0, Long.parseLong(command[2]));
        if (operation.equals("callback")) {
            callbackStatus = null;
            var history = new ArrayList<ResourcePackStatus>();
            callbackHistories.put(id.getLeastSignificantBits(), history);
            player.sendResourcePacks(ResourcePackRequest.resourcePackRequest()
                    .packs(ResourcePackInfo.resourcePackInfo(id, URI.create(ORIGIN), hash))
                    .replace(false).callback((pack, status, audience) -> {
                        if (!getServer().isPrimaryThread() || !pack.equals(id) || !audience.equals(player)) {
                            throw new AssertionError("Callback lost its original ID, audience or server thread");
                        }
                        callbackStatus = status;
                        history.add(status);
                    }).build());
            getServer().getScheduler().runTask(this, () -> mark(player, "ok"));
            return;
        }
        Packet<? super ClientGamePacketListener> packet = switch (operation) {
            case "push" -> push(id, Boolean.parseBoolean(command[3]), command[4], hash);
            case "push-id" -> push(id, Boolean.parseBoolean(command[3]), command[4], hash);
            case "replace-id" -> push(id, false, command[3], "f".repeat(40));
            case "unmatched" -> push(id, false, command[3], "f".repeat(40));
            case "url" -> new ClientboundResourcePackPushPacket(id, command[3],
                    command.length == 5 ? command[4] : "", false, Optional.empty());
            case "pop" -> new ClientboundResourcePackPopPacket(Optional.of(id));
            case "clear" -> new ClientboundResourcePackPopPacket(Optional.empty());
            default -> throw new IllegalArgumentException(operation);
        };
        var netty = channel(player);
        switch (mode) {
            case "object" -> sendObject(player, netty, packet);
            case "bundle" -> sendObject(player, netty, new ClientboundBundlePacket(List.of(packet)));
            case "fallback", "fallback-bundle" -> {
                // Exercise the production ViaVersion marker check with a native client.
                netty.eventLoop().execute(() -> {
                    if (netty.pipeline().get("via-encoder") == null) {
                        netty.pipeline().addAfter("encoder", "via-encoder", new ChannelOutboundHandlerAdapter());
                    }
                    sendObject(player, netty, mode.equals("fallback") ? packet : new ClientboundBundlePacket(List.of(packet)));
                });
            }
            case "encoded" -> {
                var codec = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(
                        ((CraftPlayer) player).getHandle().level().registryAccess())).codec();
                netty.eventLoop().execute(() -> {
                    var buffer = Unpooled.buffer();
                    buffer.writeByte(0xff);
                    codec.encode(buffer, packet);
                    buffer.readerIndex(1);
                    buffer.retain();
                    netty.pipeline().context("encoder").writeAndFlush(buffer).addListener(future -> {
                        try {
                            mark(player, future.isSuccess() && buffer.refCnt() == 1 && buffer.getByte(0) == (byte) 0xff
                                    ? (netty.pipeline().get("compress") == null ? "raw" : "compressed")
                                    : "bad write or buffer ownership");
                        } finally {
                            if (buffer.refCnt() > 0) {
                                buffer.release();
                            }
                        }
                    });
                });
            }
            default -> throw new IllegalArgumentException(mode);
        }
    }

    private void raceMirrorPublication(Player player, String firstUrl, String secondUrl) {
        Thread.ofVirtual().start(() -> {
            try {
                var host = getServer().getPluginManager().getPlugin("PaperMCPackHoster");
                var catalogField = host.getClass().getDeclaredField("catalog");
                catalogField.setAccessible(true);
                var catalog = catalogField.get(host);
                var start = catalog.getClass().getDeclaredMethod("mirrorOnDemand", String.class, String.class);
                var workers = catalog.getClass().getDeclaredField("importers");
                start.setAccessible(true);
                workers.setAccessible(true);
                CompletableFuture<?> first;
                CompletableFuture<?> second;
                synchronized (catalog) {
                    first = (CompletableFuture<?>) start.invoke(catalog, firstUrl, "");
                    second = (CompletableFuture<?>) start.invoke(catalog, secondUrl, "");
                    var active = (Iterable<?>) workers.get(catalog);
                    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1700);
                    // Both downloads and ZIP validations must finish before either worker can publish.
                    while (waitingToPublish(active) < 2) {
                        if (System.nanoTime() >= deadline) {
                            throw new AssertionError("Both verified downloads did not reach publication in time");
                        }
                        Thread.sleep(5);
                    }
                }
                CompletableFuture.allOf(first, second).get(3, TimeUnit.SECONDS);
                getServer().getScheduler().runTask(this, () -> mark(player, "race complete"));
            } catch (Exception | AssertionError e) {
                getLogger().warning("Controlled mirror publication failed: " + e.getClass().getSimpleName());
                getServer().getScheduler().runTask(this, () -> mark(player, "race failed"));
            }
        });
    }

    private static int waitingToPublish(Iterable<?> workers) {
        int waiting = 0;
        for (var worker : workers) {
            var thread = (Thread) worker;
            if (thread.getState() == Thread.State.BLOCKED && java.util.Arrays.stream(thread.getStackTrace())
                    .anyMatch(frame -> frame.getMethodName().equals("publishMirror"))) {
                waiting++;
            }
        }
        return waiting;
    }

    private void sendObject(Player player, Channel channel, Packet<?> packet) {
        channel.writeAndFlush(packet).addListener(result -> mark(player, result.isSuccess() ? "ok" : "object write failed"));
    }

    private static Channel channel(Player player) {
        return ((CraftPlayer) player).getHandle().connection.connection.channel;
    }

    private static ClientboundResourcePackPushPacket push(UUID id, boolean required, String prompt, String hash) {
        return new ClientboundResourcePackPushPacket(id, ORIGIN, hash, required,
                prompt.equals("-") ? Optional.empty() : Optional.of(Component.literal(prompt)));
    }

    private void mark(Player player, String result) {
        player.sendPluginMessage(this, CHANNEL, result.getBytes(UTF_8));
    }
}
