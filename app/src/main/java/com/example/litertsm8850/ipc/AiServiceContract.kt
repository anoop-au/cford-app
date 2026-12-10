package com.example.litertsm8850.ipc

/**
 * Messenger IPC contract between MainActivity (default process) and
 * LiteRtInferenceService (:ai process). Alias [IpcKeys] kept for call-site clarity.
 */
object AiServiceContract {
    const val MSG_REGISTER_CLIENT = 1
    const val MSG_UNREGISTER_CLIENT = 2
    const val MSG_LOAD_MODEL = 3
    const val MSG_RESET_KV = 4
    const val MSG_STOP_AND_PURGE = 5
    const val MSG_PROMPT = 6
    const val MSG_RUN_STRESS_TEST = 7
    const val MSG_CANCEL = 8
    const val MSG_MODEL_STATE = 9
    const val MSG_REQUEST_TELEMETRY = 10
    /** M1 — SM8850 userspace library / ISA probe (runs in :ai). */
    const val MSG_RUN_HW_PROBE = 11
    /** M2 — native int8 GEMV kernel bench (runs in :ai). */
    const val MSG_RUN_KERNEL_BENCH = 12

    const val MSG_STATUS = 100
    const val MSG_ERROR = 101
    const val MSG_TELEMETRY = 103

    const val KEY_MODEL_PATH = "model_path"
    const val KEY_BACKEND = "backend"
    /** Engine wire: LITERT (default) or JACKFRUIT_C. */
    const val KEY_ENGINE = "engine"
    const val KEY_PROMPT = "prompt"
    /** Absolute path to a cached image file for multimodal prompts (FastVLM). */
    const val KEY_IMAGE_PATH = "image_path"
    const val KEY_STRESS_TURNS = "stress_turns"
    const val KEY_STRESS_KEEP_KV = "stress_keep_kv"
    const val KEY_STRESS_FINAL = "stress_final"
    const val KEY_STRESS_TURN = "stress_turn"
    const val KEY_STRESS_TOTAL = "stress_total"
    const val KEY_STATUS = "status"
    const val KEY_ERROR = "error"
    const val KEY_STREAM_TEXT = "stream_text"
    const val KEY_STREAM_FINAL = "stream_final"
    const val KEY_TELEMETRY_JSON = "telemetry_json"
    const val KEY_COLD_LOAD_MS = "cold_load_ms"
    const val KEY_TTFT_MS = "ttft_ms"
    const val KEY_ELAPSED_MS = "elapsed_ms"
    const val KEY_DECODE_MS = "decode_ms"
    const val KEY_DECODE_CHUNKS = "decode_chunks"
    /** Float decode tokens/sec measured from first→last token. */
    const val KEY_DECODE_TOKS_PER_SEC = "decode_tps"
    /** Float prefill tokens/sec = prompt_tokens / ttft_s. */
    const val KEY_PREFILL_TOKS_PER_SEC = "prefill_tps"
    const val KEY_PROMPT_TOKENS = "prompt_tokens"
    const val KEY_GENERATED_TOKENS = "generated_tokens"
    const val KEY_BACKEND_RESOLVED = "backend_resolved"
    const val KEY_KV_TOKENS = "kv_tokens"
    const val KEY_MAX_TOKENS = "max_tokens"
    const val KEY_VM_RSS_MB = "vm_rss_mb"
    const val KEY_NATIVE_HEAP_MB = "native_heap_mb"
    const val KEY_THERMAL_STATUS = "thermal_status"
    const val KEY_BATTERY_TEMP_C = "battery_temp_c"
    const val KEY_BATTERY_TEMP_C_BEFORE = "battery_temp_c_before"
    const val KEY_BATTERY_TEMP_C_AFTER = "battery_temp_c_after"
    /** true when thermalStatus >= THERMAL_STATUS_MODERATE. */
    const val KEY_THROTTLED = "throttled"
    const val KEY_PEAK_VM_RSS_MB = "peak_vm_rss_mb"
    const val KEY_PEAK_NATIVE_HEAP_MB = "peak_native_heap_mb"
    /** JSON payload from M1/M2 native probes. */
    const val KEY_PROBE_JSON = "probe_json"
    const val KEY_KERNEL_ROWS = "kernel_rows"
    const val KEY_KERNEL_COLS = "kernel_cols"
    const val KEY_KERNEL_REPS = "kernel_reps"
    const val KEY_KERNEL_WARMUP = "kernel_warmup"
}

/** Convenience alias matching brief naming. */
typealias IpcKeys = AiServiceContract
