package ai.miniskydive.app.service

import ai.miniskydive.app.brain.AgentSettings
import ai.miniskydive.app.brain.LlmTransport
import ai.miniskydive.app.brain.LocalSpeechEngine
import ai.miniskydive.app.diagnostics.AudioCaptureGate
import ai.miniskydive.app.diagnostics.CarCaptureConfig
import android.util.Log
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

class VoiceInputController(
    context: Context,
    private val settingsProvider: () -> AgentSettings,
    private val transport: LlmTransport,
    private val onSpeechStart: () -> Unit,
    private val onTranscript: (text: String, isPartial: Boolean) -> Unit,
    private val onStatusError: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val localSpeech = LocalSpeechEngine(appContext.assets)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val listeningEnabled = AtomicBoolean(false)
    private var sessionJob: Job? = null
    private var captureJob: Job? = null

    fun isListening(): Boolean = listeningEnabled.get() && captureJob?.isActive == true

    fun prewarmAsync() {
        scope.launch {
            try {
                localSpeech.ensureInitialized()
            } catch (e: Throwable) {
                Log.e("MSAudioDiag", "ASR prewarm failed", e)
                onStatusError("离线语音模型加载失败: ${e.message ?: "unknown"}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (isListening()) return
        listeningEnabled.set(true)
        sessionJob?.cancel()
        val activeSession = SupervisorJob(scope.coroutineContext[Job])
        sessionJob = activeSession
        val sessionScope = CoroutineScope(activeSession + Dispatchers.IO)
        captureJob = sessionScope.launch {
            if (!AudioCaptureGate.tryAcquire()) {
                Log.w("MSAudioDiag", "Normal capture blocked: another MiniSkydive capture active")
                onStatusError("录音仍在释放或正在诊断，请稍后重新开启监听")
                return@launch
            }
            try {
                Log.i("MSAudioDiag", "Normal capture: ASR init begin")
                try {
                    localSpeech.ensureInitialized()
                    localSpeech.resetVad()
                    Log.i("MSAudioDiag", "Normal capture: ASR initialized")
                } catch (e: Throwable) {
                    Log.e("MSAudioDiag", "ASR init failed before AudioRecord", e)
                    onStatusError("离线语音引擎初始化异常: ${e.message ?: "unknown"}")
                    return@launch
                }

                val sampleRate = 16000
                val car = CarCaptureConfig.load(appContext)
                val channels = if (car.enabled) 12 else 1
                val channel = if (car.enabled) car.channel else 0
                val gain = if (car.enabled) CarCaptureConfig.gainLinear(car.gainDb) else 1f
                val minBuf = if (car.enabled) sampleRate * channels * 2 else AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                Log.i("MSAudioDiag", "Normal capture: source=6 rate=16000 channels=$channels selected=$channel gain=$gain minBuf=$minBuf")
                if (minBuf <= 0) {
                    onStatusError("麦克风初始化失败，请检查录音权限")
                    return@launch
                }
                val shortWin = ShortArray(512 * channels)
                val floatWin = FloatArray(512)
                var reopenBackoffMs = 350L

                // Outer recovery loop: automatically re-acquires AudioRecord if a video/media app
                // preempts or silences the background microphone stream on Android 10+.
                while (isActive && listeningEnabled.get()) {
                    val recorder = try {
                        if (car.enabled) AudioRecord.Builder()
                            .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                            .setAudioFormat(AudioFormat.Builder()
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelIndexMask(0xFFF).build())
                            .setBufferSizeInBytes(minBuf)
                            .build()
                        else AudioRecord(
                            MediaRecorder.AudioSource.VOICE_RECOGNITION,
                            sampleRate,
                            AudioFormat.CHANNEL_IN_MONO,
                            AudioFormat.ENCODING_PCM_16BIT,
                            (minBuf * 2).coerceAtLeast(sampleRate * 2)
                        )
                    } catch (e: Exception) {
                        Log.e("MSAudioDiag", "AudioRecord construction failed", e)
                        onStatusError("无法打开麦克风: ${e.message}")
                        delay(reopenBackoffMs)
                        reopenBackoffMs = (reopenBackoffMs * 2).coerceAtMost(2500L)
                        continue
                    }

                    Log.i("MSAudioDiag", "Normal capture: state=${recorder.state} session=${recorder.audioSessionId}")
                    if (recorder.state != AudioRecord.STATE_INITIALIZED || recorder.channelCount != channels || recorder.sampleRate != sampleRate) {
                        onStatusError("录音格式不匹配，请在车机诊断页切换录音模式")
                        recorder.release()
                        delay(reopenBackoffMs)
                        reopenBackoffMs = (reopenBackoffMs * 2).coerceAtMost(2500L)
                        continue
                    }

                    // Attach hardware Acoustic Echo Cancellation (AEC) & Noise Suppression (NS)
                    // without switching AudioManager mode so loudspeaker video playback stays normal.
                    var aec: AcousticEchoCanceler? = null
                    var ns: NoiseSuppressor? = null
                    try {
                        if (!car.enabled && AcousticEchoCanceler.isAvailable()) {
                            aec = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply { enabled = true }
                        }
                    } catch (_: Exception) {
                    }
                    try {
                        if (!car.enabled && NoiseSuppressor.isAvailable()) {
                            ns = NoiseSuppressor.create(recorder.audioSessionId)?.apply { enabled = true }
                        }
                    } catch (_: Exception) {
                    }

                    var voicedWindows = 0
                    var bargeInFired = false
                    var consecutiveReadErrors = 0
                    var consecutiveZeroWindows = 0
                    var needReopen = false
                    var lastDiagnosticMs = 0L

                    try {
                        recorder.startRecording()
                        Log.i("MSAudioDiag", "Normal capture: recordingState=${recorder.recordingState}")
                        reopenBackoffMs = 350L
                        localSpeech.resetVad()

                        while (isActive && listeningEnabled.get()) {
                            var offset = 0
                            var readFailed = false
                            while (offset < shortWin.size && isActive) {
                                val n = recorder.read(shortWin, offset, shortWin.size - offset)
                                if (n <= 0) {
                                    Log.w("MSAudioDiag", "Normal capture: read returned $n")
                                    readFailed = true
                                    break
                                }
                                offset += n
                            }
                            if (readFailed || offset < shortWin.size) {
                                consecutiveReadErrors++
                                if (consecutiveReadErrors >= 12 || (car.enabled && offset % channels != 0)) {
                                    needReopen = true
                                    break
                                }
                                delay(40L)
                                continue
                            }
                            consecutiveReadErrors = 0

                            val diagnosticNow = android.os.SystemClock.elapsedRealtime()
                            if (diagnosticNow - lastDiagnosticMs >= 2000L) {
                                lastDiagnosticMs = diagnosticNow
                                val ms = (0 until 512).sumOf { val f = shortWin[it * channels + channel] / 32768.0; f * f } / 512.0
                                val silenced = runCatching {
                                    if (Build.VERSION.SDK_INT >= 29) recorder.activeRecordingConfiguration?.isClientSilenced else null
                                }.getOrNull()
                                Log.i("MSAudioDiag", "Normal PCM rms=${rmsDbfsFromMeanSq(ms)} interactive=${powerManager.isInteractive} silenced=$silenced route=${recorder.routedDevice?.type}")
                            }

                            // Never process ambient audio or trigger screen actions while the phone screen is off/locked
                            if (!powerManager.isInteractive) {
                                if (voicedWindows > 0) {
                                    voicedWindows = 0
                                    bargeInFired = false
                                    localSpeech.resetVad()
                                }
                                continue
                            }

                            var sumSq = 0.0
                            for (i in 0 until 512) {
                                val f = shortWin[i * channels + channel] / 32768.0f
                                floatWin[i] = (f * gain).coerceIn(-1f, 32767f / 32768f)
                                sumSq += (f * f).toDouble()
                            }

                            // Detect Android OS privacy silencing (e.g. after video/call app preempts mic):
                            // 120 consecutive all-zero windows (~3.8s) while interactive -> re-open AudioRecord.
                            if (sumSq == 0.0) {
                                consecutiveZeroWindows++
                                if (consecutiveZeroWindows >= 120) {
                                    Log.w("MSAudioDiag", "Normal capture: 120 all-zero windows; reopening")
                                    needReopen = true
                                    break
                                }
                                continue
                            }
                            consecutiveZeroWindows = 0

                            val winDbfs = rmsDbfsFromMeanSq(sumSq / 512.0)
                            val mediaPlaying = audioManager.isMusicActive
                            // During video playback, require closer/louder user speech to barge-in and interrupt tasks
                            val bargeInThreshold = if (mediaPlaying) -30.0 else -44.0
                            val segmentThreshold = if (mediaPlaying) -38.0 else if (car.enabled) car.thresholdDb.toDouble() else -44.0

                            val (speaking, completedSegments) = localSpeech.feedWindow(floatWin)
                            if (speaking && winDbfs >= bargeInThreshold) {
                                voicedWindows++
                                // Require >= ~224ms (7 windows) of near-field speech before interrupting a running task
                                if (voicedWindows >= 7 && !bargeInFired && listeningEnabled.get()) {
                                    bargeInFired = true
                                    onSpeechStart()
                                }
                            } else if (!speaking) {
                                voicedWindows = 0
                                bargeInFired = false
                            }

                            for (seg in completedSegments) {
                                val rms = segmentRmsDbfs(seg) - if (car.enabled) car.gainDb.toDouble() else 0.0
                                Log.i("MSAudioDiag", "VAD segment samples=${seg.size} rms=$rms threshold=$segmentThreshold (raw-equivalent)")
                                if (listeningEnabled.get() && rms >= segmentThreshold) {
                                    dispatchSegment(sessionScope, seg, sampleRate)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        Log.e("MSAudioDiag", "Normal capture loop failed", e)
                        needReopen = true
                    } finally {
                        try {
                            aec?.release()
                        } catch (_: Exception) {
                        }
                        try {
                            ns?.release()
                        } catch (_: Exception) {
                        }
                        try {
                            recorder.stop()
                        } catch (_: Exception) {
                        }
                        recorder.release()
                    }

                    if (needReopen && isActive && listeningEnabled.get()) {
                        delay(reopenBackoffMs)
                        reopenBackoffMs = (reopenBackoffMs * 2).coerceAtMost(2000L)
                    }
                }
            } finally {
                AudioCaptureGate.release()
                Log.i("MSAudioDiag", "Normal capture released")
            }
        }
    }

    private fun dispatchSegment(targetScope: CoroutineScope, samples: FloatArray, sampleRate: Int) {
        targetScope.launch {
            if (!listeningEnabled.get()) return@launch
            val cfg = settingsProvider()
            try {
                val text = if (cfg.asrMode == "remote" && cfg.asrEndpoint.isNotBlank()) {
                    val pcm = floatsToPcm16Le(samples)
                    transport.transcribeWav(cfg, pcm, sampleRate)
                } else {
                    localSpeech.decodeFloatSamples(samples, sampleRate)
                }
                if (!listeningEnabled.get() || !isActive) return@launch
                val cleaned = text.trim()
                Log.i("MSAudioDiag", "ASR completed chars=${cleaned.length} filler=${isVoiceFiller(cleaned)}")
                if (cleaned.isNotEmpty() && !isVoiceFiller(cleaned)) {
                    onTranscript(cleaned, false)
                }
            } catch (e: Exception) {
                if (listeningEnabled.get() && isActive) {
                    Log.e("MSAudioDiag", "ASR decode failed: ${e.javaClass.simpleName}")
                    onStatusError("语音识别出错: ${(e.message ?: "unknown").take(90)}")
                }
            }
        }
    }

    fun stop() {
        listeningEnabled.set(false)
        captureJob?.cancel()
        captureJob = null
        sessionJob?.cancel()
        sessionJob = null
    }

    fun release() {
        stop()
        scope.cancel()
        localSpeech.close()
    }

    companion object {
        private val FILLER_WORDS = setOf(
            "嗯", "啊", "呃", "哦", "唉", "喂", "哈", "嗯哼", "好", "好的", "行", "是", "对", "嗯嗯",
            "uh", "um", "hm", "hmm", "ah", "oh", "ok", "okay", "yeah", "yep", "yes", "no", "hi"
        )
        private val PUNCT_STRIP = Regex("[\\s。，！？,.!?…~～、\"'“”‘’()（）\\[\\]【】]+")
        private val CJK_OR_LATIN = Regex("[A-Za-z0-9\\u4e00-\\u9fff]")

        fun isVoiceFiller(text: String): Boolean {
            val cleaned = PUNCT_STRIP.replace(text.trim(), "")
            if (cleaned.isEmpty()) return true
            if (cleaned.lowercase() in FILLER_WORDS) return true
            // Ignore short non-CJK/non-Latin background-music ASR hallucinations
            if (cleaned.length <= 16 && !CJK_OR_LATIN.containsMatchIn(cleaned)) return true
            return false
        }

        fun rmsDbfsFromMeanSq(meanSq: Double): Double {
            if (meanSq <= 1e-12) return -120.0
            return 20.0 * log10(sqrt(meanSq))
        }

        fun segmentRmsDbfs(samples: FloatArray): Double {
            if (samples.isEmpty()) return -120.0
            var sumSq = 0.0
            for (f in samples) {
                sumSq += (f * f).toDouble()
            }
            return rmsDbfsFromMeanSq(sumSq / samples.size.toDouble())
        }

        fun floatsToPcm16Le(samples: FloatArray): ByteArray {
            val buf = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (f in samples) {
                val s = (f.coerceIn(-1f, 1f) * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                buf.putShort(s)
            }
            return buf.array()
        }
    }
}
