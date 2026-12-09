# PaperMCPackHoster codebase review

## 1. Review Summary

Reviewed `main` at `82e3475d6084467f42fa0bb7ed398867998bf1a9` from a clean checkout. The plugin has a compact architecture and serves immutable, content-addressed archives, but Java offer suppression can bypass required-pack policy or discard an independent offer, and remote imports and HTTP transfers lack aggregate resource bounds. `mvn -o -B clean verify` passed on Java 25 and 26 with release target 25 and zero Maven tests. A copied loopback fixture on Paper 26.3 build 265 verified exact Java HTTP bytes with and without Geyser/Floodgate and passed simulated Bedrock registry, download, and stack assertions with Geyser 2.12.1-b1313. Current-revision Java packet behavior, translated clients, real client visuals, and production networking remain unverified.

**Findings** · P0 0 · P1 4 · P2 7 · P3 2  
**Plan** · 4 PATCH · 2 TEST

## 2. Implementation Plan

Default model for all tasks is **GPT6.2 Sol**, where available in the Codex model picker. Use the listed order in one checkout.

| Order / task | Objective | Finding IDs | Requires / gates | Effort | Codex chat |
|---|---|---|---|---|---|
| 1 · TEST-01 | Preserve a runnable smoke baseline | P2-01, P2-02 | — | Medium | New |
| 2 · PATCH-01 | Preserve Java offer and status semantics | P1-01, P1-02, P3-01 | TEST-01 | High | New |
| 3 · PATCH-02 | Bound HTTP delivery and preserve proxy URLs | P1-03, P2-03 | TEST-01 | High | New |
| 4 · PATCH-03 | Bound startup imports | P1-04 | PATCH-02 | High | PATCH-02 |
| 5 · PATCH-04 | Contain pack discovery and reclaim snapshots | P2-04, P2-05, P2-06, P3-02 | TEST-01 | Medium | New |
| 6 · TEST-02 | Verify integrated delivery and runtime dependencies | P2-07 | PATCH-01, PATCH-02, PATCH-03, PATCH-04 | Medium | New |

### TEST-01 — Preserve a runnable smoke baseline

- **P2-01:** Maven runs zero tests and the synthetic delivery probes live outside the checkout, so a fresh checkout cannot repeat the runtime baseline from repository instructions. [Build configuration](pom.xml#L51)
- **P2-02:** The Geyser API and events versions use mutable snapshot coordinates, and the local Maven cache contains two timestamped Geyser API versions under the same coordinate. [Geyser dependencies](pom.xml#L38)

**Model:** GPT6.2 Sol — Medium

**Testing Prompt — Start a fresh Codex chat**

```text
Establish a small reusable test baseline for PaperMCPackHoster, a Java 25 Maven plugin for Paper 26.3. At baseline commit 82e3475d6084467f42fa0bb7ed398867998bf1a9, mvn -o -B clean verify packages the plugin and runs zero tests. Paper 26.3 build 265 and Geyser 2.12.1-b1313 with Floodgate passed an existing loopback smoke suite. The plugin's relevant entry points are PaperMCPackHoster.onEnable/onServerLoad, PackCatalog.sources/discover/importPacks and GeyserPackStager.register. Keep production Java, plugin configuration and dependency choices intact.

First look for the existing regression.py, PackFixture and BedrockDownloadProbe under C:/Users/crosi/.cache/pack-hoster-floodgate-01a226b0 and pack-hoster-smoke-01a226b0. Inspect assertions before reuse. Capture the minimum shareable runner or documented fixture invocation in the repository using caller-supplied Paper, Geyser and Floodgate JARs. Use disposable synthetic data and loopback ports. Leave the original fixtures untouched. Keep the runner portable, with explicit missing-dependency skips, clear startup and probe failures, and guaranteed shutdown. Avoid vendoring platform JARs, copying credentials or worlds, introducing a mock server framework, or creating multiple harnesses. If the existing fixture is unavailable, provide the smallest loopback Paper HTTP fixture and explicitly mark the missing Bedrock baseline.

Re-run with Paper alone and with Geyser/Floodgate. Assert HTTP archive bytes and SHA-1, existing Geyser UUID precedence, pack eligibility and the .key sidecar. Where the Bedrock probe is available, assert downloaded bytes and pack-stack membership. Record Java, actual Paper/Geyser/Floodgate runtime identifiers and SHA-256s, resolved org.geysermc.geyser:api and org.geysermc.event:events timestamped artifacts or hashes, and the tested source revision. Verify a fresh invocation can reproduce the baseline using those inputs. Use the existing snapshot coordinates unless separately authorized to change them. The Java packet lifecycle and timing regressions belong in their corrective patches.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Actual outcome, practical benefits, observable behavior or what was verified and remains unverified.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-01 — Preserve Java offer and status semantics

- **P1-01:** A matching optional pack offered first can suppress a later required offer, including the host's `required: true` stack entry and the status it needs to enforce that policy. [Offer suppression](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L267) [Host policy](src/main/java/crosis47/minecraft/papermcpackhoster/PaperMCPackHoster.java#L190)
- **P1-02:** A sent SHA-1 is treated as sufficient to discard an independent push before successful loading and without retaining its identity, so failure, removal or a changed stack position can leave the surviving offers inconsistent. [Push, pop and status handling](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L242)
- **P3-01:** The kick message gives the same enable-packs advice for a decline, invalid URL, failed download and failed reload. [Player status handler](src/main/java/crosis47/minecraft/papermcpackhoster/PaperMCPackHoster.java#L209)

**Model:** GPT6.2 Sol — High

**Implementation Prompt — Start a fresh Codex chat**

```text
Fix Java resource-pack offer suppression in PackOfferInterceptor.ConnectionOffers (resolveOffer, rewrite, rewriteBundle, rewriteBytes and channelRead) and host-required status handling in PaperMCPackHoster.offerPacks/onPackStatus. Sources are under src/main/java/crosis47/minecraft/papermcpackhoster/. The interceptor shares a per-channel UUID-to-SHA-1 map across native packet objects and encoded bytes. It drops a same-hash push before the previous offer succeeds unless that UUID has a Paper callback or is the server.properties pack. It ignores required policy, prompt, ownership and stack position in making that decision. Paper 26.3's CraftPlayer tracks only non-no-op Adventure callbacks, so the host's request can be dropped and its own UUID never receives a status.

Separate URL mirroring by byte identity from the decision to suppress a push. Preserve required escalation, recipient timing, prompts, independent UUIDs and stack/removal behavior wherever those affect client or sender semantics. Apply a conservative equivalent rule on object and encoded paths. Forward when equivalence, status obligations or stack behavior cannot be established. Keep deduplication for demonstrably redundant offers and reuse the hosted archive for equal bytes. Avoid synthetic client statuses, invented callback responses, broad packet parsing or a second state machine. Pop, pop-all, failed/declined download, reconnect and retry must leave eligible future offers deliverable. Commit bookkeeping only for the corresponding forwarded or deliberately suppressed outcome. Keep intentional native/translated bypasses, Bedrock detection, exact hash and blank-hash URL matching, stable IDs, unmatched pass-through, server.properties configuration progress and Adventure callbacks. Preserve host-local stack precedence and enforce required failure only for offers the host owns. Give decline-specific instructions and report download/reload failure as such without exposing sensitive URLs. Update the README's deduplication description and remove superseded hash-only suppression logic.

Reuse the isolated Paper 26.3 smoke runner and fixture already established for this repo. Add focused shared regression coverage for optional-first/required-second, same-ID resend, independent push then pop, pop-all, terminal failure then resend, new connections, and unchanged pass-through. Check a non-no-op callback and server.properties terminal configuration progress. Cover standalone and bundled native objects, encoded native writes with compression on and off, preservation of prompts and IDs, Buffer ownership, and translated object fallback where available. Verify a truly redundant offer still avoids a repeat and that same content with distinct semantics gets the necessary client-visible handling. Run Maven verify and the Java/Geyser smoke baseline. Record any packet mode the available fixture could not exercise.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Actual outcome, practical benefits, observable behavior or what was verified and remains unverified.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-02 — Bound HTTP delivery and preserve proxy URLs

- **P1-03:** The public pack listener uses an unbounded virtual-thread executor and streams each GET from disk without an application transfer ceiling or response deadline. [Listener setup](src/main/java/crosis47/minecraft/papermcpackhoster/PaperMCPackHoster.java#L153) [Streaming handler](src/main/java/crosis47/minecraft/papermcpackhoster/PaperMCPackHoster.java#L286)
- **P2-03:** Public URL construction decodes reserved path escapes before rebuilding the URI and accepts out-of-range explicit ports, so valid proxy routes can change and malformed origins can be advertised. Java 25 confirmed both URI behaviors. [URL setup](src/main/java/crosis47/minecraft/papermcpackhoster/PaperMCPackHoster.java#L122) [Download URL](src/main/java/crosis47/minecraft/papermcpackhoster/PaperMCPackHoster.java#L221)

**Model:** GPT6.2 Sol — High

**Implementation Prompt — Start a fresh Codex chat**

```text
Harden the embedded JDK HttpServer in PaperMCPackHoster.startHosting/serve/stopHosting and correct public-url generation in startHosting/baseUrl/downloadUrl. The server starts a virtual thread per task and streams immutable ZIPs from disk without a per-listener admission bound. Java 25's JDK HTTP server has no default maximum total connections or request/response deadline. Introduce a bounded per-listener serving policy with a small, deterministic overload response when feasible, prompt disconnect/permit cleanup and a defined stalled-transfer/shutdown policy. Confirm which parts of request admission and timing the JDK listener can enforce before handler dispatch. If an upstream proxy or JVM startup setting is needed for pre-handler deadlines or connection limits, document that operational requirement and verify the recommended behavior against the supported JDK. Avoid process-global property mutations from the plugin, unbounded queues, or a new web-server dependency unless the existing server cannot meet the requirements.

The public URL uses getPath() then the component URI constructor, which converts an encoded separator into a literal slash. URI.create also accepts an explicit port such as 70000. Use one consistent path contract for advertised URLs and download lookup, preserving encoded path segments for proxies or explicitly rejecting ambiguous configurations at startup. Validate configured explicit ports and defer to the Minecraft virtual host when no override is set. Retain supported simple prefixes, IPv6, default ports, reverse-proxy HTTPS and the current GET/HEAD/405/404 contract. Keep immutable content-addressed paths, byte/length accuracy and cache headers on successful requests. Preserve startup failure cleanup and release files only after serving stops. Update affected config comments and README for accepted prefixes and operational capacity limits.

Reuse the repository's isolated Paper HTTP fixture and add small deterministic admission/release tests using synthetic archives and controlled test seams. Check normal concurrent GETs, HEAD, unknown paths, methods, early close, retry, restart, and bounded disposal of a held transfer. Verify caller-visible raw URLs and matching routes with a normal prefix and a reserved escape or its explicit startup rejection. Keep tests local, low-volume and away from deployed services. Run Maven verify and the existing Java HTTP smoke suite.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Actual outcome, practical benefits, observable behavior or what was verified and remains unverified.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-03 — Bound startup imports

- **P1-04:** Server-load processing downloads each configured remote pack synchronously, and the 15-second check only runs after body reads, so slow origins can serially delay server readiness and local hosting. [Startup order](src/main/java/crosis47/minecraft/papermcpackhoster/PaperMCPackHoster.java#L139) [Import loop and timeouts](src/main/java/crosis47/minecraft/papermcpackhoster/PackCatalog.java#L70)

**Model:** GPT6.2 Sol — High

**Implementation Prompt — Continue in PATCH-02's Codex chat**

```text
Bound Java mirror initialization in PaperMCPackHoster.onServerLoad/startHosting/stopHosting and PackCatalog.importPacks/download/copyDownload. First verify the HTTP listener already has bounded transfer admission, deterministic cleanup and a validated public URL/route contract. Today ServerLoadEvent blocks on a sequential remote import list before bringing up local routes. The connect and idle-read timeouts plus a deadline checked after each body read do not form an end-to-end import or startup deadline.

Set and document a bounded startup/readiness policy and enforce an end-to-end limit on waiting for remote responses. Keep ordinary local packs available within the readiness bound even when remote imports fail. Use a small bounded workload and avoid unbounded queueing or detached I/O. Choose a total budget with a bounded wait, or asynchronous readiness with an atomic route/catalog publication. In either design, only rewrite an offer after its exact ZIP is servable, let early and failed imports use the original offer, and keep server.properties pack progress and remote-only operation valid. Make stop or startup failure cancel pending work and prevent late publication, orphaned snapshots or access after disposal. Preserve configured URL and hash validation, the 250 MiB per-file limit, no redirects, byte-level deduplication, existing route/ID/cache contracts, and the origin's audience and timing. Keep Bukkit objects and calls on appropriate threads and avoid passing signed URL queries into logs. Replace the superseded partial deadline or startup loop where warranted, and document when unresolved offers pass through. Prefer the smallest design with a clear readiness contract.

Use the existing isolated Paper runner and a tiny loopback origin with synthetic ZIPs to check successful preload, slow/failed origin handling, total startup wait, local readiness, early/original offers and verified late/eligible rewrites. Include remote-only, duplicate URLs, hash mismatch and disable during pending import. Verify deterministic cancellation/cleanup and record actual timings or assertions without claiming production latency. Run Maven verify and the HTTP and relevant packet regressions.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Actual outcome, practical benefits, observable behavior or what was verified and remains unverified.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-04 — Contain pack discovery and reclaim snapshots

- **P2-04:** Discovery skips direct symlink entries but follows the `resource-packs/` or `packs/` root before listing, so root links can extend the set of files eligible for distribution. [Shared discovery](src/main/java/crosis47/minecraft/papermcpackhoster/PackCatalog.java#L180)
- **P2-05:** Lazy directory traversal can throw `UncheckedIOException` outside the Java per-candidate and per-root catch blocks, aborting otherwise independent discovery. [Directory traversal](src/main/java/crosis47/minecraft/papermcpackhoster/PackCatalog.java#L196) [Folder capture](src/main/java/crosis47/minecraft/papermcpackhoster/PackCatalog.java#L262)
- **P2-06:** Java copies and hashes ZIPs before excluding archives without Java metadata and retains separate storage for byte-identical local copies. Bedrock staging retains snapshot files and keys even when a candidate throws during parsing or is excluded for having no resource module. [Java capture](src/main/java/crosis47/minecraft/papermcpackhoster/PackCatalog.java#L213) [Bedrock staging](src/main/java/crosis47/minecraft/papermcpackhoster/GeyserPackStager.java#L97)
- **P3-02:** Folder packing closes the caller's stream, which both Java and Bedrock callers also close. [ZIP writer](src/main/java/crosis47/minecraft/papermcpackhoster/PackCatalog.java#L262) [Bedrock caller](src/main/java/crosis47/minecraft/papermcpackhoster/GeyserPackStager.java#L97)

**Model:** GPT6.2 Sol — Medium

**Implementation Prompt — Start a fresh Codex chat**

```text
Tighten pack source and snapshot ownership in PackCatalog.sources/collect/capture/zipFolder/deleteSnapshots and GeyserPackStager.stagePacks/stage/close. Preserve PaperMCPackHoster.isHostingPack(Path), startup-only snapshots, stable ServerPackHost-derived IDs, source/route aliases, Java ordering and exact hosted hashes, the CustomMCMMOAnvils combined-java.zip exclusion, and migration precedence. Keep Geyser's reflected event-library boundary, existing manifest UUID precedence, supported nested Bedrock manifests and .key ownership. Do not change public API or add hot-reload semantics.

Define the trust boundary relative to each plugin's resolved data directory, then ensure automatic pack discovery does not escape it through link/reparse-point roots or nested entries. Preserve relocated data directories where the pack root remains within the intended data directory. Document the link and publishable-content policy. Use the narrowest portable checks the filesystem supports. Handle lazy traversal I/O failures at the appropriate root or candidate boundary and include a concise source diagnostic so other valid sources still load. Keep source data intact. Distinguish content rejection from directory/read failures.

Skip copying obvious non-Java archives by using a cheap root metadata eligibility check before ZIP capture, while retaining full verification of the actual immutable snapshot. Reuse one retained Java snapshot for exact duplicate bytes while preserving all source records and their stable routes; confirm retained copy counts, bytes and ordering on fixtures. Immediately dispose of definitely rejected Bedrock snapshots and copied sidecars in all relevant failure paths. Keep files that may still be registered or in use by Geyser. On full stop, verify that a failed delete or unregister does not prevent other safe cleanup and that failures remain visible. Give zipFolder and both callers one clear ownership contract for the output stream and remove redundant closes while still finalizing ZIPs correctly. Avoid combining the two platforms' registration rules or adding a global cache.

Reuse the existing Paper and Geyser/Floodgate smoke fixture. Verify valid ZIPs and folders, mixed Java/Bedrock sources, deterministic folder hashes, same-byte sources with different IDs, legacy folder import precedence, an unrelated traversal failure and continued discovery, rejected Bedrock file/key cleanup, and successful Bedrock sidecar delivery. Check containment with synthetic data and an ordinary relocated data directory on supported filesystems, and report any link case skipped. Run Maven verify and measure retained bytes or snapshot counts on identical input before and after. Treat I/O speedup as expected unless measured.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Actual outcome, practical benefits, observable behavior or what was verified and remains unverified.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### TEST-02 — Verify integrated delivery and runtime dependencies

- **P2-07:** Paper supplies Guava 33.6.0-jre in both the compile graph and the tested build 265 runtime, which is in an advisory's affected range. This plugin has no Java object-deserialization entry point, and reachability through the deployed platform stack is unverified. [Paper dependency](pom.xml#L32) [Guava advisory](https://github.com/advisories/GHSA-xxph-c9ww-hj94)

**Model:** GPT6.2 Sol — Medium

**Testing Prompt — Start a fresh Codex chat**

```text
Run independent validation of the completed PaperMCPackHoster changes. Verify that the checkout contains the repository smoke baseline, semantics-preserving Java offer handling, bounded HTTP delivery with a validated URL/route contract, bounded startup imports, and contained discovery with deterministic snapshot cleanup. Stop if any prerequisite is missing or if the current behavior materially differs from those expectations. This is validation only. Use a single newly built Java 25 JAR and disposable synthetic fixtures. Do not edit production code, dependencies, deployed servers or live data.

Run Maven verify and the shared automated suite. On the supported Paper 26.3 target(s), check the combined path: an exact-hash export and configured remote mirror produce byte-identical cacheable HTTP downloads; an unavailable origin leaves local packs ready and its offer intact; optional followed by required still enforces the required failure policy; non-no-op callbacks, pop/resend and server.properties login progression remain intact. Verify native object/bundle and encoded pack paths under the tested compression settings, and check translated object fallback with a compatible ViaVersion setup when available. Check Geyser/Floodgate registration, native Java delivery, Bedrock bytes, manifests/key, Geyser UUID precedence and cleanup using the validated baseline runner. Include one start and stop cycle at the documented reverse-proxy prefix and the admission bound at small fixture scale. Record the exact runtime and test artifacts, build revisions and unverified compatibility claims.

Review the actual libraries on the target server using local inventory and advisory metadata. GHSA-xxph-c9ww-hj94 covers the Guava 33.6.0-jre seen in Paper 26.3 build 265 and concerns Java object deserialization. Verify the actual platform version and whether that exposure applies to the supported deployment using static inspection and vendor guidance. Check the Paper, Netty, Geyser and Floodgate runtimes as well as the provided compile dependencies, and record the advisory scope and evidence. Avoid exploit reproduction; report applicable items to the platform/operator with their update path. A plugin POM override does not update a server-supplied library. Report any missing runtime inventory or unresolved reachability as a gap, and report new product defects for scoped follow-up.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Actual outcome, practical benefits, observable behavior or what was verified and remains unverified.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

## 3. Outstanding Reviewer Actions & Risks

- **G1 · Release gate after TEST-02 for deployments using a proxy or public host override.** On a staging server with the intended external hostname, port, path forwarding and TLS, connect a Java client from the player network. Accept a required pack and confirm the announced URL returns the expected ZIP and the pack loads. Reconnect with packs declined and verify the required policy. Hold rollout to that topology if the URL is unreachable, the routed bytes differ, or the policy fails. The loopback smoke results cover neither player-network reachability nor visual rendering.
- Refresh the advertised compatibility scope against TEST-02 results. Encoded interception depends on Paper's native pipeline and is deliberately bypassed for translated connections. Paper compile API build 222 and the cached runtime build 265 are different inputs. Report the specific builds and paths exercised. [Pipeline selection](src/main/java/crosis47/minecraft/papermcpackhoster/PackWirePackets.java#L62)
- If P2-07 applies to the deployment, update the server-supplied library through its platform release and re-run TEST-02 against that runtime before clearing the finding. Exact-coordinate advisory lookups informed this review and did not cover the entire deployed plugin stack. [Guava advisory](https://github.com/advisories/GHSA-xxph-c9ww-hj94)
