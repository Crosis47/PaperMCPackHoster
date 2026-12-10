package crosis47.minecraft.papermcpackhoster;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelPipeline;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

final class PackWirePackets {
    private final int nativeVersion;
    private final Field connectionVersion;
    private final Field encoderProtocol;
    private final Method protocolId;
    private final Ids configuration;
    private final Ids play;

    PackWirePackets(ClassLoader loader, Class<?> connection) throws ReflectiveOperationException {
        var constants = loader.loadClass("net.minecraft.SharedConstants");
        nativeVersion = (int) constants.getMethod("getProtocolVersion").invoke(null);
        connectionVersion = connection.getField("protocolVersion");
        encoderProtocol = loader.loadClass("net.minecraft.network.PacketEncoder").getDeclaredField("protocolInfo");
        encoderProtocol.setAccessible(true);
        protocolId = encoderProtocol.getType().getMethod("id");
        configuration = resolveIds(loader, "configuration.ConfigurationProtocols");
        play = resolveIds(loader, "game.GameProtocols");
    }

    private static Ids resolveIds(ClassLoader loader, String protocols) throws ReflectiveOperationException {
        var common = loader.loadClass("net.minecraft.network.protocol.common.CommonPacketTypes");
        var push = common.getField("CLIENTBOUND_RESOURCE_PACK_PUSH").get(null);
        var pop = common.getField("CLIENTBOUND_RESOURCE_PACK_POP").get(null);
        var provider = loader.loadClass("net.minecraft.network.ProtocolInfo$DetailsProvider");
        var template = loader.loadClass("net.minecraft.network.protocol." + protocols).getField("CLIENTBOUND_TEMPLATE");
        var details = provider.getMethod("details");
        var visitorClass = loader.loadClass("net.minecraft.network.ProtocolInfo$Details$PacketVisitor");
        int[] ids = {-1, -1};
        var visitor = Proxy.newProxyInstance(loader, new Class<?>[]{visitorClass}, (proxy, method, args) -> {
            if (args[0].equals(push)) {
                ids[0] = (int) args[1];
            } else if (args[0].equals(pop)) {
                ids[1] = (int) args[1];
            }
            return null;
        });
        details.getReturnType().getMethod("listPackets", visitorClass).invoke(details.invoke(template.get(null)), visitor);
        if (ids[0] < 0 || ids[1] < 0) {
            throw new NoSuchFieldException("Could not resolve resource pack packet IDs for " + protocols);
        }
        return new Ids(ids[0], ids[1]);
    }

    boolean mightBePack(ByteBuf buffer) {
        if (!buffer.isReadable()) {
            return false;
        }
        int first = buffer.getUnsignedByte(buffer.readerIndex());
        return configuration.startsWith(first) || play.startsWith(first);
    }

    Ids currentIds(ChannelPipeline pipeline, Object connection) throws ReflectiveOperationException {
        var encoder = pipeline.get("encoder");
        if (!encoderProtocol.getDeclaringClass().isInstance(encoder) || connectionVersion.getInt(connection) != nativeVersion
                || pipeline.get("via-encoder") != null || pipeline.get("via-decoder") != null) {
            return null;
        }
        var phase = (Enum<?>) protocolId.invoke(encoderProtocol.get(encoder));
        return switch (phase.name()) {
            case "CONFIGURATION" -> configuration;
            case "PLAY" -> play;
            default -> null;
        };
    }

    static UUID readId(ByteBuf buffer) {
        return new UUID(buffer.readLong(), buffer.readLong());
    }

    static int readVarInt(ByteBuf buffer) {
        int value = 0;
        for (int shift = 0; shift < 32; shift += 7) {
            int next = buffer.readUnsignedByte();
            value |= (next & 0x7f) << shift;
            if ((next & 0x80) == 0) {
                return value;
            }
        }
        throw new IllegalArgumentException("Invalid packet VarInt");
    }

    static String readString(ByteBuf buffer, int maxLength) {
        int length = readVarInt(buffer);
        if (length < 0 || length > maxLength * 3) {
            throw new IllegalArgumentException("Invalid resource pack packet string");
        }
        return buffer.readCharSequence(length, StandardCharsets.UTF_8).toString();
    }

    static void writeString(ByteBuf buffer, String value) {
        var bytes = value.getBytes(StandardCharsets.UTF_8);
        writeVarInt(buffer, bytes.length);
        buffer.writeBytes(bytes);
    }

    static void writeVarInt(ByteBuf buffer, int value) {
        while (value >= 0x80) {
            buffer.writeByte((value & 0x7f) | 0x80);
            value >>>= 7;
        }
        buffer.writeByte(value);
    }

    record Ids(int push, int pop) {
        boolean startsWith(int first) {
            return first == firstByte(push) || first == firstByte(pop);
        }

        private static int firstByte(int id) {
            return id < 0x80 ? id : (id & 0x7f) | 0x80;
        }
    }
}
