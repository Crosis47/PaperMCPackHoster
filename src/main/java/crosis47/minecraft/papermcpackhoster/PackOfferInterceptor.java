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
import java.util.BitSet;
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
    private static final int MAX_PENDING_REPEATS = 128;
    private static final int HISTORY_BUCKETS = 4096;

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
    private final Object discardedAction;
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
        discardedAction = statusAction.getReturnType().getField("DISCARDED").get(null);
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
        private final RepeatOffers repeats = new RepeatOffers(MAX_PENDING_REPEATS);
        private final WireOffers wire = new WireOffers();
        private final DeferredPackWrites objectWrites = new DeferredPackWrites();
        private final DeferredPackWrites wireWrites = new DeferredPackWrites();
        private final Map<UUID, PhysicalOffer> physicalOffers = new HashMap<>();
        private final Map<UUID, SharedPack> sharedByHostId = new HashMap<>();
        private final Map<UUID, SharedPack> aliases = new HashMap<>();
        private final BitSet uncertainPhysicalIds = new BitSet();
        private boolean sharingComplete = true;
        private Map<UUID, JoinOffer> joinOffers = joinPackHashes.isEmpty() ? null : new LinkedHashMap<>();
        // A null value marks a reused, removed or otherwise ineligible ID.
        private Map<UUID, EquivalentOffer> equivalentOffers = joinPackHashes.isEmpty() ? null : new HashMap<>();
        private final Set<String> committedJoinPacks = new HashSet<>();
        private final Set<UUID> delegatedRequired = new HashSet<>();
        private Player joinedPlayer;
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
                    repeats.stop();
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
                        repeats.stop();
                        outbound = bundle ? rewriteBundle(context, packet) : rewrite(context, packet);
                        if ((joinOffers != null || equivalentOffers != null) && (!bundle || outbound != packet)) {
                            promise = watchWrite(promise);
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    repeats.stop();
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
                var wireId = popOffer(id);
                if (id != null) {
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
            var write = prepareOffer(id, mirror, offerRequired, listener);
            if (write == null) {
                return null;
            }
            if (write.orphan() != null) {
                context.write(newPop.newInstance(Optional.of(write.orphan())), context.voidPromise());
            }
            if (mirror == null || (mirror.matches(url, hash) && write.required() == offerRequired)) {
                return packet;
            }
            return newPush.newInstance(id, mirror.url(), mirror.hash(), write.required(), pushPrompt.invoke(packet));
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
                repeats.stop();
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
            if (id.equals(serverPackId) || !sharingComplete || physicalOffers.containsKey(id)
                    || uncertainPhysicalIds.get(historyBucket(id))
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
            if (!shared.loaded) {
                shared.waitingAliases.put(id, offerRequired);
            }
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

        private OfferWrite prepareOffer(UUID id, OfferChange mirror, boolean offerRequired, Object listener)
                throws ReflectiveOperationException {
            if (shareOffer(id, mirror, offerRequired, listener)) {
                return null;
            }
            if (!playListener.isInstance(listener)) {
                return new OfferWrite(recordOffer(id, mirror, offerRequired, listener), null);
            }
            var physical = physicalOffers.get(id);
            var previous = physical == null ? null : physical.shared;
            var retry = previous != null && previous.offer.equals(mirror) ? previous : null;
            // Statuses carry no generation. An outstanding reply from different bytes cannot
            // satisfy the new layer's aliases or count toward join coverage.
            boolean ambiguous = retry == null && (uncertainPhysicalIds.get(historyBucket(id))
                    || (physical != null && physical.pending != 0));
            boolean effectiveRequired = offerRequired;
            if (ambiguous) {
                forgetJoinOffer(id);
                if (equivalentOffers != null) {
                    equivalentOffers.replace(id, null);
                }
            } else if (retry == null || (retry.failed && physical.pending == 0)) {
                effectiveRequired = recordOffer(id, mirror, offerRequired, listener);
            } else if (!retry.failed && !retry.loaded && !effectiveRequired) {
                effectiveRequired = retry.waitingAliases.containsValue(true) || delegatedRequired.contains(id)
                        || (required && (joinOffers != null && joinOffers.containsKey(id)
                        || ((Map<?, ?>) callbacks.get(listener)).get(id) instanceof PaperMCPackHoster.JoinPackCallback));
            }
            return new OfferWrite(effectiveRequired,
                    trackPhysicalOffer(id, physical, retry, mirror, effectiveRequired, ambiguous));
        }

        private UUID trackPhysicalOffer(UUID id, PhysicalOffer physical, SharedPack retry, OfferChange mirror,
                                        boolean offerRequired, boolean ambiguous) throws ReflectiveOperationException {
            var orphan = aliases.containsKey(id) ? removeSharedOffer(id) : null;
            if (physical == null) {
                if (physicalOffers.size() == MAX_JOIN_OFFERS) {
                    sharingComplete = false;
                    uncertainPhysicalIds.set(historyBucket(id));
                    return orphan;
                }
                physical = new PhysicalOffer();
                physicalOffers.put(id, physical);
            }
            if (retry != null) {
                retry.originalOwner = true;
                retry.required = offerRequired;
                if (physical.pending == 0) {
                    // This push replaces the loaded client layer. Keep its owners, but wait for
                    // the new result before replaying success or counting it as join coverage.
                    retry.loaded = false;
                    retry.failed = false;
                    retry.actions.clear();
                    var equivalent = equivalentOffers == null ? null : equivalentOffers.get(id);
                    if (equivalent != null && equivalent.loaded()) {
                        equivalentOffers.put(id, new EquivalentOffer(equivalent.hostId(), equivalent.hash(), false));
                    }
                }
            } else {
                if (physical.shared != null) {
                    discardSharedPack(physical.shared, true);
                    physical.shared = null;
                }
                if (!ambiguous && mirror != null && !id.equals(serverPackId) && joinPackHashes.contains(mirror.hash())) {
                    physical.shared = new SharedPack(id, mirror, offerRequired);
                    if (debugOffers) {
                        trace("sends client pack " + id + " for " + mirror.hash() + " (host ID "
                                + mirror.packId() + ", required " + offerRequired + ")");
                    }
                }
            }
            var candidate = physical.shared;
            if (candidate != null && !candidate.failed) {
                sharedByHostId.compute(candidate.offer.packId(), (packId, current) ->
                        current == null || current.failed || id.equals(packId) ? candidate : current);
            }
            physical.active = true;
            if (physical.pending < Integer.MAX_VALUE) {
                physical.pending++;
            }
            return orphan;
        }

        private UUID popOffer(UUID id) throws ReflectiveOperationException {
            removeOffer(id);
            repeats.pop(id);
            if (id == null) {
                clearSharedPacks();
                return null;
            }
            return removeSharedOffer(id);
        }

        private UUID removeSharedOffer(UUID id) throws ReflectiveOperationException {
            var shared = aliases.remove(id);
            if (shared != null) {
                shared.aliases.remove(id);
                shared.waitingAliases.remove(id);
                if (shared.originalOwner || !shared.aliases.isEmpty()) {
                    return null;
                }
                id = shared.id;
            }
            var physical = physicalOffers.get(id);
            if (physical != null) {
                shared = physical.shared;
                if (shared != null) {
                    if (!shared.aliases.isEmpty()) {
                        shared.originalOwner = false;
                        return null;
                    }
                    discardSharedPack(shared, false);
                    physical.shared = null;
                }
                physical.active = false;
                if (physical.pending == 0) {
                    physicalOffers.remove(id);
                }
            }
            return id;
        }

        private void discardSharedPack(SharedPack shared, boolean replaced) throws ReflectiveOperationException {
            sharedByHostId.remove(shared.offer.packId(), shared);
            shared.aliases.forEach(id -> aliases.remove(id, shared));
            var handler = replaced ? channel.pipeline().context(this) : null;
            if (handler != null) {
                for (var alias : shared.waitingAliases.keySet()) {
                    handler.fireChannelRead(newStatus.newInstance(alias, discardedAction));
                }
            }
        }

        private void clearSharedPacks() {
            physicalOffers.forEach((id, offer) -> {
                if (offer.pending != 0) {
                    uncertainPhysicalIds.set(historyBucket(id));
                }
            });
            physicalOffers.clear();
            sharedByHostId.clear();
            aliases.clear();
            sharingComplete = true;
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object packet) {
            Runnable afterStatus = null;
            List<Object> forwarded = List.of();
            boolean forwardOriginal = true;
            if (!closed && (repeats.enabled || joinOffers != null || equivalentOffers != null
                    || !delegatedRequired.isEmpty() || !physicalOffers.isEmpty())
                    && statusPacket.isInstance(packet)) {
                try {
                    var action = statusAction.invoke(packet);
                    var id = (UUID) statusId.invoke(packet);
                    var name = ((Enum<?>) action).name();
                    boolean terminal = (boolean) statusTerminal.invoke(action);
                    boolean loaded = name.equals("SUCCESSFULLY_LOADED");
                    var physical = physicalOffers.get(id);
                    var shared = physical == null ? null : physical.shared;
                    boolean sharedStatus = shared != null && physical.pending != 0 && !shared.failed;
                    if (terminal) {
                        repeats.complete(id, loaded);
                        if (physical != null && physical.pending > 0) {
                            physical.pending--;
                            if (physical.pending == 0 && !physical.active) {
                                physicalOffers.remove(id);
                            }
                            if (physical.pending != 0 && sharedStatus && (loaded || action == discardedAction)) {
                                // A compatible push is still pending. A discard can be for the
                                // superseded push, and a success cannot prove the retry loaded.
                                // Paper's UUID-keyed callbacks must stay registered for its result.
                                return;
                            }
                        }
                    }
                    if (sharedStatus) {
                        boolean first = shared.actions.add(action);
                        if (terminal) {
                            shared.loaded = loaded;
                            shared.failed = !shared.loaded;
                        }
                        if (first && !shared.waitingAliases.isEmpty()) {
                            forwarded = new ArrayList<>(shared.waitingAliases.size());
                            for (var alias : shared.waitingAliases.keySet()) {
                                forwarded.add(newStatus.newInstance(alias, action));
                            }
                        }
                        if (terminal) {
                            shared.waitingAliases.clear();
                        }
                    }
                    if (shared != null) {
                        forwardOriginal = shared.originalOwner;
                    }
                    if (terminal && (shared == null || sharedStatus)) {
                        var equivalent = equivalentOffers == null ? null : equivalentOffers.get(id);
                        if (loaded) {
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
                        }
                        var failure = required ? requiredFailure(name) : null;
                        if (delegatedRequired.remove(id) && failure != null) {
                            var player = joinedPlayer;
                            afterStatus = () -> host.onPackStatus(player, failure);
                        }
                        var waiting = joinOffers == null ? null : joinOffers.get(id);
                        if (waiting != null && !loaded) {
                            if (failure == null) {
                                joinOffers.remove(id);
                            } else if (waiting.failure() == null) {
                                joinOffers.put(id, new JoinOffer(waiting.hash(), failure));
                            }
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    repeats.stop();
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
                    } else if (repeats.hasHistory()) {
                        repeats.stop();
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    repeats.stop();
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
                    if (repeats.enabled || joinOffers != null || equivalentOffers != null || !physicalOffers.isEmpty()) {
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
                    var id = input.readBoolean() ? PackWirePackets.readId(input) : null;
                    var wireId = popOffer(id);
                    if (id == null) {
                        return buffer;
                    }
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
                    repeats.stop();
                    joinOffers = null;
                    equivalentOffers = null;
                    return buffer;
                }
                var listener = packetListener.invoke(connection);
                var mirror = resolveOffer(url, hash, listener);
                // An optional push with no prompt ends in two zero bytes. Treat other tails as opaque.
                var offer = repeats.enabled && mirror != null && input.readableBytes() == 2
                        && input.getShort(input.readerIndex()) == 0 && hasNoStatusObligation(listener, id)
                        ? new RepeatableOffer(id, listener, url, hash, mirror) : null;
                if (repeats.redundant(offer)) {
                    return null;
                }
                var offerRequired = input.readBoolean();
                var write = prepareOffer(id, mirror, offerRequired, listener);
                if (write == null) {
                    return null;
                }
                if (write.orphan() != null) {
                    context.write(physicalPop(context, ids, write.orphan()), context.voidPromise());
                }
                repeats.sent(id, write.required() ? null : offer);
                return mirror == null || (mirror.matches(url, hash) && write.required() == offerRequired)
                        ? buffer : replaceOffer(context, buffer, input, prefixLength, mirror, write.required());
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

    private record OfferWrite(boolean required, UUID orphan) {
    }

    private static final class PhysicalOffer {
        private boolean active;
        private int pending;
        private SharedPack shared;
    }

    private static final class SharedPack {
        private final UUID id;
        private final OfferChange offer;
        private boolean required;
        private final Set<UUID> aliases = new LinkedHashSet<>();
        private final Map<UUID, Boolean> waitingAliases = new LinkedHashMap<>();
        private final Set<Object> actions = new LinkedHashSet<>();
        private boolean originalOwner = true;
        private boolean loaded;
        private boolean failed;

        private SharedPack(UUID id, OfferChange offer, boolean required) {
            this.id = id;
            this.offer = offer;
            this.required = required;
        }
    }

    private record RepeatableOffer(UUID id, Object listener, String originalUrl, String originalHash, OfferChange mirror) {
    }

    private static int historyBucket(UUID id) {
        return id.hashCode() & (HISTORY_BUCKETS - 1);
    }

    private static final class RepeatOffers {
        private final int limit;
        private final Map<UUID, Integer> pending = new HashMap<>();
        private final BitSet uncertainIds = new BitSet();
        private RepeatableOffer last;
        private boolean enabled = true;
        private boolean saturated;

        private RepeatOffers(int limit) {
            this.limit = limit;
        }

        private boolean redundant(RepeatableOffer offer) {
            return offer != null && offer.equals(last) && !pending.containsKey(offer.id());
        }

        private boolean hasHistory() {
            return last != null || !pending.isEmpty() || saturated || !uncertainIds.isEmpty();
        }

        private void sent(UUID id, RepeatableOffer candidate) {
            if (!enabled) {
                return;
            }
            last = null;
            int bucket = historyBucket(id);
            if (saturated || uncertainIds.get(bucket)) {
                uncertainIds.set(bucket);
                return;
            }
            int count = pending.getOrDefault(id, 0);
            if (count == limit || (count == 0 && pending.size() == limit)) {
                forgetPending();
                uncertainIds.set(bucket);
                saturated = true;
                return;
            }
            if (count == 0) {
                last = candidate;
            }
            pending.put(id, count + 1);
        }

        private void complete(UUID id, boolean loaded) {
            pending.computeIfPresent(id, (key, count) -> count == 1 ? null : count - 1);
            if (!loaded && last != null && last.id().equals(id)) {
                last = null;
            }
        }

        private void pop(UUID id) {
            last = null;
            if (id == null) {
                forgetPending();
                saturated = false;
            }
        }

        private void forgetPending() {
            // Pop-all permits fresh UUIDs to be tracked again. A fixed set of buckets
            // conservatively remembers IDs whose replies may still arrive on this connection.
            pending.keySet().forEach(id -> uncertainIds.set(historyBucket(id)));
            pending.clear();
        }

        private void stop() {
            enabled = false;
            last = null;
            pending.clear();
            uncertainIds.clear();
        }
    }
}
