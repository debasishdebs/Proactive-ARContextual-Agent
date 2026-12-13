# Offline VLM spike built (2026-11-26)

What: a standalone Android app that runs SmolVLM2-500M offline through llama.cpp + mtmd and reports speed. Built, not installed.
Where: `~/Desktop/rokid/offline-vlm-spike/` (own Gradle project, package `com.example.vlmspike`, outside this repo). README there has build, push, install and run steps.
APK: `~/Desktop/rokid/offline-vlm-spike/vlm-spike-debug.apk` (7.7 MB, arm64-v8a only, debug-signed).
Model: SmolVLM2-500M-Video-Instruct Q8_0 (436,808,704 bytes) + mmproj Q8_0 (108,785,184 bytes), from ggml-org; only Q8_0 and f16 exist for 500M.
Native build: llama.cpp b11618 @ 4dd6dd4b, -O3, -march=armv8.2-a+dotprod+i8mm (sdot and smmla present in the .so). mtmd API at this pin returns a wrapper struct from mtmd_helper_bitmap_init_from_buf and has mtmd_input_text.text_len, so the owner's sample code was adapted (the spike passes raw RGB through mtmd_bitmap_init instead).
Install needs the owner's "go": `adb install -r`, then `push-models.sh`.

Results template (fill after the device run):
| photo | threads | load ms | encode ms | prompt tok/s | decode tok/s | TTFT ms | total ms | peak RSS MB |
|---|---|---|---|---|---|---|---|---|
| test1 | 2 / 4 / 6 | | | | | | | |

## Results on the owner's phone (Galaxy S25, SM8750, 26 Nov 2026 ~01:00)
Build: SmolVLM2-500M Q8_0 + mmproj Q8_0, llama.cpp mtmd, -march=armv8.2-a+dotprod+i8mm (DOTPROD and MATMUL_INT8 confirmed active), image longest side 768 px (128 image tokens), greedy, 128 token cap, prompt "Describe this image in one sentence.", 3 bundled images, 5 runs each. PCA was running in the background on the same phone.
First cold run, 4 threads: load 570 ms, image encode 2.46 s, prompt eval 705 tok/s, decode 95 tok/s, first token 2.7 s, total 4.0 s, peak RSS 1.2 GB.
5x runs, median total latency: 2 threads 10.4-10.6 s; 4 threads 8.7-8.9 s; 6 threads 6.9-7.8 s. Image encode dominates: median 8.1-8.2 s (2 thr), 6.0-6.5 s (4 thr), 4.6-4.8 s (6 thr). Decode 50-68 tok/s. Peak RSS about 1.2 GB at every thread count.
Thermal: battery temperature rose from 39.7 to 44.0 C over the three runs; later runs are slower than the first cold run (throttling and background load). Occasional outliers (one 45 s run at 4 threads).
Not yet measured: place photos, a short yes/no compare prompt (decode would be about 1 s), smaller image size (the encode cost scales with image tokens), baseline build without i8mm, quality of answers on place photos.
Gotchas found: files pushed with adb push as the shell user are invisible to the app under scoped storage; create the models dir and files as the app user with `run-as com.example.vlmspike sh -c 'cat > path' < file`.
