package com.example.download

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

object Mp4StreamMuxer {

    /**
     * Losslessly muxes separate video-only and audio-only media files into one offline playable
     * container (.mp4 or .webm) using Android's native MediaExtractor + MediaMuxer.
     */
    fun muxVideoAndAudio(
        videoFile: File,
        audioFile: File,
        outputFile: File,
        isWebm: Boolean,
        shouldContinue: () -> Boolean
    ) {
        if (!videoFile.exists() || !audioFile.exists()) {
            throw IOException("Missing temporary media track files for muxing")
        }
        val format = if (isWebm && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
        } else {
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
        }

        val tempOut = File(outputFile.parentFile, "${outputFile.name}.mux.tmp")
        if (tempOut.exists()) tempOut.delete()

        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            val videoTrackIdx = findTrackIndex(videoExtractor, "video/")
            val audioTrackIdx = findTrackIndex(audioExtractor, "audio/")
            if (videoTrackIdx < 0 || audioTrackIdx < 0) {
                throw IOException("Invalid video/audio tracks for muxing")
            }

            videoExtractor.selectTrack(videoTrackIdx)
            audioExtractor.selectTrack(audioTrackIdx)

            val videoFormat = videoExtractor.getTrackFormat(videoTrackIdx)
            val audioFormat = audioExtractor.getTrackFormat(audioTrackIdx)

            muxer = MediaMuxer(tempOut.absolutePath, format)
            val outVideoTrack = muxer.addTrack(videoFormat)
            val outAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()
            muxerStarted = true

            val maxBufSize = maxOf(
                maxInputSizeOf(videoFormat),
                maxInputSizeOf(audioFormat),
                1024 * 1024
            )
            val buffer = ByteBuffer.allocateDirect(maxBufSize)
            val bufferInfo = MediaCodec.BufferInfo()

            copySamples(
                extractor = videoExtractor,
                muxer = muxer,
                outputTrackIndex = outVideoTrack,
                buffer = buffer,
                bufferInfo = bufferInfo,
                shouldContinue = shouldContinue
            )
            copySamples(
                extractor = audioExtractor,
                muxer = muxer,
                outputTrackIndex = outAudioTrack,
                buffer = buffer,
                bufferInfo = bufferInfo,
                shouldContinue = shouldContinue
            )
        } finally {
            runCatching {
                if (muxerStarted) {
                    muxer?.stop()
                }
            }
            runCatching { muxer?.release() }
            runCatching { videoExtractor.release() }
            runCatching { audioExtractor.release() }
        }

        if (!shouldContinue()) {
            tempOut.delete()
            throw IOException("Download cancelled")
        }
        if (outputFile.exists()) outputFile.delete()
        if (!tempOut.renameTo(outputFile)) {
            tempOut.copyTo(outputFile, overwrite = true)
            tempOut.delete()
        }
    }

    private fun findTrackIndex(extractor: MediaExtractor, mimePrefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME)?.lowercase().orEmpty()
            if (mime.startsWith(mimePrefix)) return i
        }
        return -1
    }

    private fun maxInputSizeOf(format: MediaFormat): Int {
        return if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
            format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(256 * 1024)
        } else {
            1024 * 1024
        }
    }

    private fun copySamples(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        outputTrackIndex: Int,
        buffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo,
        shouldContinue: () -> Boolean
    ) {
        var lastPtsUs = -1L
        while (shouldContinue()) {
            buffer.clear()
            val sampleSize = extractor.readSampleData(buffer, 0)
            if (sampleSize < 0) break

            val rawPts = extractor.sampleTime.coerceAtLeast(0L)
            val safePts = if (rawPts <= lastPtsUs) lastPtsUs + 1L else rawPts
            lastPtsUs = safePts

            bufferInfo.offset = 0
            bufferInfo.size = sampleSize
            bufferInfo.presentationTimeUs = safePts
            bufferInfo.flags = extractor.sampleFlags

            muxer.writeSampleData(outputTrackIndex, buffer, bufferInfo)
            extractor.advance()
        }
    }
}
