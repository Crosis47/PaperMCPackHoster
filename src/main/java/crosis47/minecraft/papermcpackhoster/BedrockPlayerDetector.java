package crosis47.minecraft.papermcpackhoster;

import java.util.List;
import java.util.UUID;
import org.bukkit.Server;
import org.bukkit.entity.Player;

final class BedrockPlayerDetector {
    private static final List<Provider> PROVIDERS = List.of(
            new Provider("Geyser-Spigot", "org.geysermc.geyser.api.GeyserApi", "api", "isBedrockPlayer"),
            new Provider("floodgate", "org.geysermc.floodgate.api.FloodgateApi", "getInstance", "isFloodgatePlayer")
    );

    private BedrockPlayerDetector() {
    }

    static boolean isBedrockPlayer(Player player) {
        return isBedrockPlayer(player.getServer(), player.getUniqueId());
    }

    static boolean isBedrockPlayer(Server server, UUID playerId) {
        var plugins = server.getPluginManager();
        for (var provider : PROVIDERS) {
            var plugin = plugins.getPlugin(provider.pluginName());
            if (plugin == null || !plugin.isEnabled()) {
                continue;
            }
            try {
                var api = plugin.getClass().getClassLoader().loadClass(provider.apiClass());
                var instance = api.getMethod(provider.accessor()).invoke(null);
                if (instance != null && Boolean.TRUE.equals(
                        api.getMethod(provider.predicate(), UUID.class).invoke(instance, playerId))) {
                    return true;
                }
            } catch (ReflectiveOperationException | LinkageError ignored) {
                // Try the other provider when this API is unavailable.
            }
        }
        return false;
    }

    private record Provider(String pluginName, String apiClass, String accessor, String predicate) {
    }
}
