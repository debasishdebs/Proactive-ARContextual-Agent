# Ask embedding calibration on the owner's photos (Mac replay, 13 Dec 2026)

Private scripts and photos stay in the owner's `PCA-experiments` folder (not in this repo). This page records what was measured so the Ask design follows data.

## Setup
- 4,259 photos: 4,212 moments (9 to 12 Dec) and 47 photos the owner marked. The 47 were labelled by eye with the ten moment kinds. 574 photos (the 47 plus every 8th moment) also ran the detector spikes.
- Embeddings are computed with the same ONNX files and recipes the phone uses: Nomic vision v1.5 / text v1.5 (256 dims) and SigLIP 2 base p16-224 (768 dims). Preprocessing matches the phone's golden pixels to 0.001; vectors agree with the full-precision reference at 0.92 to 0.97 cosine (quantisation).
- Ask is replayed as: time window, recall gate, trim and rank, marks first, top 3. 8 questions with known answers (parking, desk number, flat number, food, market, scenery), each with its window.

## Findings
1. **Nomic text-to-image does not separate relevant photos on this data.** Relevant photos: mean cosine 0.004. Everything else in the same windows: mean 0.009, 99th percentile 0.107, max 0.111. The provisional floor in `AskPhotoPolicy.MIN_SCORE` (0.22) is never reached, so any floor-based use of the image gate with Nomic never fires.
2. **SigLIP 2 separates them.** Relevant: mean 0.105. Others: mean 0.076, 99th percentile 0.121. A floor of 0.13 keeps 5 of 15 relevant photos and 0 of 242 others. Image-only search with a visual rewrite of the question finds an expected photo in the top 3 for 6 of 8 questions (Nomic: 4 of 8; raw questions: 4 and 3).
3. **Raw cosines are on different scales per embedder (about 0.05 to 0.15 here)**, so constant bonuses such as the keyword bonus 0.30 and image bonus 0.25 swamp the embedding score. Ranking by the **percentile of the image score inside the window** plus a tag bonus is scale-free: marks first, expected photo in the top 3 for 8 of 8 questions with both embedders. Without mark priority (a fairer test, since every expected answer is itself a mark): SigLIP 2 5 of 8 (6 of 8 with a visual rewrite), Nomic 4 of 8.
4. **Tags and OCR alone match 0 of 8 questions.** "Flat number" never meets the OCR text of a door plate because nothing says which number is the flat number. The owner's own labelled numbers (My details) are the missing link.
5. **Moment kind, 47 labelled photos:** zero-shot with kind prompts is weak for both embedders (38 %). Learning from the owner's labels (leave-one-out nearest centroid, 47 photos, one to sixteen per kind) reaches 68 % (Nomic) and 62 % (SigLIP 2). More labels are the lever.
6. **Detector spikes on the 47 marks (by-eye ground truth, approximate):** vehicles 8 of 9 found with 2 extras (train engines read as cars); people recall 7 of 7 (many "extras" are hands and distant pedestrians); one face, found. OCR read the flat number in 4 of 4 photos and the desk number in 3 of 3; about a third of photos without text of interest give noise reads.
7. **COCO val2017 sample (300 images):** vehicles precision 0.98, recall 0.89; person precision 0.87, recall 0.98; person count exact in 60 % of images with one to six people. Vehicle recall on the owner's photos matches (0.89).

## Consequences for the app
- Replace additive constants on raw scores by scale-free ranking in `AskRerank` (percentile of the image score per window); drop the absolute floor from the recall gate; keep a per-embedder floor only for the window-relevance decision once the embedder is chosen.
- Use SigLIP 2 for text-to-image photo recall (the phone ships it); keep Nomic text for the caption and memory text embedding. Needs the owner's decision because SigLIP 2 costs about 380 MB while loaded.
- Add a visual-rewrite step for the question before the image search (rules or the answer model).
- Feed the owner's labelled numbers and kinds into the tags so "flat number" and "parking" resolve.

## Limits
8 questions and 15 positives: direction, not proof. Marks-first is favoured because every expected answer is a mark. No captions existed on the Mac, so the text-embedding half of hybrid retrieval was not replayed. Face detection has a single positive.
