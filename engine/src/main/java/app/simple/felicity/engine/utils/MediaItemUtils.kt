package app.simple.felicity.engine.utils

import android.net.Uri
import androidx.media3.common.MediaItem
import java.net.URLDecoder

object MediaItemUtils {

    /**
     * Extracts a displayable title from a [MediaItem].
     * Priority: Title > Path/Filename from URI > Media ID > "Unknown"
     */
    fun MediaItem?.getProperMediaTitle(): String {
        if (this == null) return "Unknown"

        // Try Title from MediaMetadata
        val title = this.mediaMetadata.title?.toString()
        if (!title.isNullOrBlank()) {
            return title
        }

        // Try Path / Stripped URI (filename)
        val uri: Uri? = this.localConfiguration?.uri ?: this.requestMetadata.mediaUri
        if (uri != null) {
            val path = uri.path
            if (!path.isNullOrBlank()) {
                val fileName = path.substringAfterLast('/')
                if (fileName.isNotBlank()) {
                    return fileName
                }
            }

            val uriString = uri.toString()
            val uriFileName = uriString.substringAfterLast('/')
            if (uriFileName.isNotBlank()) {
                return try {
                    URLDecoder.decode(uriFileName, "UTF-8")
                } catch (e: Exception) {
                    uriFileName
                }
            }
        }

        // Try Media ID
        if (this.mediaId.isNotBlank()) {
            return this.mediaId
        }

        return "Unknown"
    }
}
