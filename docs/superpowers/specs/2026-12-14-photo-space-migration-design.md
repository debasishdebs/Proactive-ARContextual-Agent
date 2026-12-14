# Migrating the place and scene layers from Nomic image vectors to SigLIP 2: audit and design (phase 1)

Status: audit and design only. No production code was changed. Everything below was read from the code at `train/v1.9-siglip-photo-search` (04052cceb); nothing was run on a phone, and no Gradle task was run for this document. "Verified" means read in the source in this session; anything else is marked UNVERIFIED.

Owner decision (14 Dec): one photo-vector space for every consumer of photo vectors, SigLIP 2 (`SigLipBundle.PHOTO_SPACE_ID`). Nomic stays for TEXT only. Afterwards the Nomic photo vectors are deleted and the Nomic vision tower is never loaded again.

## 0. What the audit found (read this first)

1. **Nomic and SigLIP image vectors have the SAME width (768).** `NomicVision.STORED_DIMS = 768`, `SigLipImageEmbedder.DIM = 768`. Every width check in the code (`putImageVector`, `window()`, `decodeOrNull`, `MultiFrameQuery`, `SceneCutter.cosine`, `PhotoConfirm`) therefore does NOT stop a Nomic vector from being compared with a SigLIP vector. Today the only guards are keys (space id in `frame_vector`, fingerprint in `scene_centroid` and `place_image`). Any new code path that loads vectors without the key silently compares across spaces. `NudgeSeams` already carries a comment about exactly this. The migration needs an explicit space tag on every compared vector (section 4.1).
2. **SigLIP image-to-image cosines are not on a much smaller scale.** The 26 Nov real-data run (`calibration-1.4.4-real-2026-11-26.md`, 42 probes, 9 pins) measured, with one reference photo: SigLIP same-place p10/p50/p90 = 778/840/934 milli, other-place 713/783/852; Nomic same 817/875/926, other 795/840/879. SigLIP sits about 35 to 60 milli LOWER at the median and is more spread out, not 0.2 to 0.5. The "0.05 to 0.15" scale belongs to TEXT-to-image cosines (Ask), not to image-to-image. Every image-image threshold below is in the 0.75 to 0.97 region and has to be re-derived from distributions on both models, not scaled by a factor.
3. **Today live routing and Place Guide read and write Nomic only; only photo search is SigLIP.** `PhotoSearchSpaces.targetsForWrite()` returns the Nomic targets (`inner`). `KeyframeGraph.indexer` is built on `SpaceImageSpaces.targetsForWrite()`, and every place and scene site builds its own `SpaceImageSpaces(...)` (7 construction sites, section 2.4). On a phone where SigLIP is effective (the default once its three files verify), each keyframe is embedded by the Nomic vision tower at routing and again by SigLIP later in the background.
4. **The Nomic photo backfill is already stopped on SigLIP phones** (`IndexMaintenance.nomicPhotoBackfill`), so old photos no longer get Nomic vectors there. Nomic coverage of old photos is decaying today; the migration is partly already happening without the consumers knowing.
5. **Photos that have expired have a Nomic vector and no file, so their vector can never be re-derived** (`ForgetService.expirePhotos`: the `frame` row and JPEG go, `frame_vector` and `frame_meta` stay). `PhotoSpaceIndexer`'s work list is "stored `frame` rows without a vector", so these photos get no SigLIP vector ever. `freeCoveredImages` joins `frame`, so it never frees them either. The final cleanup needs its own rule for this class (section 4.7), and Scene cuts and centroids over old hours cannot be rebuilt in SigLIP for expired members.
6. **The SigLIP "centroid shadow channel" does not actually exist yet.** `SceneCentroidProducer` is meant to write SigLIP rows "while the shadow flag is ON", but its space list comes from `SpaceImageSpaces.targetsForWrite()`, which lists only `embedding_space` rows (SigLIP has none), and its write fence (`embeddingDao().space(spaceId)`) would reject a SigLIP id. By reading, no SigLIP `scene_centroid` row can be written today. Do not count on reusing it as working code; reuse its structure only. The SigLIP shadow of Place Guide scoring (`SiglipShadowCompare`) does work (it opens its own `SigLipBundle.open` embedder, separate from `PhotoSearch`'s budgeted one, so two SigLIP vision sessions can exist at once while its Developer flag is on).
7. **`place_image` has ONE vector per place** (columns `space`, `dim`, `vector`). Moving a pack photo to SigLIP replaces the Nomic vector. Rows whose thumbnail was trimmed (`jpeg` NULL, kept to save the 250 MB cap) cannot be re-embedded from the phone: they need a re-fetch of the Wikimedia thumbnail (network, Wi-Fi only).
8. **The scene thresholds were never calibrated.** `dedupeCos` 0.93, `driftCos` 0.25 (cosine 0.75), `SceneConfig.minCosine` 0.75, `watchCos` 0.25 are design-time guesses ("Claude, L, tune with the debug view" in the 15 Oct spec; the 21 Oct wave-2 plan just states them). The Place Guide numbers (945/846/20 and so on) are "example, not calibrated" from the 26 Nov Mac run. So "same operating point" means the operating point these numbers have on the owner's real data on Nomic, measured now, not a documented one.
9. **The watch-list term is probably dead on Nomic and expensive on SigLIP.** `watchCos` 0.25 is compared with a Nomic TEXT-to-image cosine. The 13 Dec Mac replay found Nomic text-to-image cosines of 0.004 mean for relevant photos and a maximum of 0.111 for everything, so 0.25 is never reached. On SigLIP the same term needs the 283 MB text tower (620 MB budget) loaded at capture time for the 20 watch texts. This is an owner decision (section 7).
10. **User-visible numbers derive from the Nomic cosine.** A Layer 1 accept stores `confidence = milli / 1000f` and shows `confPct = milli / 10` (`PlaceSampler.l1Accept`, `PlaceMemory.text`: "photo match 0.94"). A SigLIP cosine of 0.92 is not a 92 percent confidence. Decision needed (section 7).

## 1. Today's spaces in one picture

| Space | id (key) | Where vectors live | Written by | Read by |
|---|---|---|---|---|
| Nomic image (768) | `embedding_space.id` of the ACTIVE text space (`space_<uuid>`); its FINGERPRINT (`nomic-embed-text-v1.5|...+nomic-embed-vision-v1.5|...`) keys `scene_centroid.space` and `place_image.space` | `frame_vector(frameId, spaceId)` | `SceneIndexer` at routing; `IndexMaintenance.fillImages` (ACTIVE only while SigLIP is NOT active, BUILDING always); respec copies | scene routing, scene cutter, Place Guide Layer 1, nudge image trigger (only when not SigLIP), describe-on-demand, shadows, dev dump |
| SigLIP 2 (768) | `SigLipBundle.PHOTO_SPACE_ID` is both the `frame_vector.spaceId` and the fingerprint; no `embedding_space` row | `frame_vector` | `PhotoSpaceIndexer` only (background, gated) | `PhotoRecall` (Ask), nudge image trigger, `RagCore` |

Coupling to remove: the Nomic image half lives inside the TEXT space's fingerprint (`text+vision`), and `swapRetiring(requireImageCoverage)` and `respec` handle it. SigLIP's id is a constant independent of any text engine, which is cleaner (section 4.8).

## 2. Inventory

### 2.1 Capture-time writers of photo vectors

| Writer (file, function) | Space it picks and how | Missing or failure behaviour |
|---|---|---|
| `work/frames/scene/SceneIndexer.routeBatch` -> `embedAll` -> `db.embeddingDao().putImageVectorsForLiveFrames` | `images.targets()`; production wires `imageSpaces.targetsForWrite()` of `SpaceImageSpaces` (`KeyframeGraph.indexer`): ACTIVE and BUILDING Nomic rows. Active one is used for routing. Write fence: `frame_meta` row exists, no tombstone, target space BUILDING or ACTIVE in the same transaction, width equals `imageDims` | No target (no Nomic image-capable ACTIVE space bound, or `power.mayRunBackground(IMAGE_VECTORS)` false for the moderate case): `fastRoute` with no vector, frame stays on the per-photo path. Embed failure: retried (`DEFER_RETRY_MS` 5 s), a decode failure twice marks `imageVectorSpace='unembeddable'` |
| `KeyframeHandle.sceneActive` (`KeyframeGraph`) | `imageSpaces.targetsForWrite().any { it.active }` AND power ok. Decides whether the ingest leaves `routedAt` NULL so the router sees the frame first | Scene routing is gated on a Nomic image-capable text space being bound. After migration it must depend on the photo space only |
| `orchestration/IndexMaintenance.fillImages` | The ACTIVE text space (skipped while SigLIP is active) and the BUILDING space (always, a swap needs its images, Ruling 15) | Paused by the bulk gate; photos marked `unembeddable` or `expired` are not listed |
| `orchestration/PhotoSpaceIndexer` (via `PhotoSpaceWorker`) | `PhotoSearch.active()` = SigLIP, `putPhotoSpaceImage` -> `putPhotoSpaceVector` (frame row exists, no tombstone, width check). Newest first, 8 per batch, 160 per run, `BulkGate` (charging or battery above the gate, thermal below MODERATE, power save) | Photos with no `frame` row (expired) never listed. Unreadable photo marked after `UNREADABLE_MARK_AFTER` attempts |
| `PhotoLayer.run` (Place Guide Layer 1) | `spaces.targets().firstOrNull { it.active }` wrapped as `ImageSpaceTargetImageText`: Nomic. Uses the stored vector of the dwell frame, else ONE embed (`mayEmbed` power gate, 3 s budget) that is NOT stored | `no_model`, `hot`, `no_photo`, `timeout` skip the layer; the attempt goes on to the other layers |
| `PinReferenceVectors.embed` | Same embedder as the caller; in-memory only, keyed `(spaceId, pinId, momentId)`, dropped when the space or wipe generation changes (`dropIfStale`) | `mayEmbed` false or embed failure: no reference, 60 s back-off |
| `PlacePhotoEmbedder` (B2, `PlaceRefPhotos.embedder`) | `spaces(app).targetsForWrite().firstOrNull { it.active }` (Nomic), one image at a time, batches of 25 with a 2 s pause, gates `placeRefPhotos` flag (default ON) and thermal only; queue = `PlacePack.needsEmbed(space)` (thumbnail present and vector missing or of another space) | A place without a vector simply has no WEB reference (stays in the list) |
| `SiglipHolder` in `PlaceSamplers.shadowCompareFor` (dev flag `placeShadowSiglip`, default OFF) | Its own `SigLipBundle.open`, in-memory only | `na` in the shadow line |

### 2.2 Derived artefacts stored in the database

| Artefact | Store and key | What invalidates it today | Re-derivable from | Forget and Delete all |
|---|---|---|---|---|
| `frame_vector` | `context.db`, `(frameId, spaceId)` | Per photo (Forget cascades `deleteFrameVectorsFor`); retention (`vectorFramesBefore` + `markVectorsExpired`, all spaces); swap or discard of a space (`deleteFrameVectors`) | The photo file only (not for expired photos) | By frame id in every path; Delete all clears the table (`WipeDao.frameVectors`) |
| `frame_meta.imageVectorSpace` | Single string per frame: the space it was ROUTED in, or the sentinels `unembeddable` and `expired` | Set by `markRouted`; `expired` set by retention; `unembeddable` cleared on a new build | Not a key to the vectors of other spaces: backfilled vectors (any space) do not update it | Row goes with the photo |
| Near-dup data | `frame_meta.nearDupOf` (frame id of the earlier frame), `frame_state` NEAR_DUP, written by the 0.93 rule | Never recomputed. It is a decision, not a vector: it stays whatever the new space says | n/a | With the frame |
| Scene membership | `frame_meta.clusterId`, `frame_cluster` rows, `repFrameIds` (picked by `SceneRules.pickReps` on vectors) | Written once at routing | n/a (a decision) | With the frame or cluster |
| Pin reference vectors | Memory only (`PinReferenceVectors`), registered in `ShadowCaches` (`registerKept`), cleared by every deletion path | Space change, wipe generation, link change | The pin's Moment photo, lazily, on the next Layer 1 attempt (up to 16, 0.8 s wait) | Cleared eagerly by `ShadowCaches.listener()` |
| `scene_centroid` | `context.db`, `(sceneId, space = fingerprint)`, `membershipRev`, mean of the Scene's member vectors (duplicate groups counted once) | Stale when `membershipRev` differs; `deleteStale` at user-Forget choke points; text respec re-keys by fingerprint. Producer is behind the Developer flag `sceneCentroids` (default OFF), run by the Moment cadence worker for the previous and current hour only | Member `frame_vector` rows in the target space | `deleteStale` on user Forget; Delete all clears (`WipeDao.sceneCentroids`) |
| `place_image` (pack places) | `places.db`, one row per seeded place: thumbnail, `space` (fingerprint), `dim`, `vector`, `vecVersion` | `needsEmbed` and `needsFetch` queues treat a vector of another space as missing; `rekeyImages` for a text-half-only change | Thumbnail on the phone (`jpeg`), else a re-fetch | Public data: not touched by a Forget of the user's photo; Delete all clears the pack (`PlaceGraph.deleteAll`) |
| `PhotoMatchConfig` prefs `pm.<own|centroid|web>.<high|floor|margin>`, `pm.aggregate` | `place_guide` prefs file, user-editable in Developer mode | `resetPhotoMatch`; every value clamped | n/a | Prefs file is KEPT by Delete all and excluded from backup |
| `WatchVectors` cache | Memory only, keyed `(fingerprint, items, dims)` | Rebuilt on change | The text tower | n/a |

### 2.3 Readers

| Reader (file, function) | Space it uses and how | When the vector is missing |
|---|---|---|
| `SceneIndexer.routeWithVector` | `active.spaceId`: `frameVectorDao.window(space, ts-30 min, ts)` for novelty, `ts-10 min` for dedupe | Neighbours with no vector in that space are absent from the window; no neighbour means `maxCos` 0 (fully novel, +0.3) and no dup |
| `SceneIndexer.loadOpen` and `placeInCluster` | Members' vectors in `active.spaceId`; `cur.spaceId != active.spaceId` closes the cluster as `space_change`; all-null vectors close it as `no_vectors` | See left: a vectorless member counts but gives no centroid |
| `SceneIndexer` watch term | `WatchVectors.vectors(active.fingerprint, dims, active.embedQueryFull)`; `maxCos(v, list)` against the image vector, `>= watchCos` gives +0.3 | `watchAllowed()` false or any exception: no watch term |
| `canvas/moment/SceneBuilder.DaoSceneSource.vector` | `frame_meta.imageVectorSpace` of the first and last frame of a Moment, then `frame_vector.get(frameId, thatSpace)` | Null: `SceneCutter.frameChanged` has no embedding rule (the perceptual hash rule still applies). **Mixed spaces in one comparison are possible after a switch, and the equal width hides it** (finding 1) |
| `SceneCentroidProducer.one` | `spaces()` list (Nomic ACTIVE, SigLIP only by the unreachable shadow path), the space fingerprint resolved by id inside the transaction (D7c fence) | No usable vector: no row (`noVectors`) |
| `PhotoLayer.run` | `e.spaceId` = active fingerprint; `ownRefs`, `centroids(space, pins)`, `webRefs(space, ids)`, `glanceRefs(space, ids)`, `storedVector(frame, frameSpace(space))`, `glance(...)` | No reference: place stays (`NO_REF`). No dwell vector and no embed allowed: layer skipped. Glance extras only with stored vectors |
| `PlaceGraph.history(app).refFrames` -> `frame_vector.get(frame, space)` | Confirmed-glance REF Moments of a place, scored with the OWN numbers (B3 loop guard) | A frame without a vector in the space is simply absent |
| `PinSceneCentroids.read` | `scene_centroid` of the asked fingerprint, only when `membershipRev` matches | Absent pin: no centroid reference |
| `PlacePack.imageVectorsFor(ids, space)` | `place_image` rows of that space only | Absent: no WEB reference |
| `PlaceShadow`, `CentroidShadow`, `SiglipShadowCompare` (dev flags, default OFF) | Nomic, plus SigLIP beside it; log lines carry only buckets | `shadow=na` |
| `nudge/NudgeSeams.NewestPhotoVector` | `PhotoSearchSpaces.targets().first().spaceId` (SigLIP when effective); reads the active-space vector, else `onSkip("image_space_mismatch")` | The newest photo without a SigLIP vector yet (background lag) skips the nudge image query |
| `work/frames/recall/DescribeOnDemand.sceneFrames` | `imageSpaces.targetsForWrite().first{active}.spaceId` (Nomic), `SceneRules.pickReps` over member vectors | Falls back to newest members |
| `work/frames/recall/PhotoRecall`, `ImageScan`, `RagCore` | `PhotoSearchSpaces.targets()`: already SigLIP when effective, text tower encodes the question | Already migrated; only the Nomic fallback remains for phones without the files |
| `canvas/dump/DumpReader` (dev dump, `vecImage`), `phone/place/ReferencePhotos.kt` (`imageVectorCountOf`, any space), `phone/.../PhotoDimEval.kt` (diagnostic), `CanvasBackendImpl` (`imageCoverage` of the ACTIVE text space) | Per `frame_meta.imageVectorSpace` or any space | Diagnostics only; update labels, no behaviour |
| `EmbeddingDao.swapRetiring(requireImageCoverage)` and `imageSwapHealth` | A text-space swap into an IMAGE-capable embedder needs a vector per photo in the BUILDING space | Couples a text-engine swap to Nomic image coverage; see 4.8 |

### 2.4 Construction sites to collapse into one resolver

`SpaceImageSpaces(` is built in: `KeyframeGraph.imageSpaces`, `PlaceSamplers.photoLayerFor` (`spaces`), `PlaceSamplers.shadowFor`, `PlaceSamplers.shadowCompareFor` (`nomicSpaces`), `PlaceRefPhotos.spaces`, `MomentBuildTrigger` (`SceneTriggers`), `NudgeSeams` (wrapped in `PhotoSearchSpaces`), `PhotoRecall.forApp` (wrapped).

## 3. Thresholds and constants tied to image-vector cosines

Cosines are shown as in the code (0..1 floats or milli = cosine x 1000). Image-image unless stated.

| Name | File | Value | What it decides | How it was set |
|---|---|---|---|---|
| `SceneTuning.dedupeCos` | `work/frames/scene/SceneTuning.kt` | 0.93 | A non-dwell keyframe whose cosine to any frame of the last `dedupeWindowMs` is at or above it is a near-duplicate (`NEAR_DUP`, not sent to the AI, or `CAPTION_QUEUED` if salient) | Design guess (`2026-10-15` spec: "tunable"; line 521 "Claude, L (tune with the debug view)"). Not measured |
| `SceneTuning.dedupeWindowMs` | same | 10 min | Window of the dup search | Guess |
| `SceneTuning.noveltyWindowMs` and `wNovelty` | same | 30 min; 0.3 | Novelty term = `wNovelty * (1 - maxCos)` over the window, where `maxCos` is the best cosine to any frame in it. A LINEAR use of the cosine, so it depends on the whole scale, not one cut | Guess |
| `SceneTuning.salientAt` with `wDwell` 0.4, `wText` 0.3, `wNovelty` 0.3, `wWatch` 0.3 | same | 0.5 | Salient = sum of terms at or above 0.5. Text (0.3) plus novelty needs novelty at or above 0.2, i.e. `maxCos <= 0.33`, which two photos of one wearer's day almost never reach on Nomic. So the novelty term rarely decides anything today | Guess |
| `SceneTuning.driftCos` and `driftRun` | same | 0.25 on `1 - cos(centroid, v)`, run of 2 | A member is "drifting" when its cosine to the open cluster centroid is below 0.75; two in a row close the cluster (`drift`) and start a new one with the carried frames | Guess |
| `SceneTuning.watchCos` | same | 0.25 | TEXT-to-image: best cosine of the image to a watch text (cut to the image width) at or above it gives `wWatch` 0.3 | Guess; see finding 9 |
| `SceneConfig.minCosine` | `canvas/moment/SceneCutter.kt` | 0.75 | Scene cut `FRAME_CHANGE` when both Moments have no activity logged and cos(last photo of one, first photo of the next) is below it (the 16-of-64 perceptual-hash rule is model independent) | Guess ("starting values, to be tuned on real traces") |
| `MultiFrameConfig.MIN_SIMILARITY_MILLI` (+ `WINDOW_MS` 20 s, `MAX_EXTRA` 4, `QueryMode.MEAN`) | `memory/retrieval/PhotoMatchConfig.kt` | 920 | An extra frame of the glance joins the Layer 1 query only if its cosine to the dwell frame is at least this; the query is the normalised mean | "First guesses, example, not calibrated" |
| `MatchThresholds.OWN_HIGH/FLOOR/MARGIN_MILLI` | `memory/retrieval/MatchThresholds.kt` | 945 / 846 / 20 | Reference photo of a pin (a Moment photo) vs the dwell query: HIGH accepts (with the margin to the best other place), FLOOR drops the place from the list, MARGIN is the lead needed | From the 26 Nov Mac run: accept at 98% precision (945), reject-below (846); margin a first guess |
| `CENTROID_HIGH/FLOOR/MARGIN_MILLI` | same | 967 / 879 / 20 | Same for a Scene centroid | Same run |
| `WEB_HIGH/MARGIN_MILLI`, floor off | same | 945 / 20 | Pack place reference thumbnail (public photo of the place) vs the dwell photo | No data at all; copied from OWN |
| `KindThresholds` clamps | `PhotoMatchConfig.kt` | HIGH 500..999, FLOOR 0 (off) or 500..HIGH, MARGIN 0..200 | Every stored or edited value is clamped. **A SigLIP floor below 500 cannot be represented** | Design |
| `PhotoMatchConfig` prefs | `PlaceGuideSettings` | `pm.*` keys, defaults above | User-editable in Developer mode, one set for all spaces | n/a |
| `NOMIC_*` / `SIGLIP2_*` image and text accept and reject | `MatchThresholds.kt` | all `NOT_SET` | Shadow band (always BORDERLINE) | Not set; the 26 Nov report proposes SigLIP single 915 accept and 782 reject, centroid 960 and 850 (proposal only) |
| `MIN_ACCEPT_MARGIN_MILLI` | same | 0 | Shadow only | Unmeasured |
| `CentroidShadowConfig` | `CentroidShadow.kt` | 500 / 800 | Shadow log `medium=` flag | Starting values |
| Log buckets | `PhotoConfirm.scoreBucket` (700, 800, 850, 900, 945, 970), `PlaceShadow.scoreBucket` (200..900), margin buckets | fixed | Log text only, but they encode Nomic's range; SigLIP values need buckets that split its range | Design |
| `PlaceSampler.l1Accept` | `PlaceSampler.kt` | `confidence = milli/1000f`, `confPct = milli/10` | The confidence shown on the card and written into the place memory | Display derived from the raw cosine (finding 10) |
| Ask (already SigLIP, text-to-image, for completeness) | `AskPhotoPolicy` | `IMAGE_MATCH_FLOOR` 0.13, `SIGLIP_MIN_SCORE` 0.10, `SIGLIP_MARGIN` 0.02; Nomic fallback `MIN_SCORE` 0.22, `MARGIN` 0.05 | Ask image gate and attach rule | Mac replay 13 Dec (documented) |
| Not cosine based (no change) | `SceneRules.pickReps` (medoid by max mean cosine, farthest, sharpest), `maxMembers`, ages, gaps, `textMinWords` | rank-based or time-based | Only the vectors' space changes | n/a |

Measured SigLIP anchor points that already exist (26 Nov, small sample, building interiors, label noise, see that report): with ONE reference, SigLIP accept at 98 percent precision 914 and reject-below 782; with a centroid 957 and 851. Nomic: 945 and 852 (single), 967 and 879 (centroid). These are Layer 1 numbers only; the scene numbers have no measurement.

## 4. Migration design

### 4.1 One resolver, reads AND writes, with a space tag on every comparison

Extend `PhotoSearchSpaces` into the single "photo space" resolver (rename later if wanted):

- `targets()` (reads) and `targetsForWrite()` (writes) both return the SigLIP target when the **place and scene flag** is SIGLIP and the photo-search model is effective; the Nomic targets otherwise. A third state DUAL returns SigLIP for writes alongside Nomic (two targets, `SceneIndexer` already writes to a list of targets), and Nomic for reads. Reads never return two spaces.
- One process-wide instance built once (in `KeyframeGraph` or a new small holder) and handed to all eight construction sites in 2.4. No site builds `SpaceImageSpaces` directly any more (a source-rule test can enforce it, like `SettingsSourceRulesTest`).
- The resolver also answers `activeFingerprint()` (what `scene_centroid.space`, `place_image.space`, `MatchThresholds.spaceOf` use) so the "target space id vs fingerprint" split (`frameSpaceId`) is one function.
- **Space tag:** every place that holds vectors from two sources at once carries `(spaceId, vector)`: `SceneMoment` gets `embFirstSpace` and `embLastSpace` and `SceneCutter.cosine` compares only equal ids (this is the one live mixed-space hole, because widths are equal); `MultiFrameQuery.Frame`, `PhotoConfirm.Ref` and `PlaceRefs` get the same field, or the resolver is the only producer and a test asserts it. A unit test pins `NomicVision.STORED_DIMS == SigLipImageEmbedder.DIM` so nobody relies on width as a guard.
- `frame_meta.imageVectorSpace` stays what it is (the routing-time tag and the two sentinels). No reader may use it to decide which space to READ; `DaoSceneSource` and `NudgeSeams` ask the resolver. `loadOpen`'s `space_change` close stays.
- **The flag** "Photo space for place and scene: Nomic | SigLIP 2" (prefs `photo_search_model`, key `place_scene_space`, per device, excluded from backup like the neighbouring keys). Tri-state NOMIC (default), DUAL (developer only), SIGLIP. It is effective only when `PhotoSearch.model.effective() == SIGLIP2` (all three files size-checked and sha256-stamped). Files absent or unverified: the resolver answers Nomic, the Local models row shows the flag disabled with the reason, and nothing else changes (that phone simply stays as it is today). Open question for the owner: place and scene need only the VISION file (94.6 MB); requiring the text and tokenizer files too (283 + 4 MB) keeps one switch and one verification, at the cost of disk on a phone that never asks photo questions.

### 4.2 Capture time (writes)

- In SIGLIP and DUAL, `SceneIndexer` embeds with `BudgetedSigLip.embedImages` (one lease per batch of up to 8) and writes through a NEW batched, fenced DAO write `putPhotoSpaceVectorsForLiveFrames`: same fence as `putImageVectorsForLiveFrames` (frame_meta row exists, no tombstone, width) but without the `embedding_space` writable check, which SigLIP has no row for. This is the only new write path; `putPhotoSpaceVector` stays for the backfill.
- Routing must not wait on the gated backfill: Layer 1's glance and the dedupe window need SigLIP vectors of the last 20 s to 30 min, which the background worker (charging or battery above its gate) would not have written yet. So the live path embeds at capture exactly as the Nomic path does today, under the same `IMAGE_VECTORS` power rule; `PhotoSpaceIndexer` then covers only the library and any frame the live path skipped.
- `KeyframeHandle.sceneActive` depends on the resolver having an active write target, not on a Nomic text space.
- The `INDEXER_OWNS` clause keeps the backfill off unrouted frames in both spaces; unchanged.
- Memory and speed: SigLIP vision is budgeted at about 400 MB while loaded (Mac figure, "phone numbers not measured"). The Nomic vision tower stops loading in SIGLIP, which gives back a similar amount. Phone latency per image for both towers is UNVERIFIED and is one of the numbers needed (section 8).
- DUAL doubles per-keyframe cost for a calibration window only; it is a developer state, not a user default.

### 4.3 Stored artefacts re-derived in SigLIP (background, resumable, no mixed spaces)

All jobs are resumable because the work list is a database query ("rows with no SigLIP counterpart"), the same pattern as `PhotoSpaceIndexer`. All use `BulkGate` (charging or battery above the gate, thermal below MODERATE, power save), stop on `MemoryWipe.inProgress()` or a changed wipe generation, and write only through fenced DAOs.

1. **`frame_vector`**: exists (`PhotoSpaceIndexer`). Unchanged, plus the live path of 4.2. Coverage line exists (`imageCoverage`).
2. **Pin reference vectors**: nothing to migrate; they are in memory and keyed by space. After the flag flips, a one-time warm-up embeds the references of pins that have a Moment (max 16, one at a time, under `IMAGE_VECTORS`), so the first attempt after the switch does not time out (800 ms wait).
3. **`scene_centroid`**: `SceneCentroidProducer` gets its spaces from the resolver and a photo-space write fence (the Scene's `membershipRev` read in the same transaction stays; the space check becomes "this is the resolver's current fingerprint"). A catch-up job fills rows for the Scenes that hold a LIVE PIN's Moment (the only Scenes `PinSceneCentroids` ever reads) and for the last N days, then the 15-minute cadence keeps current and previous hours. Scenes whose members expired cannot be rebuilt in SigLIP (fewer usable members, possibly none: no row, and Layer 1 simply has no centroid reference for that pin). Note `sceneCentroids` is a Developer flag, default OFF, so on most phones there is no Nomic centroid to migrate; a decision is needed on whether the centroid kind becomes a default feature after calibration (section 7).
4. **`place_image`**: in place, no schema change. `needsEmbed(space)` already treats "vector of another space" as missing, so `PlacePhotoEmbedder` (charging not required today, thermal only) re-embeds every row that still has a thumbnail, overwriting `space`, `dim`, `vector`, `vecVersion` and adjusting `bytes` (vector width stays 768, so the 250 MB cap is unchanged). Rows with a trimmed thumbnail fall into `needsFetch` and are re-fetched over Wi-Fi by the existing fetch worker, then embedded. Until a row is re-embedded it has a Nomic vector and `imageVectorsFor(ids, sigSpace)` returns nothing for it: the place stays in the list as "no reference" (never compared across spaces). Rollback for this table is symmetric (the queue re-embeds with Nomic), which is slow but correct.
5. **`frame_meta.nearDupOf`, scene membership, `repFrameIds`**: decisions already made, never recomputed. After the switch new frames are decided by the new thresholds; old ones keep their old labels. A one-off "re-cluster history" is explicitly NOT part of this migration.
6. **`PhotoMatchConfig` prefs**: namespace per space (`pm.<space>.<kind>.<field>`); the existing un-prefixed keys belong to Nomic and keep their meaning. SIGLIP reads its own set with SigLIP defaults, so a Nomic value the owner edited in Developer mode can never be applied to SigLIP. The clamp (HIGH_MIN 500) becomes per space or is lowered if the calibration shows SigLIP floors below 500.
7. **`WatchVectors`**: per the decision in section 7 either dropped from routing, or computed once and persisted (20 short texts, 768 floats each, derived from the user's list, not from photos, so no Forget family; Delete all and a list change clear it; excluded from backup), so the 620 MB text tower is not loaded at capture.

### 4.4 Order of work and the "never mixed" rules

Order: guard and resolver (no behaviour) -> DUAL writes -> calibration numbers -> per-space thresholds -> consumers switch to SigLIP reads one at a time behind the flag -> shadow comparison on the owner's phone -> SIGLIP state -> soak -> cleanup. Details in section 6.

Rules that make mixed comparison impossible:
- A comparison site receives vectors only from the resolver or from a store keyed by the resolver's current id/fingerprint; any `(spaceId, vector)` pair with different ids is dropped, never compared (test per site).
- The flag changing mid-process: caches keyed by space (`PinReferenceVectors`, `WatchVectors`, `PlaceShadow` text cache) already drop on a space change; the open scene cluster closes with `space_change`; `PhotoLayer` reads the resolver once per attempt and passes that one space down.
- An attempt that started in one state and ends after a flip is dropped by the existing `live()` fences (add the flag generation to the Place Guide `generation` so it counts as a wipe-like fence).

### 4.5 Rollback

- Nomic data is untouched in NOMIC and DUAL, and is not written in SIGLIP. Flipping SIGLIP -> NOMIC therefore leaves a gap (photos captured in SIGLIP have no Nomic vector). On the flip back, the old paths wake: `nomicPhotoBackfill` returns true (the ACTIVE Nomic photo backfill resumes, newest first), the `place_image` queue re-embeds, centroids are produced in Nomic again. Correctness holds at once (missing = absent, never wrong); completeness returns over hours.
- While vectors are missing in the Nomic gap, Layer 1 and scene routing run on whatever has vectors, exactly as they do for a phone with Nomic backfill still running.
- No automatic rollback in v1; the owner flips the row. A kill switch for Layer 1 already exists (`placeL1Photo`).

### 4.6 SigLIP files absent

Resolver answers Nomic (the flag cannot be turned on), the Local models row shows why. Nothing else changes; the Nomic vision tower stays loaded as today on that phone. The cleanup of 4.7 and the Nomic-vision removal of 4.8 are never offered there.

### 4.7 Safe cleanup of the Nomic photo vectors

Offered only in SIGLIP state after a soak of at least 14 days (the existing `FREE_AFTER_DAYS`), and only when ALL of these hold; each is a query the button shows as a line:

1. SigLIP covers every stored (not expired) photo that is eligible: `missingImageCount(PHOTO_SPACE_ID) == 0` (unembeddable and expired excluded).
2. Every live pin that has a Moment photo has its reference embeddable in SigLIP (the photo is present), or the pin is listed as "no reference, same as before".
3. Every Scene that holds a live pin's Moment has a current SigLIP `scene_centroid` row (when the centroid kind is on), or its members are expired.
4. Every seeded `place_image` row either has a SigLIP vector, or has no vector, or is queued; none has only a Nomic vector that is still read by anything.
5. No consumer still reads Nomic: the resolver is SIGLIP for reads and writes; DUAL is off; the dev shadows are off or SigLIP-only.
6. The most recent photos (the Place Guide glance window, today "recent photos keep theirs", 14 days) are covered in SigLIP.

What it deletes, in one fenced pass: `frame_vector` rows of the Nomic text-space id for covered photos (`deleteCoveredBy`, already exists); then the orphans: Nomic `frame_vector` rows whose photo no longer exists (expired, no SigLIP counterpart possible). That second class is a decision (section 7): they are the only copy of an expired photo's vector, they are searched by nothing once SigLIP is the photo space, and they belong to the "redundant info" the owner wants gone; deleting them removes the old Scene-cut vectors of expired photos too (the Moment rebuild falls back to the hash rule). Also: Nomic `scene_centroid` rows (any space whose fingerprint is not the resolver's), Nomic `place_image` vectors that survived, `pm.*` un-prefixed values stay (they are config, not data).

### 4.8 Retiring the Nomic vision tower

Not part of the data migration; a separate, later, higher-risk step. The Nomic text space's fingerprint contains the vision half (`text+vision`) and `TextEngineRespec`, `swapRetiring(requireImageCoverage)`, `respec` and `rekeyImages` all depend on it. Dropping the 96.7 MB vision file without a rule would change the text space's fingerprint and could force a re-embed of all text memories. Needed: a defined "text-only Nomic fingerprint" transition that re-keys the space row, canaries and `scene_centroid`/`place_image` rows WITHOUT deleting text vectors, plus removing the IMAGE modality from the bound embedder and the swap-time image coverage requirement. Do this only after 4.7, and first as a research task (what does `EmbeddingSpace` need to stay valid), not as part of the first shipment.

### 4.9 Forget and Delete all

No new family: SigLIP `frame_vector` rows are deleted by frame id and by the wipe like Nomic ones (already tested through the real paths for the photo-search space); `scene_centroid` rows follow `deleteStale` (space agnostic); `place_image` is public; `PinReferenceVectors` and the watch cache are cleared by `ShadowCaches`; the new DUAL write and the centroid catch-up use the existing live-frame and generation fences; the persisted watch vectors (if chosen) are cleared by Delete all. Backup and device-transfer rules (`BackupRulesTest`) need the new prefs key only if it lives in a new prefs file; it is planned in the existing `photo_search_model` file, which is already excluded.

## 5. Calibration plan

Principle: choose each SigLIP value at the SAME operating point as the Nomic value on the same data: the same fraction of frames marked duplicate, the same fraction of members counted as drifting, the same false-accept rate at HIGH. Nomic values are taken as given (they are the behaviour the owner has lived with); only where the Nomic value is known to be dead (the watch term) the target is set from labels instead.

Data: the owner's Mac has 4,259 photos embedded with both models (4,212 moments, 9 to 12 Dec, and 47 marked photos labelled by kind). The orchestrator runs these scripts; this phase did not access them. Photo order is capture time; sessions are `frame_meta.sessionId`; "consecutive" means consecutive in capture order within a session with a gap of at most 2 min (the `gapMs`). All cosines are of the stored vectors as the phone stores them (768-d, L2 normalised); both models over the same photos so pairs match one to one.

| # | Distribution (definition) | Used for | How the SigLIP value is chosen |
|---|---|---|---|
| D1 | For every non-dwell frame f with at least one earlier frame in the 10 min before it: `m(f) = max cos(f, g)` over those g. Report the empirical CDF of `m` for each model at the quantiles 0.5, 1, 5, 10, 25, 50, 75, 90, 95, 99 percent and `p_dup = share of frames with Nomic m >= 0.93` | `dedupeCos` | `dedupeCos_sig` = the `(1 - p_dup)` quantile of SigLIP `m`. Also report the overlap of the two duplicate sets (Jaccard) and the 40 largest disagreements as frame-id pairs for the owner to eyeball (the pairs stay on the Mac) |
| D2 | Same `m` with the 30 min window (`maxCos` of the novelty term), plus the distribution of `novelty = 1 - m` | Novelty linear term, `salientAt` interplay | Compare the Nomic and SigLIP quantile curves of `1 - m`; if SigLIP's spread is smaller, map with `novelty_sig = 0.3 * q_nomic(F_sig(1 - m))` (quantile mapping), otherwise keep the formula. Report how often "text + novelty >= 0.5" would fire in each space |
| D3 | Replay `SceneRules` (route and `shouldClose`, as `SceneIndexer` does: open cluster centroid = mean of members outside the drift streak) over each session for each model with the Nomic constants. Per frame joining an open cluster: `d = 1 - cos(centroid, frame)`. Report CDF of `d`, `p_drift = share with d > 0.25` (Nomic), clusters per hour, mean members per cluster, closes by reason | `driftCos`, `driftRun` | `driftCos_sig` = the `(1 - p_drift)` quantile of SigLIP `d`. Then replay with that value and report clusters per hour and close-reason mix next to Nomic's; adjust `driftCos` (not `driftRun`) until the cluster count per hour matches within 10 percent. Also compute the adjusted Rand index between the Nomic and SigLIP partitions of the same frames |
| D4 | For adjacent Moments (consecutive Moment pairs within one clock hour, neither with an activity change, last photo of the first vs first photo of the second): `c` and whether the perceptual-hash rule already cut. Report CDF of `c` over pairs the hash rule did NOT cut, and `p_cut = share with Nomic c < 0.75` | `SceneConfig.minCosine` | `minCosine_sig` = the `p_cut` quantile of SigLIP `c` over the same pairs; replay `SceneCutter` and report scenes per hour for both |
| D5 | For frame pairs within the 20 s before a dwell frame in the same session and with no motion in between: `c(dwell, extra)`; `p_keep = share with Nomic c >= 0.92` | `MultiFrameConfig.MIN_SIMILARITY_MILLI` | `sim_sig` = the `(1 - p_keep)` quantile of SigLIP `c` |
| D6 | Place references, need place LABELS: for each labelled place (pins and, where GPS is reliable, repeat visits more than 30 min apart), same-place pairs (a frame of one visit vs the reference built from another visit) and other-place pairs (reference of a place more than 1 km away). Three reference kinds as the app builds them: single photo (OWN), mean of at least 3 frames of the Scene (CENTROID, duplicate groups counted once), and the best-of-set aggregate. Per kind and model: CDFs of same and other, and the ROC (false-accept rate vs true-accept rate), top-1 correct, and the lead (top-1 minus top-2) distribution for correct and wrong decisions. The existing harness `MatchCalibrationRealDataTest` on the 26 Nov data is the template; the new run should use the larger set | `OWN_*`, `CENTROID_*` HIGH, FLOOR, MARGIN | HIGH_sig = the score at which the false-accept rate (other-place frames at or above it) equals Nomic's false-accept rate at 945 (OWN) or 967 (CENTROID); FLOOR_sig = the score below which the same share of same-place pairs falls as Nomic's falls below 846 or 879; MARGIN_sig = the lead at which the share of wrong top-1 decisions with at least that lead equals Nomic's at 20 milli. Report recall at HIGH for both models (the point of the migration is not to lose recall) |
| D7 | WEB: owner photos of places that also have a pack thumbnail (any seeded places the owner has visited with a usable photo); same-place and other-place cosines pack-thumbnail vs owner photo | `WEB_HIGH`, `WEB_MARGIN` | Same method as D6 if at least about 20 same-place pairs exist; otherwise set `WEB_HIGH_sig` equal to `OWN_HIGH_sig` and say so (as today) |
| D8 | Watch term: for each default watch text ("keys", "car", "parking sign", "receipt", "whiteboard", "document", "a person's face") and each of the 47 labelled photos plus the 574 photos that ran the detector spikes: the text-to-image cosine in each model (texts embedded as the app does: Nomic query prefix and cut to the image width; SigLIP lowercase, 64 tokens). Report, per text, the rate of frames above a grid of cuts (Nomic 0.05 to 0.30, SigLIP 0.05 to 0.20) and precision/recall against the kind labels where one applies | `watchCos` and the decision to keep the term | If Nomic fires on none, there is no Nomic operating point: choose `watchCos_sig` from labels (precision at least 0.8, expected near the 0.13 of `AskPhotoPolicy.IMAGE_MATCH_FLOOR`), or recommend removing the term |
| D9 | Joint check on the final constants: replay all of routing (dedupe, salience, drift, Scene cuts, Layer 1 on the labelled places) with the chosen SigLIP set and with Nomic; report counts of frames sent to the AI, near-dups, clusters, Scenes, and Layer 1 accept/medium/below | Sign-off | Within 10 percent on counts and no loss of Layer 1 recall at the Nomic false-accept rate |

Rules for the numbers: quantile mapping uses the SAME population for both models (the same frames, windows and pairs); report n for every distribution; keep the distributions as summary quantiles only (no per-photo file leaves the Mac); constants are checked in with a "calibrated on N frames, date" note and a `thresholdsVersion` per space so a log line says which set it used. Cosine scales differ per consumer, so there is NO single global rescale function: each constant gets its own mapping from its own distribution (a global map fitted on D1 would not transfer to D3 or D6).

Device numbers that are not Mac numbers are listed in section 8.

## 6. Risks and the phased task list

### 6.1 Risks

| # | Risk | Mitigation |
|---|---|---|
| R1 | Mixed Nomic/SigLIP comparison (equal width 768, finding 1), most likely in `SceneCutter` over an hour that straddles the switch, or a new site that reads vectors without a key | Space tag on `SceneMoment` and every compared pair, a test that scans for unkeyed loads, a width-equality pin test, `space_change` close for the open cluster |
| R2 | SigLIP at capture is slower or heavier than Nomic on the phone (UNVERIFIED): battery, heat, RAM against the Mac-measured 400 MB peak of the vision tower | Measure first (section 8); DUAL with the same `IMAGE_VECTORS` power rule; the live path stays optional (route without a vector when the phone is moderate or hot, as today) |
| R3 | A cold SigLIP vision session misses Layer 1's 3 s budget (vision unloads after 10 min idle, `VISION_IDLE_MS`) | Warm on a dwell frame, keep the stored-vector path (the live path already embeds at capture), keep the existing `timeout` skip |
| R4 | Thresholds wrong: Layer 1 accepts a wrong place (false accept) or Scenes over-split | Each constant by operating point, D9 sign-off, shadow lines in DUAL with the Nomic decision as the control, HIGH never below the SigLIP 98 percent-precision value of the 26 Nov report without the owner's say |
| R5 | `place_image` re-fetch of trimmed thumbnails uses the network and Wikimedia | Existing fetch worker rules (Wi-Fi only, `placeRefPhotos` flag, roaming gate); report the count first; the owner can accept "no WEB reference" for trimmed rows |
| R6 | Expired photos keep Nomic vectors that no migration can reach (finding 5) | Explicit cleanup rule and an owner decision (7); the cleanup button names the count |
| R7 | The SigLIP shadow and the production path open two SigLIP vision sessions | Route the shadow through the resolver's budgeted embedder; remove `SiglipHolder` once SigLIP is production |
| R8 | Text-engine swap coupling (`requireImageCoverage`) blocks or misbehaves when Nomic image vectors are no longer written | In SIGLIP the swap must not require Nomic image coverage; covered in task T12 |
| R9 | User-edited Nomic Developer thresholds applied to SigLIP | Per-space prefs namespace (4.3 item 6) |
| R10 | Confidence shown to the user changes meaning | Decision in section 7; until then keep the number but label it as a score, or hide it |
| R11 | Rebuilding Scenes of old hours in SigLIP is incomplete (expired members) | Old hours keep their stored cuts; rebuild uses the hash rule where vectors are missing (current behaviour for missing vectors) |
| R12 | Backfill and live paths race on the same photo | `INDEXER_OWNS` already separates them; the live write is `INSERT OR REPLACE` under the same key |
| R13 | The flag flips while a Place Guide attempt is in flight | Flag generation joins the attempt's `live()` fence (4.4) |

### 6.2 Phased task list (each task independently testable and shippable; size S = under 1 day, M = 1 to 2, L = 3 or more agent-days)

| Task | Phase | Content | Size | Ships alone? |
|---|---|---|---|---|
| T1 | A: guards | Space tag on `SceneMoment`/`SceneCutter` (compare only equal ids), pin test `STORED_DIMS == DIM`, source-rule test that vector loads go through keyed APIs | S-M | Yes (no behaviour change except the closed hole) |
| T2 | A | One resolver instance (extend `PhotoSearchSpaces` with `targetsForWrite` and the tri-state flag, default NOMIC), replace the 8 construction sites, source-rule test that bans direct `SpaceImageSpaces(` outside the holder | M | Yes (flag NOMIC = today) |
| T3 | B: writes | `putPhotoSpaceVectorsForLiveFrames` (fenced, batched); `SceneIndexer` writes SigLIP in DUAL and SIGLIP; `sceneActive` on the resolver; Forget/Delete-all tests through the real paths | M | Yes, developer-only DUAL |
| T4 | B | Reconcile `IndexMaintenance.nomicPhotoBackfill` and `PhotoSpaceIndexer` gating for DUAL and rollback; coverage counters per space on the Local models page | S | Yes |
| T5 | B (device) | Measure SigLIP vs Nomic vision latency, RAM and heat on the phone, cold and warm; one real-capture session in DUAL | S (device time) | Gate for T3 to ship beyond developer |
| T6 | C: calibration | Orchestrator runs D1 to D9 on the Mac and writes the numbers to the report | M | n/a (data) |
| T7 | C | Per-space tables: `SceneTuning`/`SceneConfig`/`MultiFrameConfig`/`PhotoMatchConfig` defaults per space, `thresholdsVersion`, per-space `pm.*` keys, clamp per space, log buckets for SigLIP's range | M | Yes (no effect until SIGLIP) |
| T8 | D: consumers | Scene layer on the resolver: `SceneIndexer` windows, `DaoSceneSource` via the resolver, `DescribeOnDemand`, `NudgeSeams`; tests per reader with missing vectors | M | Behind the flag |
| T9 | D | Place Guide Layer 1 on the resolver: `PhotoLayer`, `PinReferenceVectors` warm-up, `glanceOf`, `refFrames`, `webRefs`; flag generation in the `live()` fence; confidence display decision applied | M | Behind the flag |
| T10 | D | `place_image` re-embed with the SigLIP embedder and re-fetch of trimmed rows; `PlaceRefPhotos.embedder` on the resolver; counts line | M-L | Behind the flag |
| T11 | D | `SceneCentroidProducer` on the photo space (fence, spaces list), catch-up for live pins' Scenes, decision on the `sceneCentroids` default | M | Behind the flag |
| T12 | D | Text-space swap decoupled from Nomic image coverage in SIGLIP; `CanvasBackendImpl`, `ReferencePhotos`, `DumpReader`, `PhotoDimEval` labels | S-M | Yes |
| T13 | D | Watch term: drop, or persist watch vectors (decision) | S-M | Behind the flag |
| T14 | E: verify | DUAL shadow lines (counts and buckets only, no ids or scores) comparing Nomic and SigLIP decisions at routing and Layer 1; one owner session; report | M + device | Developer only |
| T15 | E | Local models row "Photo space for place and scene" (route-fed, no `LocalContext`), coverage lines, disabled reason when files are absent; settings and source-rule tests | S-M | Yes |
| T16 | F: cleanup | Safe cleanup button with the six checks of 4.7, covered-photo delete, orphan class (decision), Nomic centroid and `place_image` residue; tests for each refusal | M | After 14 days of SIGLIP soak |
| T17 | F | Research then build: text-only Nomic fingerprint transition and Nomic vision file removal (4.8) | L | Separate release |

Suggested release order: T1, T2 (invisible), T3 to T5 (developer), T6 and T7 (numbers), T8 to T13 (behind the flag), T14 and T15 (owner verifies), flip on the owner's phone, soak, T16, later T17.

## 7. Decisions the owner must take

1. **Watch-list term**: keep it (needs SigLIP text-tower vectors at capture, either by loading 620 MB or by persisting 20 small vectors) or remove it from routing. On Nomic it appears never to fire.
2. **Confidence shown on place cards** (`milli/10` percent and "photo match 0.94"): keep as a raw score, replace by a calibrated per-space mapping (needs D6), or stop showing a number for Layer 1.
3. **Scene centroid as a default**: `sceneCentroids` is a Developer flag, default OFF; on most phones there is nothing to migrate. Turn the centroid kind on by default once SigLIP thresholds exist, or leave it off.
4. **Orphan Nomic vectors of expired photos**: delete them in the final cleanup (they cannot be re-derived and nothing searches them), or keep them.
5. **Trimmed `place_image` rows**: allow the Wi-Fi re-fetch to rebuild their SigLIP vectors, or accept "no WEB reference" for them.
6. **SigLIP files required for place and scene**: all three (one switch, 380 MB) or vision only (94.6 MB).
7. **Retiring the Nomic vision file** (about 97 MB): only after the cleanup, as its own release (4.8).

## 8. Numbers needed from the Mac and from the phone

Mac (orchestrator, private data, summary quantiles only, with n): D1 to D9 of section 5, in this order of priority: D1 (dedupe), D3 (drift and cluster counts), D4 (scene cut), D6 (Layer 1: needs place labels; reuse the 26 Nov harness on the larger set), D5 (multi-frame similarity), D2 (novelty), D8 (watch), D7 (WEB, if data exists), D9 (joint replay). Plus: the share of the 4,259 photos for which each model has a vector (to confirm the sets are identical), and the count of photos per session and per hour (to size the clusters-per-hour comparison).

Phone (small, one session): vision-tower latency per image for SigLIP and Nomic (cold start, warm, batch 1 and 8), peak resident memory of each, heat over a 10-minute capture in DUAL; number of `place_image` rows with and without a thumbnail; number of Nomic `scene_centroid` rows (if any); number of photos with a Nomic vector and no `frame` row (expired); library size (stored photos) and the SigLIP coverage line.

## 9. Not verified in this phase

Nothing was run: no Gradle task, no test, no phone, no Mac data. The reading above may miss a call site that builds a space by a path other than the greps used (`frameVectorDao`, `imageVectorSpace`, `ImageSpaceTarget`, `SpaceImageSpaces`, `activeSpaceId`, `imageVectorsFor`, `frame_vector`, `scene_centroid`, `place_image`, `embedImage`). The claim that no SigLIP `scene_centroid` row can be written today (finding 6) is from reading `SceneCentroidProducer` and `SpaceImageSpaces`, not from a test. The 26 Nov numbers are quoted from the repository's own report and carry its sample-size and label-noise caveats.
