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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.logging.Level;
import net.kyori.adventure.key.Key;

final class PackOfferInterceptor implements AutoCloseable {
    private static final Key KEY = Key.key("papermcpackhoster", "pack_offers");
    private static final String HANDLER = "papermcpackhoster_pack_offers";
    private static final String WIRE_HANDLER = "papermcpackhoster_wire_packs";

    private final PaperMCPackHoster host;
    private final BiFunction<InetSocketAddress, PackCatalog.HostedPack, URI> downloadUrl;
    private final PackCatalog catalog;
    private final Map<Channel, ConnectionOffers> channels = new ConcurrentHashMap<>();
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
    private final Class<?> statusPacket;
    private final Method statusId;
    private final Method statusAction;
    private final Method statusTerminal;
    private final Class<?> bundlePacket;
    private final Constructor<?> newBundle;
    private final Method bundleContents;
    private final Field virtualHost;
    private final Method packetListener;
    private final Class<?> commonListener;
    private final Method profile;
    private final Method profileId;
    private final Field callbacks;
    private final UUID serverPackId;
    private final PackWirePackets wirePackets;
    private volatile boolean closed;

    PackOfferInterceptor(PaperMCPackHoster host, PackCatalog catalog,
                         BiFunction<InetSocketAddress, PackCatalog.HostedPack, URI> downloadUrl)
            throws ReflectiveOperationException {
        this.host = host;
        this.downloadUrl = downloadUrl;
        this.catalog = catalog;
        var serverPack = host.getServer().getServerResourcePack();
        serverPackId = serverPack == null ? null : serverPack.getId();

        // Paper's server classes expose the connection before either configuration or play sends pack offers.
        var loader = host.getServer().getClass().getClassLoader();
        var connection = loader.loadClass("net.minecraft.network.Connection");
        wirePackets = wirePackets(loader, connection);
        virtualHost = connection.getField("virtualHost");
        packetListener = connection.getMethod("getPacketListener");
        commonListener = loader.loadClass("net.minecraft.server.network.ServerCommonPacketListenerImpl");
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
        statusPacket = loader.loadClass(packetPackage + "ServerboundResourcePackPacket");
        statusId = statusPacket.getMethod("id");
        statusAction = statusPacket.getMethod("action");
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
                var handler = new ConnectionOffers(connection);
                channel.pipeline().addBefore("packet_handler", HANDLER, handler);
                channels.put(channel, handler);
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
                if (channel.pipeline().context(handler.wire) != null) {
                    channel.pipeline().remove(handler.wire);
                }
                if (channel.pipeline().context(handler) != null) {
                    channel.pipeline().remove(handler);
                }
            });
        } catch (RejectedExecutionException ignored) {
            channels.remove(channel, handler);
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
        channels.forEach(this::uninstall);
    }

    private final class ConnectionOffers extends ChannelDuplexHandler {
        private final Object connection;
        private final Map<UUID, Integer> pending = new HashMap<>();
        private final WireOffers wire = new WireOffers();
        private RepeatableOffer lastOffer;
        private boolean canTrack = true;
        private boolean bedrock;

        private ConnectionOffers(Object connection) {
            this.connection = connection;
        }

        @Override
        public void write(ChannelHandlerContext context, Object packet, ChannelPromise promise) {
            Object outbound = packet;
            if (!closed && !bedrock) {
                try {
                    boolean bundle = bundlePacket.isInstance(packet);
                    if ((bundle || pushPacket.isInstance(packet) || popPacket.isInstance(packet))
                            && (context.pipeline().context(wire) == null
                            || wirePackets.currentIds(context.pipeline(), connection) == null)) {
                        // Encoded writes on this connection can bypass inspection, so the stack is unknown.
                        stopTracking();
                        outbound = bundle ? rewriteBundle(packet) : rewrite(packet);
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    stopTracking();
                    warn(e);
                }
            }
            context.write(outbound, promise);
        }

        private Object rewriteBundle(Object bundle) throws ReflectiveOperationException {
            // Paper sends Adventure's play-phase requests as a bundle. Most gameplay bundles contain no packs.
            var contents = (Iterable<?>) bundleContents.invoke(bundle);
            for (var packet : contents) {
                if (pushPacket.isInstance(packet) || popPacket.isInstance(packet)) {
                    var outgoing = new ArrayList<>();
                    boolean changed = false;
                    for (var member : contents) {
                        var replacement = rewrite(member);
                        changed |= replacement != member;
                        outgoing.add(replacement);
                    }
                    return changed ? newBundle.newInstance(outgoing) : bundle;
                }
            }
            return bundle;
        }

        private Object rewrite(Object packet) throws ReflectiveOperationException {
            if (bedrock || !pushPacket.isInstance(packet)) {
                return packet;
            }
            var url = (String) pushUrl.invoke(packet);
            var hash = (String) pushHash.invoke(packet);
            var mirror = resolveOffer(url, hash, packetListener.invoke(connection));
            if (mirror == null || mirror.matches(url, hash)) {
                return packet;
            }
            return newPush.newInstance(pushId.invoke(packet), mirror.url(), mirror.hash(),
                    pushRequired.invoke(packet), pushPrompt.invoke(packet));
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
                return null;
            }

            var url = downloadUrl.apply((InetSocketAddress) virtualHost.get(connection), pack);
            return url == null ? null : new OfferChange(url.toASCIIString(), pack.sha1());
        }

        private boolean hasNoStatusObligation(Object listener, UUID id) throws IllegalAccessException {
            // Vanilla can wait for this pack ID to finish configuration. Adventure callbacks also belong to an ID.
            return !id.equals(serverPackId) && commonListener.isInstance(listener)
                    && !((Map<?, ?>) callbacks.get(listener)).containsKey(id);
        }

        private void stopTracking() {
            canTrack = false;
            lastOffer = null;
            pending.clear();
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object packet) {
            if (!closed && canTrack && statusPacket.isInstance(packet)) {
                try {
                    var action = statusAction.invoke(packet);
                    if ((boolean) statusTerminal.invoke(action)) {
                        var id = (UUID) statusId.invoke(packet);
                        pending.computeIfPresent(id, (key, count) -> count == 1 ? null : count - 1);
                        if (lastOffer != null && lastOffer.id().equals(id)
                                && !((Enum<?>) action).name().equals("SUCCESSFULLY_LOADED")) {
                            lastOffer = null;
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    stopTracking();
                    warn(e);
                }
            }
            context.fireChannelRead(packet);
        }

        @Override
        public void handlerRemoved(ChannelHandlerContext context) {
            channels.remove(context.channel(), this);
        }

        private final class WireOffers extends ChannelOutboundHandlerAdapter {
            @Override
            public void write(ChannelHandlerContext context, Object packet, ChannelPromise promise) {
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
                    warn(e);
                }

                if (outbound != buffer) {
                    buffer.release();
                }
                if (outbound == null) {
                    promise.trySuccess();
                } else {
                    if (canTrack) {
                        promise = promise.unvoid().addListener(result -> {
                            if (!result.isSuccess()) {
                                stopTracking();
                            }
                        });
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
                var outbound = mirror == null || mirror.matches(url, hash)
                        ? buffer : replaceAddress(context, buffer, input, prefixLength, mirror);
                if (canTrack) {
                    // Replies only identify the UUID. An overlapping resend cannot establish which push loaded.
                    lastOffer = awaitingStatus ? null : offer;
                    pending.merge(id, 1, Integer::sum);
                }
                return outbound;
            }

            private ByteBuf replaceAddress(ChannelHandlerContext context, ByteBuf buffer, ByteBuf tail,
                                           int prefixLength, OfferChange mirror) {
                var output = context.alloc().buffer(buffer.readableBytes());
                try {
                    output.writeBytes(buffer, buffer.readerIndex(), prefixLength);
                    PackWirePackets.writeString(output, mirror.url());
                    PackWirePackets.writeString(output, mirror.hash());
                    output.writeBytes(tail);
                    return output;
                } catch (RuntimeException | Error e) {
                    output.release();
                    throw e;
                }
            }
        }
    }

    private record OfferChange(String url, String hash) {
        boolean matches(String url, String hash) {
            return this.url.equals(url) && this.hash.equals(hash);
        }
    }

    private record RepeatableOffer(UUID id, Object listener, String originalUrl, String originalHash, OfferChange mirror) {
    }
}
