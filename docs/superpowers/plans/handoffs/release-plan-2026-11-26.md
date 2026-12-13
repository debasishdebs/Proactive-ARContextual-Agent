# Release plan 2026-11-26 (proposal, nothing pushed)

Scope: every commit on `feat/v101-ask-eval` that is not in a pushed release branch. Read-only analysis. Owner rule: minor release = features; patch (x.y.Z) = review fixes, bug fixes, or a minor-release feature that must ship early. Nothing here was cherry-picked, tagged or pushed. This file itself is personal and stays local (add it to the push_clean exclusions, section 5).

## 1. Where the pushed line stands (GitHub, checked with ls-remote)

| Pushed branch | Local tip | What it holds |
|---|---|---|
| rel-1.5 | cbcb5702 | v17 line, date and time range filter (no map key) |
| rel-1.6 | f43512d7 | Room v18 first part (card history, Moment location, import route, test place, network wake) |
| rel-1.7 | 34da3bed | rel-1.8 tip plus dump API and two decision docs (c56ee6a0) |
| rel-1.8 and rel-1.9 | 876cd8ed | same commit (410f6620): Retention P2, zones P2/P3, Activity Scenes list, canvas 2.1/2.2, calibration |

These five are labels on one line, not a ladder (handoff section 7 says the same). Everything not pushed is the 119 commits `rel-1.9..HEAD` (876cd8ed to a1abdb6e). Pushed copies have different hashes (push_clean rewrites history). The first three rows below the 1.7.0 header (91bc5812, 69d677d2, 34da3bed) are already in pushed rel-1.7 but not in 1.8/1.9.

Consequence for building the patch branches: all 119 sit on top of the pushed 1.9 code, so a branch named rel-1.6.1 cut from rel-1.6 will not compile (the later commits use code from the pushed 1.8/1.9 line). The only buildable method is to stack cumulative cuts on top of `rel-1.9` (876cd8ed) in this version order: 1.5.1, 1.6.0, 1.6.1, 1.7.0, 1.7.1, 1.8.0, 1.8.1, 1.9.1. Each branch = previous branch + its rows, cherry-picked in the order shown (the original commit order, which keeps the dependencies). The label then marks a cut point, not the first time the feature existed. Alternative: ship ONE tip build and use this table only as the changelog (decision D1).

## 2. Proposed versions and deviations from ROADMAP rows 1.5-1.11

Kept: 1.5 (filter + key), 1.6 (Room v18), 1.7 (import, embedding match, dump), 1.8 (retention, maps, seeding, Forget v2), 1.9.x (canvas). 1.10.0 (stronger on-phone vision model) and 1.11.x (Nexus line) are untouched by these commits.
Deviation 1: the map key (row 1.5.0) is missing from pushed rel-1.5, so it becomes patch 1.5.1 (shipped early). The red offline banner moves from row 1.6.0 to 1.8.0 because it edits the Activity map that arrives in 1.8.0.
Deviation 2: the offline captioner, offline intro and Maybe tier (row 1.10.0) were pulled in before Sikkim, flags off, so they ship as patch 1.9.1; 1.10.0 keeps only the stronger on-phone vision model.
Deviation 3: review fixes become patches of the version they fix (1.6.1, 1.7.1, 1.8.1, 1.9.1); the dump API stays in 1.7.0 (ROADMAP "1.7.0 (dev)") as Developer-only. The glasses screen-wake commit (5bc43acb) has no ROADMAP row; I put it in 1.8.0.

## 3. Commit table (119 commits)

Counts: 1.5.1 = 2, 1.6.0 = 12, 1.6.1 = 9, 1.7.0 = 12, 1.7.1 = 19, 1.8.0 = 16, 1.8.1 = 9, 1.9.1 = 10, stay local = 30 (89 publishable). Kinds: feature, review-fix, docs, test, tooling, personal-doc.

### Version 1.5.1 (2 commits)

| version | branch | commit | subject | kind | notes |
|---|---|---|---|---|---|
| 1.5.1 | rel-1.5.1 | d72b35c4 | feat(maps): map key in Settings, no compiled key in release | feature | Map key in Settings, no key compiled into the release. ROADMAP row 1.5.0 lists it but pushed rel-1.5 lacks it. Touches zones map files that later commits rewrote: does NOT cherry-pick onto rel-1.5 (v17 line). |
| 1.5.1 | rel-1.5.1 | 28d55220 | fix(review2): map key vault read and commit move off the main thread; loading state for the street map | review-fix | Needs d72b35c4 first. Also edits Activity map code that only exists after 18f56bf9 (1.8.0): split the Activity hunks out or fold into 1.8.1. |

### Version 1.6.0 (12 commits)

| version | branch | commit | subject | kind | notes |
|---|---|---|---|---|---|
| 1.6.0 | rel-1.6.0 | 5723f372 | feat(scene): scene_centroid side table in context.db v18 (WP10) | feature | Room v18 scene_centroid. Edits schema 18.json: pick with 24d5b1b5 and c9656102 in this order or the schema file conflicts. Needs no flag. |
| 1.6.0 | rel-1.6.0 | 24d5b1b5 | feat(db): model_attribution side table in context.db v18 (WP11a) | feature | Room v18 model_attribution. Same 18.json chain, after 5723f372. |
| 1.6.0 | rel-1.6.0 | 0325eb11 | feat(places): seed-area name column in places.db v3 (WP11b) | feature | places.db v3 seed-area name column (3.json). Pairs with 10affd71; needs UI files rewritten by 1.8.0 seeding commits (conflict-prone if split). |
| 1.6.0 | rel-1.6.0 | 329907f3 | feat(scene): scene centroid producer (WP12a) | feature | Scene centroid producer, flag sceneCentroids OFF. Needs 5723f372 and the Forget family in it. |
| 1.6.0 | rel-1.6.0 | c9656102 | feat(places): place_link table, PLACE_LINK Forget family and the card link writer (S1) | feature | Room v18 place_link + PLACE_LINK Forget family. Must travel with 5723f372 and 24d5b1b5 (one v18 schema, one install). Last of the v18 schema edits. |
| 1.6.0 | rel-1.6.0 | 10affd71 | feat(places): place_ref reference-caption table in places.db v3 with cascades (C1) | feature | places.db v3 place_ref table. After 0325eb11 (3.json). |
| 1.6.0 | rel-1.6.0 | 68c60d3e | Release signing plumbing: keystore.properties outside the repo, unsigned fallback | tooling | Release signing plumbing. Comment in release-signing.gradle names the keystore folder path: reword before it goes public (see section 5). |
| 1.6.0 | rel-1.6.0 | bb6d9527 | Add key-rotation signing helper (debug key -> release key lineage) | tooling | Key-rotation helper (debug key to release key). Needed before a signed v18 install. |
| 1.6.0 | rel-1.6.0 | e8c54d2f | Add release APK secrets scan (tools/dev/scan_release_apk.sh) | tooling | Release APK secrets scan. |
| 1.6.0 | rel-1.6.0 | 295be471 | feat(tools): installer accepts v3/v3.1 lineage key rotation, --cert-compare self-test, handoff 12o | tooling | Installer accepts rotated keys. Mixed with a handoff file (12o): drop that file. |
| 1.6.0 | rel-1.6.0 | 41a89e16 | fix(installer): lineage needs EVERY installed signer in the candidate lineage (A>B vs A>C no longer passes through ancestor A) | tooling | Installer lineage fix. Also edits .gitattributes (owner: do not touch); check that hunk before pushing. |
| 1.6.0 | rel-1.6.0 | 9d96cfaf | fix(signing): sign_with_rotation reads keystore.properties as data, not shell code (spaces/metacharacters in passwords) | tooling | Fix: signing helper reads keystore.properties as data. After bb6d9527. |

### Version 1.6.1 (9 commits)

| version | branch | commit | subject | kind | notes |
|---|---|---|---|---|---|
| 1.6.1 | rel-1.6.1 | f38487e0 | docs: Codex review round 2 (v18 additions) and prompt | docs | Codex review round record (prompt + result). Publishable (not excluded by push_clean). Optional for the release. |
| 1.6.1 | rel-1.6.1 | 502734fe | fix(review2): Scene centroid uses own members only and resolves duplicate chains with cycle protection | review-fix | Scene centroid uses own members only. Needs 329907f3. |
| 1.6.1 | rel-1.6.1 | 6bc612b4 | docs: Codex review round 3 prompt and result (v18) | docs | Codex review round record (prompt + result). Publishable (not excluded by push_clean). Optional for the release. |
| 1.6.1 | rel-1.6.1 | 22b63bd1 | docs: Codex review round 4 (prompt and result) | docs | Codex review round record (prompt + result). Publishable (not excluded by push_clean). Optional for the release. |
| 1.6.1 | rel-1.6.1 | bb7ea418 | docs: Codex review round 5 (prompt, result) and handoff 12q | docs | Codex round 5 record, mixed with a handoff file (12q): drop the handoff file. |
| 1.6.1 | rel-1.6.1 | 51f26f34 | docs: Codex review round 6 (prompt, result) and handoff 12r | docs | Codex round 6 record, mixed with a handoff file (12r): drop the handoff file. |
| 1.6.1 | rel-1.6.1 | 210ce518 | docs: Codex review round 7 (prompt, result) | docs | Codex review round record (prompt + result). Publishable (not excluded by push_clean). Optional for the release. |
| 1.6.1 | rel-1.6.1 | 79a74f70 | docs: Codex review round 8 (prompt, result) | docs | Codex review round record (prompt + result). Publishable (not excluded by push_clean). Optional for the release. |
| 1.6.1 | rel-1.6.1 | 38533988 | test(memory): androidTest encrypted places.db v2->v3 rehearsal; the v16->v17 device test reopens at v18 with MIGRATION_17_18 | test | androidTest for the v17-to-v18 and places v2-to-v3 upgrades. Needs all 1.6.0 schema commits. Emulator-verified. |

### Version 1.7.0 (12 commits)

| version | branch | commit | subject | kind | notes |
|---|---|---|---|---|---|
| 1.7.0 | rel-1.7.0 | 91bc5812 | feat(dev): read-only dump API behind devDump | feature | Developer dump API, flag devDump OFF, Developer-only. Already in pushed rel-1.7 (hash c56ee6a0), not in pushed rel-1.8/1.9. |
| 1.7.0 | rel-1.7.0 | 69d677d2 | feat(tools): pull_dump.py client | tooling | pull_dump.py client. Already in pushed rel-1.7 only. |
| 1.7.0 | rel-1.7.0 | 9d6f6b8c | feat(models): SigLIP 2 in the model catalog | feature | SigLIP 2 in the model catalog (download only on the owner tap). Not on by default. |
| 1.7.0 | rel-1.7.0 | 1b72a142 | feat(match): shadow centroid matcher and margin sweep (WP12b) | feature | Shadow centroid matcher, flag placeShadowCentroid OFF (log only, cards unchanged). Needs 329907f3. |
| 1.7.0 | rel-1.7.0 | 1426dc6e | feat(dump): query params, vectors endpoint removed | feature | Dump query parameters, vectors endpoint removed. After 91bc5812. |
| 1.7.0 | rel-1.7.0 | 3b134eb9 | feat(dump): order, batch_size and object_type[] (items stream) on the Developer dump API | feature | Dump order, batch size, object types. After 1426dc6e. |
| 1.7.0 | rel-1.7.0 | 05d23899 | feat(dump): Developer import API (POST /api/import) and tools/push_import.py | feature | Developer import API (POST /api/import), flag devImport OFF, Developer-only. After the dump commits. |
| 1.7.0 | rel-1.7.0 | 32231508 | feat(import): restore marks with their real kind (MarkRecorder.importMark), standalone mark items | feature | Import restores marks. Travels with 05d23899; place cards need c9656102 (place_link) and Scenes need 5723f372. |
| 1.7.0 | rel-1.7.0 | 70a7e3f3 | feat(import): restore pins through PlacePinning.importPin (original id/time/link, zone refusal, link dropped when the Moment is gone) | feature | Import restores pins. Travels with 05d23899; place cards need c9656102 (place_link) and Scenes need 5723f372. |
| 1.7.0 | rel-1.7.0 | 9faad7b7 | feat(import): restore place cards via PlaceCardHistory.add (original id/time, its fences, its place_link) | feature | Import restores place cards. Travels with 05d23899; place cards need c9656102 (place_link) and Scenes need 5723f372. |
| 1.7.0 | rel-1.7.0 | 4cce1044 | feat(import): restore Scenes by deterministic rebuild from the imported Moments (id mapped old to new), imported text with attribution 'imported' | feature | Import restores Scenes. Travels with 05d23899; place cards need c9656102 (place_link) and Scenes need 5723f372. |
| 1.7.0 | rel-1.7.0 | bb1ddda9 | docs+tools: import restores pins, marks, place cards and Scenes (push_import order, handoff 12n, dump-api) | tooling | push_import.py and import docs. Mixed with a handoff file (12n): drop it. |

### Version 1.7.1 (19 commits)

| version | branch | commit | subject | kind | notes |
|---|---|---|---|---|---|
| 1.7.1 | rel-1.7.1 | c6655bf4 | fix(match): shadow3 log line is a literal for LogContentScan | review-fix | Log-line literal for the shadow matcher; after 1b72a142. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 482dba12 | fix(review2): dump hides stale derived values and invalidated memories; real-Forget dump test (both flags) | review-fix | Dump hides stale values; real-Forget test. Needs the dump commits and Forget families. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | dff88451 | fix(review2): dump reads hold the export side of the data-op gate so no Forget commits mid-read | review-fix | Dump reads hold the export gate (no Forget mid-read). Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | d83d1837 | fix(review3): dump items paging no longer stops early when rows share a timestamp (Codex r3 P2-3) | review-fix | Dump paging fix; after 3b134eb9. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 5ab8302d | fix(import): no log sink on the import's PlacePinning (LogContentScanTest); route counts test | review-fix | Import log-scan fix. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | f03a9182 | fix(import): a restored location inside/near a pause zone, with unreadable zones, or in a paused second is not saved (as the location import) | review-fix | Import respects pause zones. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 7feabdd4 | fix(import): frame writer gets the request's Delete all generation and never overwrites/deletes an archive file it did not create | review-fix | Import frame writer guard. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | e1a13613 | fix(import): place cards of an already-present Moment are restored on a deduped re-send; push_import re-sends card Moments after the pins | review-fix | Import re-send restores cards. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | aadf52a2 | fix(import): Delete all generation checked inside the frame commit transaction; the import publishes its photo by hard link and never replaces or deletes a file it did not create | review-fix | Import atomic photo publish; touches memory Forget code, so apply with the Forget commits already in. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 9736356d | fix(import): a photo-less card-only re-send is a valid request (restores cards of an existing Moment; skipped 'empty' otherwise); test through the real parser | review-fix | Card-only re-send valid. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 9a4cd517 | test(import): frame store hard-link publish never replaces/deletes a foreign file, temp cleanup, Delete all barrier leaves no row/file; sweep stale .imp-* temps | test | Import frame store tests (with 6b7c7dfb). |
| 1.7.1 | rel-1.7.1 | 54473b26 | fix(build): appendFrame keeps its 3-arg shape (the fenced variant is its own name), so a from-scratch Kotlin compile no longer crashes on the FrameAppender default reference; import temp name carries wall-clock creation ms | review-fix | From-scratch compile crash fix (FrameAppender). Pick before the build, early in 1.7.1. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 2bbc3067 | fix(import): a place card is restored only while its Moment is still here and not forgotten (checked before every card); test | review-fix | Card restored only while its Moment exists. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 6b7c7dfb | fix(import): the .imp-* sweep ages a temp by the creation time in its name, not its mtime (the original capture time); test | review-fix | Temp sweep ages by name. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 36084718 | fix(import): the place-card Moment-exists/not-forgotten check runs inside the PlaceCardHistory.add transaction (momentGuard), not before it; barrier test | review-fix | Card check inside the add transaction. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 81d6fd1e | fix(import): the orphan .part sweep leaves .imp-* temps alone and the import sweep skips temps this process is writing (name parse accepts .part); test | review-fix | Sweep leaves live temps alone. Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 024b5915 | fix(import): the imported memory write declares its delivery proof (imageDelivered = null, unknown) so the PromptKeyImageUse scan passes | review-fix | Import declares delivery proof (prompt scan). Codex round fix; keep original order. |
| 1.7.1 | rel-1.7.1 | 838de0e9 | test(import): ratchet entries for the import's MOMENT tombstone and wipe-generation checks; the import source rule allows its own temp cleanup | test | Ratchet entries for import. |
| 1.7.1 | rel-1.7.1 | ef470704 | test(phone): SensorRecSetting tests scroll to the rate row (the new Developer rows push it below the fold) | test | Phone test scrolls below the new Developer rows. |

### Version 1.8.0 (16 commits)

| version | branch | commit | subject | kind | notes |
|---|---|---|---|---|---|
| 1.8.0 | rel-1.8.0 | 5bc43acb | feat(glasses): wake the screen on auto-opened cards | feature | Glasses wake the screen on auto-opened cards (touches glasses APK). No ROADMAP row: owner to confirm the label. |
| 1.8.0 | rel-1.8.0 | 18f56bf9 | feat(activity): map view of Moments (heat-map) | feature | Activity map view of Moments (heat map). Needs Moment location (already pushed). |
| 1.8.0 | rel-1.8.0 | a6aa8512 | docs: Place as its own object design | docs | Place-as-object design. Publishable. |
| 1.8.0 | rel-1.8.0 | 15941efb | docs: offline maps and centre-on-me design | docs | Offline maps / Centre on me design. Publishable. |
| 1.8.0 | rel-1.8.0 | 80dfeab5 | feat(places): background seeding with progress (S3) | feature | Background seeding with progress. Needs 0325eb11 and 10affd71 (places.db v3). |
| 1.8.0 | rel-1.8.0 | f0150e5b | feat(places): confirm before deleting a place, mode (a) dialog (S2) | feature | Confirm before deleting a place. Needs c9656102 (place_link). |
| 1.8.0 | rel-1.8.0 | 64bc0c56 | feat(maps): red no-network banner and white blank grid on the zones, map-zones and Activity maps (owner 6e) | feature | Red no-network banner on three maps. ROADMAP row says 1.6.0; moved here because it edits the Activity map from 18f56bf9. |
| 1.8.0 | rel-1.8.0 | 984c823c | feat(maps): Centre on me on the Activity map from the zone guard's last fix (design S2) | feature | Centre on me on the Activity map (first version). Needs 18f56bf9. |
| 1.8.0 | rel-1.8.0 | 82a787dc | feat(forget): Forget v2 multi-select default ON with a Settings > Privacy switch; handoff 12e and DEVICE CHECK | feature | Forget v2 multi-select ON by default, Settings > Privacy switch. Mixed with a handoff file (12e): drop it. DEFAULT ON. |
| 1.8.0 | rel-1.8.0 | 69ee3dc9 | feat(place): S4/S5 seeded-areas list stats, seed estimate (places, size, time estimate), data attribution | feature | Seeded-areas list stats, estimate, data credit. After 80dfeab5. |
| 1.8.0 | rel-1.8.0 | 72860540 | docs: third-party notices for seeding data, models and map tiles; handoff section 13 (end of 26 Nov) | docs | THIRD_PARTY_NOTICES (publishable) mixed with handoff section 13 (drop that file). Notices list data sources, models and map tiles. |
| 1.8.0 | rel-1.8.0 | 695b61cc | feat(maps): Centre on me per design S2: fresh fix, else permission ask then ONE fix (GPS up to 20 s offline), Finding you with Cancel | feature | Centre on me, fresh fix or one GPS fix with Cancel. After 984c823c. |
| 1.8.0 | rel-1.8.0 | c0dc2e1a | feat(place): seeded-areas list: rename (label only), Seed again and tap-to-focus on each row (S4) | feature | Seeded-areas rename, Seed again, tap to focus. Needs 0325eb11 (name column). |
| 1.8.0 | rel-1.8.0 | f19a009f | feat(place): seed failure handling: one area at a time, 5 tries with backoff, FAILED state with count and Retry failed cells, no stuck seeding | feature | Seeding failure handling, retry. After 80dfeab5. |
| 1.8.0 | rel-1.8.0 | 1f208362 | feat(place): measured seed time per cell (7.4 s mean on a laptop), phone's own per-cell timing refines the estimate; measurement script | feature | Measured seed time per cell. After 80dfeab5; includes a laptop measurement script. |
| 1.8.0 | rel-1.8.0 | 02080d8b | feat(place): mode (b) delete the place and its Moments via the multi-select Forget (S3); handoff 12k and DEVICE CHECK | feature | Delete a place and its Moments (multi-select Forget). Needs 82a787dc, c9656102. Mixed with a handoff file (12k): drop it. |

### Version 1.8.1 (9 commits)

| version | branch | commit | subject | kind | notes |
|---|---|---|---|---|---|
| 1.8.1 | rel-1.8.1 | 250ccff9 | fix(review2): retention re-reads photo exemptions under the pin lock right before expiry | review-fix | Retention re-checks photo exemptions under the pin lock. Needs the pushed Retention P2. |
| 1.8.1 | rel-1.8.1 | a8f8169f | fix(review2): activity map fences location reads against deletions and clears selected cells | review-fix | Activity map location reads fenced against deletions. Needs 18f56bf9. |
| 1.8.1 | rel-1.8.1 | a104c68a | fix(tests): seed polling moves to a shared ticker, activity map and marks tests follow the screen | test | Seed polling and activity map tests follow the screen. Needs 80dfeab5. |
| 1.8.1 | rel-1.8.1 | 96aef28b | fix(maps): Activity map offline banner says only what applies there; handoff 12f | review-fix | Activity map banner wording. Needs 64bc0c56. |
| 1.8.1 | rel-1.8.1 | 7dd4aee8 | fix(review3): seeded-area delete uses the seeded cells, not the drawn rectangle (Codex r3 P2-4) | review-fix | Seeded-area delete uses seeded cells. Needs 80dfeab5. |
| 1.8.1 | rel-1.8.1 | 7bc1dfac | fix(review3): no cached online tiles painted while offline on the three maps (Codex r3 P2-5) | review-fix | No cached online tiles while offline. Needs 64bc0c56. |
| 1.8.1 | rel-1.8.1 | 8ecc13ce | fix(place): seed timing prefs excluded from backup, literal log lines, label test; handoff 12j and DEVICE CHECK | review-fix | Seed timing settings kept out of backups. Mixed with a handoff file (12j): drop it. |
| 1.8.1 | rel-1.8.1 | c52cb8ac | PlaceDelete: log a literal count form (passes LogContentScanTest) | review-fix | PlaceDelete log line literal. Needs 02080d8b. |
| 1.8.1 | rel-1.8.1 | 0dcaf95a | fix(place): S3 delete whose cleanup is still owed no longer reads as plain success | review-fix | Place delete with cleanup still owed no longer shows as plain success. Needs 02080d8b. |

### Version 1.9.1 (10 commits)

| version | branch | commit | subject | kind | notes |
|---|---|---|---|---|---|
| 1.9.1 | rel-1.9.1 | a1c4bb47 | docs: canvas catalogue revised for the deploy model | docs | Canvas catalogue revised; also edits ROADMAP.md (conflict-prone). |
| 1.9.1 | rel-1.9.1 | 64805bd5 | docs: offline VLM spike place-identification results and decisions | docs | Offline spike / caption-match result document. Publishable. |
| 1.9.1 | rel-1.9.1 | ce269d9b | docs: spike semantic caption-match result | docs | Offline spike / caption-match result document. Publishable. |
| 1.9.1 | rel-1.9.1 | db041ad5 | docs: offline caption-match test (pack PoI text + averaged references) | docs | Offline spike / caption-match result document. Publishable. |
| 1.9.1 | rel-1.9.1 | d03453ba | fix(review2): node backend restriction applies to every provider attempt incl. fallbacks | review-fix | Canvas model-node backend restriction covers fallbacks. Applies to the pushed canvasModelNodes code only. |
| 1.9.1 | rel-1.9.1 | ac8a32ec | feat(vision): offline captioner module, flag off (V1) | feature | Offline photo captioner V1, Developer switch, flag OFF. Native library never run on a device. Pulled in early, so patch instead of 1.10.0. |
| 1.9.1 | rel-1.9.1 | f5d04a98 | feat(places): offline cards show the stored intro (V2a) | feature | Offline cards show the stored intro (no flag: shows when offline with a seeded place). After 0325eb11. |
| 1.9.1 | rel-1.9.1 | 71fa2279 | feat(places): offline Maybe tier from photo captions, flags off (V2b) | feature | Offline "Maybe" tier, flags OFF (three switches). Needs ac8a32ec and f5d04a98; uses reference captions from 10affd71. |
| 1.9.1 | rel-1.9.1 | 173288f0 | fix(review3): offline guess text only to an on-device embedder; stale temp photo removed at start (Codex r3 P1-1, P1-2) | review-fix | Offline guess text only to an on-device embedder; needs 71fa2279. |
| 1.9.1 | rel-1.9.1 | 4db314c3 | docs: refresh ROADMAP for 26 Nov (builds, pending items, versioning) | docs | ROADMAP refresh. Conflict-prone: apply last or regenerate. Public via push_clean. |

### Stay local (not published) (30 commits)

| version | branch | commit | subject | kind | notes |
|---|---|---|---|---|---|
| - | (local only) | 34da3bed | docs: owner decisions 26 Nov (embeddings, names, canvas) | personal-doc | Owner decisions (rel-1.7 on GitHub already holds a copy: see section 5). Stays local. |
| - | (local only) | a9251ae7 | docs: owner decisions round 2 (canvas deploy model, centroid on Scene) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 3de2eb3c | docs: owner decisions round 3 | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | e948cd1d | docs: owner decisions round 4 | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 070c8e37 | docs: offline VLM spike built | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | c02221b5 | docs: offline VLM spike results on the S25 | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 10cd2274 | docs: full handoff 26 Nov (state, decisions, queue, schedule, release) | personal-doc | Handoff text that mentions the signing key location. Stays local. |
| - | (local only) | 26adee0d | docs: handoff addendum (device checks, post-install tasks, housekeeping) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 520e9373 | docs: owner decision round 5 (place-match tiers, offline fallback) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 152c1c9e | docs: offline tier shows Maybe label (owner decision) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | c3768b0e | docs: owner decisions round 5 answers and overnight order | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | af354c2c | docs: handoff overnight result (section 11) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 53d17b3f | docs: owner decisions round 6 (offline tier pulled into the pre-Sikkim build) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 172560a2 | docs: owner rulings round 6b (Forget v2, Place object now, dump spec, offline maps) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 49d19393 | docs: owner clarification, no tile storage (round 6c) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 616b5ef1 | docs: owner round 6d (PoI image captions for matching) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | d2348eb6 | docs: owner round 6e (no-network banner on map screens) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 95464c20 | docs: owner round 6f (background seeding with progress) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 01351dfb | docs: owner round 6g (reference captions, resolver backend, offline maps, delete seeded area) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | c2d1c529 | docs: handoff section 12 (state at 26 Nov midday, queue, WIP warnings) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | b92acc3d | docs: handoff gaps from the audit (12b) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | ea0fb49e | docs: handoff 12g (Codex round 3) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | c9e70fc1 | docs: handoff 12h (verify_final result) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 0f5a0634 | docs: owner round 7 (Developer import API rulings) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | e8f199f6 | docs: owner round 7b (import restores pins, scenes, marks, place cards) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | abaf8263 | Handoff 12m: release signing, rotation, APK secrets scan | personal-doc | Handoff text that mentions the signing key location. Stays local. |
| - | (local only) | 00d0651c | docs: handoff 12p (Codex round 4) | personal-doc | Handoff text that mentions the signing key location. Stays local. |
| - | (local only) | f072d98a | docs: handoff 12s (round 7, atomic card guard, clean verify_final) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | 59a18422 | docs: handoff 12t (round 8, verify_final, rotation data-retention proof) | personal-doc | Handoff / owner decision / spike record. Stays local. |
| - | (local only) | a1abdb6e | docs: handoff 12u (emulator rehearsal of the v18 / places v3 upgrades, install-day checklist) | personal-doc | Handoff / owner decision / spike record. Stays local. |
## 4. Dependencies and cherry-pick risk

Dependency order (earlier must be in before later): 1) 1.5.1 map key; 2) 1.6.0 schema chain 5723f372, 24d5b1b5, then 0325eb11, 10affd71 (places.db v3), c9656102 (place_link), then 329907f3; 3) 1.6.1 fixes and the upgrade test; 4) 1.7.0 dump (91bc5812, 69d677d2, 1426dc6e, 3b134eb9), import (05d23899, then the four restore commits), matcher 1b72a142; 5) 1.7.1 in original order; 6) 1.8.0 Activity map, banner, Centre on me, Forget v2 (82a787dc) before mode (b) delete (02080d8b), seeding chain 80dfeab5 then f19a009f, 1f208362, 69ee3dc9, c0dc2e1a; 7) 1.8.1; 8) 1.9.1 captioner, then intro, then Maybe, then 173288f0.

Must travel together:
- Schema group: 5723f372 + 24d5b1b5 + c9656102 (one context.db v18; 18.json edited by all three) and 0325eb11 + 10affd71 (places.db v3, 3.json). Never ship a partial set: v18 was folded in place with no version bump, so a device on a partial v18 cannot upgrade to the full one. The pushed rel-1.6 already holds the first v18 shape; no device runs it, but nobody should install it.
- Forget family: c9656102 (PLACE_LINK) + 329907f3 (scene centroid delete) + 82a787dc (Forget v2) + 02080d8b (delete place and Moments) + aadf52a2 and 482dba12 (their real-Forget tests).
- Import group: 05d23899 + the four restore commits + every 1.7.1 import fix (they close data-loss and Forget-race findings; the import must not ship without them).
- Dump group: 91bc5812, 1426dc6e, 3b134eb9 + 482dba12, dff88451, d83d1837.
- Maps: 18f56bf9, 64bc0c56, 984c823c, 695b61cc with the 1.8.1 fixes a8f8169f, 96aef28b, 7bc1dfac.
- Offline tier: ac8a32ec, f5d04a98, 71fa2279, 173288f0.

Unlikely to apply cleanly:
- d72b35c4 and 28d55220 on rel-1.5 (zones files rewritten since); even on rel-1.9 the second needs its Activity hunks split.
- 4db314c3, a1c4bb47 and any commit that edits ROADMAP.md or a handoff file (conflict, or the dropped file is missing in the base).
- The schema JSON edits if picked out of order (5723f372, 24d5b1b5, c9656102; 0325eb11, 10affd71).
- 02080d8b, 80dfeab5 and the 1.8.0 UI commits: many touch the same Settings and map-zone screens; pick the chain in order, never a single one.
- 41a89e16 edits `.gitattributes`.
Not buildable in isolation: any 1.8.1 commit without its 1.8.0 parent, 28d55220 without the Activity map, d03453ba without the pushed canvas code.

## 5. Personal / not publishable, and what push_clean does

push_clean.sh strips only four path patterns from history: handoffs/pin-moment-candidates-*, trip-analysis-*, trip-gap-analysis-*, retention-redaction-analysis-*. None of the 119 commits touches them. It does NOT strip HANDOFF-*, owner-decisions-*, the offline-spike handoffs, the Codex review folder or ROADMAP.md, and the GitHub repo is public. So the 30 "stay local" rows would be pushed today. To keep them local, extend the push_clean globs (they then vanish from history automatically) or skip them in the cherry-picks. Mixed commits (code or publishable docs plus a handoff file: 295be471, bb1ddda9, bb7ea418, 51f26f34, 72860540, 82a787dc, 02080d8b, 8ecc13ce) need the handoff file dropped.
Signing key location: release-signing.gradle (commit 68c60d3e) names the keystore folder in a comment; handoff files 10cd2274, abaf8263, 00d0651c and the Codex record f38487e0 mention keystore files. Reword the code comment before pushing; handoffs stay local; check f38487e0. Handoffs, owner decisions and ROADMAP are already public in the pushed rel-1.x. ROADMAP.md is tracked and public (not local-only); it holds trip dates, so decide whether that is acceptable (D3).
This release-plan file: personal, local; add `release-plan-*.md` to push_clean.

## 6. Flags and exposure

Default OFF: Maybe tier (needs the Developer switch, the Settings "Offline place guess (Maybe)" switch and the captioner switch), offline photo captions, Developer import (devImport), Developer dump (devDump), scene centroids (sceneCentroids), shadow centroid matcher (placeShadowCentroid), SigLIP shadow (placeShadowSiglip), pack Moments (packMoments), and the already pushed Retention P2 (retentionP2), canvas model nodes and Test run.
Default ON: Moment location recording, place card history, Forget v2 multi-select (switch in Settings > Privacy), offline intro on cards (only shows offline near a seeded place).
Developer-only: dump API, import API, offline captioner switch, Maybe tier switch, shadow flags, canvas flags.
Verification: device-verified = none. Emulator-verified = Room v17 to v18 and places v2 to v3 migrations (38533988, a1abdb6e) and key rotation keeping app data (handoff 12t). Everything else is unit-tested only (the captioner native library has never run in the app; Maybe tier, Centre on me, seeding, dump, import and Forget v2 await the 28 Nov device session). Screen rotation was reported emulator-verified by the owner but I found no commit in this range recording it.

## 7. Changelog bullets (plain English)

1.5.1: You can enter your own street-map key in Settings; the public build ships without one. Map loading no longer freezes the screen.
1.6.0: Newer private memory format: it remembers which photos belong to which scene, which model wrote each caption and summary, and links place cards to the places they came from. Place data gets room for names and reference descriptions. Builds can be signed with a release key while keeping your existing data.
1.6.1: Fixes to scene grouping and a tested upgrade path from the previous format. Review records published.
1.7.0: New Developer tools to read your data out of the phone and put saved places, pins, marks, cards and scenes back in. Both are off by default and need Developer mode. An optional second image model can be downloaded. Place matching can learn from several photos of one place, in test mode only (nothing changes on screen).
1.7.1: Safety fixes to the Developer tools: pause zones are respected, forgetting during a read or restore cannot leave pieces behind, files that belong to something else are never replaced, and a crash on clean builds is fixed.
1.8.0: Activity gets a map of your Moments, a "no network" banner and a Centre on me button. You can seed whole areas in the background with progress, retry failures, rename areas and see their size. Deleting a place asks first and can also forget its Moments. Forgetting several items at once is on by default (switch in Settings, Privacy). Glasses wake up when a card opens by itself. Data credits added for map and place sources.
1.8.1: Fixes: clean-up no longer removes photos a card or pin still needs, maps do not show old online tiles while offline, deleting an area removes exactly the seeded places, and timing values are kept out of backups.
1.9.1: Offline place cards can show a short stored description. Experimental and off by default: on-phone photo descriptions and a hedged "Maybe: place" card when you are offline (needs a model download and three switches). Canvas model nodes respect the chosen backend on fallbacks too. Design notes added.

## 8. Decisions for the owner

D1. Ladder or single build: stack eight cumulative branches on rel-1.9 (labels as above), or ship one tip build and keep this file as the changelog only.
D2. Map key as 1.5.1 (needs hand-splitting), or fold d72b35c4 and 28d55220 into 1.6.0 and update the ROADMAP row.
D3. Extend push_clean to strip handoffs, owner decisions, spike handoffs and this file; decide whether ROADMAP.md stays public.
D4. Reword the keystore folder comment in release-signing.gradle (68c60d3e) before any push; check f38487e0.
D5. Offline tier as 1.9.1 (my proposal) or keep it 1.10.0 and ship it dark.
D6. Confirm the label for 5bc43acb (glasses wake) and the banner move to 1.8.0.
D7. Pushed rel-1.6 and rel-1.7 hold an earlier v18 shape and decision text; re-push (force-with-lease) or leave. Nobody has installed them.
