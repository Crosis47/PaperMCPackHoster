# PaperMCPackHoster

PaperMCPackHoster serves Java resource packs from one HTTP port on Paper 26.3. It discovers exported packs in each enabled plugin's `resource-packs/` folder and sends Java packs as a native pack stack. With Geyser-Spigot on the same server, it also stages discovered Bedrock resource packs for Geyser to send.

## Setup

1. Put the PaperMCPackHoster JAR in the Paper server's `plugins` folder.
2. Set `java.enabled: false` in Block Nexus's `resource-packs.yml` so it exports its ZIP for PaperMCPackHoster to serve. Custom mcMMO Anvils exports its ZIP and delegates delivery automatically in builds with PaperMCPackHoster integration. For older Anvils builds and other plugins, turn off their original Java pack delivery if they still export their ZIPs.
3. Restart the server and make **TCP 31651** reachable to Java players. Change the port in `plugins/PaperMCPackHoster/config.yml` if needed.

Add existing ZIPs or unpacked Java packs with `pack.mcmeta` at their root to `plugins/PaperMCPackHoster/packs/` to serve them alongside the discovered exports. The host takes a fresh snapshot on each startup. Plugin packs are ordered by plugin name and then filename. Packs from the host's own folder are sent last so they can override earlier packs.

The embedded HTTP listener uses the hostname each Java player connected to by default. With a reverse proxy, set `public-url` to the reachable HTTP or HTTPS base URL and forward its `/packs/` path to the configured port. Set `required: false` to make the pack stack optional.

Java discovery includes packs exported by Block Nexus and Custom mcMMO Anvils. It skips the Anvils plugin's generated combined archive to avoid delivering its assets twice.

## Bedrock packs

On startup, PaperMCPackHoster gives Geyser-Spigot the Bedrock `.mcpack` and `.zip` archives it discovers in plugin exports and in `plugins/PaperMCPackHoster/packs/`. The host's own folder also accepts unpacked Bedrock packs with `manifest.json` or `pack_manifest.json` at the root. Supply a Bedrock-format pack for each set of assets Bedrock players should receive. Packs with the same manifest UUID as a pack Geyser already loaded, such as Block Nexus's directly installed pack, are skipped. Geyser controls delivery and whether Bedrock players must accept the packs.

## Upgrading from ServerPackHost

Replace the old JAR with the PaperMCPackHoster JAR. When `plugins/PaperMCPackHoster/` is absent, the plugin copies the previous `config.yml` and `packs/` directory into it on startup. An existing PaperMCPackHoster folder takes precedence.

Build using Java 25 and `mvn clean package` from the PaperMCPackHoster project directory.
