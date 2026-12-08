package com.example.litertsm8850.litert

/**
 * Pure AUTO/explicit backend cascade. Extracted for unit tests without Android/LiteRT.
 * Labels match EngineLifecycleController wire names (NPU/GPU/CPU).
 */
object BackendOrder {
    enum class Option { AUTO, NPU, GPU, CPU }

    fun parse(requested: String?): Option {
        val raw = requested?.trim()?.uppercase().orEmpty()
        return when (raw) {
            "NPU" -> Option.NPU
            "GPU" -> Option.GPU
            "CPU" -> Option.CPU
            "AUTO", "" -> Option.AUTO
            else -> Option.AUTO
        }
    }

    /** Returns ordered backend labels for the given option and model path/filename. */
    fun labels(option: Option, modelPath: String): List<String> {
        val isSm8850 = modelPath.substringAfterLast('/').contains("sm8850", ignoreCase = true)
        return when (option) {
            Option.NPU -> listOf("NPU", "GPU", "CPU")
            Option.GPU -> listOf("GPU", "CPU")
            Option.CPU -> listOf("CPU")
            Option.AUTO -> if (isSm8850) listOf("NPU", "GPU", "CPU") else listOf("GPU", "CPU")
        }
    }

    fun isSm8850Model(modelPath: String): Boolean =
        modelPath.substringAfterLast('/').contains("sm8850", ignoreCase = true)
}
