package app.simple.felicity.shared.models

data class ParsedBand(
        var gain: Float,
        var q: Float,
        var frequencyHz: Float,
        var color: Int = 0,
        var type: Int = 0
)
