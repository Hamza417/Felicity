package app.simple.felicity.repository.models

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
        tableName = "play_history",
        indices = [
            Index(value = ["audioHash"]),
            Index(value = ["timestamp"])
        ]
)
data class PlayHistory(
        @PrimaryKey(autoGenerate = true)
        val id: Long = 0L,
        val audioHash: Long,
        val timestamp: Long,
        val durationMs: Long,
        val completed: Boolean
)
