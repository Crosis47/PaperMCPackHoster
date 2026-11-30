# PaperMCPackHoster

PaperMCPackHoster serves Java resource packs from one HTTP port on Paper 26.3. It discovers exported packs in each enabled plugin's `resource-packs/` folder and sends Java packs as a native pack stack. It also intercepts matching Java pack offers from other plugins and `server.properties`. With Geyser-Spigot on the same server, it stages discovered Bedrock resource packs for Geyser to send.

## Setup

1. Put the PaperMCPackHoster JAR in the Paper server's `plugins` folder.
2. Restart the server and make **TCP 31651** reachable to Java players. Change the port in `plugins/PaperMCPackHoster/config.yml` if needed.

Plugin exports and `plugins/PaperMCPackHoster/packs/` both accept Java ZIPs and unpacked packs with `pack.mcmeta` at their root. The host takes a fresh snapshot on each startup. Its stack orders plugin packs by plugin name and then filename, with packs from the host's own folder last. Identical ZIPs in that stack keep their highest-priority position.

The embedded HTTP listener uses the hostname each Java player connected to by default. With a reverse proxy, set `public-url` to the reachable HTTP or HTTPS base URL and forward its `/packs/` path to the configured port. Set `required: false` to make the pack stack optional.

### How Java interception works

Block Nexus and Custom mcMMO Anvils can keep their Java delivery enabled. When an outgoing offer's SHA-1 matches a hosted ZIP, PaperMCPackHoster serves those exact bytes from its own URL. The first offer keeps its pack ID, prompt, and required flag. The host suppresses later copies unless the offer has an Adventure callback or is the pack configured in `server.properties`, where Paper may need a response for that pack ID.

The host handles Paper's play and configuration offers, including bundles and already encoded Java resource-pack packets on native 26.3 connections. On translated connections it handles Paper's native packet objects before translation. A proxy such as Velocity can also originate packs on its own connection to the client. Those offers need to be managed on the proxy.

### URL-only Java packs

The host mirrors the `resource-pack` URL from `server.properties` on startup, including when `resource-pack-sha1` is blank. For packs that other plugins offer only by URL, add their exact direct HTTP(S) download links to `remote-packs` in `plugins/PaperMCPackHoster/config.yml`.

```yaml
remote-packs:
  - 'https://packs.example.org/seasonal.zip'
```

Imported packs follow the sender's existing audience and timing. For an offer without a hash, the host matches the configured URL and supplies the downloaded ZIP's SHA-1. An offer with a hash must match the hosted bytes. A failed import or unmatched offer keeps its original URL. The host fetches configured links on each restart and expects direct download URLs that serve the same pack to every recipient.

Java discovery skips the Anvils plugin's generated `combined-java.zip` to avoid stacking it over the individual exports.

## Bedrock packs

On startup, PaperMCPackHoster gives Geyser-Spigot the Bedrock `.mcpack` and `.zip` archives it discovers in plugin exports and in `plugins/PaperMCPackHoster/packs/`. Both locations also accept unpacked Bedrock packs with `manifest.json` or `pack_manifest.json` at the root. Supply a Bedrock-format pack for each set of assets Bedrock players should receive. Packs with the same manifest UUID as a pack Geyser already loaded, such as Block Nexus's directly installed pack, are skipped. Geyser controls delivery and whether Bedrock players must accept the packs, including its own folder and global or per-session packs registered by extensions.

## Upgrading from ServerPackHost

Replace the old JAR with the PaperMCPackHoster JAR. When `plugins/PaperMCPackHoster/` is absent, the plugin copies the previous `config.yml` and `packs/` directory into it on startup. An existing PaperMCPackHoster folder takes precedence.

Build using Java 25 and `mvn clean package` from the PaperMCPackHoster project directory.
