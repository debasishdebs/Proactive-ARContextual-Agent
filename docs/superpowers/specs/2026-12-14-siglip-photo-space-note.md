# SigLIP 2 as the photo-search space (v1.9): design note

Owner decision (13 Dec): HYBRID. SigLIP 2 for the PHOTO channel (photo vectors and the question's image search); Nomic text stays for MEMORY TEXT. Nomic's image tower is retired from photo search once SigLIP 2 is active.

## How spaces work today
- `embedding_space` rows are TEXT spaces (one ACTIVE, at most one BUILDING). A text space whose embedder has IMAGE also holds its photo vectors in `frame_vector (frameId, spaceId = the row id)`.
- `SpaceImageSpaces` turns the ACTIVE/BUILDING rows into `ImageSpaceTarget`s; `PhotoRecall` scans only the ACTIVE target and encodes the question with that target's text tower; `RagCore.photosWindowedFrom` / `photosByVectorFrom`, the photo search screen, the nudge and Ask debug all go through `PhotoRecall.forApp`.
- The Nomic photo vectors are written by the scene indexer (routing) and by `IndexMaintenance.fillImages` (backfill, resumable by the DB query "stored photos with no vector in this space").

## What changes
- SigLIP vectors live in the same `frame_vector` table under their own space id (`SigLipBundle.PHOTO_SPACE_ID`, the fingerprint) with NO `embedding_space` row: it is a photo space, never a text space, never `current()`. Forget (by frame id) and Delete all (whole table) remove them with no new code; tested through the real paths.
- `PhotoSearchModel` (prefs `photo_search_model`, backup-excluded): NOMIC or SIGLIP2. SIGLIP2 is the default only when the three files are present, size-checked and sha256-verified (a stamp per file, hashed off the Ask path); otherwise NOMIC and nothing changes.
- `PhotoSearchSpaces` decorates `ImageSpaces` for READS: with SigLIP active the one target is SigLIP (question encoded by `embedText`, only that space scanned); else the old targets. Writes keep the old targets.
- `PhotoSpaceIndexer` + `PhotoSpaceWorker`: background embedding of photos with no SigLIP vector, newest first (new photos, then the old library), DB-derived cursor, bulk gate per batch (charging/battery, thermal, power save), woken by every index wake. `IndexMaintenance` stops the ACTIVE Nomic photo backfill while SigLIP is active.
- Floor: `AskPhotoPolicy.imageFloor(siglipActive)`: 0.13 for SigLIP, null (never relevant by image) for Nomic; `RagCore.imageRelevant(hits, floor)`.
- Memory: both towers are heavy `BudgetedModel`s (vision 400 MB, text 620 MB) leased per native call; the text tower is created at the first question and released right after it; the Nomic text session is freed (`OnnxTextEngine.trim`) inside the lease before it loads.
- The old Nomic photo vectors are not freed (last section).

## Old Nomic photo vectors are kept on purpose
Nothing frees them. Place Guide reads them for the user's pinned reference photos (old frames), scene centroids and `DescribeOnDemand`/`SceneBuilder` need member vectors, and a switch back to Nomic needs them. A cleanup would need a design that excludes pinned reference frames and scene members, and it would save only about 70 MB.

## Eligibility and integrity notes
- One eligibility rule for the photo space: a stored photo WITH a `frame_meta` row (the recall scans join it, so a legacy import without one could never be returned). The work list, the "N of M" count, the write and the recall agree; a legacy photo without metadata is neither embedded nor counted.
- Switching to Nomic retires the SigLIP embedder through the model budget: a tower in use is unloaded when its lease ends, never under a running batch, and new work throws.
- The verified-file stamp is size plus modified time. Replacing a verified file by one of the same length and the same modified time needs app-level access to the private models folder and is out of scope (no partial hash: it would cost file reads on the Ask path).
