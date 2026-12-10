import static java.nio.charset.StandardCharsets.UTF_8;

import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.kyori.adventure.resource.ResourcePackInfo;
import net.kyori.adventure.resource.ResourcePackRequest;
import net.kyori.adventure.resource.ResourcePackStatus;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundResourcePackPopPacket;
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.GameProtocols;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

public class JavaOfferFixture extends JavaPlugin implements Listener {
    private static final String CHANNEL = "packtest:check";
    private static final String ORIGIN = "https://fixture.invalid/original.zip";
    private static final UUID OPENING = new UUID(0, 100);
    private String hash;
    private ResourcePackStatus callbackStatus;

    @Override
    public void onEnable() {
        try {
            var local = Path.of("plugins/PaperMCPackHoster/packs/java.zip");
            if (Files.exists(local)) {
                hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(local)));
            }
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getMessenger().registerIncomingPluginChannel(this, CHANNEL, this::request);
        getServer().getMessenger().registerOutgoingPluginChannel(this, CHANNEL);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        // Join offers run before the host's scheduled send. The probe withholds a result for this push.
        if (hash != null) {
            channel(event.getPlayer()).writeAndFlush(push(OPENING, false, "join", hash));
        }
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
        var id = new UUID(0, Long.parseLong(command[2]));
        if (operation.equals("callback")) {
            callbackStatus = null;
            player.sendResourcePacks(ResourcePackRequest.resourcePackRequest()
                    .packs(ResourcePackInfo.resourcePackInfo(id, URI.create(ORIGIN), hash))
                    .replace(false).callback((pack, status, audience) -> {
                        if (pack.equals(id) && audience.equals(player)) {
                            callbackStatus = status;
                        }
                    }).build());
            getServer().getScheduler().runTask(this, () -> mark(player, "ok"));
            return;
        }
        Packet<? super ClientGamePacketListener> packet = switch (operation) {
            case "push" -> push(id, Boolean.parseBoolean(command[3]), command[4], hash);
            case "unmatched" -> push(id, false, command[3], "f".repeat(40));
            case "url" -> new ClientboundResourcePackPushPacket(id, command[3], "", false, Optional.empty());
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
