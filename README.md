# LiteRT-LM SM8850 Stress Test Demo

Minimal Jetpack Compose demo showcasing LiteRT-LM inference on Samsung Galaxy Z Fold 8 Ultra (SM8850) with backend isolation and zero-leak teardown.

## Highlights
- Manifest linker hook for Qualcomm Hexagon V81 (`libcdsprpc.so`) and large heap flag.
- Foreground service in isolated `:ai` process hosting LiteRT engine.
- Automatic backend selection with NPU → GPU → CPU fallback.
- Single-flight dispatcher + KV cache guard and manual reset.
- Model manager with presets and streaming telemetry (VmRSS, native heap, KV tokens, cold load, TTFT, decode rate).
- `[Stop & Purge RAM]` kills the `:ai` process to reclaim GPU/NPU memory.

## Qualcomm QAIRT Dependencies for NPU
Place the following shared libraries in `app/src/main/jniLibs/arm64-v8a/` to enable `Backend.NPU`:
- `libLiteRtDispatch_Qualcomm.so`
- `libQnnHtp.so`
- `libQnnHtpV81Stub.so`
- `libQnnHtpV81Skel.so`
- `libQnnSystem.so`

Without these files the demo automatically falls back to GPU and then CPU. GPU backend benefits from cached OpenCL artifacts in `cacheDir`.

## Building
```bash
./gradlew assembleDebug
```
