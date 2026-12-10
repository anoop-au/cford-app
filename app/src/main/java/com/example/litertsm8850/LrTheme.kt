package com.example.litertsm8850

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Design tokens from redesigned mockup (index.css). */
object Lr {
    val Bg = Color(0xFF0A0F14)
    val BgDeep = Color(0xFF05080C)
    val Surface = Color(0xFF141C24)
    val Surface2 = Color(0xFF1A2530)
    val Line = Color(0xFF243242)
    val Text = Color(0xFFF2F6F8)
    val Muted = Color(0xFF8FA3B2)
    val Faint = Color(0xFF64798A)
    val Teal = Color(0xFF2DD4BF)
    val TealDark = Color(0xFF06231F)
    val Green = Color(0xFF22C55E)
    val GreenBg = Color(0xFF12291B)
    val Amber = Color(0xFFF59E0B)
    val AmberBg = Color(0xFF2A2210)
    val Danger = Color(0xFFE58A8A)
    val CardRadius = 16.dp
}

enum class AppTab(val label: String) { Chat("Chat"), Bench("Bench"), Models("Models") }
enum class UiBackend(val wire: String) { AUTO("AUTO"), GPU("GPU"), CPU("CPU"), NPU("NPU") }
/** Dual-engine selector — wire values match EngineKind / KEY_ENGINE. */
enum class UiEngine(val wire: String, val label: String) {
    LITERT("LITERT", "LiteRT-LM"),
    JACKFRUIT_C("JACKFRUIT_C", "Jackfruit C")
}
enum class MsgRole { User, Assistant }
data class ChatMsg(val id: Long, val role: MsgRole, val text: String, val meta: String? = null)
data class BenchHistory(
    val run: String,
    val whenLabel: String,
    val speed: String,
    val ttft: String,
    val note: String,
    val engine: String = "",
    val backend: String = "",
    val prefillTps: Float = 0f,
    val decodeTps: Float = 0f,
    val promptTokens: Int = 0,
    val generatedTokens: Int = 0,
    val batteryBeforeC: Float = -1f,
    val batteryAfterC: Float = -1f,
    val throttled: Boolean = false
)
enum class ModelMode { Loaded, Downloading, Ready, Needs }
