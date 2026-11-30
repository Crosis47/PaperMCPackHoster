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
    private static final OfferChange DROP = new OfferChange(null, null);

    private final PaperMCPackHoster host;
    private final BiFunction<InetSocketAddress, PackCatalog.HostedPack, URI> downloadUrl;
    private final Map<String, PackCatalog.HostedPack> packs = new HashMap<>();
    private final Map<URI, PackCatalog.HostedPack> urlPacks;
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
    private final Method popId;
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

    PackOfferInterceptor(PaperMCPackHoster host, List<PackCatalog.HostedPack> packs,
                         Map<URI, PackCatalog.HostedPack> urlPacks,
                         BiFunction<InetSocketAddress, PackCatalog.HostedPack, URI> downloadUrl)
            throws ReflectiveOperationException {
        this.host = host;
        this.downloadUrl = downloadUrl;
        this.urlPacks = urlPacks;
        var serverPack = host.getServer().getServerResourcePack();
        serverPackId = serverPack == null ? null : serverPack.getId();
        for (var pack : packs) {
            this.packs.putIfAbsent(pack.sha1(), pack);
        }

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
        popId = popPacket.getMethod("id");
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
        private final Map<UUID, String> offered = new HashMap<>();
        private final WireOffers wire = new WireOffers();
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
                        outbound = bundle ? rewriteBundle(packet) : intercept(packet);
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    warn(e);
                }
            }

            if (outbound == null) {
                promise.trySuccess();
            } else {
                context.write(outbound, promise);
            }
        }

        private Object rewriteBundle(Object bundle) throws ReflectiveOperationException {
            // Paper sends Adventure's play-phase requests as a bundle. Most gameplay bundles contain no packs.
            var contents = (Iterable<?>) bundleContents.invoke(bundle);
            for (var packet : contents) {
                if (pushPacket.isInstance(packet) || popPacket.isInstance(packet)) {
                    var outgoing = new ArrayList<>();
                    boolean changed = false;
                    for (var member : contents) {
                        var replacement = intercept(member);
                        changed |= replacement != member;
                        if (replacement != null) {
                            outgoing.add(replacement);
                        }
                    }
                    if (!changed) {
                        return bundle;
                    }
                    return outgoing.isEmpty() ? null : newBundle.newInstance(outgoing);
                }
            }
            return bundle;
        }

        private Object intercept(Object packet) throws ReflectiveOperationException {
            if (!bedrock && pushPacket.isInstance(packet)) {
                return rewrite(packet);
            }
            if (popPacket.isInstance(packet)) {
                var id = (Optional<?>) popId.invoke(packet);
                if (id.isPresent()) {
                    offered.remove(id.get());
                } else {
                    offered.clear();
                }
            }
            return packet;
        }

        private Object rewrite(Object packet) throws ReflectiveOperationException {
            var id = (UUID) pushId.invoke(packet);
            var change = resolveOffer(id, (String) pushUrl.invoke(packet), (String) pushHash.invoke(packet));
            if (change == null) {
                return packet;
            }
            return change == DROP ? null : newPush.newInstance(id, change.url(), change.hash(),
                    pushRequired.invoke(packet), pushPrompt.invoke(packet));
        }

        private OfferChange resolveOffer(UUID id, String originalUrl, String originalHash) throws ReflectiveOperationException {
            var hash = originalHash.toLowerCase(Locale.ROOT);
            var pack = packs.get(hash);
            if (pack == null && hash.isEmpty() && !urlPacks.isEmpty()) {
                var url = PackCatalog.packUrl(originalUrl);
                if (url != null) {
                    pack = urlPacks.get(url);
                }
            }
            if (pack == null) {
                offered.remove(id);
                return null;
            }

            var listener = packetListener.invoke(connection);
            if (commonListener.isInstance(listener) && BedrockPlayerDetector.isBedrockPlayer(host.getServer(),
                    (UUID) profileId.invoke(profile.invoke(listener)))) {
                bedrock = true;
                return null;
            }

            var url = downloadUrl.apply((InetSocketAddress) virtualHost.get(connection), pack);
            if (url == null) {
                return null;
            }
            hash = pack.sha1();
            if (offered.containsValue(hash) && !needsStatus(listener, id)) {
                return DROP;
            }
            var address = url.toASCIIString();
            offered.put(id, hash);
            return address.equals(originalUrl) && hash.equals(originalHash) ? null : new OfferChange(address, hash);
        }

        private boolean needsStatus(Object listener, UUID id) throws IllegalAccessException {
            // Vanilla can wait for this pack ID to finish configuration. Adventure callbacks also belong to an ID.
            return id.equals(serverPackId)
                    || (commonListener.isInstance(listener) && ((Map<?, ?>) callbacks.get(listener)).containsKey(id));
        }

        @Override
        public void channelRead(ChannelHandlerContext context, Object packet) {
            if (!closed && !offered.isEmpty() && statusPacket.isInstance(packet)) {
                try {
                    var action = statusAction.invoke(packet);
                    if (!((Enum<?>) action).name().equals("SUCCESSFULLY_LOADED") && (boolean) statusTerminal.invoke(action)) {
                        offered.remove(statusId.invoke(packet));
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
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
                    }
                } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
                    warn(e);
                }

                if (outbound != buffer) {
                    buffer.release();
                }
                if (outbound == null) {
                    promise.trySuccess();
                } else {
                    context.write(outbound, promise);
                }
            }

            private ByteBuf rewriteBytes(ChannelHandlerContext context, ByteBuf buffer, PackWirePackets.Ids ids)
                    throws ReflectiveOperationException {
                var input = buffer.duplicate();
                int type = PackWirePackets.readVarInt(input);
                if (type == ids.pop()) {
                    if (input.readableBytes() == 1 && input.readUnsignedByte() == 0) {
                        offered.clear();
                    } else if (input.readableBytes() == 17 && input.readUnsignedByte() == 1) {
                        offered.remove(PackWirePackets.readId(input));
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
                    return buffer;
                }
                var change = resolveOffer(id, url, hash);
                if (change == null) {
                    return buffer;
                }
                if (change == DROP) {
                    return null;
                }
                var output = context.alloc().buffer(buffer.readableBytes());
                try {
                    output.writeBytes(buffer, buffer.readerIndex(), prefixLength);
                    PackWirePackets.writeString(output, change.url());
                    PackWirePackets.writeString(output, change.hash());
                    output.writeBytes(input);
                    return output;
                } catch (RuntimeException | Error e) {
                    output.release();
                    throw e;
                }
            }
        }
    }

    private record OfferChange(String url, String hash) {
    }
}
