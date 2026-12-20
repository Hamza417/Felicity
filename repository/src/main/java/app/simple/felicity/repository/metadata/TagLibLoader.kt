package app.simple.felicity.repository.metadata

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import android.webkit.MimeTypeMap
import app.simple.felicity.core.utils.StringUtils.normalizeForSearch
import app.simple.felicity.repository.constants.FileConstants.getAudioMimeType
import app.simple.felicity.repository.models.Audio

/**
 * The native bridge object that loads the TagLib JNI shared library and
 * exposes its single entry point to Kotlin.
 *
 * The actual heavy lifting (C++ TagLib calls, fd duplication, tag extraction)
 * all lives in taglib_jni.cpp. This Kotlin object is just the thin glue that
 * loads the .so and declares the external function.
 *
 * @author Hamza417
 */
object TagLibBridge {

    init {
        System.loadLibrary("taglib_jni")
    }

    /**
     * Asks TagLib to read the audio file pointed to by [fd] and return all
     * available metadata as a [TagLibMetadata] object.
     *
     * The fd is duplicated inside the native code (via `dup()`), so the caller
     * can close their file descriptor independently of what TagLib does with it.
     *
     * @param fd A readable POSIX file descriptor pointing at an audio file.
     * @return A populated [TagLibMetadata], or null if the format is unsupported
     *         or the file is unreadable.
     */
    external fun nativeLoadFromFd(fd: Int): TagLibMetadata?

    /**
     * Asks TagLib to write the provided tag fields into the audio file pointed
     * to by [fd]. The descriptor must be open for both reading and writing — use
     * `ContentResolver.openFileDescriptor(uri, "rw")` for SAF URIs or
     * `ParcelFileDescriptor.open(file, MODE_READ_WRITE)` for plain files.
     *
     * Fields that are passed as null are left untouched in the file.
     * Passing an empty string will erase that field from the tag entirely.
     *
     * @return `true` if the tags were saved successfully, `false` otherwise.
     */
    /**
     * Asks TagLib to pull the embedded lyrics text out of the audio file
     * pointed to by [fd]. This covers USLT frames (MP3), the ©lyr atom (M4A),
     * LYRICS Vorbis comments (FLAC/OGG), and any other format TagLib
     * recognizes — all in one call, no JAudioTagger required.
     *
     * @param fd A readable POSIX file descriptor pointing at an audio file.
     * @return The embedded lyrics string, or null if none were found.
     */
    external fun nativeExtractLyricsFromFd(fd: Int): String?

    external fun nativeSaveToFd(
            fd: Int,
            title: String?,
            artist: String?,
            album: String?,
            albumArtist: String?,
            year: String?,
            trackNumber: String?,
            numTracks: String?,
            discNumber: String?,
            genre: String?,
            composer: String?,
            lyricist: String?,
            compilation: String?,
            comment: String?,
            lyrics: String?,
            replayGainTrackGain: String?,
            replayGainTrackPeak: String?,
            replayGainAlbumGain: String?,
            replayGainAlbumPeak: String?
    ): Boolean

    /**
     * Embeds raw image bytes into the audio file as front cover art.
     *
     * Uses TagLib 2.x's complex properties API under the hood, so it works
     * for MP3 (ID3v2 APIC), M4A (covr atom), FLAC/OGG (METADATA_BLOCK_PICTURE),
     * and every other format TagLib knows about — all from this one call.
     *
     * The fd must be open for both reading and writing.
     *
     * @param fd          Read/write POSIX file descriptor of the audio file.
     * @param artworkData Raw bytes of the image to embed (JPEG or PNG).
     * @param mimeType    MIME type of the image, e.g. "image/jpeg".
     * @return `true` if the artwork was saved, `false` otherwise.
     */
    external fun nativeSaveArtworkToFd(fd: Int, artworkData: ByteArray, mimeType: String): Boolean

    /**
     * Reads the embedded cover art from an audio file and returns the raw image
     * bytes. This is particularly useful for WAV files, which MediaMetadataRetriever
     * sometimes fails to handle correctly.
     *
     * @param fd A readable POSIX file descriptor pointing at an audio file.
     * @return The raw image bytes of the embedded cover, or null if none was found.
     */
    external fun nativeExtractArtworkFromFd(fd: Int): ByteArray?
}

/**
 * The Kotlin-side metadata loader that replaces JAudioTagger.
 *
 * Supports both regular File paths (for internal storage) and SAF content
 * URIs (for folders the user picked via the system folder picker). Both paths
 * end up at the same place: an open file descriptor passed to TagLib via JNI.
 *
 * @author Hamza417
 */
object TagLibLoader {

    private const val TAG = "TagLibLoader"

    /**
     * Reads metadata from a local [File] on disk.
     *
     * Opens a [FileInputStream] to get a raw fd, passes it to TagLib via JNI,
     * and converts the result into a fully populated [Audio] model.
     *
     * @param file The audio file to read.
     * @return A populated [Audio], or null if TagLib couldn't read the file.
     */
    fun loadFromFile(file: java.io.File): Audio? {
        return try {
            // ParcelFileDescriptor.open() gives us a raw int fd directly,
            // whereas FileInputStream.fd is a FileDescriptor *object* — not an int.
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                // MimeTypeMap has no entry for audiobook containers like ".m4b", so we
                // fall back to our own suffix table before giving up and passing null.
                val mimeType = MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(file.extension.lowercase())
                    ?: file.getAudioMimeType()
                TagLibBridge.nativeLoadFromFd(pfd.fd)
                    ?.toAudio(
                            name = file.name,
                            path = file.absolutePath,
                            size = file.length(),
                            dateModified = file.lastModified(),
                            mimeType = mimeType
                    )
            }
        } catch (e: Exception) {
            Log.e(TAG, "TagLib failed for file: ${file.name}", e)
            null
        }
    }

    /**
     * Reads metadata from a SAF content URI.
     *
     * Opens the URI as a [android.os.ParcelFileDescriptor] through the
     * ContentResolver, grabs its raw int fd, and passes it to TagLib via JNI.
     * The size and last-modified values must come from the [DocumentFile] that
     * supplied the URI, since a bare Uri has no built-in way to report them.
     *
     * @param context      Android context for ContentResolver access.
     * @param uri          The content:// URI of the audio file.
     * @param fileSize     File size in bytes (from DocumentFile.length()).
     * @param lastModified Timestamp in ms (from DocumentFile.lastModified()).
     * @return A populated [Audio], or null if TagLib couldn't read the URI.
     */
    fun loadFromUri(context: Context, uri: Uri, fileSize: Long, lastModified: Long): Audio? {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                // The content resolver already knows the MIME type for the URI — no
                // need to guess from the extension here. Some providers still hand out
                // the generic octet-stream for extensions they don't know (m4b, for
                // example), so a name-based fallback keeps the type meaningful.
                val mimeType = context.contentResolver.getType(uri)
                    ?.takeUnless { it.isBlank() || it.equals("application/octet-stream", ignoreCase = true) }
                    ?: (uri.lastPathSegment ?: "").getAudioMimeType()
                TagLibBridge.nativeLoadFromFd(pfd.fd)
                    ?.toAudio(
                            name = uri.lastPathSegment ?: uri.toString(),
                            path = uri.toString(),
                            size = fileSize,
                            dateModified = lastModified,
                            mimeType = mimeType
                    )
            }
        } catch (e: Exception) {
            Log.e(TAG, "TagLib failed for URI: $uri", e)
            null
        }
    }

    /**
     * Converts a raw [TagLibMetadata] bag-of-fields into the full [Audio]
     * database model, filling in the file-system fields (name, path, size,
     * date) that TagLib doesn't know about.
     */
    private fun TagLibMetadata.toAudio(
            name: String,
            path: String,
            size: Long,
            dateModified: Long,
            mimeType: String?
    ): Audio {
        val audio = Audio()
        audio.name = name
        audio.uri = path
        audio.title = title
        audio.titleNormalized = title?.normalizeForSearch()
        audio.artist = artist
        audio.artistNormalized = artist?.normalizeForSearch()
        audio.album = album
        audio.albumNormalized = album?.normalizeForSearch()
        audio.genre = genre
        audio.genreNormalized = genre?.normalizeForSearch()
        audio.year = year
        audio.composer = composer
        audio.composerNormalized = composer?.normalizeForSearch()
        audio.albumArtist = albumArtist
        audio.writer = lyricist
        audio.compilation = compilation
        audio.date = year        // mirror year into the date field for display purposes
        audio.discNumber = discNumber
        audio.trackNumber = trackNumber
        audio.numTracks = numTracks
        audio.duration = duration
        audio.bitrate = bitrate
        audio.sampleRate = sampleRate
        audio.bitPerSample = bitsPerSample
        audio.size = size
        audio.dateModified = dateModified
        audio.dateAdded = System.currentTimeMillis()
        audio.mimeType = mimeType
        audio.replayGainTrackGain = replayGainTrackGain
        audio.replayGainTrackPeak = replayGainTrackPeak
        audio.replayGainAlbumGain = replayGainAlbumGain
        audio.replayGainAlbumPeak = replayGainAlbumPeak
        // Generate the stable content hash last, after all fields are set,
        // so the hash reflects the full metadata fingerprint.
        audio.hash = with(MetaDataHelper) { audio.generateStableHash() }
        return audio
    }
}

