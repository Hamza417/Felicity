package app.simple.felicity.engine.model

data class PipelineScore(val total: Int, val items: List<ScoreItem>)

data class ScoreItem(val delta: Int, val reason: String)

enum class OutputDeviceType {
    USB, WIRED_HEADSET, BLUETOOTH, SPEAKER, OTHER
}
