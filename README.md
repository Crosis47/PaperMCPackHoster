# PaperMCPackHoster

PaperMCPackHoster serves Java resource packs from one HTTP port on Paper 26.3. It discovers exported packs in each enabled plugin's `resource-packs/` folder and sends Java packs as a native pack stack. It also intercepts matching Java pack offers from other plugins and `server.properties`. With Geyser-Spigot on the same server, it stages discovered Bedrock resource packs for Geyser to send.

## Setup

1. Put the PaperMCPackHoster JAR in the Paper server's `plugins` folder.
2. Restart the server and make **TCP 31651** reachable to Java players. Change the port in `plugins/PaperMCPackHoster/config.yml` if needed.

Plugin exports and `plugins/PaperMCPackHoster/packs/` both accept Java ZIPs and unpacked packs with `pack.mcmeta` at their root. The host takes a fresh snapshot on each startup. Its stack orders plugin packs by plugin name and then filename, with packs from the host's own folder last. Identical ZIPs in that stack keep their highest-priority position. Keep only the packs you intend to publish in these folders, including any generated archives.

Each plugin's resolved data directory is the boundary for automatic discovery. To relocate packs, relocate the data directory and keep `resource-packs/` or `packs/` as a regular directory inside it. Discovery requires a regular pack directory and skips symbolic links, filesystem redirects such as junctions, and special files among its contents. The same rules apply to legacy pack imports and neighboring Bedrock `.key` files. Ordinary files, including hard links, are treated as publishable content. An unpacked pack publishes every regular file included in its snapshot. An accepted archive is served byte for byte. Keep private files outside pack folders and archives, and keep the source tree stable during startup.

By default, the download URL uses the player's Minecraft virtual hostname and the pack listener's port. With a reverse proxy, set `public-url` to the reachable HTTP or HTTPS base URL, for example `https://cdn.example.org/minecraft/assets`. Forward the full `/minecraft/assets/packs/…` path to the plugin's HTTP listener. IPv6 addresses in overrides use brackets. An omitted port uses the scheme's default, and explicit ports must be 1–65535. An optional prefix uses single slashes and ASCII letters, digits, `.`, `_`, `~` or `-`. A trailing slash is optional. Percent escapes, `.` and `..` segments, repeated slashes, credentials, queries and fragments are rejected at startup. Set `required: false` to make the pack stack optional.

### HTTP capacity

Each listener allows 16 simultaneous ZIP downloads and 20 concurrent HTTP tasks, including requests whose headers are still being parsed. There is no request queue. An otherwise valid download that reaches the handler while all download slots are busy receives an empty `503` with `Retry-After: 1`. When all 20 tasks are busy, the JDK closes newly dispatched connections before parsing their requests, so clients may see a disconnect. The TCP listen backlog requests 32 pending connections from the OS.

The plugin gives each dispatched HTTP task two minutes from worker start, including parsing and streaming. Expiry interrupts the worker and aborts blocked socket I/O. Shutdown closes listener sockets immediately and waits up to two seconds for workers. If a worker is still exiting, snapshot deletion waits in the background until the workers have stopped.

By default, Java 25's listener sets limits on header size and idle time and leaves total connections and request and response deadlines unlimited. For public exposure, enforce connection limits and request-header deadlines at a reverse proxy and bind the plugin listener to loopback or restrict access to the proxy. If the JDK listener is directly reachable, set limits on the Java command line before `-jar`, for example `-Djdk.httpserver.maxConnections=64 -Dsun.net.httpserver.maxReqTime=5`. These startup properties apply to every embedded JDK HTTP server in the JVM. Java 25 applies the connection limit per listener, counting idle, newly accepted and active sockets, and closes excess connections without an HTTP response. The request deadline uses seconds and covers parsing from the first readable data through the request body. It also shortens the idle allowance of sockets that have sent nothing. JDK timeouts are checked periodically, so allow for timer granularity. [Java 25 HTTP server properties](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.httpserver/module-summary.html#httpserverprops) [OpenJDK 25 implementation](https://github.com/openjdk/jdk25u/blob/master/src/jdk.httpserver/share/classes/sun/net/httpserver/ServerImpl.java)

### How Java interception works

Plugins can keep their Java delivery enabled. When an outgoing offer's SHA-1 matches a hosted ZIP, PaperMCPackHoster replaces the URL with its own and serves the exact bytes. During the join tick and the following tick, the host applies its required policy to the first eligible matching offer and uses that offer for the join stack. It sends its own offers for the remaining packs. A late offer that matches a host fallback can share the packet already sent to the client. The host relays the client's actual statuses to the producer's pack ID and keeps the shared pack until its last owner removes it. Independent producer offers retain their IDs, prompts and callbacks. The `server.properties` offer keeps its own required flag and login responses. On native connections, the host skips an identical optional, promptless repeat after the client confirms it loaded, while the same offer is still the latest stack change.

The host handles Paper's play and configuration offers, including bundles and already encoded Java resource-pack packets on native 26.3 connections. A matching configuration pack that the client confirms it loaded also satisfies the join stack. On translated connections the host handles Paper's native packet objects before translation. A proxy can also originate packs on its own connection to the client. Those offers need to be managed on the proxy.

### URL-only Java packs

The host starts a background mirror batch on startup, beginning with the `resource-pack` URL from `server.properties`, including when `resource-pack-sha1` is blank. For packs that other plugins offer only by URL, add their exact direct HTTP(S) download links to `remote-packs` in `plugins/PaperMCPackHoster/config.yml`.

```yaml
remote-packs:
  - 'https://packs.example.org/seasonal.zip'
```

The listener is ready after local discovery and binding. Startup waits zero seconds for remote imports. A remote-only listener starts with no ZIP routes and adds them as mirrors validate. One worker tries up to eight distinct URLs in order, with up to four seconds to receive each response's headers and a shared 12-second budget that also covers reading and publishing the ZIPs. A stalled body can consume the remaining batch time. Each ZIP is capped at 250 MiB, and origins must serve it directly without redirects. Shutdown cancels pending imports. After HTTP workers finish, the host allows up to one second for importer cleanup. If the importer is still exiting, it removes snapshots when it finishes.

An offer becomes eligible for rewriting as soon as its verified ZIP route is published. For an offer without a hash, the host matches a configured URL after downloading and validating its ZIP, then supplies the ZIP's SHA-1. An offer with a hash matches only the hosted bytes. A known `resource-pack-sha1` can reuse those bytes without contacting the configured origin. It provides no URL-only match, even when the same URL also appears in `remote-packs`. Unresolved offers, including offers sent before an import completes and offers for failed or skipped imports, keep their original URLs and continue through the sender's usual pack-status flow. The host preserves the sender's audience and timing and does not resend an earlier offer when a mirror becomes ready. Use startup URL-only sources that serve the same bytes to every recipient.

### On-demand mirrors

By default, `mirror-on-demand` is `false`. Hosted packs and configured startup mirrors still rewrite matching offers. An unfamiliar producer URL stays with the original offer. Set `mirror-on-demand: true` to let offers during Java play trigger a server-side fetch from a direct HTTP(S) URL. Enable it only when you trust installed plugins and the sources of the URLs they supply. Check this setting on upgrade because existing config files can still contain the previous default of `true`.

An on-demand offer with a SHA-1 must match the downloaded ZIP. For an offer without a hash, also list its exact URL in `on-demand-url-only-packs`. Use query-free URLs you trust to serve the same immutable bytes to every player. Give each new version its own URL. For hashless offers, unlisted URLs and responses with `Vary`, `Set-Cookie`, or a `private`, `no-cache`, or `no-store` directive keep their original URLs. If a producer pins a listed URL with a hash, that URL loses its on-demand URL-only eligibility until restart. The published ZIP remains available at its original download route and by SHA-1. Configured startup URL-only imports retain their independently verified mappings.

An on-demand offer can wait up to two seconds. The host tries at most two downloads at a time, caches up to sixteen successful mirrors per startup and caps each download at 64 MiB. Identical in-progress requests share a fetch. Downloads use the server's network access and never follow redirects. When validation fails or the time budget expires, the original offer continues. For a large archive, add its direct URL to `remote-packs` or export the ZIP in a discovery folder.

## Bedrock packs

On startup, PaperMCPackHoster gives Geyser-Spigot the Bedrock `.mcpack` and `.zip` archives it discovers in plugin exports and in `plugins/PaperMCPackHoster/packs/`. Both locations also accept unpacked Bedrock packs with `manifest.json` or `pack_manifest.json` at the root. Supply a Bedrock-format pack for each set of assets Bedrock players should receive. When a discovered pack shares a manifest UUID with a pack already registered in Geyser, the existing registration takes precedence. Geyser controls delivery and whether Bedrock players must accept the packs, including its own folder and global or per-session packs registered by extensions.

## Upgrading from ServerPackHost

Replace the old JAR with the PaperMCPackHoster JAR. When `plugins/PaperMCPackHoster/` is absent, the plugin copies the previous `config.yml` and `packs/` directory into it on startup. An existing PaperMCPackHoster folder takes precedence.

Build using Java 25 and `mvn clean package` from the PaperMCPackHoster project directory.
