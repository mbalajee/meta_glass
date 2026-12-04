package com.example.meta

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import com.meta.wearable.dat.camera.types.VideoFrame
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred

/** Writes a single DAT camera stream to a standard MP4 container. */
internal class HevcRecording(private val output: File) {
    private val parameterSets = mutableMapOf<Int, ByteArray>()
    private var muxer: MediaMuxer? = null
    private var track = -1
    private var started = false
    private var firstTimestamp = 0L
    private var lastTimestamp = -1L
    private var width = 0
    private var height = 0
    val firstFrame = CompletableDeferred<Unit>()

    // The stream collector is the only writer. Stop that collector before calling finish().
    fun consume(frame: VideoFrame) {
        if (!frame.isCompressed) return
        val buffer = frame.buffer.duplicate()
        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
        val units = hevcUnits(bytes)
        if (units.isEmpty()) return
        if (frame.width > 0 && frame.height > 0) {
            width = frame.width
            height = frame.height
        }
        for (unit in units) {
            if (unit.type in 32..34) {
                parameterSets[unit.type] = startCode + bytes.copyOfRange(unit.payload, unit.end)
            }
        }
        val isKeyFrame = units.any { it.type in 16..21 }
        if (!units.any { it.type in 0..31 }) return

        if (!started) {
            if (!isKeyFrame || width <= 0 || height <= 0 || parameterSets.size != 3) return
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height)
            val codecData = parameterSets.getValue(32) + parameterSets.getValue(33) +
                parameterSets.getValue(34)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(codecData))
            val writer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = writer
            track = writer.addTrack(format)
            writer.start()
            started = true
            firstTimestamp = frame.presentationTimeUs
        }

        val timestamp = (frame.presentationTimeUs - firstTimestamp).coerceAtLeast(lastTimestamp + 1)
        val flags = if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        val info = MediaCodec.BufferInfo().apply { set(0, bytes.size, timestamp, flags) }
        checkNotNull(muxer).writeSampleData(track, ByteBuffer.wrap(bytes), info)
        lastTimestamp = timestamp
        firstFrame.complete(Unit)
    }

    fun finish() {
        val writer = muxer
        muxer = null
        try {
            if (started) writer?.stop()
            check(lastTimestamp >= 0 && output.length() > 0) { "No video frames were recorded." }
        } finally {
            writer?.release()
        }
    }

    private companion object {
        val startCode = byteArrayOf(0, 0, 0, 1)
    }
}

internal data class HevcUnit(val payload: Int, val end: Int, val type: Int)

internal fun hevcUnits(data: ByteArray): List<HevcUnit> {
    val codes = mutableListOf<Pair<Int, Int>>()
    var offset = 0
    while (offset + 2 < data.size) {
        val size = when {
            data[offset] != 0.toByte() || data[offset + 1] != 0.toByte() -> 0
            data[offset + 2] == 1.toByte() -> 3
            offset + 3 < data.size && data[offset + 2] == 0.toByte() &&
                data[offset + 3] == 1.toByte() -> 4
            else -> 0
        }
        if (size == 0) {
            offset++
        } else {
            codes += offset to (offset + size)
            offset += size
        }
    }
    return codes.mapIndexedNotNull { index, (_, payload) ->
        val end = codes.getOrNull(index + 1)?.first ?: data.size
        if (end - payload < 2) null
        else HevcUnit(payload, end, (data[payload].toInt() and 0x7e) shr 1)
    }
}
