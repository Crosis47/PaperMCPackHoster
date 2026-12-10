package crosis47.minecraft.papermcpackhoster;

import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.local.LocalChannel;
import java.lang.invoke.MethodHandleProxies;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.logging.Level;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.resource.ResourcePackStatus;
import org.bukkit.entity.Player;

final class PackOfferInterceptor implements AutoCloseable {
    private static final Key KEY = Key.key("papermcpackhoster", "pack_offers");
    private static final String HANDLER = "papermcpackhoster_pack_offers";
    private static final String WIRE_HANDLER = "papermcpackhoster_wire_packs";
    private static final int MAX_JOIN_OFFERS = 128;

    private final PaperMCPackHoster host;
    private final BiFunction<InetSocketAddress, PackCatalog.HostedPack, URI> downloadUrl;
    private final PackCatalog catalog;
    private final Set<String> joinPackHashes;
    private final boolean required;
    private final boolean debugOffers;
    private final Map<Object, ConnectionOffers> connections = new ConcurrentHashMap<>();
    private final AtomicBoolean warned = new AtomicBoolean();
    private final Method removeListener;
    private final Class<?> pushPacket;
    private final Constructor<?> newPush;
    private final Method pushId;
    private final Method pushUrl;
    private final Method pushHash;
    private final Method pushRequired;
    private final Method pushPrompt;
    private final Class<?> popPacket;
    private final Constructor<?> newPop;
    private final Method popId;
    private final Class<?> statusPacket;
    private final Constructor<?> newStatus;
    private final Method statusId;
    private final Method statusAction;
    private final Method statusTerminal;
    private final Class<?> bundlePacket;
    private final Constructor<?> newBundle;
    private final Method bundleContents;
    private final Field virtualHost;
    private final Method packetListener;
    private final Class<?> commonListener;
    private final Class<?> playListener;
    private final Method playerHandle;
    private final Field playerListener;
    private final Field listenerConnection;
    private final Method profile;
    private final Method profileId;
    private final Field callbacks;
    private final UUID serverPackId;
    private final PackWirePackets wirePackets;
    private volatile boolean closed;

    PackOfferInterceptor(PaperMCPackHoster host, PackCatalog catalog,
                         BiFunction<InetSocketAddress, PackCatalog.HostedPack, URI> downloadUrl,
                         Set<String> joinPackHashes, boolean required)
            throws ReflectiveOperationException {
        this.host = host;
        this.downloadUrl = downloadUrl;
        this.catalog = catalog;
        this.joinPackHashes = Set.copyOf(joinPackHashes);
        this.required = required;
        this.debugOffers = host.getConfig().getBoolean("debug-pack-offers", false);
        var serverPack = host.getServer().getServerResourcePack();
        serverPackId = serverPack == null ? null : serverPack.getId();

        // Paper's server classes expose the connection before either configuration or play sends pack offers.
        var loader = host.getServer().getClass().getClassLoader();
        var connection = loader.loadClass("net.minecraft.network.Connection");
        wirePackets = wirePackets(loader, connection);
        virtualHost = connection.getField("virtualHost");
        packetListener = connection.getMethod("getPacketListener");
        commonListener = loader.loadClass("net.minecraft.server.network.ServerCommonPacketListenerImpl");
        playListener = loader.loadClass("net.minecraft.server.network.ServerGamePacketListenerImpl");
        playerHandle = loader.loadClass("org.bukkit.craftbukkit.entity.CraftPlayer").getMethod("getHandle");
        playerListener = playerHandle.getReturnType().getField("connection");
        listenerConnection = commonListener.getField("connection");
        profile = commonListener.getMethod("getOwner");
        profileId = profile.getReturnType().getMethod("id");
        callbacks = commonListener.getField("packCallbacks");

        var packetPackage = "net.minecraft.network.protocol.common.";
        pushPacket = loader.loadClass(packetPackage + "ClientboundResourcePackPushPacket");
        newPush = pushPacket.getConstructor(UUID.class, String.class, String.class, boolean.class, Optional.class);
        pushId = pushPacket.getMethod("id");
        pushUrl = pushPacket.getMethod("url");
        pushHash = pushPacket.getMethod("hash");
        pushRequired = pushPacket.getMethod("required");
        pushPrompt = pushPacket.getMethod("prompt");
        popPacket = loader.loadClass(packetPackage + "ClientboundResourcePackPopPacket");
        newPop = popPacket.getConstructor(Optional.class);
        popId = popPacket.getMethod("id");
        statusPacket = loader.loadClass(packetPackage + "ServerboundResourcePackPacket");
        statusId = statusPacket.getMethod("id");
        statusAction = statusPacket.getMethod("action");
        newStatus = statusPacket.getConstructor(UUID.class, statusAction.getReturnType());
        statusTerminal = statusAction.getReturnType().getMethod("isTerminal");
        bundlePacket = loader.loadClass("net.minecraft.network.protocol.game.ClientboundBundlePacket");
        newBundle = bundlePacket.getConstructor(Iterable.class);
        bundleContents = bundlePacket.getMethod("subPackets");

        var listenerType = loader.loadClass("io.papermc.paper.network.ChannelInitializeListener");
        var holder = loader.loadClass("io.papermc.paper.network.ChannelInitializeListenerHolder");
        removeListener = holder.getMethod("removeListener", Key.class);
        var install = MethodHandles.lookup().findVirtual(PackOfferInterceptor.class, "install",
                MethodType.methodType(void.class, Channel.class)).bindTo(this);
        var listener = MethodHandleProxies.asInterfaceInstance(listenerType, install);
        holder.getMethod("addListener", Key.class, listenerType).invoke(null, KEY, listener);
    }

    void finishJoin(Player player, Runnable send) {
        try {
            var listener = playerListener.get(playerHandle.invoke(player));
            var handler = connections.get(listenerConnection.get(listener));
            if (handler != null) {
                var channel = handler.channel;
                channel.eventLoop().execute(() -> {
                    if (!closed && channel.isActive()) {
                        handler.finishJoin(player, send);
                    }
                });
                return;
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            warn(e);
        }
        if (debugOffers) {
            host.getLogger().info("Java pack join has no attached connection handler; using the host stack.");
        }
        send.run();
    }

    private PackWirePackets wirePackets(ClassLoader loader, Class<?> connection) {
        try {
            return new PackWirePackets(loader, connection);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            host.getLogger().log(Level.WARNING, "Could not enable encoded resource pack interception.", e);
            return null;
        }
    }

    private void install(Channel channel) {
        if (closed || channel instanceof LocalChannel) {
            return;
        }
        try {
            var connection = channel.pipeline().get("packet_handler");
            if (connection != null && virtualHost.getDeclaringClass().isInstance(connection)) {
                var handler = new ConnectionOffers(connection, channel);
                channel.pipeline().addBefore("packet_handler", HANDLER, handler);
                connections.put(connection, handler);
                if (wirePackets != null && channel.pipeline().context("prepender") != null) {
                    var beforeFraming = channel.pipeline().context("compress") == null ? "prepender" : "compress";
                    channel.pipeline().addAfter(beforeFraming, WIRE_HANDLER, handler.wire);
                }
                if (closed) {
                    uninstall(channel, handler);
                }
            }
        } catch (RuntimeException | LinkageError e) {
            warn(e);
        }
    }

    private void uninstall(Channel channel, ConnectionOffers handler) {
        try {
            channel.eventLoop().execute(() -> {
                handler.objectWrites.forwardPending();
                handler.wireWrites.forwardPending();
                channel.flush();
                if (channel.pipeline().context(handler.wire) != null) {
                    channel.pipeline().remove(handler.wire);
                }
                if (channel.pipeline().context(handler) != null) {
                    channel.pipeline().remove(handler);
                }
            });
        } catch (RejectedExecutionException ignored) {
            connections.remove(handler.connection, handler);
        }
    }

    private void warn(Throwable error) {
        if (warned.compareAndSet(false, true)) {
            host.getLogger().log(Level.WARNING, "Could not intercept a Java resource pack offer. Passing it through.", error);
        }
    }

    @Override
    public void close() {
        closed = true;
        try {
            removeListener.invoke(null, KEY);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            host.getLogger().log(Level.WARNING, "Could not unregister the resource pack channel listener.", e);
        }
        connections.values().forEach(handler -> uninstall(handler.channel, handler));
    }

    private final class ConnectionOffers extends ChannelDuplexHandler {
        private final Object connection;
        private final Channel channel;
        private final Map<UUID, Integer> pending = new HashMap<>();
        private final WireOffers wire = new WireOffers();
        private final DeferredPackWrites objectWrites = new DeferredPackWrites();
        private final DeferredPackWrites wireWrites = new DeferredPackWrites();
        private final Map<UUID, SharedPack> physicalPacks = new HashMap<>();
        private final Map<UUID, SharedPack> sharedByHostId = new HashMap<>();
        private final Map<UUID, SharedPack> aliases = new HashMap<>();
        private final Set<UUID> physicalOfferIds = new HashSet<>();
        private boolean sharingComplete = true;
        private Map<UUID, JoinOffer> joinOffers = joinPackHashes.isEmpty() ? null : new LinkedHashMap<>();
        // A null value marks a reused, removed or otherwise ineligible ID.
        private Map<UUID, EquivalentOffer> equivalentOffers = joinPackHashes.isEmpty() ? null : new HashMap<>();
        private final Set<String> committedJoinPacks = new HashSet<>();
        private final Set<UUID> delegatedRequired = new HashSet<>();
        private Player joinedPlayer;
        private RepeatableOffer lastOffer;
        private boolean canTrack = true;
        private boolean bedrock;

        private ConnectionOffers(Object connection, Channel channel) {
            this.connection = connection;
            this.channel = channel;
        }

        private void trace(String message) {
            host.getLogger().info("Java pack connection " + channel.id().asShortText() + " " + message);
        }

        private void finishJoin(Player player, Runnable send) {
            joinedPlayer = player;
            // Keep tracking until each fallback reaches this event loop. Writes and replies can
            // change coverage while the server thread builds and sends the Adventure request.
            host.getServer().getScheduler().runTask(host, send);
        }

        private boolean recordOffer(UUID id, OfferChange mirror, boolean offerRequired, Object listener) {
            forgetJoinOffer(id);
            boolean play = playListener.isInstance(listener);
            boolean configurationPack = !play && joinOffers != null && id.equals(serverPackId);
            if (!configurationPack && (!play || id.equals(serverPackId))) {
                return offerRequired;
            }
            boolean matchesJoinPack = mirror != null && (configurationPack || !id.equals(mirror.packId()))
                    && joinPackHashes.contains(mirror.hash());
            boolean freshEquivalent = false;
            if (equivalentOffers != null) {
                if (equivalentOffers.containsKey(id)) {
                    equivalentOffers.put(id, null);
                } else if (equivalentOffers.size() == MAX_JOIN_OFFERS) {
                    equivalentOffers = null;
                } else {
                    freshEquivalent = matchesJoinPack;
                    var equivalent = matchesJoinPack
                            ? new EquivalentOffer(mirror.packId(), mirror.hash(), false) : null;
                    equivalentOffers.put(id, equivalent);
                }
            }
            if (!play || joinOffers == null || !matchesJoinPack || committedJoinPacks.contains(mirror.hash())) {
                return offerRequired;
            }

            // Apply the host's join policy to the first eligible producer offer for these bytes.
            // A separate required push would assign a second cache ID to the same ZIP.
            boolean effectiveRequired = offerRequired || (required && freshEquivalent
                    && joinOffers.values().stream().noneMatch(offer -> offer.hash().equals(mirror.hash()))
                    && joinOffers.size() < MAX_JOIN_OFFERS);
            if (joinOffers.size() == MAX_JOIN_OFFERS) {
                joinOffers = null;
            } else if (!required || effectiveRequired) {
                joinOffers.put(id, new JoinOffer(mirror.hash(), null));
            }
            return effectiveRequired;
        }

        private void forgetJoinOffer(UUID id) {
            if (joinOffers != null) {
                if (id == null) {
                    joinOffers.clear();
                } else {
                    joinOffers.remove(id);
                }
            }
            if (id == null) {
                delegatedRequired.clear();
            } else {
                delegatedRequired.remove(id);
            }
        }

        private void removeOffer(UUID id) {
            forgetJoinOffer(id);
            var player = joinedPlayer;
            if (player != null && !closed) {
                host.getServer().getScheduler().runTask(host, () -> host.forgetJoinOffer(player, id));
            }
            if (equivalentOffers != null) {
                if (id == null) {
                    equivalentOffers.replaceAll((packId, offer) -> null);
                } else {
                    equivalentOffers.replace(id, null);
                }
            }
        }

        private ChannelPromise watchWrite(ChannelPromise promise) {
            return promise.unvoid().addListener(result -> {
                if (!result.isSuccess()) {
                    stopTracking();
                    joinOffers = null;
                    equivalentOffers = null;
                    sharingComplete = false;
                }
            });
        }

        @Override
        public void write(ChannelHandlerContext context, Object packet, ChannelPromise promise) {
            if (!closed && !bedrock) {
                try {
                    if (objectWrites.isWaiting() || ((pushPacket.isInstance(packet) || bundlePacket.isInstance(packet))
                            && (context.pipeline().context(wire) == null
                            || wirePackets.currentIds(context.pipeline(), connection) == null))) {
                        objectWrites.submit(context, packet, promise, () -> mirrorObjects(packet),
                                () -> writeNow(context, packet, promise));
                        return;
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    warn(e);
                }
            }
            writeNow(context, packet, promise);
        }

        private CompletableFuture<Void> mirrorObjects(Object packet) {
            if (closed || bedrock) {
                return null;
            }
            try {
                var listener = packetListener.invoke(connection);
                if (pushPacket.isInstance(packet)) {
                    return mirrorIfUnknown((String) pushUrl.invoke(packet), (String) pushHash.invoke(packet), listener);
                }
                if (bundlePacket.isInstance(packet)) {
                    var mirrors = new ArrayList<CompletableFuture<Void>>();
                    for (var member : (Iterable<?>) bundleContents.invoke(packet)) {
                        if (pushPacket.isInstance(member)) {
                            var pendingMirror = mirrorIfUnknown((String) pushUrl.invoke(member),
                                    (String) pushHash.invoke(member), listener);
                            if (pendingMirror != null) {
                                mirrors.add(pendingMirror);
                            }
                        }
                    }
                    return mirrors.isEmpty() ? null : CompletableFuture.allOf(mirrors.toArray(CompletableFuture<?>[]::new));
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                warn(e);
            }
            return null;
        }

        private CompletableFuture<Void> mirrorIfUnknown(String url, String hash, Object listener)
                throws ReflectiveOperationException {
            return playListener.isInstance(listener)
                    && !BedrockPlayerDetector.isBedrockPlayer(host.getServer(), (UUID) profileId.invoke(profile.invoke(listener)))
                    ? catalog.mirrorOnDemand(url, hash) : null;
        }

        private void writeNow(ChannelHandlerContext context, Object packet, ChannelPromise promise) {
            Object outbound = packet;
            if (!closed && !bedrock) {
                try {
                    boolean bundle = bundlePacket.isInstance(packet);
                    if ((bundle || pushPacket.isInstance(packet) || popPacket.isInstance(packet))
                            && (context.pipeline().context(wire) == null
                            || wirePackets.currentIds(context.pipeline(), connection) == null)) {
                        // Encoded writes on this connection can bypass inspection, so the stack is unknown.
                        stopTracking();
                        outbound = bundle ? rewriteBundle(context, packet) : rewrite(context, packet);
                        if ((joinOffers != null || equivalentOffers != null) && (!bundle || outbound != packet)) {
                            promise = watchWrite(promise);
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    stopTracking();
                    joinOffers = null;
                    equivalentOffers = null;
                    warn(e);
                }
            }
            if (outbound == null) {
                promise.trySuccess();
            } else {
                context.write(outbound, promise);
            }
        }

        private Object rewriteBundle(ChannelHandlerContext context, Object bundle) throws ReflectiveOperationException {
            // Paper sends Adventure's play-phase requests as a bundle. Most gameplay bundles contain no packs.
            var contents = (Iterable<?>) bundleContents.invoke(bundle);
            for (var packet : contents) {
                if (pushPacket.isInstance(packet) || popPacket.isInstance(packet)) {
                    var outgoing = new ArrayList<>();
                    boolean changed = false;
                    for (var member : contents) {
                        var replacement = rewrite(context, member);
                        changed |= replacement != member;
                        if (replacement != null) {
                            outgoing.add(replacement);
                        }
                    }
                    return outgoing.isEmpty() ? null : changed ? newBundle.newInstance(outgoing) : bundle;
                }
            }
            return bundle;
        }

        private Object rewrite(ChannelHandlerContext context, Object packet) throws ReflectiveOperationException {
            if (popPacket.isInstance(packet)) {
                var id = (UUID) ((Optional<?>) popId.invoke(packet)).orElse(null);
                removeOffer(id);
                if (id == null) {
                    clearSharedPacks();
                } else {
                    var wireId = removeSharedOffer(id);
                    if (wireId == null) {
                        return null;
                    }
                    if (!wireId.equals(id)) {
                        return newPop.newInstance(Optional.of(wireId));
                    }
                }
            }
            if (bedrock || !pushPacket.isInstance(packet)) {
                return packet;
            }
            var url = (String) pushUrl.invoke(packet);
            var hash = (String) pushHash.invoke(packet);
            var listener = packetListener.invoke(connection);
            var mirror = resolveOffer(url, hash, listener);
            var id = (UUID) pushId.invoke(packet);
            var offerRequired = (boolean) pushRequired.invoke(packet);
            if (shareOffer(id, mirror, offerRequired, listener)) {
                return null;
            }
            var effectiveRequired = recordOffer(id, mirror, offerRequired, listener);
            var orphan = trackPhysicalOffer(id, mirror, effectiveRequired, listener);
            if (orphan != null) {
                context.write(newPop.newInstance(Optional.of(orphan)), context.voidPromise());
            }
            if (mirror == null || (mirror.matches(url, hash) && effectiveRequired == offerRequired)) {
                return packet;
            }
            return newPush.newInstance(id, mirror.url(), mirror.hash(), effectiveRequired, pushPrompt.invoke(packet));
        }

        private OfferChange resolveOffer(String originalUrl, String originalHash, Object listener)
                throws ReflectiveOperationException {
            var hash = originalHash.toLowerCase(Locale.ROOT);
            var pack = catalog.match(originalUrl, hash);
            if (pack == null) {
                return null;
            }

            if (commonListener.isInstance(listener) && BedrockPlayerDetector.isBedrockPlayer(host.getServer(),
                    (UUID) profileId.invoke(profile.invoke(listener)))) {
                bedrock = true;
                stopTracking();
                joinOffers = null;
                equivalentOffers = null;
                return null;
            }

            var url = downloadUrl.apply((InetSocketAddress) virtualHost.get(connection), pack);
            return url == null ? null : new OfferChange(url.toASCIIString(), pack.sha1(), pack.id());
        }

        private boolean hasNoStatusObligation(Object listener, UUID id) throws IllegalAccessException {
            // Vanilla can wait for this pack ID to finish configuration. Adventure callbacks also belong to an ID.
            return !id.equals(serverPackId) && commonListener.isInstance(listener)
                    && !((Map<?, ?>) callbacks.get(listener)).containsKey(id);
        }

        private boolean shareOffer(UUID id, OfferChange mirror, boolean offerRequired, Object listener)
                throws ReflectiveOperationException {
            // Share the host's fallback with an equivalent producer layer on the same connection.
            if (mirror == null || !playListener.isInstance(listener)
                    || !joinPackHashes.contains(mirror.hash())) {
                return false;
            }
            boolean hostOffer = id.equals(mirror.packId());
            if (hostOffer && joinedPlayer != null && coverJoinOffer(id, mirror.hash(), listener)) {
                return true;
            }
            var shared = sharedByHostId.get(mirror.packId());
            if (id.equals(serverPackId) || !sharingComplete || physicalOfferIds.contains(id)
                    || shared == null || shared.failed || (!hostOffer && !shared.id.equals(mirror.packId()))
                    || (offerRequired && !shared.required && !shared.loaded)
                    || aliases.size() >= MAX_JOIN_OFFERS
                    || (aliases.containsKey(id) && aliases.get(id) != shared)) {
                return false;
            }
            var handler = channel.pipeline().context(this);
            if (handler == null) {
                return false;
            }
            var replay = new ArrayList<Object>(shared.actions.size());
            for (var action : shared.actions) {
                replay.add(newStatus.newInstance(id, action));
            }
            shared.aliases.add(id);
            aliases.put(id, shared);
            if (debugOffers) {
                trace("shares " + id + " with client pack " + shared.id + " for " + mirror.hash());
            }
            replay.forEach(handler::fireChannelRead);
            return true;
        }

        private boolean coverJoinOffer(UUID id, String hash, Object listener) throws IllegalAccessException {
            var registered = (Map<?, ?>) callbacks.get(listener);
            if (!(registered.get(id) instanceof PaperMCPackHoster.JoinPackCallback callback)
                    || !committedJoinPacks.add(hash)) {
                return false;
            }
            var selected = takeJoinOffer(hash);
            boolean loaded = hasLoadedJoinOffer(hash);
            if (!loaded && selected == null) {
                return false;
            }
            var failure = loaded ? null : selected.getValue().failure();
            if (!loaded && failure == null && required) {
                delegatedRequired.add(selected.getKey());
            }
            var player = joinedPlayer;
            host.getServer().getScheduler().runTask(host, () -> {
                // The fallback never went out. Retire its own callback without producing a status
                // or claiming ownership of the producer's physical pack.
                registered.remove(id, callback);
                callback.covered(id);
                if (failure != null) {
                    host.onPackStatus(player, failure);
                }
            });
            return true;
        }

        private Map.Entry<UUID, JoinOffer> takeJoinOffer(String hash) {
            if (joinOffers == null) {
                return null;
            }
            var selected = joinOffers.entrySet().stream().filter(entry -> entry.getValue().hash().equals(hash))
                    .findFirst().orElse(null);
            joinOffers.values().removeIf(offer -> offer.hash().equals(hash));
            if (committedJoinPacks.size() == joinPackHashes.size()) {
                joinOffers = null;
            }
            return selected;
        }

        private boolean hasLoadedJoinOffer(String hash) {
            if (equivalentOffers != null) {
                for (var offer : equivalentOffers.values()) {
                    if (offer != null && offer.loaded() && offer.hash().equals(hash)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private UUID trackPhysicalOffer(UUID id, OfferChange mirror, boolean offerRequired, Object listener) {
            if (!playListener.isInstance(listener)) {
                return null;
            }
            if (physicalOfferIds.size() < MAX_JOIN_OFFERS) {
                physicalOfferIds.add(id);
            } else if (!physicalOfferIds.contains(id)) {
                sharingComplete = false;
            }
            var previous = physicalPacks.get(id);
            if (previous != null) {
                discardSharedPack(previous);
                return null;
            }
            var orphan = aliases.containsKey(id) ? removeSharedOffer(id) : null;
            if (mirror != null && !id.equals(serverPackId) && joinPackHashes.contains(mirror.hash())
                    && physicalPacks.size() < MAX_JOIN_OFFERS) {
                var candidate = new SharedPack(id, mirror.packId(), offerRequired);
                physicalPacks.put(id, candidate);
                sharedByHostId.compute(mirror.packId(), (packId, current) ->
                        current == null || current.failed || id.equals(packId) ? candidate : current);
                if (debugOffers) {
                    trace("sends client pack " + id + " for " + mirror.hash() + " (host ID "
                            + mirror.packId() + ", required " + offerRequired + ")");
                }
            }
            return orphan;
        }

        private UUID removeSharedOffer(UUID id) {
            var shared = aliases.remove(id);
            if (shared != null) {
                shared.aliases.remove(id);
                if (shared.originalOwner || !shared.aliases.isEmpty()) {
                    return null;
                }
                discardSharedPack(shared);
                physicalOfferIds.remove(shared.id);
                return shared.id;
            }
            shared = physicalPacks.get(id);
            if (shared != null) {
                if (!shared.aliases.isEmpty()) {
                    shared.originalOwner = false;
                    return null;
                }
                discardSharedPack(shared);
            }
            physicalOfferIds.remove(id);
            return id;
        }

        private void discardSharedPack(SharedPack shared) {
            physicalPacks.remove(shared.id);
            sharedByHostId.remove(shared.hostId, shared);
            shared.aliases.forEach(aliases::remove);
        }

        private void clearSharedPacks() {
            physicalPacks.clear();
            sharedByHostId.clear();
            aliases.clear();
            physicalOfferIds.clear();
            sharingComplete = true;
        }

        private void stopTracking() {
            canTrack = false;
            lastOffer = null;
            pending.clear();
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object packet) {
            Runnable afterStatus = null;
            List<Object> forwarded = List.of();
            boolean forwardOriginal = true;
            if (!closed && (canTrack || joinOffers != null || equivalentOffers != null
                    || !delegatedRequired.isEmpty() || !physicalPacks.isEmpty())
                    && statusPacket.isInstance(packet)) {
                try {
                    var action = statusAction.invoke(packet);
                    var id = (UUID) statusId.invoke(packet);
                    var name = ((Enum<?>) action).name();
                    boolean terminal = (boolean) statusTerminal.invoke(action);
                    var shared = physicalPacks.get(id);
                    if (shared != null && !shared.loaded && !shared.failed) {
                        shared.actions.add(action);
                        if (terminal) {
                            shared.loaded = name.equals("SUCCESSFULLY_LOADED");
                            shared.failed = !shared.loaded;
                        }
                        if (!shared.aliases.isEmpty()) {
                            forwarded = new ArrayList<>(shared.aliases.size());
                            for (var alias : shared.aliases) {
                                forwarded.add(newStatus.newInstance(alias, action));
                            }
                        }
                    }
                    if (shared != null) {
                        forwardOriginal = shared.originalOwner;
                    }
                    if (terminal) {
                        pending.computeIfPresent(id, (key, count) -> count == 1 ? null : count - 1);
                        var equivalent = equivalentOffers == null ? null : equivalentOffers.get(id);
                        if (name.equals("SUCCESSFULLY_LOADED")) {
                            if (equivalent != null && !equivalent.loaded()) {
                                equivalentOffers.put(id, new EquivalentOffer(equivalent.hostId(), equivalent.hash(), true));
                                var player = joinedPlayer;
                                if (player != null && committedJoinPacks.contains(equivalent.hash())) {
                                    afterStatus = () -> host.removeDuplicateJoinOffer(player, equivalent.hostId());
                                }
                            }
                        } else {
                            if (equivalent != null) {
                                // This offer settled without loading. A later push can use the ID again.
                                equivalentOffers.remove(id);
                            }
                            if (lastOffer != null && lastOffer.id().equals(id)) {
                                lastOffer = null;
                            }
                        }
                        var failure = required ? requiredFailure(name) : null;
                        if (delegatedRequired.remove(id) && failure != null) {
                            var player = joinedPlayer;
                            afterStatus = () -> host.onPackStatus(player, failure);
                        }
                        var waiting = joinOffers == null ? null : joinOffers.get(id);
                        if (waiting != null && !name.equals("SUCCESSFULLY_LOADED")) {
                            if (failure == null) {
                                joinOffers.remove(id);
                            } else if (waiting.failure() == null) {
                                joinOffers.put(id, new JoinOffer(waiting.hash(), failure));
                            }
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    stopTracking();
                    joinOffers = null;
                    equivalentOffers = null;
                    clearSharedPacks();
                    warn(e);
                }
            }
            if (forwardOriginal) {
                context.fireChannelRead(packet);
            }
            forwarded.forEach(context::fireChannelRead);
            if (afterStatus != null && !closed) {
                host.getServer().getScheduler().runTask(host, afterStatus);
            }
        }

        private ResourcePackStatus requiredFailure(String name) {
            return switch (name) {
                case "DECLINED", "FAILED_DOWNLOAD", "INVALID_URL", "FAILED_RELOAD" -> ResourcePackStatus.valueOf(name);
                default -> null;
            };
        }

        @Override
        public void channelInactive(ChannelHandlerContext context) {
            objectWrites.discardPending();
            wireWrites.discardPending();
            context.fireChannelInactive();
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext context) {
            objectWrites.discardPending();
            wireWrites.discardPending();
            connections.remove(connection, this);
        }

        private final class WireOffers extends ChannelOutboundHandlerAdapter {
            @Override
            public void write(ChannelHandlerContext context, Object packet, ChannelPromise promise) {
                if (!closed && !bedrock && (wireWrites.isWaiting()
                        || (packet instanceof ByteBuf buffer && wirePackets.mightBePack(buffer)))) {
                    wireWrites.submit(context, packet, promise, () -> mirrorBytes(context, packet),
                            () -> writeNow(context, packet, promise));
                    return;
                }
                writeNow(context, packet, promise);
            }

            private CompletableFuture<Void> mirrorBytes(ChannelHandlerContext context, Object packet) {
                if (closed || bedrock || !(packet instanceof ByteBuf buffer) || !wirePackets.mightBePack(buffer)) {
                    return null;
                }
                try {
                    var ids = wirePackets.currentIds(context.pipeline(), connection);
                    var input = buffer.duplicate();
                    if (ids != null && PackWirePackets.readVarInt(input) == ids.push()) {
                        PackWirePackets.readId(input);
                        var url = PackWirePackets.readString(input, 32_767);
                        var hash = PackWirePackets.readString(input, 40);
                        return mirrorIfUnknown(url, hash, packetListener.invoke(connection));
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    warn(e);
                }
                return null;
            }

            private void writeNow(ChannelHandlerContext context, Object packet, ChannelPromise promise) {
                if (closed || bedrock || !(packet instanceof ByteBuf buffer) || !wirePackets.mightBePack(buffer)) {
                    context.write(packet, promise);
                    return;
                }

                ByteBuf outbound = buffer;
                try {
                    var ids = wirePackets.currentIds(context.pipeline(), connection);
                    if (ids != null) {
                        outbound = rewriteBytes(context, buffer, ids);
                    } else if (lastOffer != null || !pending.isEmpty()) {
                        stopTracking();
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    stopTracking();
                    joinOffers = null;
                    equivalentOffers = null;
                    warn(e);
                }

                if (outbound != buffer) {
                    buffer.release();
                }
                if (outbound == null) {
                    promise.trySuccess();
                } else {
                    if (canTrack || joinOffers != null || equivalentOffers != null) {
                        promise = watchWrite(promise);
                    }
                    context.write(outbound, promise);
                }
            }

            private ByteBuf rewriteBytes(ChannelHandlerContext context, ByteBuf buffer, PackWirePackets.Ids ids)
                    throws ReflectiveOperationException {
                var input = buffer.duplicate();
                int type = PackWirePackets.readVarInt(input);
                if (type == ids.pop()) {
                    // A removal can change precedence. Keep pending counts for replies already in flight.
                    lastOffer = null;
                    var id = input.readBoolean() ? PackWirePackets.readId(input) : null;
                    removeOffer(id);
                    if (id == null) {
                        clearSharedPacks();
                        return buffer;
                    }
                    var wireId = removeSharedOffer(id);
                    if (wireId == null) {
                        return null;
                    }
                    if (!wireId.equals(id)) {
                        return physicalPop(context, ids, wireId);
                    }
                    return buffer;
                }
                if (type != ids.push()) {
                    return buffer;
                }

                var id = PackWirePackets.readId(input);
                int prefixLength = input.readerIndex() - buffer.readerIndex();
                var url = PackWirePackets.readString(input, 32_767);
                var hash = PackWirePackets.readString(input, 40);
                if (input.readableBytes() < 2) {
                    stopTracking();
                    joinOffers = null;
                    equivalentOffers = null;
                    return buffer;
                }
                var listener = packetListener.invoke(connection);
                var mirror = resolveOffer(url, hash, listener);
                // An optional push with no prompt ends in two zero bytes. Treat other tails as opaque.
                var offer = canTrack && mirror != null && input.readableBytes() == 2
                        && input.getShort(input.readerIndex()) == 0 && hasNoStatusObligation(listener, id)
                        ? new RepeatableOffer(id, listener, url, hash, mirror) : null;
                boolean awaitingStatus = pending.containsKey(id);
                if (offer != null && !awaitingStatus && offer.equals(lastOffer)) {
                    return null;
                }
                var offerRequired = input.readBoolean();
                if (shareOffer(id, mirror, offerRequired, listener)) {
                    return null;
                }
                var effectiveRequired = recordOffer(id, mirror, offerRequired, listener);
                var orphan = trackPhysicalOffer(id, mirror, effectiveRequired, listener);
                if (orphan != null) {
                    context.write(physicalPop(context, ids, orphan), context.voidPromise());
                }
                var outbound = mirror == null || (mirror.matches(url, hash) && effectiveRequired == offerRequired)
                        ? buffer : replaceOffer(context, buffer, input, prefixLength, mirror, effectiveRequired);
                if (canTrack) {
                    // Replies only identify the UUID. An overlapping resend cannot establish which push loaded.
                    lastOffer = awaitingStatus || effectiveRequired ? null : offer;
                    pending.merge(id, 1, Integer::sum);
                }
                return outbound;
            }

            private ByteBuf physicalPop(ChannelHandlerContext context, PackWirePackets.Ids ids, UUID id) {
                var output = context.alloc().buffer(22);
                PackWirePackets.writeVarInt(output, ids.pop());
                output.writeBoolean(true);
                output.writeLong(id.getMostSignificantBits());
                output.writeLong(id.getLeastSignificantBits());
                return output;
            }

            private ByteBuf replaceOffer(ChannelHandlerContext context, ByteBuf buffer, ByteBuf prompt,
                                         int prefixLength, OfferChange mirror, boolean required) {
                var output = context.alloc().buffer(buffer.readableBytes());
                try {
                    output.writeBytes(buffer, buffer.readerIndex(), prefixLength);
                    PackWirePackets.writeString(output, mirror.url());
                    PackWirePackets.writeString(output, mirror.hash());
                    output.writeBoolean(required);
                    output.writeBytes(prompt);
                    return output;
                } catch (RuntimeException | Error e) {
                    output.release();
                    throw e;
                }
            }
        }
    }

    private record OfferChange(String url, String hash, UUID packId) {
        boolean matches(String url, String hash) {
            return this.url.equals(url) && this.hash.equals(hash);
        }
    }

    private record JoinOffer(String hash, ResourcePackStatus failure) {
    }

    private record EquivalentOffer(UUID hostId, String hash, boolean loaded) {
    }

    private static final class SharedPack {
        private final UUID id;
        private final UUID hostId;
        private final boolean required;
        private final Set<UUID> aliases = new LinkedHashSet<>();
        private final Set<Object> actions = new LinkedHashSet<>();
        private boolean originalOwner = true;
        private boolean loaded;
        private boolean failed;

        private SharedPack(UUID id, UUID hostId, boolean required) {
            this.id = id;
            this.hostId = hostId;
            this.required = required;
        }
    }

    private record RepeatableOffer(UUID id, Object listener, String originalUrl, String originalHash, OfferChange mirror) {
    }
}
