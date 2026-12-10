# PaperMCPackHoster codebase review · 9c0ed7d

## 1. Review Summary

Reviewed `main` at `9c0ed7d34cebfc72bfb1e7ad9ebd17d2ab31a352`. The previous review report was the only untracked file. The current build retains the underlying-connection fix from the historical **TEST-02 - Validate PaperMCPackHoster changes** chat, where the operator confirmed one pack per producer on the live server. Fresh probes reproduced three other defects in required-offer timing, shared pack ownership, and mirror selection. Direct runtime and dependency checks also identified platform advisory applicability that remains deployment-specific.

**Findings** · P0 0 · P1 3 · P2 3 · P3 1. **Plan** · 4 PATCH tasks · 1 TEST task.

- **PASS** Maven `-B -o clean verify` on Temurin 25.0.5+8 compiled nine sources and ran zero Maven tests. The standalone `--mode both --java-offers` suite passed on Paper 26.3 build 265, including both native compression modes, HTTP limits and cleanup, Geyser 2.12.1-b1313 and Floodgate 2.2.5-SNAPSHOT b141, and a verified Bedrock download and stack.
- **PASS** On Paper 26.3 build 273 and Temurin 26.0.2, the wrapped-channel test with Block Nexus and Custom mcMMO Anvils produced exactly two required push packets, two byte-identical ZIP downloads, and two real producer success callbacks. The disposable translated client also passed independently on Paper build 265 with Minecraft 1.21.11, ViaVersion 5.12.3 and ViaBackwards 5.12.3. It received one required offer under the producer ID, served through the tested reverse-proxy prefix.
- **REPRODUCED** Throwaway probes observed an optional packet during a required host's join handoff, lost callbacks and ownership after the physical host ID repeated, and a blank-hash lookup selecting a pinned archive after the loopback origin changed versions. The attempted post-snapshot pop produced a normal required fallback, so that attempted run did not reproduce stale coverage. These runtime checks used JAR SHA-256 `585107b3b524a128067c9147b011bc59da74186282173a665109d95aebf513f7`. Windows denied junction creation in the translated fixture. No live deployment was changed or rechecked.

## 2. Implementation Plan

Default model **GPT‑6.2 Sol**. Execute sequentially in the checkout. Task IDs in this review are independent of historical TEST-02.

| Order / task | Objective | Finding IDs | Requires / gates | Effort | Codex chat |
| --- | --- | --- | --- | --- | --- |
| 1 · PATCH-01 | Preserve required join arbitration | P1-01 | — | High | New |
| 2 · PATCH-02 | Preserve owners and bound repeat tracking | P1-02, P2-01 | PATCH-01 | High | PATCH-01 |
| 3 · PATCH-03 | Keep mirror identity and origin scope intact | P1-03, P2-02, P2-03 | PATCH-02 | High | New |
| 4 · PATCH-04 | Report incomplete smoke runs and shutdowns | P3-01 | — | Medium | New |
| 5 · TEST-01 | Verify release-candidate behavior across runtimes | — | PATCH-03, PATCH-04 | High | New |

### PATCH-01 — Preserve required join arbitration

- **P1-01:** A producer that offers the ZIP after `finishJoin` snapshots coverage but before the host sends its fallback can leave the client with an **optional** physical offer under `required: true`. This reproduced on Paper build 265. The host fallback aliases the pending optional producer because the required compatibility check exempts host IDs. [Join handoff](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L144) [Sharing check](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L536)

**Model** · GPT‑6.2 Sol · High

**Implementation Prompt — Start a fresh Codex chat**

```text
Fix the required join handoff in PackOfferInterceptor (finishJoin on both threads, ConnectionOffers.recordOffer/shareOffer/channelRead) and PaperMCPackHoster.onJoin/offerPacks. A matching optional producer between the Netty coverage snapshot and the main-thread fallback send can become the sole physical offer with required=false. Reproduce with the existing Paper JavaOfferFixture and JavaOfferProbe by placing the producer after coverage selection and before the host packet is written. With required=true, the selected pending offer must carry the required flag and enforce the host's failure policy. If the ZIP is already successfully loaded, use that fact to satisfy coverage without a second push. Retain a compatible producer's UUID, prompt and real status callbacks.

Keep coverage current until the fallback decision. Exercise the related orderings where the selected producer pops or is replaced after the snapshot, and where an early terminal failure arrives before finishJoin adds the UUID to delegatedRequired. The former did not reproduce in a tick-timed attempt and the latter is source-derived. Use controlled ordering, establish the actual client effect before correcting either path, and include the result. Legitimate withdrawal before coverage is committed must allow a fallback. Run Bukkit callbacks/actions on the server thread and preserve Netty ordering on the connection's event loop. Avoid enlarging the join delay, cycling pushes, or merging independent producer layers.

Use the existing tests/smoke runner with --java-offers and add only the cases that distinguish the affected orderings. Establish the two-archive acceptance check in the shared fixture so follow-up patches can reuse it. Count all client push packets before counting active entries, including any push later popped. Verify producer-first and host-first delivery with a wrapped Channel, required=true, one physical offer per eligible archive, original producer IDs on actual acceptance and terminal callbacks, byte-exact hosted ZIPs and correct failure messages. PackOfferInterceptor.install and finishJoin must continue to locate the same state through Minecraft's underlying Connection. Preserve server.properties configuration status flow, uncompressed and compressed encoded paths, object/bundle fallback, and unrelated offers. Use disposable Paper only.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain in everyday language, for a non-technical reader, what was wrong, what is better now, and why it matters. Focus on practical outcomes, not how the code works; keep technical details in Changed Files. For validation-only work, explain what was verified and any remaining uncertainty.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-02 — Preserve shared owners and bound repeat tracking

- **P1-02:** Repeating an active physical UUID discards its aliases. The Paper probe then saw neither acceptance nor success at the producer callback, and popping the host ID removed the pack while that producer still owned it. [Physical registration](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L569) [Ownership removal](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L598)
- **P2-01:** Native repeat suppression stores a pending count for every observed push ID, even unmatched IDs. Pops retain the counts for late replies and silent entries have no cap or expiry on a long-lived connection. [Native writes](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L766) [Encoded tracking](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L838)

**Model** · GPT‑6.2 Sol · High

**Implementation Prompt — Continue in PATCH-01's Codex chat**

```text
Fix ConnectionOffers.trackPhysicalOffer, discardSharedPack, removeSharedOffer and channelRead in PackOfferInterceptor. When a physical ID already exists, trackPhysicalOffer drops its shared record and every attached alias before writing the repeat. A pending host-packet retry then loses producer acceptance and success, and the host owner can remove the last physical layer while a producer still owns it. Extend the existing JavaOfferFixture/JavaOfferProbe to cover this order and a repeat after success. Preserve compatible aliases and their status obligations across a retry of the same bytes. Handle a changed URL, hash, prompt or policy according to actual equivalence and callback obligations. Assess same-ID status ambiguity explicitly because replies identify only UUIDs. If a genuine replacement cannot inherit a logical owner, resolve it without giving that owner a false success or removing an unrelated layer.

Bound the pending repeat-suppression state populated by WireOffers.rewriteBytes. Track only what is needed to prove a safe no-op repeat and abandon that optimization when bounded history is insufficient. Preserve suppression after confirmed load for truly redundant optional, promptless offers, and keep join coverage, required handling and real callbacks independent of that optimization. Test a short sequence at a controlled small tracking bound with missing replies, pops and stale terminal statuses. Confirm ordinary offers continue through and late replies cannot newly justify suppressing a resend. Keep recovery on explicit pop-all and disconnect. Keep object and encoded decisions aligned, extracting common lifecycle logic only where it removes actual duplication introduced or touched by the fix.

Prerequisites are the required handoff regression and the Python smoke runner's Java offer cases. Retain the underlying Connection association and the wrapped producer-first and host-first two-archive checks. Verify packet counts, byte-exact downloads, producer callbacks, terminal retries, independent removal by either owner, last-owner physical pop, pop-all, reconnect and distinct-content same-ID reuse. Run the existing Java offer probes under both compression settings and exercise translated object fallback independently where the supplied runtime is available.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain in everyday language, for a non-technical reader, what was wrong, what is better now, and why it matters. Focus on practical outcomes, not how the code works; keep technical details in Changed Files. For validation-only work, explain what was verified and any remaining uncertainty.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-03 — Keep mirror identity and origin scope intact

- **P1-03:** `publishMirror` makes a hash-specific result the global URL-only answer. A loopback origin served version B while a new blank-hash lookup inherited the version-A snapshot obtained for an earlier pinned offer. [Matching](src/main/java/crosis47/minecraft/papermcpackhoster/PackCatalog.java#L97) [Publication](src/main/java/crosis47/minecraft/papermcpackhoster/PackCatalog.java#L321)
- **P2-02:** Two workers that check identical bytes before either publishes can lose the later valid URL association. Publication rejects the second snapshot by object identity without reconciling it with the now-canonical archive. This interleaving is source-confirmed. [Import and publication](src/main/java/crosis47/minecraft/papermcpackhoster/PackCatalog.java#L284)
- **P2-03:** By default, a new producer-supplied HTTP(S) URL causes a fetch using the server's network access and can publish the response as a public route. The URL originates in an installed plugin's offer. Exposure depends on where that producer gets the URL. [On-demand setting](src/main/resources/config.yml#L15) [Fetch eligibility](src/main/java/crosis47/minecraft/papermcpackhoster/PackOfferInterceptor.java#L414)

**Model** · GPT‑6.2 Sol · High

**Implementation Prompt — Start a fresh Codex chat**

```text
Fix PackCatalog.match, mirrorOnDemand, importPack and publishMirror, with any necessary interception and config/docs changes. A pinned offer is validated by its bytes. It must never populate or replace a URL-only association for a later unpinned offer. This includes startup's known-hash fast path that can associate a URL without fetching it. Keep explicit remote-packs and server.properties URL-only behavior when approved sources are actually imported and validated. Preserve already-published immutable routes and byte-exact SHA-1 resolution.

Reconcile concurrent publication when workers independently validate identical bytes. Publish each eligible URL against one canonical snapshot, preserving route and hash consistency, deadline checks, and cleanup ownership. Compare exact bytes when the canonical instance differs and keep the index publication atomic. Avoid holding the catalog monitor across file comparison. Preserve initial readiness, timeout fail-open, no redirects and existing resource bounds.

Use the existing mirror-on-demand setting as the operator opt-in for server-side fetching of previously unseen producer URLs. Keep automatic rewrites for content already hosted and configured startup mirrors, even when on-demand fetching is disabled. For opted-in URL-only mirrors, document and enforce the scope of stable operator-trusted sources so a volatile, personalized or previously hash-pinned URL cannot silently inherit an unrelated cached answer. Keep secrets and URL query values out of diagnostics. Describe the resulting default and operator choice in config.yml and README.md. Keep unsupported or unresolved offers on their original URL.

Extend the existing Python loopback mirror fixture and JavaOfferProbe. Test a pinned version A followed by a blank-hash offer when the same fixture URL serves version B, known-hash startup reuse, and controlled concurrent publication of two eligible URLs for one archive. Assert original or verified URLs as appropriate, exact bytes, one canonical snapshot, cancellation cleanup, and no reoffer solely because a mirror becomes ready. Exercise default and opt-in fetching with synthetic loopback fixtures. The previous join and ownership work must pass --java-offers with both compression settings, including the wrapped two-producer case, true required policy, callback continuity and one physical offer per eligible archive.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain in everyday language, for a non-technical reader, what was wrong, what is better now, and why it matters. Focus on practical outcomes, not how the code works; keep technical details in Changed Files. For validation-only work, explain what was verified and any remaining uncertainty.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### PATCH-04 — Report incomplete smoke runs and shutdowns

- **P3-01:** `--mode both` can return success after one requested mode skips. The runner can also silently kill Paper on stop timeout and never report the cleanup failure as a shutdown failure. The README's revision label predates the current fixtures. [Mode results](tests/smoke/regression.py#L647) [Teardown](tests/smoke/regression.py#L309) [Fixture provenance](tests/smoke/README.md#tested-inputs)

**Model** · GPT‑6.2 Sol · Medium

**Implementation Prompt — Start a fresh Codex chat**

```text
Update tests/smoke/regression.py main/run/stop and tests/smoke/README.md so a requested combined run with a skipped mode has an explicit incomplete result, and a successful run requires graceful shutdown where the fixture expects it. Preserve specific SKIP reasons, all-skipped exit 77 and explicit single-mode use. Keep forced cleanup for timed-out or already-failing runs, but surface abnormal exit or forced kill without hiding the primary failure. Distinguish historical fixture artifact provenance from the revision verified in a current run. Document the result semantics and retain SHA-256 inventory and all regression assertions.

Check for tracked consumers before changing exit behavior. Verify combined success, partial skip, all skip, failure, clean stop and forced cleanup using controlled cases and at least one real smoke mode with the packaged plugin. Verify that offer-count and callback failures propagate and that intentional negative startup/configuration cases still report their expected outcomes. Limit changes to the existing runner and its README.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain in everyday language, for a non-technical reader, what was wrong, what is better now, and why it matters. Focus on practical outcomes, not how the code works; keep technical details in Changed Files. For validation-only work, explain what was verified and any remaining uncertainty.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

### TEST-01 — Verify release-candidate behavior across runtimes

Verify the host-first and producer-first regression cases independently, then run integrated Java, Bedrock and HTTP checks against one candidate.

**Model** · GPT‑6.2 Sol · High

**Testing Prompt — Start a fresh Codex chat**

```text
Validate the current checkout without editing product code or fixtures. Verify prerequisites directly: installation and lookup share state keyed by the underlying Minecraft Connection, the required handoff tests cover a pending producer, same-ID retries preserve valid logical owners, mirror lookup keeps pinned and URL-only identity distinct, and the smoke runner reports incomplete runs and abnormal shutdown. Stop on missing prerequisites. Build one Java 25 JAR with Maven clean verify and record its SHA-256, revision and runtime identities.

Run tests/smoke/regression.py --mode both --java-offers on disposable Paper 26.3 build 265, Temurin 25, Geyser 2.12.1-b1313 and Floodgate 2.2.5-SNAPSHOT b141, or record the exact compatible replacements. Require every requested mode. Check compressed and uncompressed native packets, object and bundle fallback, required flags and failure reasons, exact ZIP routes and bytes, independent pops and retries, reconnect, early server.properties progression, failed mirror pass-through, bounded shutdown and Geyser registration/UUID precedence/Bedrock archives and keys. Recheck the reverse-proxy prefix and a true Minecraft 1.21.11 client with compatible ViaVersion and ViaBackwards on Paper 26.3. Report that independently from the simulated marker test.

Run the wrapped late-producer case on disposable Paper 26.3 build 273 with Java 26 and enabled Java offers from Block Nexus and Custom mcMMO Anvils. Delay producer offers until after the host's two physical pushes, with required=true. Count every push including those later popped. Expect exactly two pushes, one per ZIP, both exact archives from the host, and actual acceptance and success at each original producer ID. Check producer-first and one distinct independent offer using the checked-in fixture. If the real producers are unavailable, the two-archive synthetic check can validate the invariant, but it cannot clear the real-producer release check. Report which setup ran.

Inventory actual Paper, Geyser, Floodgate and Netty libraries on the candidate deployment or explicitly list gaps. Check applicable vendor advisories with static reachability and configuration review, particularly Guava GHSA-xxph-c9ww-hj94 and the Netty CORS and SNI advisories. Keep platform findings with their owning component and operator update path. No exploit testing, live servers or deployment changes.

Verify prerequisites and current code; stop on blockers. Preserve unrelated behavior, reuse relevant context and existing tests, and default to one agent.
Report briefly:
- What Changed & Why It Matters: Explain in everyday language, for a non-technical reader, what was wrong, what is better now, and why it matters. Focus on practical outcomes, not how the code works; keep technical details in Changed Files. For validation-only work, explain what was verified and any remaining uncertainty.
- Changed Files: Group related technical changes; state if none.
- Validation: PASS, FAIL or NOT RUN, including meaningful skips and gaps.
- Reviewer Actions: Outstanding targeted checks (setup, action, expected result) and required manual steps.
- Exceptions: Skipped, failed, partial or deviated work and why.
Distinguish verified results from expected benefits. Omit empty sections, repetition, diffs and logs.
```

## 3. Outstanding Reviewer Actions & Risks

- **Release check.** After TEST-01 passes, run the exact candidate in the target Java setup with `required: true` and both producers' Java delivery enabled. Restart and reconnect. Expect one entry for Block Nexus and one for Custom mcMMO Anvils, both with the expected textures. Hold rollout on extra pushes or missing callbacks. Keep the JAR hash and connection-scoped offer diagnostics from the failed session.
- **Platform libraries.** The checked Paper 265 and 273 inventories include Guava `33.6.0-jre` and Netty `4.2.16.Final`. Exact-version checks found Guava deserialization and Netty HTTP CORS and TLS SNI advisories. The sampled Floodgate JAR also contains Guava `31.0.1-jre`, which has additional filesystem advisories. The sampled Geyser JAR reports separate Netty HTTP and HAProxy codec metadata for `4.1.139.Final`. The plugin serves HTTP with the JDK listener and its source has no Java object-deserialization, Netty CORS or Netty SNI path. Actual exposure through the deployment's platform, proxies and plugins remains unverified. Resolve any applicability in TEST-01 with the platform operator. [Guava deserialization](https://github.com/advisories/GHSA-xxph-c9ww-hj94) [Guava temporary directories](https://github.com/advisories/GHSA-7g45-4rm6-3mm3) [Guava information disclosure](https://github.com/advisories/GHSA-5mg8-w23w-74h3) [Netty CORS](https://github.com/advisories/GHSA-8c42-7qj2-3j46) [Netty SNI routing](https://github.com/advisories/GHSA-c4c3-7fpv-j4q5) [Netty SNI parsing](https://github.com/advisories/GHSA-fccg-mwvh-qqg4)
- **Bedrock snapshot ownership.** A host-only disable may retain ZIPs and keys handed to Geyser because sessions can still reference those paths. Keep that retention until Geyser proves it has released the codecs. The current supported restart cycle passed; reclamation after host-only disable is deferred. [Geyser cleanup](src/main/java/crosis47/minecraft/papermcpackhoster/GeyserPackStager.java#L178)
