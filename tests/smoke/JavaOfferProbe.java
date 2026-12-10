import static java.nio.charset.StandardCharsets.UTF_8;
import static org.geysermc.mcprotocollib.protocol.data.game.ResourcePackStatus.*;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.geysermc.geyser.platform.spigot.shaded.net.kyori.adventure.key.Key;
import org.geysermc.geyser.platform.spigot.shaded.net.kyori.adventure.text.Component;
import org.geysermc.mcprotocollib.network.ClientSession;
import org.geysermc.mcprotocollib.network.Session;
import org.geysermc.mcprotocollib.network.event.session.DisconnectedEvent;
import org.geysermc.mcprotocollib.network.event.session.SessionAdapter;
import org.geysermc.mcprotocollib.network.factory.ClientNetworkSessionFactory;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.data.game.ResourcePackStatus;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundCustomPayloadPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundResourcePackPopPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundResourcePackPushPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundCustomPayloadPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundResourcePackPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.ClientboundPlayerPositionPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundPlayerLoadedPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.level.ServerboundAcceptTeleportationPacket;

public final class JavaOfferProbe implements AutoCloseable {
    private static final Key CHANNEL = Key.key("packtest:check");
    private static final String ORIGIN = "https://fixture.invalid/original.zip";
    private static final UUID CONFIG = new UUID(0, 26);
    private static final UUID OPENING = new UUID(0, 100);
    private final LinkedBlockingQueue<Object> events = new LinkedBlockingQueue<>();
    private final CountDownLatch joined = new CountDownLatch(1);
    private final ClientSession session;
    private final String hosted;
    private final UUID hostId;
    private final String rawMarker;

    private JavaOfferProbe(String[] args) {
        this(args, "PackProbe");
    }

    private JavaOfferProbe(String[] args, String name) {
        hosted = args[1];
        hostId = hosted.equals("-") ? null
                : UUID.fromString(hosted.substring(hosted.lastIndexOf('/') - 36, hosted.lastIndexOf('/')));
        rawMarker = args[3];
        session = ClientNetworkSessionFactory.factory().setAddress("127.0.0.1", Integer.parseInt(args[0]))
                .setProtocol(new MinecraftProtocol(name)).create();
        session.addListener(new SessionAdapter() {
            @Override
            public void packetReceived(Session session, Packet packet) {
                if (packet instanceof ClientboundPlayerPositionPacket position) {
                    var point = position.getPosition();
                    session.send(new ServerboundAcceptTeleportationPacket(position.getId(),
                            point.getX(), point.getY(), point.getZ(), position.getYRot(), position.getXRot()));
                    session.send(ServerboundPlayerLoadedPacket.INSTANCE);
                    joined.countDown();
                } else if (packet instanceof ClientboundResourcePackPushPacket
                        || packet instanceof ClientboundResourcePackPopPacket) {
                    events.add(packet);
                } else if (packet instanceof ClientboundCustomPayloadPacket payload && CHANNEL.equals(payload.getChannel())) {
                    events.add(new String(payload.getData(), UTF_8));
                }
            }

            @Override
            public void disconnected(DisconnectedEvent event) {
                events.add(event);
            }
        });
        session.connect(true);
    }

    public static void main(String[] args) throws Exception {
        if (args[3].equals("matching-config")) {
            try (var probe = new JavaOfferProbe(args)) {
                probe.checkConfigOffer(args[2], SUCCESSFULLY_LOADED);
                expectPush(probe.next(), OPENING, ORIGIN, "f".repeat(40), false, "join");
                equal(null, probe.events.poll(400, TimeUnit.MILLISECONDS), "loaded configuration pack covers join");
            }
            try (var probe = new JavaOfferProbe(args)) {
                probe.checkConfigOffer(args[2], FAILED_DOWNLOAD);
                expectPush(probe.next(), OPENING, ORIGIN, "f".repeat(40), false, "join");
                expectPush(probe.next(), probe.hostId, probe.hosted, true, "Load the server resource packs?");
                probe.reply(probe.hostId, SUCCESSFULLY_LOADED);
            }
            System.out.println("PASS matching configuration offer avoids a second download after successful load");
            return;
        }
        if (args[3].equals("mirror")) {
            try (var probe = new JavaOfferProbe(args)) {
                probe.checkMirrorOffers(args);
            }
            return;
        }
        try (var probe = new JavaOfferProbe(args)) {
            probe.join(args[2], FAILED_DOWNLOAD);
            probe.reply(OPENING, FAILED_DOWNLOAD);
            equal(List.of(), probe.request("object", "callback 190", "ok"), "late callback shares pending host offer");
            probe.reply(probe.hostId, ACCEPTED);
            equal(List.of(), probe.request("object", "status", "ACCEPTED"), "real acceptance reaches late owner");
            probe.reply(probe.hostId, SUCCESSFULLY_LOADED);
            equal(List.of(), probe.request("object", "status", "SUCCESSFULLY_LOADED"), "real success reaches late owner");
            equal(List.of(), probe.request("object", "callback 191", "ok"), "already loaded host offer is shared");
            equal(List.of(), probe.request("object", "status", "SUCCESSFULLY_LOADED"), "late owner receives prior success");
            equal(List.of(), probe.request("object", "pop 191", "ok"), "one producer can remove its share");
            equal(List.of(), probe.request("object", "pop-id " + probe.hostId, "ok"), "producer keeps the host entry loaded");
            equal(new ClientboundResourcePackPopPacket(probe.hostId), only(probe.request("encoded", "pop 190", probe.rawMarker)),
                    "last owner removes the physical host entry");
            probe.exercise("object", 200);
            probe.exercise("bundle", 300);
            probe.exercise("encoded", 400);

            // A proven offer from the object encoder also covers an identical raw write.
            probe.push("object", 500, false, "-");
            probe.reply(id(500), SUCCESSFULLY_LOADED);
            equal(List.of(), probe.request("encoded", "push 500 false -", probe.rawMarker), "cross-path repeat");
            expectPush(only(probe.request("bundle", "callback 500", "ok")), id(500), probe.hosted, false, "-");
            probe.reply(id(500), FAILED_DOWNLOAD);
            equal(List.of(), probe.request("object", "status", "FAILED_DOWNLOAD"), "Paper callback");

            probe.push("fallback", 600, false, "before");
            probe.push("fallback-bundle", 600, true, "after");
            equal(new ClientboundResourcePackPopPacket(id(600)),
                    only(probe.request("fallback-bundle", "pop 600", "ok")), "fallback removal");
            expectPush(only(probe.request("fallback-bundle", "unmatched 601 untouched", "ok")),
                    id(601), ORIGIN, false, "untouched");
        }
        for (var failure : List.of(DECLINED, FAILED_DOWNLOAD, FAILED_RELOAD)) {
            try (var probe = new JavaOfferProbe(args)) {
                probe.join(args[2], SUCCESSFULLY_LOADED);
                probe.reply(probe.hostId, failure);
                var disconnect = (DisconnectedEvent) probe.next();
                var expected = switch (failure) {
                    case DECLINED -> "The server resource packs are required. Enable server resource packs and reconnect.";
                    case FAILED_DOWNLOAD -> "The required server resource packs could not be downloaded. Try reconnecting.";
                    case FAILED_RELOAD -> "The required server resource packs could not be applied. Try reconnecting.";
                    default -> throw new AssertionError(failure);
                };
                equal(Component.text(expected), disconnect.getReason(), "host kick for " + failure);
            }
        }
        try (var probe = new JavaOfferProbe(args, "JoinOwner")) {
            probe.checkConfigOffer(args[2], SUCCESSFULLY_LOADED);
            expectPush(probe.next(), OPENING, probe.hosted, true, "join owner");
            equal(null, probe.events.poll(400, TimeUnit.MILLISECONDS), "one centrally hosted required join offer");
            probe.session.send(new ServerboundCustomPayloadPacket(Key.key("minecraft:register"),
                    CHANNEL.asString().getBytes(UTF_8)));
            probe.reply(OPENING, ACCEPTED);
            equal(List.of(), probe.request("object", "status", "ACCEPTED"), "join owner's callback");
            probe.reply(OPENING, FAILED_DOWNLOAD);
            var disconnect = (DisconnectedEvent) probe.next();
            equal(Component.text("The required server resource packs could not be downloaded. Try reconnecting."),
                    disconnect.getReason(), "required external join offer failure");
        }
        try (var probe = new JavaOfferProbe(args, "JoinRemoved")) {
            probe.checkConfigOffer(args[2], SUCCESSFULLY_LOADED);
            expectPush(probe.next(), OPENING, probe.hosted, true, "join owner");
            equal(new ClientboundResourcePackPopPacket(OPENING), probe.next(), "external join removal");
            expectPush(probe.next(), probe.hostId, probe.hosted, true, "Load the server resource packs?");
            probe.reply(probe.hostId, SUCCESSFULLY_LOADED);
        }
        try (var probe = new JavaOfferProbe(args, "JoinWrapped")) {
            probe.checkConfigOffer(args[2], SUCCESSFULLY_LOADED);
            expectPush(probe.next(), OPENING, probe.hosted, true, "join owner");
            equal(null, probe.events.poll(400, TimeUnit.MILLISECONDS), "wrapped connection gets one offer");
            probe.reply(OPENING, SUCCESSFULLY_LOADED);
        }
        System.out.println("PASS Java pack lifecycle with " + args[3] + " encoded writes and simulated Via marker");
    }

    private void join(String configUrl, ResourcePackStatus configResult) throws Exception {
        checkConfigOffer(configUrl, configResult);
        expectPush(next(), OPENING, ORIGIN, "f".repeat(40), false, "join");
        expectPush(next(), hostId, hosted, true, "Load the server resource packs?");
        session.send(new ServerboundCustomPayloadPacket(Key.key("minecraft:register"), CHANNEL.asString().getBytes(UTF_8)));
    }

    private void checkConfigOffer(String configUrl, ResourcePackStatus configResult) throws Exception {
        expectPush(next(), CONFIG, configUrl, false, "-");
        reply(CONFIG, ACCEPTED);
        reply(CONFIG, configResult);
    }

    private void checkMirrorOffers(String[] args) throws Exception {
        expectPush(next(), CONFIG, args[2], args[4], false, "-");
        reply(CONFIG, ACCEPTED);
        reply(CONFIG, SUCCESSFULLY_LOADED);
        equal(true, joined.await(8, TimeUnit.SECONDS), "configuration completed");
        if (hostId != null) {
            expectPush(next(), OPENING, ORIGIN, "f".repeat(40), false, "join");
            expectPush(next(), hostId, hosted, true, "Load the server resource packs?");
            reply(OPENING, SUCCESSFULLY_LOADED);
            reply(hostId, SUCCESSFULLY_LOADED);
        }
        session.send(new ServerboundCustomPayloadPacket(Key.key("minecraft:register"), CHANNEL.asString().getBytes(UTF_8)));
        for (int i = 5; i < args.length; i += 3) {
            if (args[i].equals("disable")) {
                equal(List.of(), request("object", "disable", "disabled"), "disable acknowledgement");
                return;
            }
            var id = id(700 + i);
            expectPush(only(request("object", "url " + (700 + i) + " " + args[i], "ok")), id, args[i + 1],
                    args[i + 2], false, "-");
            reply(id, SUCCESSFULLY_LOADED);
        }
    }

    private void exercise(String mode, long first) throws Exception {
        var a = id(first);
        var b = id(first + 1);
        var marker = mode.equals("encoded") ? rawMarker : "ok";
        push(mode, first, false, "-");
        reply(a, ACCEPTED);
        push(mode, first, false, "-"); // An exact pending resend still gets through.
        push(mode, first, true, "escalated");
        reply(a, DISCARDED);
        reply(a, DISCARDED);
        reply(a, FAILED_DOWNLOAD);
        push(mode, first, false, "-");
        reply(a, SUCCESSFULLY_LOADED);
        equal(List.of(), request(mode, "push " + first + " false -", marker), mode + " redundant repeat");
        push(mode, first, false, "changed");
        reply(a, SUCCESSFULLY_LOADED);
        push(mode, first, false, "-");
        reply(a, SUCCESSFULLY_LOADED);

        push(mode, first + 1, false, "-");
        reply(b, SUCCESSFULLY_LOADED);
        push(mode, first, false, "-");
        reply(a, SUCCESSFULLY_LOADED);
        equal(new ClientboundResourcePackPopPacket(b), only(request(mode, "pop " + (first + 1), marker)), mode + " pop");
        push(mode, first + 1, false, "-");
        reply(b, SUCCESSFULLY_LOADED);
        equal(new ClientboundResourcePackPopPacket((UUID) null), only(request(mode, "clear 0", marker)), mode + " pop-all");
        push(mode, first + 1, false, "-");
        reply(b, DECLINED);
        push(mode, first + 1, false, "-");
        reply(b, SUCCESSFULLY_LOADED);
        expectPush(only(request(mode, "unmatched " + (first + 2) + " untouched", marker)),
                id(first + 2), ORIGIN, false, "untouched");
        push(mode, first + 1, false, "-"); // The intervening push can change stack precedence.
        reply(b, SUCCESSFULLY_LOADED);

        // A status from the push before a pop cannot establish that the retry loaded.
        var retry = first + 3;
        push(mode, retry, false, "-");
        equal(new ClientboundResourcePackPopPacket(id(retry)), only(request(mode, "pop " + retry, marker)), mode + " pending pop");
        push(mode, retry, false, "-");
        reply(id(retry), SUCCESSFULLY_LOADED);
        push(mode, retry, false, "-");
        reply(id(retry), DISCARDED);
        reply(id(retry), SUCCESSFULLY_LOADED);
    }

    private void push(String mode, long number, boolean required, String prompt) throws Exception {
        var result = request(mode, "push " + number + " " + required + " " + prompt,
                mode.equals("encoded") ? rawMarker : "ok");
        equal(1, result.size(), mode + " push " + number + " packet count");
        expectPush(result.getFirst(), id(number), hosted, required, prompt);
    }

    private List<Object> request(String mode, String command, String expected) throws Exception {
        session.send(new ServerboundCustomPayloadPacket(CHANNEL, (mode + " " + command).getBytes(UTF_8)));
        var packets = new ArrayList<>();
        for (var event = next(); ; event = next()) {
            if (event instanceof String marker) {
                equal(expected, marker, mode + " " + command);
                return packets;
            }
            if (event instanceof DisconnectedEvent disconnected) {
                throw new AssertionError(mode + " " + command + " disconnected: " + disconnected.getReason(), disconnected.getCause());
            }
            packets.add(event);
        }
    }

    private static void expectPush(Object packet, UUID id, String url, boolean required, String prompt) {
        var hash = url.equals(ORIGIN) ? "f".repeat(40) : url.substring(url.lastIndexOf('/') + 1, url.length() - 4);
        expectPush(packet, id, url, hash, required, prompt);
    }

    private static void expectPush(Object packet, UUID id, String url, String hash, boolean required, String prompt) {
        if (!(packet instanceof ClientboundResourcePackPushPacket offer)) {
            throw new AssertionError("Expected push for " + id + ", got " + packet);
        }
        equal(id, offer.getId(), "offer ID");
        equal(url, offer.getUrl(), "offer URL");
        equal(hash, offer.getHash(), "offer hash");
        equal(required, offer.isRequired(), "required flag");
        equal(prompt.equals("-") ? null : Component.text(prompt), offer.getPrompt(), "prompt");
    }

    private void reply(UUID id, ResourcePackStatus status) {
        session.send(new ServerboundResourcePackPacket(id, status));
    }

    private Object next() throws InterruptedException {
        var event = events.poll(12, TimeUnit.SECONDS);
        if (event == null) {
            throw new AssertionError("Timed out waiting for server packet");
        }
        return event;
    }

    private static Object only(List<Object> packets) {
        equal(1, packets.size(), "number of packets " + packets);
        return packets.getFirst();
    }

    private static UUID id(long number) {
        return new UUID(0, number);
    }

    private static void equal(Object expected, Object actual, String label) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError(label + " expected " + expected + ", got " + actual);
        }
    }

    @Override
    public void close() {
        session.disconnect("probe finished");
    }
}
