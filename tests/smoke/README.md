# Pack hosting smoke baseline

From the repository root, put a Java 25 JDK, Maven and Python 3.11 or later on
PATH. With the dependencies populated in `.mvn/repository`, build the plugin:

```sh
mvn -o -B clean verify
```

Run both modes with the caller-supplied JARs below. Use `--accept-eula` if you
accept the Minecraft EULA for the disposable servers. Paths in this example are
relative to the current directory.

```sh
python tests/smoke/regression.py --accept-eula --paper paper-265.jar --geyser Geyser-Spigot.jar --floodgate floodgate.jar --mojang-server mojang_26.3.jar
```

Use `--mode paper` with only Paper and the built plugin for HTTP coverage, or
`--mode bedrock` for the Geyser/Floodgate case. `--java`, `--javac` and `--plugin`
override the executables and the built JAR. The optional `--mojang-server` seeds
Paperclip's cache with the server bundle SHA-256 declared in the supplied Paper
JAR. Without it, Paperclip downloads that bundle. Geyser can download its runtime
assets on a fresh start.

Add `--java-offers` to the command above to run the Java offer regression on
disposable Paper-only servers, with compression threshold 1 and with compression disabled.
The Java probe uses the protocol client bundled in `--geyser`; the Geyser plugin
is only installed in Bedrock mode. Use `--mode paper --java-offers` to run the
Java offer cases without Floodgate or the Bedrock probe.

Each run creates a new server directory under `target` (or `--work-dir`),
uses loopback listeners and synthetic packs, then shuts down and deletes the
directory. The Bedrock probe uses a self-signed identity and ephemeral keys
against the disposable Geyser instance. Floodgate is loaded to exercise the
shared-library integration. Each mode with missing inputs prints a `SKIP` line
listing those inputs. The runner uses these exit codes:

- `0` means every requested mode passed, including when a single mode was requested.
- `3` means a combined run was `INCOMPLETE`. One mode passed and the other skipped.
- `77` means every requested mode skipped.
- `1` means a startup, probe or shutdown check failed. The failure takes
  precedence over any skips.

Each Paper server must respond to the console `stop` command and exit with
code zero within 20 seconds. This includes the escaped-prefix case, where
the plugin is expected to reject its configuration while Paper stays up.
An early exit, abnormal exit code or forced kill fails the run. The runner
still attempts cleanup after a failed assertion and reports any shutdown
problem alongside the original failure.

- Both modes verify exact HTTP bytes and the SHA-1 route for a discovered pack
  and a server-properties pack imported from a loopback origin. A wrong SHA-1
  route must return 404. The discovery source is the host's local directory in
  Paper-only mode and an enabled plugin export in Geyser/Floodgate mode.
- Paper mode also runs the packaged HTTP listener with small limits and
  controlled writers. It covers concurrent GETs, HEAD, 404, 405, 503,
  executor rejection, disconnect and stalled-write recovery, and bounded
  shutdown with deferred cleanup and same-port restart. A separate Java 25
  process verifies the JDK connection cap and partial-header and silent-socket
  expiry using JVM startup flags.
- With `--java-offers`, the compressed case first verifies that Paper rejects
  an escaped prefix before binding. It then restarts with a simple prefix,
  compares the client's exact public IPv6 HTTPS URLs, and fetches those paths
  through the local HTTP listener.
- The Java mirror cases keep a loopback origin pending during Paper startup.
  They compare the original configuration and URL-only offers before publication
  with the rewritten offers after validation. They measure header and batch
  cancellation, check duplicate URL and ZIP handling, hash mismatch, HTTP
  failure, redirect and size rejection, and disable the host plugin during a
  remote-only transfer to check transport and snapshot cleanup. The same client
  stays connected during validation to detect an unsolicited reoffer. The
  default mode leaves unfamiliar pinned and URL-only offers at their origins.
  Opt-in cases verify the source list, query and personalization exclusions,
  a version change after a pinned offer, and a pin retiring an existing URL-only
  match while its HTTP route still serves the same bytes. A publication barrier
  holds two validated downloads before either can install a route. Both URLs
  must resolve to one byte-exact route and one snapshot. A stalled on-demand
  origin leaves the original offer intact and its partial snapshot is removed.
- The Geyser fixture checks the exact eligible UUIDs, precedence for the
  Geyser-native duplicate, uppercase and nested archives, an unpacked pack and
  the `.key` sidecar. A behavior pack and a malformed archive are included as
  ineligible inputs. The Bedrock client checks the required offer, SHA-256,
  reassembled bytes and pack-stack membership.
- The Java fixture exercises standalone objects, bundles, and encoded writes
  using the same offer sequence. It checks required escalation, UUIDs, prompts,
  suppression after confirmed load, independent removal, pop-all, terminal
  retries, reconnects, unmatched offers, and Netty buffer ownership. It also
  checks real Adventure callback delivery, host kick reasons, and terminal
  configuration progress for the `server.properties` pack, including mirroring
  its exact URL when the configured SHA-1 is blank. A configuration pack that
  is also exported locally covers the join offer after a successful load. A
  known startup pin reuses those bytes without fetching the origin or creating
  a match for a later URL-only offer.
- A next-tick optional plugin offer with the same bytes becomes the single
  required join offer. The probe verifies that the plugin keeps its ID,
  prompt and callback, the host enforces a failed required download, and a
  pop before the join stack is built leaves the host's fallback offer eligible.
  Late matching offers share the host's physical offer. The probe verifies
  relayed acceptance and success, success replay for an already loaded
  pack, and physical removal only after the last owner removes its offer.
  Both compression settings exercise two producers on a wrapped connection
  and verify one physical required offer per eligible archive and real callbacks
  for both producers.
- The Java fixture covers the object fallback with a simulated ViaVersion
  pipeline marker. A client on a different protocol version is outside this
  smoke run.

Both protocol probes use the Geyser build below.

## Historical fixture inputs

The inventory below comes from the fixture run against production source
revision `82e3475d6084467f42fa0bb7ed398867998bf1a9`. That build and runtime
used Eclipse Temurin 25.0.5+8-LTS and Maven 3.9.15. Maven packages the plugin
and runs zero tests.

For a current run, record the checkout from `git rev-parse HEAD`, any local
changes, the exit result and the SHA-256 values printed by the runner.
Build the plugin from that checkout before running the smoke tests so its
reported JAR hash identifies the build under test.

| Input | Runtime identity or resolved artifact | SHA-256 |
| --- | --- | --- |
| Paper | `26.3-265-main@26549c0` | `2c64cbdd19625acd8a9d3a726801b47e01269dbcbf70b4d1c63367a3987004dc` |
| Geyser-Spigot | `2.12.1-b1313 (git-master-1db6e73)` | `43144c55ba4836e7c1debe1950441b9562800f3d21d77836314879a08c5f9cce` |
| Floodgate | `2.2.5-SNAPSHOT (b141-81b65cc)` | `21570aff9ce17d6983928e8552777760e1ede5050026b04c686b0ae112e6fd7e` |
| Mojang server bundle | `mojang_26.3.jar` | `d052f14d7a173734fba553711e5b570162e2f2a313267ee31a21b975a679be64` |
| `org.geysermc.geyser:api` | `2.12.1-SNAPSHOT` resolved JAR. Cached OpenCollab metadata selects `2.12.1-20261130.023115-44`, whose JAR matches. | `f6bed4f84b12c666b0963d48ec369edcaa624fb16ccda0e96989d1b1d3e51ce4` |
| `org.geysermc.event:events` | `1.1-SNAPSHOT` resolved JAR. Cached OpenCollab metadata selects `1.1-20230815.153219-4`, whose JAR matches. | `2d3530f40e64a7590e6f3129eb1edd2b4169793d397265c15d9709a248e60231` |

Check the resolved snapshot JAR hashes before building if Maven populated the
cache from newer metadata. Use the recorded artifact bytes to reproduce this
baseline.
