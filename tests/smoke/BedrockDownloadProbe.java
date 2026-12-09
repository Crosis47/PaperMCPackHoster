import com.google.gson.Gson;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import org.cloudburstmc.netty.channel.raknet.RakChannelFactory;
import org.cloudburstmc.netty.channel.raknet.config.RakChannelOption;
import org.cloudburstmc.protocol.bedrock.BedrockClientSession;
import org.cloudburstmc.protocol.bedrock.codec.v2225.Bedrock_v2225;
import org.cloudburstmc.protocol.bedrock.data.EncodingSettings;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthType;
import org.cloudburstmc.protocol.bedrock.data.auth.CertificateChainPayload;
import org.cloudburstmc.protocol.bedrock.data.definitions.BlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleBlockDefinition;
import org.cloudburstmc.protocol.bedrock.netty.initializer.BedrockClientInitializer;
import org.cloudburstmc.protocol.bedrock.packet.*;
import org.cloudburstmc.protocol.bedrock.util.EncryptionUtils;
import org.cloudburstmc.protocol.common.PacketSignal;
import org.cloudburstmc.protocol.common.DefinitionRegistry;
import org.geysermc.geyser.network.bedrock.GameProtocol;
import org.jose4j.jws.JsonWebSignature;

import java.net.InetSocketAddress;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class BedrockDownloadProbe implements BedrockPacketHandler {
    private static final Gson JSON = new Gson();
    private final CountDownLatch done = new CountDownLatch(1);
    private final KeyPair key = EncryptionUtils.createKeyPair();
    private final UUID oldId = UUID.fromString("00000000-0000-0000-0000-000000000005");
    private final UUID newId = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private final Map<Integer, byte[]> chunks = new java.util.TreeMap<>();
    private final byte[] expected;
    private final int port;
    private long chunkCount;
    private volatile boolean passed;
    private BedrockClientSession client;

    private BedrockDownloadProbe(byte[] expected, int port) {
        this.expected = expected;
        this.port = port;
    }

    public static void main(String[] args) throws Exception {
        var probe = new BedrockDownloadProbe(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(args[0])),
                Integer.parseInt(args[1]));
        var group = new NioEventLoopGroup(1);
        try {
            new Bootstrap().group(group).channelFactory(RakChannelFactory.client(NioDatagramChannel.class))
                    .option(RakChannelOption.RAK_PROTOCOL_VERSION, 11)
                    .handler(new BedrockClientInitializer() {
                        @Override protected void initSession(BedrockClientSession client) { probe.start(client); }
                    }).connect(new InetSocketAddress("127.0.0.1", probe.port)).sync();
            if (!probe.done.await(18, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the Bedrock resource pack stack");
            }
        } finally {
            group.shutdownGracefully().sync();
        }
        if (!probe.passed) System.exit(1);
    }

    private void start(BedrockClientSession client) {
        this.client = client;
        client.setCodec(Bedrock_v2225.CODEC);
        var helper = client.getPeer().getCodecHelper();
        helper.setEncodingSettings(EncodingSettings.UNLIMITED);
        helper.setBlockDefinitions(new DefinitionRegistry<BlockDefinition>() {
            public BlockDefinition getDefinition(int id) {
                return new SimpleBlockDefinition("minecraft:air", id, org.cloudburstmc.nbt.NbtMap.EMPTY);
            }
            public boolean isRegistered(BlockDefinition definition) { return true; }
        });
        client.setPacketHandler(this);
        var req = new RequestNetworkSettingsPacket();
        req.setProtocolVersion(GameProtocol.DEFAULT_BEDROCK_PROTOCOL);
        client.sendPacketImmediately(req);
    }

    private String sign(Map<String, ?> payload) throws Exception {
        var jwt = new JsonWebSignature();
        jwt.setAlgorithmHeaderValue("ES384");
        jwt.setHeader("x5u", Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
        jwt.setKey(key.getPrivate());
        jwt.setPayload(JSON.toJson(payload));
        return jwt.getCompactSerialization();
    }

    @Override public PacketSignal handle(NetworkSettingsPacket packet) {
        try {
            client.setCompression(packet.getCompressionAlgorithm());
            var name = "PackDownloadProbe";
            long now = Instant.now().getEpochSecond();
            var publicKey = Base64.getEncoder().encodeToString(key.getPublic().getEncoded());
            var identity = sign(Map.of("identityPublicKey", publicKey, "nbf", now - 30, "exp", now + 3600,
                    "iat", now, "certificateAuthority", true, "extraData", Map.of("displayName", name,
                    "identity", UUID.nameUUIDFromBytes(name.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString(), "XUID", "0")));
            var data = new java.util.HashMap<String, Object>();
            data.put("GameVersion", GameProtocol.DEFAULT_BEDROCK_VERSION);
            data.put("ServerAddress", "127.0.0.1:" + port);
            data.put("LanguageCode", "en_US");
            data.put("DeviceOS", 7);
            data.put("UIProfile", 0);
            data.put("CurrentInputMode", 1);
            data.put("DefaultInputMode", 1);
            data.put("DeviceId", UUID.randomUUID().toString());
            data.put("SkinId", "probe");
            data.put("SkinImageWidth", 64);
            data.put("SkinImageHeight", 64);
            data.put("SkinData", Base64.getEncoder().encodeToString(new byte[64 * 64 * 4]));
            data.put("SkinResourcePatch", encode("{\"geometry\":{\"default\":\"geometry.humanoid.custom\"}}"));
            data.put("SkinGeometryData", encode("{}"));
            data.put("CapeId", "");
            data.put("CapeData", "");
            data.put("SkinAnimationData", "");
            var login = new LoginPacket();
            login.setProtocolVersion(client.getCodec().getProtocolVersion());
            login.setAuthPayload(new CertificateChainPayload(List.of(identity), AuthType.SELF_SIGNED));
            login.setClientJwt(sign(data));
            client.sendPacket(login);
            return PacketSignal.HANDLED;
        } catch (Exception ex) { throw new RuntimeException(ex); }
    }

    private static String encode(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Override public PacketSignal handle(ServerToClientHandshakePacket packet) {
        try {
            var jwt = new JsonWebSignature();
            jwt.setCompactSerialization(packet.getJwt());
            var serverKey = EncryptionUtils.parseKey(jwt.getHeader("x5u"));
            jwt.setKey(serverKey);
            var payload = JSON.fromJson(jwt.getPayload(), com.google.gson.JsonObject.class);
            byte[] salt = Base64.getDecoder().decode(payload.get("salt").getAsString());
            client.enableEncryption(EncryptionUtils.getSecretKey(key.getPrivate(), serverKey, salt));
            client.sendPacketImmediately(new ClientToServerHandshakePacket());
            return PacketSignal.HANDLED;
        } catch (Exception ex) { throw new RuntimeException(ex); }
    }

    @Override public PacketSignal handle(ResourcePacksInfoPacket packet) {
        try {
            if (!packet.isForcedToAccept()) throw new IllegalStateException("Pack was optional");
            var entry = packet.getResourcePackInfos().stream()
                    .filter(info -> info.getPackId().equals(newId)).findFirst().orElseThrow();
            if (!entry.getPackVersion().equals("1.0.0") || entry.getPackSize() != expected.length
                    || packet.getResourcePackInfos().stream().anyMatch(info -> info.getPackId().equals(oldId))) {
                throw new IllegalStateException("Unexpected pack offer: " + packet.getResourcePackInfos());
            }
            var reply = new ResourcePackClientResponsePacket();
            reply.setStatus(ResourcePackClientResponsePacket.Status.SEND_PACKS);
            reply.getPackIds().add(newId + "_1.0.0");
            client.sendPacket(reply);
            return PacketSignal.HANDLED;
        } catch (Exception error) { return failed(error); }
    }

    @Override public PacketSignal handle(ResourcePackDataInfoPacket packet) {
        try {
            if (!packet.getPackId().equals(newId) || packet.getCompressedPackSize() != expected.length
                    || !java.util.Arrays.equals(packet.getHash(), java.security.MessageDigest.getInstance("SHA-256").digest(expected))) {
                throw new IllegalStateException("Unexpected pack download info: " + packet);
            }
            chunkCount = packet.getChunkCount();
            for (int index = 0; index < chunkCount; index++) {
                var request = new ResourcePackChunkRequestPacket();
                request.setPackId(newId);
                request.setPackVersion("1.0.0");
                request.setChunkIndex(index);
                client.sendPacket(request);
            }
            return PacketSignal.HANDLED;
        } catch (Exception error) { return failed(error); }
    }

    @Override public PacketSignal handle(ResourcePackChunkDataPacket packet) {
        try {
            if (!packet.getPackId().equals(newId)) throw new IllegalStateException("Wrong pack chunk");
            var buffer = packet.getData();
            byte[] bytes = new byte[buffer.readableBytes()];
            buffer.getBytes(buffer.readerIndex(), bytes);
            chunks.put(packet.getChunkIndex(), bytes);
            if (chunks.size() == chunkCount) {
                var joined = new java.io.ByteArrayOutputStream();
                for (var chunk:chunks.values()) joined.write(chunk);
                if (!java.util.Arrays.equals(joined.toByteArray(), expected)) throw new IllegalStateException("Download bytes differed");
                var reply=new ResourcePackClientResponsePacket();
                reply.setStatus(ResourcePackClientResponsePacket.Status.HAVE_ALL_PACKS);
                client.sendPacket(reply);
            }
            return PacketSignal.HANDLED;
        } catch (Exception error) { return failed(error); }
    }

    @Override public PacketSignal handle(ResourcePackStackPacket packet) {
        try {
            if (chunkCount == 0 || chunks.size() != chunkCount || packet.getResourcePacks().stream().noneMatch(info ->
                    info.getPackId().equals(newId.toString()) && info.getPackVersion().equals("1.0.0"))) {
                throw new IllegalStateException("Downloaded pack missing from resource pack stack");
            }
            System.out.println("PACK_DOWNLOAD_PASS: required 1.0.0 offer with a new UUID, verified full download and pack stack");
            passed = true;
            done.countDown();
            return PacketSignal.HANDLED;
        } catch (Exception error) { return failed(error); }
    }

    private PacketSignal failed(Throwable error) {
        error.printStackTrace();
        done.countDown();
        return PacketSignal.HANDLED;
    }

    @Override public void onDisconnect(CharSequence reason) {
        if (!passed) System.err.println("Bedrock disconnected: " + reason);
        done.countDown();
    }

    @Override public PacketSignal handle(DisconnectPacket packet) {
        System.out.println("Server disconnect: " + packet);
        done.countDown();
        return PacketSignal.HANDLED;
    }
}
