package app.simple.felicity.repository.database.instances

import androidx.room.TypeConverter

class Converters {
    @TypeConverter
    fun fromTimestampList(value: List<Long>?): String {
        return value?.joinToString(",") ?: ""
    }

    @TypeConverter
    fun toTimestampList(value: String?): List<Long> {
        if (value.isNullOrEmpty()) return emptyList()
        return value.split(",").mapNotNull { it.toLongOrNull() }
    }
}
