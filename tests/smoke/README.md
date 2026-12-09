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

Each run creates a new server directory under `target` (or `--work-dir`),
uses loopback listeners and synthetic packs, then shuts down and deletes the
directory. The Bedrock probe uses a self-signed identity and ephemeral keys
against the disposable Geyser instance. Floodgate is loaded to exercise the
shared-library integration. Missing inputs produce explicit `SKIP` lines
(exit 77 if all requested modes skip). Startup and probe failures exit nonzero.

- Both modes verify exact HTTP bytes and the SHA-1 route for a discovered pack
  and a server-properties pack imported from a loopback origin. A wrong SHA-1
  route must return 404. The discovery source is the host's local directory in
  Paper-only mode and an enabled plugin export in Geyser/Floodgate mode.
- The Geyser fixture checks the exact eligible UUIDs, precedence for the
  Geyser-native duplicate, uppercase and nested archives, an unpacked pack and
  the `.key` sidecar. A behavior pack and a malformed archive are included as
  ineligible inputs. The Bedrock client checks the required offer, SHA-256,
  reassembled bytes and pack-stack membership.

The Bedrock probe targets the codec shipped with the Geyser build below. This
baseline covers pack hosting and staging. Java packet lifecycle and timing
coverage belongs with its corrective patches.

## Tested inputs

Production source revision `82e3475d6084467f42fa0bb7ed398867998bf1a9`.
Build and runtime used Eclipse Temurin 25.0.5+8-LTS, with Maven 3.9.15 for
`mvn -o -B clean verify`. Maven packages the plugin and runs zero tests.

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
