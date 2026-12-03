package app.simple.felicity.engine.extractors

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.ParserException
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.metadata.id3.Id3Decoder
import kotlin.math.min
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
class AiffExtractor : Extractor {

    private enum class TransformMode {
        NONE,
        SIGNED_8_TO_UNSIGNED_8,
        SWAP_32_ENDIAN,
        FLOAT_64_BE_TO_FLOAT_32_LE,
        ULAW_TO_PCM_16_LE,
        ALAW_TO_PCM_16_LE,
        IMA4_TO_PCM_16_LE
    }

    private lateinit var extractorOutput: ExtractorOutput
    private lateinit var trackOutput: TrackOutput

    private val scratch = ParsableByteArray(12)
    private val id3Decoder = Id3Decoder()

    private var state = STATE_READ_FORM_HEADER
    private var isAifc = false
    private var hasComm = false
    private var hasSsnd = false
    private var id3Metadata: Metadata? = null

    private var channels = 0
    private var sampleRate = 0
    private var inputBytesPerPacket = 0
    private var outputBytesPerPacket = 0
    private var framesPerPacket = 1
    private var pcmEncoding = C.ENCODING_INVALID
    private var transformMode = TransformMode.NONE

    private var dataStartPosition = C.INDEX_UNSET.toLong()
    private var dataSize = 0L
    private var dataEndPosition = C.INDEX_UNSET.toLong()

    private var pendingOutputBytes = 0
    private var pendingInputBytes = 0
    private var totalFramesOutput = 0L

    private var inputBuffer = ByteArray(0)
    private var outputBuffer = ByteArray(0)
    private val sampleScratch = ParsableByteArray()

    override fun sniff(input: ExtractorInput): Boolean {
        if (!input.peekFully(
                        /* target = */ scratch.data,
                        /* offset = */ 0,
                        /* length = */ 12,
                        /* allowEndOfInput= */true)) {
            return false // Not enough data to sniff
        }
        scratch.position = 0
        val formId = scratch.readInt()
        scratch.skipBytes(4) // total file size
        val formType = scratch.readInt()
        return formId == FORM_ID && (formType == AIFF_ID || formType == AIFC_ID)
    }

    override fun init(output: ExtractorOutput) {
        extractorOutput = output
        trackOutput = output.track(0, C.TRACK_TYPE_AUDIO)
        output.endTracks()
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        return when (state) {
            STATE_READ_FORM_HEADER -> readFormHeader(input)
            STATE_SCAN_CHUNKS -> scanChunks(input, seekPosition)
            STATE_READ_SAMPLES -> readSamples(input)
            else -> Extractor.RESULT_END_OF_INPUT
        }
    }

    private fun readFormHeader(input: ExtractorInput): Int {
        input.readFully(scratch.data, 0, 12)
        scratch.position = 0
        val formId = scratch.readInt()
        scratch.skipBytes(4) // total file size
        val formType = scratch.readInt()
        if (formId != FORM_ID || (formType != AIFF_ID && formType != AIFC_ID)) {
            throw ParserException.createForMalformedContainer("Not a valid AIFF header", null)
        }
        isAifc = formType == AIFC_ID
        state = STATE_SCAN_CHUNKS
        return Extractor.RESULT_CONTINUE
    }

    private fun scanChunks(input: ExtractorInput, seekPosition: PositionHolder): Int {
        val inputLength = input.length

        while (true) {
            if (!input.readFully(scratch.data, 0, 8, /* allowEndOfInput= */ true)) {
                break
            }

            scratch.position = 0
            val chunkId = scratch.readInt()
            val chunkSize = scratch.readUnsignedInt()
            val chunkDataStart = input.position
            val paddedSize = chunkSize + (chunkSize and 1L) // IFF chunks are 2-byte aligned
            val nextChunkPosition = chunkDataStart + paddedSize

            when (chunkId) {
                COMM_ID -> {
                    if (chunkSize !in 18L..MAX_COMM_CHUNK_SIZE) {
                        throw ParserException.createForMalformedContainer(
                                "Invalid COMM chunk size: $chunkSize",
                                null
                        )
                    }
                    val commBytes = ByteArray(chunkSize.toInt())
                    input.readFully(commBytes, 0, commBytes.size)
                    if (paddedSize > chunkSize) {
                        input.readFully(scratch.data, 0, 1, /* allowEndOfInput= */ true)
                    }

                    val comm = ParsableByteArray(commBytes)
                    channels = comm.readUnsignedShort()
                    comm.skipBytes(4) // numSampleFrames
                    val bitsPerSample = comm.readUnsignedShort()
                    sampleRate = readIeee80Extended(comm)
                    val compressionType = if (isAifc && comm.bytesLeft() >= 4) {
                        comm.readInt()
                    } else {
                        NONE_ID
                    }

                    if (channels <= 0 || sampleRate <= 0) {
                        throw ParserException.createForMalformedContainer(
                                "Invalid AIFF audio parameters: channels=$channels, sampleRate=$sampleRate",
                                null
                        )
                    }

                    configureEncoding(bitsPerSample, compressionType)
                    hasComm = true

                    if (hasSsnd && (id3Metadata != null || !hasRemainingChunks(input, nextChunkPosition))) {
                        configureTrackAndSeekMap()
                        state = STATE_READ_SAMPLES
                        seekPosition.position = dataStartPosition
                        return Extractor.RESULT_SEEK
                    }
                }

                SSND_ID -> {
                    if (chunkSize < 8L) {
                        throw ParserException.createForMalformedContainer(
                                "Invalid SSND chunk size: $chunkSize",
                                null
                        )
                    }
                    input.readFully(scratch.data, 0, 8)
                    scratch.position = 0
                    val offset = scratch.readUnsignedInt()
                    scratch.skipBytes(4) // blockSize

                    dataStartPosition = input.position + offset
                    val rawDataSize = (chunkSize - 8L - offset).coerceAtLeast(0L)
                    dataSize = if (inputLength != C.LENGTH_UNSET.toLong()) {
                        min(rawDataSize, (inputLength - dataStartPosition).coerceAtLeast(0L))
                    } else {
                        rawDataSize
                    }
                    dataEndPosition = dataStartPosition + dataSize
                    hasSsnd = true

                    val shouldScanPastSsnd =
                        !hasComm || (id3Metadata == null && hasRemainingChunks(input, nextChunkPosition))

                    if (!shouldScanPastSsnd) {
                        if (offset > 0L) skipFullyLong(input, offset)
                        configureTrackAndSeekMap()
                        state = STATE_READ_SAMPLES
                        return Extractor.RESULT_CONTINUE
                    }

                    if (inputLength != C.LENGTH_UNSET.toLong()) {
                        if (nextChunkPosition <= inputLength) {
                            seekPosition.position = nextChunkPosition
                            return Extractor.RESULT_SEEK
                        }
                        break
                    } else {
                        skipFullyLong(input, (paddedSize - 8L).coerceAtLeast(0L))
                    }
                }

                ID3_ID, ID3_LOWER_ID -> {
                    val canReadId3 = chunkSize in 10L..MAX_ID3_CHUNK_SIZE &&
                            (inputLength == C.LENGTH_UNSET.toLong() || chunkDataStart + chunkSize <= inputLength)

                    if (canReadId3) {
                        val id3Bytes = ByteArray(chunkSize.toInt())
                        input.readFully(id3Bytes, 0, id3Bytes.size)
                        if (paddedSize > chunkSize) {
                            input.readFully(scratch.data, 0, 1, /* allowEndOfInput= */ true)
                        }

                        val decoded = id3Decoder.decode(id3Bytes, id3Bytes.size)
                        if (decoded != null) {
                            id3Metadata = id3Metadata?.copyWithAppendedEntriesFrom(decoded) ?: decoded
                        }

                        if (hasComm && hasSsnd) {
                            configureTrackAndSeekMap()
                            state = STATE_READ_SAMPLES
                            seekPosition.position = dataStartPosition
                            return Extractor.RESULT_SEEK
                        }
                    } else {
                        if (inputLength != C.LENGTH_UNSET.toLong() && nextChunkPosition > inputLength) {
                            break
                        }
                        skipFullyLong(input, paddedSize)
                    }
                }

                else -> {
                    if (inputLength != C.LENGTH_UNSET.toLong() && nextChunkPosition > inputLength) {
                        break
                    }
                    if (paddedSize > LARGE_SKIP_THRESHOLD && inputLength != C.LENGTH_UNSET.toLong()) {
                        seekPosition.position = nextChunkPosition
                        return Extractor.RESULT_SEEK
                    }
                    skipFullyLong(input, paddedSize)
                }
            }
        }

        if (hasComm && hasSsnd) {
            configureTrackAndSeekMap()
            state = STATE_READ_SAMPLES
            seekPosition.position = dataStartPosition
            return Extractor.RESULT_SEEK
        }

        throw ParserException.createForMalformedContainer("Missing COMM or SSND chunk in AIFF", null)
    }

    private fun hasRemainingChunks(input: ExtractorInput, nextChunkPosition: Long): Boolean {
        val inputLength = input.length
        return inputLength != C.LENGTH_UNSET.toLong() && nextChunkPosition + 8L <= inputLength
    }

    private fun configureEncoding(bitsPerSample: Int, compressionType: Int) {
        when (compressionType) {
            IMA4_ID, IMA4_UPPER_ID -> {
                pcmEncoding = C.ENCODING_PCM_16BIT
                transformMode = TransformMode.IMA4_TO_PCM_16_LE
                inputBytesPerPacket = channels * IMA4_PACKET_BYTES
                outputBytesPerPacket = channels * IMA4_SAMPLES_PER_PACKET * 2
                framesPerPacket = IMA4_SAMPLES_PER_PACKET
            }

            ULAW_ID, ULAW_UPPER_ID -> {
                pcmEncoding = C.ENCODING_PCM_16BIT
                transformMode = TransformMode.ULAW_TO_PCM_16_LE
                inputBytesPerPacket = channels
                outputBytesPerPacket = channels * 2
                framesPerPacket = 1
            }

            ALAW_ID, ALAW_UPPER_ID -> {
                pcmEncoding = C.ENCODING_PCM_16BIT
                transformMode = TransformMode.ALAW_TO_PCM_16_LE
                inputBytesPerPacket = channels
                outputBytesPerPacket = channels * 2
                framesPerPacket = 1
            }

            FL64_ID, FL64_UPPER_ID -> {
                pcmEncoding = C.ENCODING_PCM_FLOAT
                transformMode = TransformMode.FLOAT_64_BE_TO_FLOAT_32_LE
                inputBytesPerPacket = channels * 8
                outputBytesPerPacket = channels * 4
                framesPerPacket = 1
            }

            FL32_ID, FL32_UPPER_ID -> {
                pcmEncoding = C.ENCODING_PCM_FLOAT
                transformMode = TransformMode.SWAP_32_ENDIAN
                inputBytesPerPacket = channels * 4
                outputBytesPerPacket = channels * 4
                framesPerPacket = 1
            }

            RAW_ID -> {
                if (bitsPerSample != 8) {
                    throw ParserException.createForUnsupportedContainerFeature(
                            "Unsupported AIFF-C raw bit depth: $bitsPerSample"
                    )
                }
                pcmEncoding = C.ENCODING_PCM_8BIT
                transformMode = TransformMode.NONE
                inputBytesPerPacket = channels
                outputBytesPerPacket = channels
                framesPerPacket = 1
            }

            NONE_ID, TWOS_ID, SOWT_ID -> {
                val littleEndian = compressionType == SOWT_ID
                framesPerPacket = 1
                when (bitsPerSample) {
                    8 -> {
                        pcmEncoding = C.ENCODING_PCM_8BIT
                        transformMode = TransformMode.SIGNED_8_TO_UNSIGNED_8
                        inputBytesPerPacket = channels
                        outputBytesPerPacket = channels
                    }
                    16 -> {
                        pcmEncoding = if (littleEndian) C.ENCODING_PCM_16BIT else C.ENCODING_PCM_16BIT_BIG_ENDIAN
                        transformMode = TransformMode.NONE
                        inputBytesPerPacket = channels * 2
                        outputBytesPerPacket = channels * 2
                    }
                    24 -> {
                        pcmEncoding = if (littleEndian) C.ENCODING_PCM_24BIT else C.ENCODING_PCM_24BIT_BIG_ENDIAN
                        transformMode = TransformMode.NONE
                        inputBytesPerPacket = channels * 3
                        outputBytesPerPacket = channels * 3
                    }
                    32 -> {
                        pcmEncoding = if (littleEndian) C.ENCODING_PCM_32BIT else C.ENCODING_PCM_32BIT_BIG_ENDIAN
                        transformMode = TransformMode.NONE
                        inputBytesPerPacket = channels * 4
                        outputBytesPerPacket = channels * 4
                    }
                    else -> throw ParserException.createForUnsupportedContainerFeature(
                            "Unsupported AIFF bit depth: $bitsPerSample"
                    )
                }
            }

            else -> throw ParserException.createForUnsupportedContainerFeature(
                    "Unsupported AIFF-C compression type: 0x${compressionType.toString(16)}"
            )
        }

        if (transformMode != TransformMode.NONE) {
            val packetsPerChunk = if (framesPerPacket > 1) 16 else 1024
            inputBuffer = ByteArray(inputBytesPerPacket * packetsPerChunk)
            outputBuffer = ByteArray(outputBytesPerPacket * packetsPerChunk)
        }
    }

    private fun configureTrackAndSeekMap() {
        val bitrate = (sampleRate.toLong() * outputBytesPerPacket * 8L / framesPerPacket)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt()

        trackOutput.format(
                Format.Builder()
                    .setContainerMimeType(if (isAifc) "audio/aifc" else "audio/aiff")
                    .setSampleMimeType(MimeTypes.AUDIO_RAW)
                    .setChannelCount(channels)
                    .setSampleRate(sampleRate)
                    .setPcmEncoding(pcmEncoding)
                    .setAverageBitrate(bitrate)
                    .setPeakBitrate(bitrate)
                    .setMetadata(id3Metadata)
                    .build()
        )

        val totalPackets = dataSize / inputBytesPerPacket
        val totalFrames = totalPackets * framesPerPacket
        val durationUs = Util.scaleLargeTimestamp(
                totalFrames,
                C.MICROS_PER_SECOND,
                sampleRate.toLong()
        )

        extractorOutput.seekMap(object : SeekMap {
            override fun isSeekable(): Boolean = true
            override fun getDurationUs(): Long = durationUs
            override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
                val targetFrame = Util.constrainValue(
                        Util.scaleLargeTimestamp(timeUs, sampleRate.toLong(), C.MICROS_PER_SECOND),
                        0L,
                        totalFrames
                )
                val packet = targetFrame / framesPerPacket
                val seekPos = dataStartPosition + packet * inputBytesPerPacket
                val seekTimeUs = Util.scaleLargeTimestamp(
                        packet * framesPerPacket,
                        C.MICROS_PER_SECOND,
                        sampleRate.toLong()
                )
                return SeekMap.SeekPoints(SeekPoint(seekTimeUs, seekPos))
            }
        })
    }

    private fun readSamples(input: ExtractorInput): Int {
        return if (transformMode == TransformMode.NONE) {
            readDirectSamples(input)
        } else {
            readTransformedSamples(input)
        }
    }

    private fun readDirectSamples(input: ExtractorInput): Int {
        val bytesLeft = dataEndPosition - input.position
        if (bytesLeft <= 0L) return Extractor.RESULT_END_OF_INPUT

        val maxChunk = min(bytesLeft, (inputBytesPerPacket * 1024).toLong()).toInt()
        val bytesAppended = trackOutput.sampleData(input, maxChunk, /* allowEndOfInput= */ true)
        if (bytesAppended == C.RESULT_END_OF_INPUT) return Extractor.RESULT_END_OF_INPUT

        pendingOutputBytes += bytesAppended
        val framesToCommit = pendingOutputBytes / inputBytesPerPacket
        if (framesToCommit > 0) {
            val bytesToCommit = framesToCommit * inputBytesPerPacket
            val timeUs = Util.scaleLargeTimestamp(
                    totalFramesOutput,
                    C.MICROS_PER_SECOND,
                    sampleRate.toLong()
            )
            pendingOutputBytes -= bytesToCommit
            trackOutput.sampleMetadata(
                    timeUs,
                    C.BUFFER_FLAG_KEY_FRAME,
                    bytesToCommit,
                    pendingOutputBytes,
                    null
            )
            totalFramesOutput += framesToCommit
        }
        return Extractor.RESULT_CONTINUE
    }

    private fun readTransformedSamples(input: ExtractorInput): Int {
        val bytesLeft = dataEndPosition - input.position
        if (bytesLeft <= 0L) return Extractor.RESULT_END_OF_INPUT

        val maxRead = min(bytesLeft, (inputBuffer.size - pendingInputBytes).toLong()).toInt()
        val bytesRead = input.read(inputBuffer, pendingInputBytes, maxRead)
        if (bytesRead == C.RESULT_END_OF_INPUT) return Extractor.RESULT_END_OF_INPUT

        val totalBuffered = pendingInputBytes + bytesRead
        val packetsToCommit = totalBuffered / inputBytesPerPacket
        if (packetsToCommit == 0) {
            pendingInputBytes = totalBuffered
            return Extractor.RESULT_CONTINUE
        }

        val inputBytesToConsume = packetsToCommit * inputBytesPerPacket
        val outputBytesToCommit = packetsToCommit * outputBytesPerPacket

        when (transformMode) {
            TransformMode.SIGNED_8_TO_UNSIGNED_8 -> {
                for (i in 0 until inputBytesToConsume) {
                    outputBuffer[i] = (inputBuffer[i].toInt() xor 0x80).toByte()
                }
            }

            TransformMode.SWAP_32_ENDIAN -> {
                var i = 0
                while (i < inputBytesToConsume) {
                    outputBuffer[i] = inputBuffer[i + 3]
                    outputBuffer[i + 1] = inputBuffer[i + 2]
                    outputBuffer[i + 2] = inputBuffer[i + 1]
                    outputBuffer[i + 3] = inputBuffer[i]
                    i += 4
                }
            }

            TransformMode.FLOAT_64_BE_TO_FLOAT_32_LE -> {
                var inIdx = 0
                var outIdx = 0
                while (inIdx < inputBytesToConsume) {
                    val bits = ((inputBuffer[inIdx].toLong() and 0xFFL) shl 56) or
                            ((inputBuffer[inIdx + 1].toLong() and 0xFFL) shl 48) or
                            ((inputBuffer[inIdx + 2].toLong() and 0xFFL) shl 40) or
                            ((inputBuffer[inIdx + 3].toLong() and 0xFFL) shl 32) or
                            ((inputBuffer[inIdx + 4].toLong() and 0xFFL) shl 24) or
                            ((inputBuffer[inIdx + 5].toLong() and 0xFFL) shl 16) or
                            ((inputBuffer[inIdx + 6].toLong() and 0xFFL) shl 8) or
                            (inputBuffer[inIdx + 7].toLong() and 0xFFL)
                    val floatBits = Double.fromBits(bits).toFloat().toRawBits()
                    outputBuffer[outIdx] = (floatBits and 0xFF).toByte()
                    outputBuffer[outIdx + 1] = ((floatBits ushr 8) and 0xFF).toByte()
                    outputBuffer[outIdx + 2] = ((floatBits ushr 16) and 0xFF).toByte()
                    outputBuffer[outIdx + 3] = ((floatBits ushr 24) and 0xFF).toByte()
                    inIdx += 8
                    outIdx += 4
                }
            }

            TransformMode.ULAW_TO_PCM_16_LE -> decodeLookupTable(inputBytesToConsume, ULAW_TABLE)

            TransformMode.ALAW_TO_PCM_16_LE -> decodeLookupTable(inputBytesToConsume, ALAW_TABLE)

            TransformMode.IMA4_TO_PCM_16_LE -> decodeIma4Packets(packetsToCommit)

            TransformMode.NONE -> Unit
        }

        sampleScratch.reset(outputBuffer, outputBytesToCommit)
        trackOutput.sampleData(sampleScratch, outputBytesToCommit)

        val timeUs = Util.scaleLargeTimestamp(
                totalFramesOutput,
                C.MICROS_PER_SECOND,
                sampleRate.toLong()
        )
        trackOutput.sampleMetadata(
                timeUs,
                C.BUFFER_FLAG_KEY_FRAME,
                outputBytesToCommit,
                /* offset= */ 0,
                /* cryptoData= */ null
        )
        totalFramesOutput += packetsToCommit.toLong() * framesPerPacket

        val leftover = totalBuffered - inputBytesToConsume
        if (leftover > 0) {
            System.arraycopy(inputBuffer, inputBytesToConsume, inputBuffer, 0, leftover)
        }
        pendingInputBytes = leftover

        return Extractor.RESULT_CONTINUE
    }

    private fun decodeLookupTable(inputBytes: Int, table: ShortArray) {
        var outIdx = 0
        for (inIdx in 0 until inputBytes) {
            val sample = table[inputBuffer[inIdx].toInt() and 0xFF].toInt()
            outputBuffer[outIdx] = (sample and 0xFF).toByte()
            outputBuffer[outIdx + 1] = ((sample ushr 8) and 0xFF).toByte()
            outIdx += 2
        }
    }

    private fun decodeIma4Packets(packetCount: Int) {
        val frameStrideBytes = channels * 2
        for (p in 0 until packetCount) {
            val packetInBase = p * inputBytesPerPacket
            val packetOutBase = p * outputBytesPerPacket

            for (ch in 0 until channels) {
                val chIn = packetInBase + ch * IMA4_PACKET_BYTES
                val preamble = ((inputBuffer[chIn].toInt() and 0xFF) shl 8) or
                        (inputBuffer[chIn + 1].toInt() and 0xFF)

                var stepIndex = (preamble and 0x7F).coerceIn(0, 88)
                var predictor = (preamble and 0xFF80).toShort().toInt()
                var outPos = packetOutBase + ch * 2

                for (b in 0 until IMA4_DATA_BYTES) {
                    val packed = inputBuffer[chIn + 2 + b].toInt() and 0xFF

                    // Low nibble first
                    val n0 = packed and 0x0F
                    val step0 = IMA_STEP_TABLE[stepIndex]
                    var diff0 = step0 ushr 3
                    if ((n0 and 1) != 0) diff0 += step0 ushr 2
                    if ((n0 and 2) != 0) diff0 += step0 ushr 1
                    if ((n0 and 4) != 0) diff0 += step0
                    predictor = (if ((n0 and 8) != 0) predictor - diff0 else predictor + diff0)
                        .coerceIn(-32768, 32767)
                    stepIndex = (stepIndex + IMA_INDEX_TABLE[n0]).coerceIn(0, 88)
                    outputBuffer[outPos] = (predictor and 0xFF).toByte()
                    outputBuffer[outPos + 1] = ((predictor ushr 8) and 0xFF).toByte()
                    outPos += frameStrideBytes

                    // High nibble second
                    val n1 = packed ushr 4
                    val step1 = IMA_STEP_TABLE[stepIndex]
                    var diff1 = step1 ushr 3
                    if ((n1 and 1) != 0) diff1 += step1 ushr 2
                    if ((n1 and 2) != 0) diff1 += step1 ushr 1
                    if ((n1 and 4) != 0) diff1 += step1
                    predictor = (if ((n1 and 8) != 0) predictor - diff1 else predictor + diff1)
                        .coerceIn(-32768, 32767)
                    stepIndex = (stepIndex + IMA_INDEX_TABLE[n1]).coerceIn(0, 88)
                    outputBuffer[outPos] = (predictor and 0xFF).toByte()
                    outputBuffer[outPos + 1] = ((predictor ushr 8) and 0xFF).toByte()
                    outPos += frameStrideBytes
                }
            }
        }
    }

    override fun seek(position: Long, timeUs: Long) {
        pendingOutputBytes = 0
        pendingInputBytes = 0
        if (position == 0L) {
            state = STATE_READ_FORM_HEADER
            isAifc = false
            hasComm = false
            hasSsnd = false
            id3Metadata = null
            totalFramesOutput = 0L
        } else {
            state = STATE_READ_SAMPLES
            val byteOffset = (position - dataStartPosition).coerceAtLeast(0L)
            val packets = if (inputBytesPerPacket > 0) byteOffset / inputBytesPerPacket else 0L
            totalFramesOutput = packets * framesPerPacket
        }
    }

    override fun release() = Unit

    private fun readIeee80Extended(data: ParsableByteArray): Int {
        val exp = data.readUnsignedShort() and 0x7FFF
        val hi = data.readUnsignedInt()
        val lo = data.readUnsignedInt()
        if (exp == 0 && hi == 0L && lo == 0L) return 0
        val mantissa = hi * 4294967296.0 + lo
        return Math.scalb(mantissa, exp - 16383 - 63).roundToInt()
    }

    private fun skipFullyLong(input: ExtractorInput, bytes: Long) {
        var remaining = bytes
        while (remaining > 0L) {
            val step = min(remaining, Int.MAX_VALUE.toLong()).toInt()
            input.skipFully(step)
            remaining -= step
        }
    }

    companion object {
        private const val STATE_READ_FORM_HEADER = 0
        private const val STATE_SCAN_CHUNKS = 1
        private const val STATE_READ_SAMPLES = 2

        private const val MAX_COMM_CHUNK_SIZE = 1024L
        private const val MAX_ID3_CHUNK_SIZE = 16L * 1024L * 1024L // 16 MB cap for embedded cover art
        private const val LARGE_SKIP_THRESHOLD = 64L * 1024L

        private const val IMA4_PACKET_BYTES = 34
        private const val IMA4_DATA_BYTES = 32
        private const val IMA4_SAMPLES_PER_PACKET = 64

        private const val FORM_ID = 0x464F524D       // "FORM"
        private const val AIFF_ID = 0x41494646       // "AIFF"
        private const val AIFC_ID = 0x41494643       // "AIFC"
        private const val COMM_ID = 0x434F4D4D       // "COMM"
        private const val SSND_ID = 0x53534E44       // "SSND"
        private const val ID3_ID = 0x49443320        // "ID3 "
        private const val ID3_LOWER_ID = 0x69643320  // "id3 "

        private const val NONE_ID = 0x4E4F4E45       // "NONE" (big-endian signed PCM)
        private const val TWOS_ID = 0x74776F73       // "twos" (big-endian signed PCM)
        private const val SOWT_ID = 0x736F7774       // "sowt" (little-endian signed PCM)
        private const val RAW_ID = 0x72617720        // "raw " (unsigned 8-bit PCM)
        private const val FL32_ID = 0x666C3332       // "fl32" (big-endian 32-bit float)
        private const val FL32_UPPER_ID = 0x464C3332 // "FL32" (big-endian 32-bit float)
        private const val FL64_ID = 0x666C3634       // "fl64" (big-endian 64-bit float)
        private const val FL64_UPPER_ID = 0x464C3634 // "FL64" (big-endian 64-bit float)
        private const val ULAW_ID = 0x756C6177       // "ulaw" (G.711 mu-law)
        private const val ULAW_UPPER_ID = 0x554C4157 // "ULAW" (G.711 mu-law)
        private const val ALAW_ID = 0x616C6177       // "alaw" (G.711 A-law)
        private const val ALAW_UPPER_ID = 0x414C4157 // "ALAW" (G.711 A-law)
        private const val IMA4_ID = 0x696D6134       // "ima4" (Apple IMA 4:1 ADPCM)
        private const val IMA4_UPPER_ID = 0x494D4134 // "IMA4" (Apple IMA 4:1 ADPCM)

        private val ULAW_TABLE = ShortArray(256) { i ->
            val u = i xor 0xFF
            val sign = u and 0x80
            val exponent = (u ushr 4) and 0x07
            val mantissa = u and 0x0F
            val sample = (((mantissa shl 3) + 0x84) shl exponent) - 0x84
            (if (sign != 0) -sample else sample).toShort()
        }

        private val ALAW_TABLE = ShortArray(256) { i ->
            val a = i xor 0x55
            val t = a and 0x0F
            val seg = (a ushr 4) and 0x07
            val sample = if (seg == 0) {
                (t shl 4) + 8
            } else {
                ((t shl 4) + 0x108) shl (seg - 1)
            }
            (if ((a and 0x80) != 0) sample else -sample).toShort()
        }

        private val IMA_INDEX_TABLE = intArrayOf(
                -1, -1, -1, -1, 2, 4, 6, 8,
                -1, -1, -1, -1, 2, 4, 6, 8
        )

        private val IMA_STEP_TABLE = intArrayOf(
                7, 8, 9, 10, 11, 12, 13, 14, 16, 17,
                19, 21, 23, 25, 28, 31, 34, 37, 41, 45,
                50, 55, 60, 66, 73, 80, 88, 97, 107, 118,
                130, 143, 157, 173, 190, 209, 230, 253, 279, 307,
                337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
                876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
                2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358,
                5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
                15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767
        )
    }
}
