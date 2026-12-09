import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.bukkit.plugin.java.JavaPlugin;
import org.geysermc.geyser.api.GeyserApi;
import org.geysermc.geyser.api.event.EventRegistrar;
import org.geysermc.geyser.api.event.lifecycle.GeyserPostInitializeEvent;
import org.geysermc.geyser.api.pack.PathPackCodec;
import org.geysermc.geyser.registry.Registries;

public class PackFixture extends JavaPlugin {
    @Override
    public void onEnable() {
        GeyserApi.api().eventBus().subscribe(EventRegistrar.of(this), GeyserPostInitializeEvent.class, this::check);
    }

    private void check(GeyserPostInitializeEvent event) {
        var packs = Registries.RESOURCE_PACKS.get();
        var expected = Map.of(1L, "From enabled exporter", 2L, "Nested", 3L, "Geyser original", 4L, "Unpacked");
        var expectedIds = expected.keySet().stream().map(number -> new UUID(0, number)).collect(
                java.util.stream.Collectors.toSet());
        if (!packs.keySet().equals(expectedIds)) {
            throw new AssertionError("Unexpected Geyser resource pack UUIDs: " + packs.keySet());
        }
        for (var entry : expected.entrySet()) {
            var pack = packs.get(new UUID(0, entry.getKey())).pack();
            if (!entry.getValue().equals(pack.manifest().header().name())) {
                throw new AssertionError("Wrong pack for " + entry.getKey());
            }
            if (entry.getKey() == 1L && !"fixture-content-key".equals(pack.contentKey())) {
                throw new AssertionError("Missing .key");
            }
            var path = ((PathPackCodec) pack.codec()).path();
            if ((entry.getKey() == 3L) != path.getFileName().equals(Path.of("existing.mcpack"))) {
                throw new AssertionError("Unexpected source for " + entry.getKey() + " " + path);
            }
        }
        getLogger().info("GEYSER_PACK_REGISTRY_PASS");
    }
}
