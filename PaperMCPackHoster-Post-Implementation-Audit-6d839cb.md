# PaperMCPackHoster post-implementation audit

## 1. Audit Summary & Current Readiness

The matching original review names `9c0ed7d34cebfc72bfb1e7ad9ebd17d2ab31a352`, the parent of the first remediation commit, as its reviewed revision. The audit target was clean `main` at `6d839cb495adfea925c6bfae308ae966b7b0687c`, including join and ownership changes, mirror policy and publication changes, and smoke-runner changes across `016299a`, `ae913b0`, and `6d839cb`. [Original review](PaperMCPackHoster-Code-Review-9c0ed7d.md)

**PASS** `mvn -o -B clean verify` on Temurin 25.0.5+8 and Maven 3.9.15 compiled nine sources and ran zero Maven tests, and `python tests/smoke/regression.py --mode both --java-offers` with the documented runtime inputs passed eight Paper-only scenarios and one Geyser/Floodgate scenario, with no skips. The same JAR (SHA-256 `a19a6676cc1ead87759de3491fc8ed8017c0ceff5e606a34b819ab70d855f853`) also passed separate Minecraft 1.21.11 ViaVersion/ViaBackwards and loopback reverse-proxy checks on Paper 265, and a wrapped host-first check with both producer JARs on Paper 273 and Temurin 26.0.2. [Smoke invocation and artifact identities](tests/smoke/README.md)

**Not ready — corrective work required.** The plan assigns one confirmed regression (P1), one release validation gap (P2), and one confirmed cleanup (P3) to **1 PATCH and 1 TEST**, with zero P0 findings and zero defects classified as new behavior; a focused Paper retry check failed on the candidate and passed on the verified baseline, while target client visuals and deployed-library applicability remain **NOT RUN**.

## 2. Original Finding Verification

- **Verified resolved (6)** · Original P1-01, P1-03, P2-01, P2-02, P2-03, P3-01.
- **Partially resolved (1)** · Original P1-02. Compatible pending retries preserve owners and incompatible replacements settle old waiting aliases in the checked-in probe. A failed retry after a previous load can still satisfy a new alias with the previous success (audit P1-01, PATCH-01).
- **Other statuses (0)** · Implemented with validation pending, unresolved, intentionally deferred or superseded, and unable to verify.

The three commits account for Original PATCH-01 through PATCH-04, with PATCH-02 partial as above. The controlled runner checks passed for full and partial completion, all-skipped exit 77, failure propagation, clean stop, early exit, forced cleanup, and preservation of the primary failure. The audit independently exercised Original TEST-01's automated delivery checks. The Paper 273 producer run observed two required pushes, both exact archives, and Paper acceptance and success events for both original producer IDs. Real Adventure callback dispatch was independently exercised by the checked-in Paper 265 fixture. The deployed-stack and visual release checks remain open under TEST-01 and the reviewer gates. The original deferral of Geyser snapshot reclamation on host-only disable remains in effect while Geyser can reference the files. [Smoke cases](tests/smoke/JavaOfferProbe.java#L125) [Original release checks and deferral](PaperMCPackHoster-Code-Review-9c0ed7d.md#3-outstanding-reviewer-actions--risks)

## 3. Corrective Implementation Plan

Default model · GPT-6.2 Sol.

| Order / task | Objective | Finding IDs | Requires / gates | Effort | Codex chat |
| --- | --- | --- | --- | --- | --- |
| 1 · PATCH-01 | Keep retry results and pack owners consistent | P1-01, P3-01 | — | High | New |
| 2 · TEST-01 | Independently verify the corrected candidate | P2-01 | PATCH-01; GATE-01 and GATE-02 for release | Medium | New |

### PATCH-01 — Keep retry results and pack owners consistent

- **P1-01 (Regression, confirmed; Original P1-02).** After a previously successful host offer is resent under the same UUID and the client reports `FAILED_RELOAD`, the next matching producer receives `SUCCESSFULLY_LOADED` from the earlier delivery without seeing a new client push. The same Paper 265 probe passed on `9c0ed7d`, where the producer got an independent push and its callback settled only after the client replied. `trackPhysicalOffer` now preserves `SharedPack.loaded` and its replay list on a compatible retry, and `channelRead` skips shared outcome processing once `loaded` is true. A producer can incorrectly treat the pack as applied. [Offer sharing](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L517) [Retry update](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L641) [Status handling](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L746)
- **P3-01 (Patch-related cleanup, confirmed).** `offerPacks` now maps every entry of the nonempty join stack after the coverage filter moved to interception. The post-map `infos.isEmpty()` check became unreachable in `016299a`. [Join request](src/main/java/crosis47/minecraft/papermcpackhoster/PaperMCPackHoster.java#L187)

**Model** · GPT-6.2 Sol · High

**Implementation Prompt — Start a fresh Codex chat**

```text
Fix shared Java pack results across same-UUID retries in PaperMCPackHoster. In src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java, inspect ConnectionOffers.prepareOffer, trackPhysicalOffer, shareOffer, and channelRead. Verify the prerequisite fix preserves aliases on an equivalent physical retry and retains the event-loop join handoff keyed by the underlying Minecraft Connection. If the stale replay is already corrected, verify its regression coverage before changing anything.

Reproduce with the existing tests/smoke/JavaOfferFixture.java and JavaOfferProbe.java on disposable Paper. Let the host's required join slot report ACCEPTED then SUCCESSFULLY_LOADED. Resend the same hosted ZIP under its physical UUID with a changed prompt and an optional encoded push so the retry reaches the client. Let that retry report ACCEPTED then FAILED_RELOAD. A different UUID from the existing Adventure callback fixture then requests the same ZIP. At 6d839cb it receives SUCCESSFULLY_LOADED immediately and no physical push. The identical Paper 265/Temurin 25 probe on 9c0ed7d gave the producer a push and kept the callback unset until the client actually reported success. Use this as a deterministic regression assertion. Observe the retry status before requesting the fresh logical owner and check the callback's ID, audience, server thread, and terminal status.

Keep logical ownership across compatible retries and keep fresh success replay tied to a known successful physical layer. Once the relevant retry settles unsuccessfully, neither a newly arriving alias nor join coverage may inherit an earlier success from that physical UUID. Allow a new producer to obtain a valid physical offer and its own real result, or to share a valid in-flight or independently loaded layer where its policy allows it. Client status packets identify only the UUID. Handle ambiguous overlap conservatively and preserve the existing protection for a superseded DISCARDED reply while an equivalent retry is still pending. Keep one terminal callback per waiting request, required failure enforcement, independent removal, last-owner pop, and recovery on a later successful retry. Established owners retain their removal rights and settled callbacks. Preserve suppression and replay for an already loaded equivalent offer that remains valid. Keep native and translated object handling aligned, including Netty order and server-thread callback delivery.

Remove the now-unreachable infos.isEmpty() check after the unfiltered mapping in PaperMCPackHoster.offerPacks. Keep the initial empty-stack and offline guards. Leave URL matching, mirror policy, public APIs, settings, and dependencies as they are. Extend the existing Java probe to cover failed retry followed by a new owner, successful retry recovery, and the passing overlapping-retry and last-owner cases. Run mvn -o -B clean verify and the existing --mode paper --java-offers smoke suite with both compression settings. Include the two-archive wrapped case, translated object marker, failed required join, and known configuration-pack regression assertions. Use synthetic packs and isolated loopback servers with an operator-accepted fixture. Report any runtime case that could not run.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain in everyday language what was wrong, what is better now, and why it matters. Keep technical details in Changed Files.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### TEST-01 — Independently verify the corrected candidate

- **P2-01 (Validation gap / suspected issue, validation gap; Original TEST-01).** Disposable clients validated packets, callbacks and bytes. The installed target stack and graphical resource loading still need the two release gates below.

**Model** · GPT-6.2 Sol · Medium

GATE-01 and GATE-02 apply to release readiness. Automated checks can proceed independently.

**Testing Prompt — Start a fresh Codex chat**

```text
Independently validate the corrected PaperMCPackHoster checkout. Use a single fresh candidate JAR and avoid product or fixture edits. Before running, inspect PackOfferInterceptor.ConnectionOffers trackPhysicalOffer, shareOffer and channelRead, PaperMCPackHoster.offerPacks, and tests/smoke/JavaOfferProbe.java. Require a deterministic assertion covering this sequence: host UUID loads, an optional native retry of that UUID and ZIP fails with FAILED_RELOAD, a different producer UUID requests the pack, and its Adventure callback gets no old success and settles only once from valid client evidence. Require coverage for existing alias ownership across a pending same-UUID retry, a superseded DISCARDED reply, later successful recovery, and independent removal. Verify the redundant post-map empty check has been removed from offerPacks and the initial empty-stack and offline checks remain.

Run mvn -o -B clean verify on Java 25 and record revision, working-tree status, JAR SHA-256, test execution count, and runtime identities. With the accepted disposable setup and the artifacts identified in tests/smoke/README.md, run python tests/smoke/regression.py --mode both --java-offers with the candidate JAR and caller-supplied Paper, Geyser, Floodgate and, if available, Mojang bundle. Require both modes to pass. Verify both Java compression settings, required flags and error handling, real Adventure callbacks, ownership and retry assertions, wrapped host-first and producer-first handling, configuration progression, hash/URL separation, default and opt-in mirror eligibility, concurrent mirror publication, exact HTTP bytes and bounds, Geyser registry/precedence/keys, Bedrock download and stack, and graceful shutdown. Treat any skips or unavailable inputs as explicitly incomplete and record the exact replacements if used.

Independently supplement the native run with a real Minecraft 1.21.11 protocol connection through ViaVersion/ViaBackwards (tested versions 5.12.3), the object fallback, and a loopback reverse proxy with a path prefix. Then exercise the candidate on disposable Paper 26.3 build 273 and Java 26 with both real Java producers, Block Nexus and Custom mcMMO Anvils, enabled. Delay the producers until after the host's two pushes on a wrapped connection. Expect exactly two pushes counted before any removal, both required, exact downloaded bytes, and client-derived acceptance and success delivered under both original producer IDs. Record separately which results came from Bukkit status events and which from Adventure callbacks. A synthetic producer check can establish the packet invariant when real JARs are unavailable. Report the real-producer result separately.

Account for GATE-01 by recording the operator's target-equivalent visual result for this same candidate hash, or marking it NOT RUN. Account for GATE-02 by confirming the operator's actual Paper, Geyser, Floodgate, proxy and library inventory and reviewing enabled feature reachability for applicable Guava and Netty advisories, or recording which inputs remain unavailable. The sampled Paper 265 and 273 include Guava 33.6.0-jre and Netty HTTP and handler 4.2.16.Final. Verify the actual versions against current vendor advisories. Use static source, configuration and artifact checks. Use synthetic data, loopback services, and disposable servers throughout. Leave live systems and deployed data untouched.

Report candidate readiness and select NO — Stop after final validation, NOT YET — Targeted follow-up only, or YES — Repeat the comprehensive review. Close the review if the localized correction and gates pass and there is no evidence of a systemic problem. Use targeted follow-up for named gaps or localized failures. Recommend a fresh comprehensive review only if evidence points to broader contract failure, recurring defects across independent paths, or significant newly exposed scope. For any newly blocking result identify evidence and the smallest correction and revalidation.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain in everyday language what was verified and what remains uncertain.
- Changed Files: State whether any files changed.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

## 4. Outstanding Reviewer Actions & Risks

- **GATE-01 · Target Java client.** After automated validation, start an authorized target-equivalent instance with the exact candidate JAR, `required: true`, the intended public URL/proxy, and both producers' Java pack delivery enabled. Check a fresh official Java client connection and confirm one entry per pack, both expected textures and real producer status delivery. Hold release for extra pushes, missing statuses, or missing artwork. Existing configurations can contain the former generated `mirror-on-demand: true` setting. Check the effective setting before startup and retain it only where server-side fetching is intended. [On-demand upgrade behavior](README.md#on-demand-mirrors)
- **GATE-02 · Platform inventory.** Obtain the actual target Paper, Geyser, Floodgate, proxy and supplied-library inventory and the enabled features that use them. Sampled Paper 265 and 273 include Guava `33.6.0-jre` and Netty HTTP and handler `4.2.16.Final`, within the cited vendor ranges. The plugin's affected paths use the JDK HTTP listener/client and Minecraft packet handlers. Applicability of the Guava, CORS and SNI advisories through the deployed platform remains unverified. Record relevant exposure and the owning component's update or mitigation with the operator before release. [Guava advisory](https://github.com/advisories/GHSA-xxph-c9ww-hj94) [Netty CORS advisory](https://github.com/advisories/GHSA-8c42-7qj2-3j46) [Netty SNI routing advisory](https://github.com/advisories/GHSA-c4c3-7fpv-j4q5) [Netty SNI parsing advisory](https://github.com/advisories/GHSA-fccg-mwvh-qqg4)

## 5. Final Recommendation — Repeat the Initial Comprehensive Review?

**NO — Stop after final validation.** Confidence is high that the observed regression is localized to retry status and ownership on one connection. Required joins, mirror identity and publication, HTTP delivery, and Bedrock staging passed independent checks across the affected paths. Complete PATCH-01, TEST-01, and the release gates. Reconsider a comprehensive review if corrected validation finds independent lifecycle failures across multiple delivery paths or the target platform inventory shows broader exposure.
