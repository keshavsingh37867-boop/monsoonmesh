package com.monsoonmesh.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaRecorder
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.min

/**
 * Real field media capture utilities for Wi-Fi Direct bulk SOS bundles:
 * 1. Flood photo compression (scales camera bitmaps to <= 640px JPEG ~15-35 KB).
 * 2. Low-bitrate AAC Voice SOS recording (.m4a ~3 KB/s) capped for fast P2P transfer.
 */
object MediaCaptureHelper {

    fun compressBitmapToJpegBytes(bitmap: Bitmap, maxDimPx: Int = 640, quality: Int = 55): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val scale = if (w > maxDimPx || h > maxDimPx) {
            min(maxDimPx.toFloat() / w, maxDimPx.toFloat() / h)
        } else {
            1f
        }
        val targetW = (w * scale).toInt().coerceAtLeast(1)
        val targetH = (h * scale).toInt().coerceAtLeast(1)
        val scaled = if (scale < 1f) {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        } else {
            bitmap
        }
        val out = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (scaled !== bitmap) scaled.recycle()
        return out.toByteArray()
    }

    class VoiceSosRecorder(private val context: Context) {
        private var recorder: MediaRecorder? = null
        private var outputFile: File? = null
        var isRecording: Boolean = false
            private set

        fun startRecording(): Boolean {
            if (isRecording) return false
            val file = File(context.cacheDir, "sos_voice_${System.currentTimeMillis()}.m4a")
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            return runCatching {
                rec.setAudioSource(MediaRecorder.AudioSource.MIC)
                rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioChannels(1)
                rec.setAudioSamplingRate(16_000)
                rec.setAudioEncodingBitRate(24_000)
                rec.setMaxDuration(10_000)
                rec.setOutputFile(file.absolutePath)
                rec.prepare()
                rec.start()
                recorder = rec
                outputFile = file
                isRecording = true
                true
            }.getOrElse {
                runCatching { rec.release() }
                file.delete()
                false
            }
        }

        fun stopAndReadBytes(): ByteArray? {
            if (!isRecording) return null
            isRecording = false
            val rec = recorder
            val file = outputFile
            recorder = null
            outputFile = null
            runCatching {
                rec?.stop()
            }
            runCatching {
                rec?.release()
            }
            if (file == null || !file.exists()) return null
            val bytes = runCatching { file.readBytes() }.getOrNull()
            file.delete()
            return bytes
        }

        fun cancel() {
            stopAndReadBytes()
        }
    }
}
