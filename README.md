# LiteRT-LM SM8850 / Bigger Jackfruit dual-engine testbed

Jetpack Compose demo for on-device LLM work on Samsung Galaxy Z Fold 8 (Snapdragon SM8850).

## Engines
- **LiteRT-LM** (`litertlm-android:0.20.0`) — baseline / fallback. Full load, stream, stress, backend matrix, purge loop unchanged.
- **Jackfruit C** — native C11/C17 + JNI inside the `:ai` process. M1 hardware probe + M2 int8 GEMV kernel proof. Full model decode is **not** wired yet (prove placement first).

## Process isolation
`LiteRtInferenceService` runs in `android:process=":ai"`. All LiteRT and Jackfruit native work (dlopen, model alloc, kernels) stays there. `[Stop & Purge RAM]` kills `:ai` so Adreno/Hexagon mappings drop.

## Engine selection
Settings → **Inference engine**: `LiteRT-LM` or `Jackfruit C`. Wire value `KEY_ENGINE` = `LITERT` | `JACKFRUIT_C` on `MSG_LOAD_MODEL`.

## M1 — Hardware probe
Bench tab → **M1 HW probe** → `MSG_RUN_HW_PROBE` → `hw_probe.c` via JNI:
- `dlopen` of `libcdsprpc.so`, `libQnnHtp.so`, `libQnnHtpV81Stub.so`, `libQnnSystem.so`, `libOpenCL.so`, …
- CPU ISA via `getauxval(AT_HWCAP/2)` (NEON, dotprod, i8mm, fp16, SVE/SME)
- JSON returned over Messenger IPC (availability ≠ NPU execution proof)

## M2 — Kernel bench
Bench tab → **M2 kernel** → `MSG_RUN_KERNEL_BENCH` → `kernel_bench.c`:
- int8 GEMV vs scalar reference (`max_abs_err` / RMSE)
- latency, effective GOPS/bandwidth, VmRSS delta, battery/thermal before·after

## Benchmark parity
- Prefill tok/s = `prompt_tokens / ttft_s`; decode tok/s separate
- Battery temp before/after, thermal status, `throttled` (≥ MODERATE)
- CSV export + JSONL under `filesDir/benchmarks/bench-YYYYMMDD.jsonl`
- `ModelRepository.installedModels()` surfaces `.litertlm`, `.gguf`, `.bin`, `.ctx`, `.raw`

## Qualcomm QAIRT (LiteRT NPU only)
Place under `app/src/main/jniLibs/arm64-v8a/` for `Backend.NPU`:
- `libLiteRtDispatch_Qualcomm.so`
- `libQnnHtp.so`
- `libQnnHtpV81Stub.so`
- `libQnnHtpV81Skel.so`
- `libQnnSystem.so`

Without these files LiteRT falls back to GPU then CPU. Jackfruit never claims NPU without verified probe/placement.

## Native build
NDK CMake (`app/src/main/cpp/`, arm64-v8a, `-O3`) produces `libjackfruit.so`.

## Building
```bash
./gradlew test
./gradlew assembleDebug
# or
/root/bin/build-apk.sh /root/cford-app
```
