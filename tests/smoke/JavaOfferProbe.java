import static java.nio.charset.StandardCharsets.UTF_8;
import static org.geysermc.mcprotocollib.protocol.data.game.ResourcePackStatus.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
    private static final UUID SECOND = new UUID(0, 101);
    private static final String HOST_PROMPT = "Load the server resource packs?";
    private static final Component DOWNLOAD_FAILURE = Component.text(
            "The required server resource packs could not be downloaded. Try reconnecting.");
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
                probe.reply(OPENING, SUCCESSFULLY_LOADED);
                probe.registerChannel();
                probe.expectMirrorOffer(730, args[4], "", args[4], "");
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
        if (args[3].equals("join-handoff")) {
            var failures = new ArrayList<String>();
            for (var name : List.of("JoinProducers", "JoinHostFirst", "JoinGap", "JoinGapLoaded",
                    "JoinPopAfter", "JoinReplace", "JoinEarly")) {
                try (var probe = new JavaOfferProbe(args, name)) {
                    probe.checkJoinHandoff(args[2], args[4], name);
                    System.out.println("PASS " + name);
                } catch (AssertionError error) {
                    failures.add(name + ": " + error.getMessage());
                }
            }
            equal(List.of(), failures, "controlled join handoff failures");
            return;
        }
        try (var probe = new JavaOfferProbe(args)) {
            probe.checkFailedHostRetry(args[2], "encoded");
        }
        try (var probe = new JavaOfferProbe(args)) {
            probe.checkFailedHostRetry(args[2], "fallback-bundle");
        }
        try (var probe = new JavaOfferProbe(args)) {
            probe.checkHostRetryRecovery(args[2]);
        }
        try (var probe = new JavaOfferProbe(args)) {
            probe.join(args[2], FAILED_DOWNLOAD);
            probe.reply(OPENING, FAILED_DOWNLOAD);
            equal(List.of(), probe.request("object", "callback 190", "ok"), "late callback shares pending host offer");
            probe.retryHost("object", false, true, "retry");
            probe.reply(probe.hostId, DISCARDED);
            equal(List.of(), probe.request("object", "status", "null"), "superseded retry does not settle the producer");
            probe.reply(probe.hostId, ACCEPTED);
            equal(List.of(), probe.request("object", "status", "ACCEPTED"), "real acceptance reaches late owner");
            probe.reply(probe.hostId, SUCCESSFULLY_LOADED);
            equal(List.of(), probe.request("object", "status", "SUCCESSFULLY_LOADED"), "real success reaches late owner");
            probe.retryHost("encoded", true, true, "-");
            probe.reply(probe.hostId, ACCEPTED);
            probe.reply(probe.hostId, SUCCESSFULLY_LOADED);
            probe.request("object", "pack-statuses " + probe.hostId, "[ACCEPTED, SUCCESSFULLY_LOADED, ACCEPTED, SUCCESSFULLY_LOADED]");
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
        try (var probe = new JavaOfferProbe(args)) {
            probe.checkSharedReplacement(args[2]);
        }
        try (var probe = new JavaOfferProbe(args)) {
            probe.checkRepeatBound(args[2]);
        }
        try (var probe = new JavaOfferProbe(args)) {
            probe.join(args[2], SUCCESSFULLY_LOADED);
            probe.clearForRepeatTracking();
            probe.push("encoded", 803, false, "-");
            probe.reply(id(803), SUCCESSFULLY_LOADED);
            equal(List.of(), probe.request("encoded", "push 803 false -", probe.rawMarker),
                    "reconnect starts with fresh repeat history");
        }
        for (var failure : List.of(DECLINED, FAILED_DOWNLOAD, FAILED_RELOAD)) {
            try (var probe = new JavaOfferProbe(args)) {
                probe.join(args[2], SUCCESSFULLY_LOADED);
                if (failure == FAILED_DOWNLOAD) {
                    probe.retryHost("bundle", false, true, "retry");
                    probe.reply(probe.hostId, DISCARDED);
                }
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

    private void retryHost(String mode, boolean requestedRequired, boolean effectiveRequired, String prompt) throws Exception {
        expectPush(only(request(mode, "push-id " + hostId + " " + requestedRequired + " " + prompt,
                mode.equals("encoded") ? rawMarker : "ok")), hostId, hosted, effectiveRequired, prompt);
    }

    private void checkFailedHostRetry(String configUrl, String mode) throws Exception {
        loadHost(configUrl);
        retryHost(mode, false, false, "optional-retry");
        reply(hostId, ACCEPTED);
        reply(hostId, FAILED_RELOAD);
        request("object", "pack-statuses " + hostId, "[ACCEPTED, SUCCESSFULLY_LOADED, ACCEPTED, FAILED_RELOAD]");

        var pushes = request("object", "callback 191", "ok");
        checkCallbackHistory(191, "[]");
        expectPush(only(pushes), id(191), hosted, false, "-");
        reply(id(191), ACCEPTED);
        reply(id(191), SUCCESSFULLY_LOADED);
        checkCallbackHistory(191, "[ACCEPTED, SUCCESSFULLY_LOADED]");
    }

    private void loadHost(String configUrl) throws Exception {
        join(configUrl, SUCCESSFULLY_LOADED);
        reply(OPENING, SUCCESSFULLY_LOADED);
        reply(hostId, ACCEPTED);
        reply(hostId, SUCCESSFULLY_LOADED);
        request("object", "pack-statuses " + hostId, "[ACCEPTED, SUCCESSFULLY_LOADED]");
    }

    private void checkCallbackHistory(int producer, String statuses) throws Exception {
        request("object", "callback-history " + producer, statuses);
    }

    private void checkHostRetryRecovery(String configUrl) throws Exception {
        loadHost(configUrl);
        equal(List.of(), request("object", "callback 193", "ok"), "settled host offer is shared");
        checkCallbackHistory(193, "[ACCEPTED, SUCCESSFULLY_LOADED]");

        retryHost("encoded", false, false, "first-retry");
        equal(List.of(), request("object", "callback 194", "ok"), "producer shares the retry in flight");
        checkCallbackHistory(194, "[]");
        retryHost("object", false, false, "overlapping-retry");
        reply(hostId, ACCEPTED);
        reply(hostId, SUCCESSFULLY_LOADED);
        checkCallbackHistory(194, "[ACCEPTED]");
        reply(hostId, FAILED_RELOAD);
        checkCallbackHistory(194, "[ACCEPTED, FAILED_RELOAD]");

        expectPush(only(request("object", "callback 195", "ok")), id(195), hosted, false, "-");
        reply(id(195), SUCCESSFULLY_LOADED);
        checkCallbackHistory(195, "[SUCCESSFULLY_LOADED]");
        retryHost("encoded", false, false, "recovery");
        reply(hostId, ACCEPTED);
        reply(hostId, SUCCESSFULLY_LOADED);
        equal(List.of(), request("object", "callback 196", "ok"), "recovered host offer is shared again");
        checkCallbackHistory(196, "[ACCEPTED, SUCCESSFULLY_LOADED]");
        checkCallbackHistory(193, "[ACCEPTED, SUCCESSFULLY_LOADED]");
        checkCallbackHistory(194, "[ACCEPTED, FAILED_RELOAD]");

        equal(List.of(), request("object", "pop 196", "ok"), "new alias removes only its own share");
        equal(List.of(), request("object", "pop-id " + hostId, "ok"), "old aliases retain the recovered layer");
        equal(List.of(), request("object", "pop 193", "ok"), "failed alias still owns a share");
        equal(new ClientboundResourcePackPopPacket(hostId), only(request("encoded", "pop 194", rawMarker)),
                "last surviving alias removes the recovered physical layer");
        equal(new ClientboundResourcePackPopPacket(id(195)), only(request("object", "pop 195", "ok")),
                "independent producer removes its own physical layer");
    }

    private void checkSharedReplacement(String configUrl) throws Exception {
        join(configUrl, SUCCESSFULLY_LOADED);
        equal(List.of(), request("object", "callback 192", "ok"), "producer shares pending host offer");
        expectPush(only(request("object", "replace-id " + hostId + " unrelated", "ok")),
                hostId, ORIGIN, false, "unrelated");
        reply(hostId, SUCCESSFULLY_LOADED);
        equal(List.of(), request("object", "status", "DISCARDED"), "replacement cannot settle the producer as loaded");
        var removal = request("encoded", "pop 192", rawMarker);
        equal(false, removal.contains(new ClientboundResourcePackPopPacket(hostId)),
                "old producer cannot remove the unrelated replacement");
        equal(new ClientboundResourcePackPopPacket(hostId),
                only(request("object", "pop-id " + hostId, "ok")), "physical owner can remove the replacement");
    }

    private void checkRepeatBound(String configUrl) throws Exception {
        join(configUrl, SUCCESSFULLY_LOADED);
        clearForRepeatTracking();
        equal(List.of(), request("object", "small-repeat-bound", "ok"), "install two-slot repeat tracker");
        push("encoded", 801, false, "-");
        expectPush(only(request("encoded", "unmatched 802 untouched", rawMarker)), id(802), ORIGIN, false, "untouched");
        equal(new ClientboundResourcePackPopPacket(id(802)), only(request("encoded", "pop 802", rawMarker)),
                "a pending pop cannot erase the reply still in flight");
        push("encoded", 803, false, "-");
        reply(id(803), SUCCESSFULLY_LOADED);
        push("encoded", 803, false, "-");
        push("encoded", 804, false, "-");
        reply(id(804), SUCCESSFULLY_LOADED);
        push("encoded", 804, false, "-");

        clearForRepeatTracking();
        push("encoded", 805, false, "-");
        reply(id(805), SUCCESSFULLY_LOADED);
        equal(List.of(), request("encoded", "push 805 false -", rawMarker), "pop-all recovers for a fresh UUID");
        push("encoded", 803, false, "-");
        reply(id(803), SUCCESSFULLY_LOADED);
        push("encoded", 803, false, "-");
    }

    private void clearForRepeatTracking() throws Exception {
        equal(new ClientboundResourcePackPopPacket((UUID) null), only(request("encoded", "clear 0", rawMarker)), "pop-all");
    }

    private void checkJoinHandoff(String configUrl, String secondUrl, String name) throws Exception {
        checkConfigOffer(configUrl, SUCCESSFULLY_LOADED);
        boolean hostFirst = name.equals("JoinHostFirst");
        boolean popped = name.equals("JoinPopAfter");
        boolean replaced = name.equals("JoinReplace");
        boolean early = name.equals("JoinEarly");
        boolean loaded = name.equals("JoinGapLoaded");
        var packets = new ArrayList<Object>();
        if (early || loaded) {
            var first = next();
            packets.add(first);
            expectPush(first, OPENING, hosted, loaded ? null : true,
                    "join owner 100");
            reply(OPENING, ACCEPTED);
            reply(OPENING, early ? FAILED_DOWNLOAD : SUCCESSFULLY_LOADED);
        }
        equal(true, joined.await(12, TimeUnit.SECONDS), "entered play");
        for (Object event; (event = events.poll(800, TimeUnit.MILLISECONDS)) != null; ) {
            packets.add(event);
        }
        // Count pushes before applying pops or replacing active entries with the same ID.
        var pushes = packets.stream().filter(ClientboundResourcePackPushPacket.class::isInstance)
                .map(ClientboundResourcePackPushPacket.class::cast).toList();
        if (early) {
            var reasons = packets.stream().filter(DisconnectedEvent.class::isInstance)
                    .map(DisconnectedEvent.class::cast).map(DisconnectedEvent::getReason).toList();
            equal(List.of(DOWNLOAD_FAILURE), reasons, "early required failure, wire pushes " + summarize(pushes));
            equal(1L, pushes.stream().filter(push -> push.getUrl().equals(hosted)).count(), "early failure has no retry");
            return;
        }
        equal(popped ? 3 : replaced ? 4 : 2, pushes.size(), "physical push count " + summarize(pushes)
                + ", pops " + packets.stream().filter(ClientboundResourcePackPopPacket.class::isInstance).toList());
        var active = new LinkedHashMap<UUID, ClientboundResourcePackPushPacket>();
        for (var packet : packets) {
            if (packet instanceof ClientboundResourcePackPushPacket push) {
                active.put(push.getId(), push);
            } else if (packet instanceof ClientboundResourcePackPopPacket pop) {
                active.remove(pop.getId());
            } else {
                throw new AssertionError("Unexpected join event " + packet);
            }
        }
        var firstId = hostFirst || popped || replaced ? hostId : OPENING;
        var secondId = hostFirst ? hostedId(secondUrl) : SECOND;
        equal(replaced ? 3 : 2, active.size(), "active pack count");
        expectPush(active.get(firstId), firstId, hosted, loaded ? null : true,
                firstId.equals(hostId) ? (hostFirst ? hostPrompt(pushes, firstId) : null) : "join owner 100");
        expectPush(active.get(secondId), secondId, secondUrl, true,
                hostFirst ? hostPrompt(pushes, secondId) : "join owner 101");
        if (popped) {
            equal(List.of(new ClientboundResourcePackPopPacket(OPENING)),
                    packets.stream().filter(ClientboundResourcePackPopPacket.class::isInstance).toList(), "withdrawal on wire");
        }
        if (replaced) {
            expectPush(active.get(OPENING), OPENING, ORIGIN, false, "join owner 100");
        }
        if (popped || replaced) {
            return;
        }
        session.send(new ServerboundCustomPayloadPacket(Key.key("minecraft:register"), CHANNEL.asString().getBytes(UTF_8)));
        if (hostFirst) {
            equal(List.of(), request("object", "join-producers", "ok"), "host-first producers send no extra push");
        }
        if (!loaded) {
            reply(firstId, ACCEPTED);
        }
        reply(secondId, ACCEPTED);
        var accepted = List.of(ACCEPTED);
        var complete = List.of(ACCEPTED, SUCCESSFULLY_LOADED);
        checkJoinStatuses(loaded ? complete : accepted, accepted);
        if (name.equals("JoinGap")) {
            reply(firstId, FAILED_DOWNLOAD);
            var disconnect = next();
            equal(DOWNLOAD_FAILURE, disconnect instanceof DisconnectedEvent event ? event.getReason() : disconnect,
                    "required producer selected during the handoff enforces the host policy");
            return;
        }
        if (!loaded) {
            reply(firstId, SUCCESSFULLY_LOADED);
        }
        reply(secondId, SUCCESSFULLY_LOADED);
        checkJoinStatuses(complete, complete);
        equal(null, events.poll(400, TimeUnit.MILLISECONDS), "no push/pop after producer callbacks");
    }

    private void checkJoinStatuses(List<ResourcePackStatus> first, List<ResourcePackStatus> second) throws Exception {
        equal(List.of(), request("object", "join-statuses", "{" + OPENING + "=" + first + ", " + SECOND + "=" + second + "}"),
                "real statuses reach both original producer callbacks");
    }

    private static List<String> summarize(List<ClientboundResourcePackPushPacket> pushes) {
        return pushes.stream().map(push -> push.getId() + " " + (push.isRequired() ? "required" : "optional")
                + " " + push.getHash()).toList();
    }

    private static UUID hostedId(String url) {
        int end = url.lastIndexOf('/');
        return UUID.fromString(url.substring(end - 36, end));
    }

    private static String hostPrompt(List<ClientboundResourcePackPushPacket> pushes, UUID id) {
        return pushes.getLast().getId().equals(id) ? HOST_PROMPT : "-";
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
        registerChannel();
        for (int i = 5; i < args.length;) {
            switch (args[i++]) {
                case "offer" -> {
                    expectMirrorOffer(700 + i, args[i], args[i + 1], args[i + 2], args[i + 3]);
                    i += 4;
                }
                case "get" -> equal(200, httpStatus(args[i++]), "loopback fixture update");
                case "ready" -> {
                    String url = args[i++];
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
                    while (httpStatus(url) != 200) {
                        equal(true, System.nanoTime() < deadline, "mirror ready while the same client stays connected");
                        Thread.sleep(25);
                    }
                    equal(null, events.poll(600, TimeUnit.MILLISECONDS), "mirror readiness did not reoffer the pack");
                }
                case "race" -> {
                    String first = args[i];
                    String second = args[i + 1];
                    equal(List.of(), request("object", "mirror-race " + first + " " + second, "race complete"),
                            "controlled publication did not issue a pack offer");
                    int firstStatus = httpStatus(args[i + 2]);
                    int secondStatus = httpStatus(args[i + 3]);
                    equal(true, (firstStatus == 200 && secondStatus == 404) || (firstStatus == 404 && secondStatus == 200),
                            "exactly one canonical route");
                    String canonical = args[i + (firstStatus == 200 ? 2 : 3)];
                    expectMirrorOffer(700 + i, first, "", canonical, args[i + 4]);
                    expectMirrorOffer(800 + i, second, "", canonical, args[i + 4]);
                    i += 5;
                }
                case "disable" -> equal(List.of(), request("object", "disable", "disabled"), "disable acknowledgement");
                default -> throw new AssertionError("Unknown mirror probe action");
            }
        }
    }

    private void registerChannel() {
        session.send(new ServerboundCustomPayloadPacket(Key.key("minecraft:register"), CHANNEL.asString().getBytes(UTF_8)));
    }

    private void expectMirrorOffer(long number, String url, String hash, String expectedUrl, String expectedHash)
            throws Exception {
        var command = "url " + number + " " + url + (hash.isEmpty() ? "" : " " + hash);
        expectPush(only(request("object", command, "ok")), id(number), expectedUrl, expectedHash, false, "-");
        reply(id(number), SUCCESSFULLY_LOADED);
    }

    private static int httpStatus(String url) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(2)).build();
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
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

    private static void expectPush(Object packet, UUID id, String url, Boolean required, String prompt) {
        var hash = url.equals(ORIGIN) ? "f".repeat(40) : url.substring(url.lastIndexOf('/') + 1, url.length() - 4);
        expectPush(packet, id, url, hash, required, prompt);
    }

    private static void expectPush(Object packet, UUID id, String url, String hash, Boolean required, String prompt) {
        if (!(packet instanceof ClientboundResourcePackPushPacket offer)) {
            throw new AssertionError("Expected push for " + id + ", got " + packet);
        }
        equal(id, offer.getId(), "offer ID");
        equal(url, offer.getUrl(), "offer URL");
        equal(hash, offer.getHash(), "offer hash");
        if (required != null) {
            equal(required, offer.isRequired(), "required flag for " + id);
        }
        if (prompt != null) {
            equal(prompt.equals("-") ? null : Component.text(prompt), offer.getPrompt(), "prompt");
        }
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
