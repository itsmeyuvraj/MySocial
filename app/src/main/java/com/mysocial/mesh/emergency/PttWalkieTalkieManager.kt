package com.mysocial.mesh.emergency

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import com.mysocial.mesh.crypto.CryptoManager
import com.mysocial.mesh.model.ContentType
import com.mysocial.mesh.model.PttVoiceBurstPayload
import com.mysocial.mesh.protocol.GossipSyncEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.math.abs

/**
 * Manages half-duplex Push-to-Talk (PTT) voice bursts over the peer-to-peer mesh.
 * Audio is recorded at 16kHz 16-bit mono PCM, amplified via dynamic gain normalization,
 * base64-encoded, and broadcast across active mesh peers.
 */
class PttWalkieTalkieManager(
    private val context: Context,
    private val cryptoManager: CryptoManager,
    private val syncEngine: GossipSyncEngine,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO),
    private val onContentPublished: (() -> Unit)? = null
) {
    var onPttBroadcast: ((PttVoiceBurstPayload) -> Unit)? = null
    private val playedBurstIds: MutableSet<String> = java.util.Collections.synchronizedSet(
        object : java.util.LinkedHashMap<String, Boolean>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean {
                return size > 500
            }
        }.let { java.util.Collections.newSetFromMap(it) }
    )
    private val playbackMutex = kotlinx.coroutines.sync.Mutex()
    private var recordingFocusRequest: Any? = null
    private var playbackFocusRequest: Any? = null

    private fun requestTransientFocus(isRecording: Boolean): Boolean {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return true
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val usage = if (isRecording) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
                val contentType = AudioAttributes.CONTENT_TYPE_SPEECH
                val req = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(usage)
                            .setContentType(contentType)
                            .build()
                    )
                    .build()
                if (isRecording) recordingFocusRequest = req else playbackFocusRequest = req
                audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    null,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (_: Exception) {
            true
        }
    }

    private fun abandonTransientFocus(isRecording: Boolean) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = if (isRecording) recordingFocusRequest as? android.media.AudioFocusRequest else playbackFocusRequest as? android.media.AudioFocusRequest
                if (req != null) {
                    audioManager.abandonAudioFocusRequest(req)
                    if (isRecording) recordingFocusRequest = null else playbackFocusRequest = null
                }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        } catch (_: Exception) {}
    }

    companion object {
        private const val TAG = "PttWalkieTalkie"
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT

        /**
         * Amplifies 16-bit little-endian PCM audio samples by dynamic gain normalization.
         * Ensures voice audio is loud, punchy, and clearly audible on device loudspeakers.
         */
        fun amplifyPcm(rawBytes: ByteArray, maxGain: Float = 8.0f, targetPeak: Int = 29500): ByteArray {
            if (rawBytes.size < 2) return rawBytes
            val sampleCount = rawBytes.size / 2
            var currentPeak = 0

            // Find current peak sample
            for (i in 0 until sampleCount) {
                val b0 = rawBytes[i * 2].toInt() and 0xFF
                val b1 = rawBytes[i * 2 + 1].toInt()
                val sample = ((b1 shl 8) or b0).toShort().toInt()
                val absVal = abs(sample)
                if (absVal > currentPeak) {
                    currentPeak = absVal
                }
            }

            if (currentPeak == 0) return rawBytes

            // Dynamic gain: boost quiet recordings, clamp to maxGain (never amplify loud signals above targetPeak)
            val desiredGain = (targetPeak.toFloat() / currentPeak).coerceIn(1.0f, maxGain)

            val amplified = ByteArray(rawBytes.size)
            for (i in 0 until sampleCount) {
                val b0 = rawBytes[i * 2].toInt() and 0xFF
                val b1 = rawBytes[i * 2 + 1].toInt()
                val sample = ((b1 shl 8) or b0).toShort().toInt()
                val scaled = (sample * desiredGain).toInt().coerceIn(-32768, 32767)
                amplified[i * 2] = (scaled and 0xFF).toByte()
                amplified[i * 2 + 1] = ((scaled shr 8) and 0xFF).toByte()
            }
            return amplified
        }

        /**
         * Generates a 60ms subtle dual-frequency (880Hz + 1320Hz) radio squelch chirp
         * to indicate an incoming walkie-talkie transmission.
         */
        fun generateRadioChirp(): ByteArray {
            val sampleRate = SAMPLE_RATE
            val durationMs = 60
            val numSamples = (sampleRate * durationMs) / 1000
            val chirp = ByteArray(numSamples * 2)
            val freq1 = 880.0
            val freq2 = 1320.0
            for (i in 0 until numSamples) {
                val angle1 = 2.0 * Math.PI * freq1 * i / sampleRate
                val angle2 = 2.0 * Math.PI * freq2 * i / sampleRate
                val sampleVal = ((Math.sin(angle1) * 0.5 + Math.sin(angle2) * 0.5) * 22000).toInt().coerceIn(-32768, 32767).toShort()
                chirp[i * 2] = (sampleVal.toInt() and 0xFF).toByte()
                chirp[i * 2 + 1] = ((sampleVal.toInt() shr 8) and 0xFF).toByte()
            }
            return chirp
        }
    }

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _selectedChannel = MutableStateFlow(EmergencyChannels.DEFAULT_CHANNEL)
    val selectedChannel: StateFlow<String> = _selectedChannel.asStateFlow()

    private val _lastReceivedBurst = MutableStateFlow<PttVoiceBurstPayload?>(null)
    val lastReceivedBurst: StateFlow<PttVoiceBurstPayload?> = _lastReceivedBurst.asStateFlow()

    private val _recordingError = MutableStateFlow<String?>(null)
    val recordingError: StateFlow<String?> = _recordingError.asStateFlow()

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel: StateFlow<Float> = _audioLevel.asStateFlow()

    private fun computeNormalizedRms(pcm: ByteArray, length: Int): Float {
        if (length < 2) return 0f
        val sampleCount = length / 2
        var sumSq = 0.0
        for (i in 0 until sampleCount) {
            val b0 = pcm[i * 2].toInt() and 0xFF
            val b1 = pcm[i * 2 + 1].toInt()
            val sample = ((b1 shl 8) or b0).toShort().toDouble() / 32768.0
            sumSq += sample * sample
        }
        val rms = kotlin.math.sqrt(sumSq / sampleCount).toFloat()
        return (rms * 4.0f).coerceIn(0f, 1f)
    }

    fun clearRecordingError() {
        _recordingError.value = null
    }

    private fun isRobolectricEnvironment(): Boolean {
        return android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
    }

    private var recordingJob: Job? = null
    @Volatile
    private var recordedBytesStream: ByteArrayOutputStream? = null
    private var recordingStartTime = 0L
    private val recordLock = Any()
    private var activeAudioRecord: AudioRecord? = null

    fun setChannel(channel: String) {
        _selectedChannel.value = channel
    }

    /**
     * Starts recording audio from the microphone with hardware AGC / voice communication profile.
     * On real hardware, missing permission or mic initialization failure sets [recordingError]
     * instead of silently broadcasting synthetic tones.
     */
    fun startRecording(allowSimulatedFallback: Boolean = isRobolectricEnvironment()) {
        if (_isRecording.value) return
        _recordingError.value = null
        val hasPermission = ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasPermission && !allowSimulatedFallback) {
            Log.w(TAG, "RECORD_AUDIO permission not granted for PTT Walkie-Talkie")
            _recordingError.value = "Microphone permission required for Walkie-Talkie"
            _isRecording.value = false
            return
        }

        val previousJob = recordingJob
        val sessionStream = ByteArrayOutputStream()
        requestTransientFocus(isRecording = true)
        _isRecording.value = true
        recordingStartTime = System.currentTimeMillis()
        recordedBytesStream = sessionStream

        recordingJob = scope.launch(Dispatchers.IO) {
            previousJob?.join()
            var sessionRecord: AudioRecord? = null
            try {
                if (!hasPermission) {
                    Log.w(TAG, "RECORD_AUDIO permission not granted in test harness, using simulated capture")
                    simulateAudioCapture(sessionStream)
                    return@launch
                }

                val bufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
                val effectiveBufferSize = bufferSize.coerceAtLeast(4096)
                val readChunk = ByteArray(1280.coerceAtMost(effectiveBufferSize))

                var record: AudioRecord? = null
                // 1. Try VOICE_COMMUNICATION for hardware AGC and noise suppression
                try {
                    record = AudioRecord(
                        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                        SAMPLE_RATE,
                        CHANNEL_CONFIG,
                        AUDIO_FORMAT,
                        effectiveBufferSize
                    )
                } catch (e: Exception) {
                    Log.w(TAG, "VOICE_COMMUNICATION AudioRecord failed: ${e.message}")
                }

                // 2. Fallback to standard MIC if uninitialized
                if (record == null || record.state != AudioRecord.STATE_INITIALIZED) {
                    try { record?.release() } catch (_: Exception) {}
                    record = AudioRecord(
                        MediaRecorder.AudioSource.MIC,
                        SAMPLE_RATE,
                        CHANNEL_CONFIG,
                        AUDIO_FORMAT,
                        effectiveBufferSize
                    )
                }

                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    sessionRecord = record
                    synchronized(recordLock) { activeAudioRecord = record }
                    record.startRecording()
                    val maxRecordingDurationMs = 60_000L
                    while (_isRecording.value && recordedBytesStream === sessionStream) {
                        if (System.currentTimeMillis() - recordingStartTime > maxRecordingDurationMs) {
                            Log.w(TAG, "Maximum voice burst duration (60s) reached, stopping recording automatically")
                            _isRecording.value = false
                            break
                        }
                        val read = record.read(readChunk, 0, readChunk.size)
                        if (read > 0) {
                            sessionStream.write(readChunk, 0, read)
                            _audioLevel.value = computeNormalizedRms(readChunk, read)
                        } else if (read < 0) {
                            Log.w(TAG, "AudioRecord read error ($read), stopping recording")
                            _recordingError.value = "Microphone read error ($read)"
                            _isRecording.value = false
                            break
                        }
                    }
                } else {
                    try { record.release() } catch (_: Exception) {}
                    if (allowSimulatedFallback) {
                        Log.w(TAG, "AudioRecord failed to initialize in test harness, using simulated capture")
                        simulateAudioCapture(sessionStream)
                    } else {
                        Log.w(TAG, "AudioRecord failed to initialize on device")
                        _recordingError.value = "Microphone is unavailable or in use"
                        _isRecording.value = false
                    }
                }
            } catch (e: Exception) {
                if (allowSimulatedFallback) {
                    Log.w(TAG, "Microphone recording error in test harness, using simulated capture: ${e.message}")
                    simulateAudioCapture(sessionStream)
                } else {
                    Log.w(TAG, "Microphone recording error: ${e.message}")
                    _recordingError.value = "Could not record audio: ${e.message ?: "mic error"}"
                    _isRecording.value = false
                }
            } finally {
                _audioLevel.value = 0f
                synchronized(recordLock) {
                    val toRelease = sessionRecord ?: activeAudioRecord
                    try {
                        toRelease?.stop()
                    } catch (_: Exception) {}
                    try {
                        toRelease?.release()
                    } catch (_: Exception) {}
                    if (activeAudioRecord === toRelease) {
                        activeAudioRecord = null
                    }
                }
                abandonTransientFocus(isRecording = true)
            }
        }
    }

    private suspend fun simulateAudioCapture(targetStream: ByteArrayOutputStream) {
        val sampleRate = SAMPLE_RATE
        val durationMs = 100
        val numSamples = (sampleRate * durationMs) / 1000
        val dummyPcm = ByteArray(numSamples * 2)
        val freq = 650.0
        for (i in 0 until numSamples) {
            val angle = 2.0 * Math.PI * freq * i / sampleRate
            val sampleVal = (Math.sin(angle) * 18000).toInt().coerceIn(-32768, 32767).toShort()
            dummyPcm[i * 2] = (sampleVal.toInt() and 0xFF).toByte()
            dummyPcm[i * 2 + 1] = ((sampleVal.toInt() shr 8) and 0xFF).toByte()
        }
        val maxRecordingDurationMs = 60_000L
        while (_isRecording.value && recordedBytesStream === targetStream) {
            if (System.currentTimeMillis() - recordingStartTime > maxRecordingDurationMs) {
                _isRecording.value = false
                break
            }
            targetStream.write(dummyPcm)
            _audioLevel.value = computeNormalizedRms(dummyPcm, dummyPcm.size)
            delay(100)
        }
    }

    fun cancelRecording() {
        _isRecording.value = false
        recordedBytesStream = null
        synchronized(recordLock) {
            try {
                activeAudioRecord?.stop()
            } catch (_: Exception) {}
        }
        recordingJob?.cancel()
        recordingJob = null
        abandonTransientFocus(isRecording = true)
    }

    /**
     * Stops recording, applies software gain normalization, and broadcasts to the mesh.
     */
    suspend fun stopAndBroadcast(
        displayName: String = "Responder",
        channel: String = _selectedChannel.value
    ): Result<PttVoiceBurstPayload> = withContext(Dispatchers.IO) {
        _isRecording.value = false
        synchronized(recordLock) {
            try {
                activeAudioRecord?.stop()
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping activeAudioRecord: ${e.message}")
            }
        }
        recordingJob?.join()
        recordingJob = null

        val rawAudio = recordedBytesStream?.toByteArray() ?: ByteArray(0)
        val durationMs = System.currentTimeMillis() - recordingStartTime
        recordedBytesStream = null

        val err = _recordingError.value
        if (err != null) {
            return@withContext Result.failure(IllegalStateException(err))
        }
        if (rawAudio.isEmpty()) {
            val msg = if (durationMs < 200) "Hold button longer to talk" else "No audio captured from microphone"
            return@withContext Result.failure(IllegalArgumentException(msg))
        }
        val effectiveAudio = rawAudio
        // Normalize and amplify PCM audio before broadcasting
        val amplifiedAudio = amplifyPcm(effectiveAudio, maxGain = 8.0f, targetPeak = 29500)
        val audioBase64 = Base64.encodeToString(amplifiedAudio, Base64.NO_WRAP)
        val burstId = UUID.randomUUID().toString()

        val payload = PttVoiceBurstPayload(
            burstId = burstId,
            senderAuthorId = cryptoManager.authorId,
            senderDisplayName = displayName,
            channel = channel,
            durationMs = durationMs.coerceAtLeast(200L),
            audioBase64 = audioBase64,
            timestamp = System.currentTimeMillis()
        )

        // Publish to mesh log
        val publishResult = syncEngine.createAndPublishLocalEntry(
            ContentType.PTT_VOICE_BURST,
            payload.toJson()
        )

        if (publishResult.isSuccess) {
            onPttBroadcast?.invoke(payload)
            onContentPublished?.invoke()
            Result.success(payload)
        } else {
            Result.failure(publishResult.exceptionOrNull() ?: IllegalStateException("Failed to broadcast PTT burst"))
        }
    }

    /**
     * Plays an incoming PTT voice burst with squelch chirp and loudspeaker amplification.
     */
    fun playVoiceBurst(payload: PttVoiceBurstPayload, forceReplay: Boolean = false) {
        if (!forceReplay && !playedBurstIds.add(payload.burstId)) {
            Log.d(TAG, "Ignoring duplicate playback for burst ${payload.burstId}")
            return
        }
        playedBurstIds.add(payload.burstId)
        _lastReceivedBurst.value = payload
        scope.launch(Dispatchers.IO) {
            playbackMutex.withLock {
                _isPlaying.value = true
                requestTransientFocus(isRecording = false)
                var audioTrack: AudioTrack? = null
                var previousVolume: Int? = null
                var volumeAudioManager: AudioManager? = null
                try {
                    val pcmData = Base64.decode(payload.audioBase64, Base64.NO_WRAP)
                    if (pcmData.isEmpty()) return@withLock

                    // 1. Boost volume on receiving side as well
                    val boostedVoice = amplifyPcm(pcmData, maxGain = 6.0f, targetPeak = 30000)
                    val chirp = generateRadioChirp()
                    val fullAudio = chirp + boostedVoice

                    // 2. Temporarily raise device media volume to at least 75%, restoring it afterwards
                    try {
                        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                        if (audioManager != null) {
                            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            val curVol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                            val minEmergencyVol = (maxVol * 0.75f).toInt()
                            if (curVol < minEmergencyVol) {
                                volumeAudioManager = audioManager
                                previousVolume = curVol
                                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, minEmergencyVol, 0)
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Unable to adjust stream volume: ${e.message}")
                    }

                    val minBufferSize = AudioTrack.getMinBufferSize(
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_OUT_MONO,
                        AUDIO_FORMAT
                    ).coerceAtLeast(4096)
                    val streamBufferSize = maxOf(minBufferSize, SAMPLE_RATE) // ~0.5s at 16kHz 16-bit mono

                    audioTrack = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setEncoding(AUDIO_FORMAT)
                                .setSampleRate(SAMPLE_RATE)
                                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                .build()
                        )
                        .setBufferSizeInBytes(streamBufferSize)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()

                    audioTrack.setVolume(AudioTrack.getMaxVolume())
                    audioTrack.play()
                    var offset = 0
                    while (offset < fullAudio.size) {
                        val toWrite = minOf(streamBufferSize, fullAudio.size - offset)
                        val chunkRms = if (toWrite >= 2) {
                            computeNormalizedRms(fullAudio.copyOfRange(offset, offset + toWrite), toWrite)
                        } else 0f
                        _audioLevel.value = chunkRms
                        val written = audioTrack.write(fullAudio, offset, toWrite)
                        if (written < 0) {
                            Log.w(TAG, "AudioTrack write error ($written), aborting playback")
                            break
                        }
                        if (written == 0) {
                            delay(10)
                        } else {
                            offset += written
                        }
                    }

                    // Drain AudioTrack fully until all samples reach loudspeaker
                    val totalFrames = fullAudio.size / 2
                    val maxWaitMs = payload.durationMs + 1500L
                    val startTime = System.currentTimeMillis()
                    while (audioTrack.playState == AudioTrack.PLAYSTATE_PLAYING &&
                        audioTrack.playbackHeadPosition < totalFrames &&
                        (System.currentTimeMillis() - startTime) < maxWaitMs
                    ) {
                        delay(40)
                    }
                    delay(120) // Final drain margin
                } catch (e: Exception) {
                    Log.w(TAG, "AudioTrack playback error: ${e.message}")
                } finally {
                    _audioLevel.value = 0f
                    try {
                        audioTrack?.stop()
                    } catch (_: Exception) {}
                    try {
                        audioTrack?.release()
                    } catch (_: Exception) {}
                    val prevVol = previousVolume
                    if (prevVol != null && volumeAudioManager != null) {
                        try {
                            volumeAudioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, prevVol, 0)
                        } catch (_: Exception) {}
                    }
                    abandonTransientFocus(isRecording = false)
                    _isPlaying.value = false
                }
            }
        }
    }
}
