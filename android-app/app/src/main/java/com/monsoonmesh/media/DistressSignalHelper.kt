package com.monsoonmesh.media

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

/**
 * Physical distress signaling helpers for trapped survivors in flooded/blackout environments:
 * 1. Camera LED Morse-code SOS strobe (... --- ...).
 * 2. High-salience 2.8-3.4 kHz synthesized rescue whistle siren using AudioTrack.
 */
class DistressSignalHelper(context: Context) {

    private val cameraManager =
        context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager

    private val torchCameraId: String? by lazy {
        runCatching {
            cameraManager?.cameraIdList?.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull()
    }

    private var strobeJob: Job? = null
    private var sirenJob: Job? = null

    fun isStrobeActive(): Boolean = strobeJob?.isActive == true
    fun isSirenActive(): Boolean = sirenJob?.isActive == true

    fun startSosStrobe(scope: CoroutineScope) {
        if (strobeJob?.isActive == true) return
        val camId = torchCameraId ?: return
        strobeJob = scope.launch(Dispatchers.Default) {
            // SOS pattern: 3 short (150ms), 3 long (450ms), 3 short (150ms)
            val pattern = listOf(150L, 150L, 150L, 450L, 450L, 450L, 150L, 150L, 150L)
            try {
                while (isActive) {
                    for ((idx, onMs) in pattern.withIndex()) {
                        if (!isActive) break
                        setTorch(camId, true)
                        delay(onMs)
                        setTorch(camId, false)
                        val gap = if (idx == 2 || idx == 5) 350L else 150L
                        delay(gap)
                    }
                    delay(1200L)
                }
            } finally {
                setTorch(camId, false)
            }
        }
    }

    fun stopSosStrobe() {
        strobeJob?.cancel()
        strobeJob = null
        torchCameraId?.let { setTorch(it, false) }
    }

    private fun setTorch(cameraId: String, on: Boolean) {
        runCatching { cameraManager?.setTorchMode(cameraId, on) }
    }

    fun startRescueSiren(scope: CoroutineScope) {
        if (sirenJob?.isActive == true) return
        sirenJob = scope.launch(Dispatchers.Default) {
            val sampleRate = 44_100
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)

            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(sampleRate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull() ?: return@launch

            val chunkSamples = sampleRate / 20 // 50ms chunks
            val pcm = ShortArray(chunkSamples)
            var phase = 0.0
            var step = 0L

            try {
                track.play()
                while (isActive) {
                    // Warble between 2800 Hz and 3400 Hz with brief silent breath gap
                    val cyclePos = (step % 30).toInt() // 1.5s cycle
                    val active = cyclePos < 22
                    val freq = if (cyclePos % 4 < 2) 3250.0 else 2850.0
                    val phaseInc = 2.0 * PI * freq / sampleRate
                    for (i in 0 until chunkSamples) {
                        if (active) {
                            pcm[i] = (sin(phase) * Short.MAX_VALUE * 0.72).toInt().toShort()
                            phase += phaseInc
                            if (phase >= 2.0 * PI) phase -= 2.0 * PI
                        } else {
                            pcm[i] = 0
                        }
                    }
                    track.write(pcm, 0, pcm.size)
                    step++
                }
            } finally {
                runCatching {
                    track.stop()
                    track.release()
                }
            }
        }
    }

    fun stopRescueSiren() {
        sirenJob?.cancel()
        sirenJob = null
    }

    fun stopAll() {
        stopSosStrobe()
        stopRescueSiren()
    }
}
