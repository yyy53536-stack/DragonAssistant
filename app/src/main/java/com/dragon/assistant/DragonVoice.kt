package com.dragon.assistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class DragonVoice(
    private val context: Context,
    private val memory: DragonMemory
) {

    @Volatile
    private var currentTrack: AudioTrack? = null

    @Volatile
    private var currentPlayer: MediaPlayer? = null

    @Volatile
    private var currentTempFile: File? = null

    @Volatile
    private var localTts: TextToSpeech? = null

    @Volatile
    private var localTtsReady = false

    @Volatile
    private var geminiTtsCooldownUntil = 0L

    init {
        runCatching {
            localTts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    configureLocalArabicVoice()
                }
            }
        }
    }

    private fun configureLocalArabicVoice(): Boolean {
        val tts = localTts ?: return false
        val res = runCatching { tts.setLanguage(Locale("ar")) }
            .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        val ok = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
        if (ok) {
            runCatching {
                val voices = tts.voices.orEmpty().filter {
                    it.locale.language.lowercase(Locale.ROOT) == "ar"
                }
                val best = voices.maxByOrNull { v ->
                    var score = 0
                    val name = v.name.lowercase(Locale.ROOT)
                    if (name.contains("google")) score += 40
                    if (name.contains("enhanced") || name.contains("high") || name.contains("neural")) score += 25
                    if (name.contains("network")) score += 10
                    if (v.quality >= 400) score += 15
                    if (!v.isNetworkConnectionRequired) score += 5
                    score
                }
                if (best != null) tts.voice = best
            }
            runCatching {
                tts.setSpeechRate(memory.androidSpeechRate)
                tts.setPitch(memory.androidSpeechPitch)
            }
        }
        localTtsReady = ok
        return ok
    }

    fun getActiveLocalVoiceLabel(): String {
        val tts = localTts ?: return "غير جاهز"
        val v = runCatching { tts.voice }.getOrNull() ?: return "الافتراضي"
        return "${v.name} (${v.locale.toLanguageTag()})"
    }

    fun stop() {
        val t = currentTrack
        currentTrack = null
        runCatching {
            t?.pause()
            t?.flush()
            t?.stop()
            t?.release()
        }

        val p = currentPlayer
        currentPlayer = null
        runCatching {
            if (p?.isPlaying == true) p.stop()
            p?.release()
        }

        val f = currentTempFile
        currentTempFile = null
        runCatching { f?.delete() }

        runCatching { localTts?.stop() }
    }

    fun release() {
        stop()
        runCatching { localTts?.shutdown() }
        localTts = null
        localTtsReady = false
    }

    fun speakNatural(text: String, onError: ((String) -> Unit)? = null) {
        speakWithEngine(text, memory.voiceEngine, onError)
    }

    fun speakWithEngine(
        text: String,
        engineOverride: String,
        onError: ((String) -> Unit)? = null
    ) {
        val cleanText = text
            .replace(Regex("[*#`🐉🎙️🔥✦•→←↑↓]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(700)
        if (cleanText.isEmpty()) return
        stop()

        val engine = engineOverride.trim().lowercase(Locale.ROOT)
        when (engine) {
            "edge" -> {
                val ratePercent = ((memory.androidSpeechRate - 1.0f) * 100f).toInt().coerceIn(-35, 45)
                val pitchHz = ((memory.androidSpeechPitch - 1.0f) * 40f).toInt().coerceIn(-25, 25)
                val result = EdgeNeuralTts.synthesize(
                    text = cleanText,
                    voiceName = memory.edgeVoiceName,
                    ratePercent = ratePercent,
                    pitchHz = pitchHz
                )
                if (result.audioMp3 != null) {
                    if (playMp3Bytes(result.audioMp3)) {
                        return
                    }
                    onError?.invoke("وصل صوت Edge لكن تعذر تشغيل MP3 على الجهاز.")
                } else {
                    val reason = result.error ?: "تعذر الاتصال بـ Edge"
                    if (speakLocalArabic(cleanText)) {
                        onError?.invoke("$reason — تم التبديل لصوت أندرويد")
                    } else {
                        onError?.invoke(reason)
                    }
                }
            }

            "gemini" -> {
                val key = memory.geminiKey
                val now = System.currentTimeMillis()
                if (key.isNotEmpty() && now >= geminiTtsCooldownUntil) {
                    val models = listOf("gemini-3.8-flash-lite-tts", "gemini-3.8-flash-tts")
                    var rawAudio: ByteArray? = null
                    var mimeType = ""
                    var sawQuotaLimit = false
                    var lastErr = ""

                    for (model in models) {
                        val result = requestSpeech(model, key, cleanText)
                        if (result.audio != null) {
                            rawAudio = result.audio
                            mimeType = result.mimeType
                            break
                        }
                        lastErr = result.error.orEmpty()
                        if (lastErr.contains("HTTP429")) {
                            sawQuotaLimit = true
                        }
                    }

                    if (rawAudio != null) {
                        val parsed = extractPcmAndRate(rawAudio, mimeType)
                        var rawPcm = parsed.first
                        val sampleRate = parsed.second.coerceIn(8000, 48000)
                        if (rawPcm.size % 2 != 0) rawPcm = rawPcm.copyOf(rawPcm.size - 1)
                        if (rawPcm.size >= 4) {
                            applySmoothFade(rawPcm, sampleRate, 28)
                            playPcmStream(rawPcm, sampleRate)
                            return
                        }
                    } else if (sawQuotaLimit) {
                        geminiTtsCooldownUntil = now + 120_000L
                    }
                    if (speakLocalArabic(cleanText)) {
                        onError?.invoke(
                            if (sawQuotaLimit) "انتهت حصة Gemini TTS مؤقتاً — تم التبديل لصوت أندرويد"
                            else "تعذر تشغيل Gemini TTS (${lastErr.take(40)}) — تم التبديل لصوت أندرويد"
                        )
                        return
                    }
                } else {
                    if (speakLocalArabic(cleanText)) {
                        onError?.invoke(
                            if (key.isEmpty()) "لا يوجد مفتاح Gemini — تم استخدام صوت أندرويد"
                            else "Gemini TTS بفترة انتظار — تم استخدام صوت أندرويد"
                        )
                        return
                    }
                }
                onError?.invoke("تعذر تشغيل صوت Gemini وصوت الجهاز غير متوفر بالعربية.")
            }

            else -> {
                if (!speakLocalArabic(cleanText)) {
                    onError?.invoke("صوت أندرويد العربي غير متوفر — ثبّت بيانات الصوت العربية من إعدادات الجهاز.")
                }
            }
        }
    }

    private fun speakLocalArabic(text: String): Boolean {
        val tts = localTts ?: return false
        if (!localTtsReady && !configureLocalArabicVoice()) return false
        runCatching {
            tts.setSpeechRate(memory.androidSpeechRate)
            tts.setPitch(memory.androidSpeechPitch)
        }

        // Split by Arabic/Latin punctuation for more natural human-like phrasing and micro-pauses.
        val clauses = text.split(Regex("(?<=[،؛.؟!,:])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(text) }

        val stamp = System.currentTimeMillis()
        var started = false
        for (i in clauses.indices) {
            val clause = clauses[i]
            val mode = if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
            val code = runCatching {
                tts.speak(clause, mode, null, "dragon_${stamp}_$i")
            }.getOrDefault(TextToSpeech.ERROR)
            if (code == TextToSpeech.SUCCESS) started = true
            if (i < clauses.lastIndex) {
                val pauseMs = when {
                    clause.endsWith(".") || clause.endsWith("؟") || clause.endsWith("!") -> 260L
                    clause.endsWith("؛") -> 180L
                    else -> 130L
                }
                runCatching {
                    tts.playSilentUtterance(pauseMs, TextToSpeech.QUEUE_ADD, "pause_${stamp}_$i")
                }
            }
        }
        return started
    }

    private fun playMp3Bytes(mp3: ByteArray): Boolean {
        return try {
            val tmp = File.createTempFile("dragon_edge_", ".mp3", context.cacheDir)
            tmp.writeBytes(mp3)
            currentTempFile = tmp

            val player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(tmp.absolutePath)
                setOnCompletionListener { mp ->
                    if (currentPlayer === mp) {
                        stop()
                    } else {
                        runCatching { mp.release() }
                        runCatching { tmp.delete() }
                    }
                }
                setOnErrorListener { mp, _, _ ->
                    if (currentPlayer === mp) {
                        stop()
                    } else {
                        runCatching { mp.release() }
                        runCatching { tmp.delete() }
                    }
                    true
                }
                prepare()
                start()
            }
            currentPlayer = player
            true
        } catch (_: Exception) {
            stop()
            false
        }
    }

    private data class TtsResult(
        val audio: ByteArray?,
        val mimeType: String,
        val error: String?
    )

    private fun requestSpeech(
        model: String,
        key: String,
        text: String
    ): TtsResult {
        return try {
            val url = URL(
                "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            )
            val body = JSONObject().apply {
                put("contents", JSONArray().put(JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", text)))
                }))
                put("generationConfig", JSONObject().apply {
                    put("responseModalities", JSONArray().put("AUDIO"))
                    put("speechConfig", JSONObject().apply {
                        put("voiceConfig", JSONObject().apply {
                            put("prebuiltVoiceConfig", JSONObject().apply {
                                put("voiceName", memory.voiceName.ifBlank { "Puck" })
                            })
                        })
                    })
                })
            }

            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 9000
                readTimeout = 20000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("x-goog-api-key", key)
            }

            val code: Int
            val response: String
            try {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(body.toString())
                }
                code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                response = stream?.let {
                    BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader ->
                        reader.readText()
                    }
                } ?: ""
            } finally {
                conn.disconnect()
            }

            if (code !in 200..299) {
                val detail = runCatching {
                    JSONObject(response).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("")
                return TtsResult(null, "", "TTS $model HTTP$code ${detail.take(80)}".trim())
            }

            val json = JSONObject(response)
            val parts = json.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
            var encoded = ""
            var mime = ""
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inline = part.optJSONObject("inlineData")
                    ?: part.optJSONObject("inline_data")
                if (inline != null) {
                    encoded = inline.optString("data", "")
                    mime = inline.optString("mimeType", inline.optString("mime_type", ""))
                    if (encoded.isNotEmpty()) break
                }
            }
            if (encoded.isEmpty()) {
                TtsResult(null, "", "TTS $model: لم أجد بيانات صوت في الرد.")
            } else {
                TtsResult(Base64.decode(encoded, Base64.DEFAULT), mime, null)
            }
        } catch (e: Exception) {
            TtsResult(null, "", "TTS $model: ${e.message?.take(80) ?: "خطأ غير معروف"}")
        }
    }

    private fun extractPcmAndRate(audio: ByteArray, mimeType: String): Pair<ByteArray, Int> {
        var sampleRate = Regex("rate=(\\d+)").find(mimeType)?.groupValues?.get(1)?.toIntOrNull() ?: 24000

        if (audio.size >= 12 &&
            audio[0] == 'R'.code.toByte() &&
            audio[1] == 'I'.code.toByte() &&
            audio[2] == 'F'.code.toByte() &&
            audio[3] == 'F'.code.toByte() &&
            audio[8] == 'W'.code.toByte() &&
            audio[9] == 'A'.code.toByte() &&
            audio[10] == 'V'.code.toByte() &&
            audio[11] == 'E'.code.toByte()
        ) {
            var offset = 12
            var dataStart = -1
            var dataLen = -1
            while (offset + 8 <= audio.size) {
                val chunkId = String(audio, offset, 4, Charsets.US_ASCII)
                val chunkSize = readIntLE(audio, offset + 4)
                val bodyStart = offset + 8
                if (chunkSize < 0) break
                if (chunkId == "fmt " && bodyStart + 8 <= audio.size) {
                    val sr = readIntLE(audio, bodyStart + 4)
                    if (sr in 8000..48000) sampleRate = sr
                } else if (chunkId == "data") {
                    dataStart = bodyStart
                    dataLen = minOf(chunkSize, audio.size - bodyStart)
                    break
                }
                val paddedSize = chunkSize + (chunkSize and 1)
                offset = bodyStart + paddedSize
            }
            if (dataStart >= 0 && dataLen > 0) {
                return audio.copyOfRange(dataStart, dataStart + dataLen) to sampleRate
            }
            if (audio.size > 44) {
                return audio.copyOfRange(44, audio.size) to sampleRate
            }
        }
        return audio to sampleRate
    }

    private fun readIntLE(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun applySmoothFade(pcm: ByteArray, sampleRate: Int, fadeMs: Int) {
        val totalSamples = pcm.size / 2
        if (totalSamples < 8) return
        val fadeSamples = minOf((sampleRate * fadeMs) / 1000, totalSamples / 4)
        for (i in 0 until fadeSamples) {
            val t = i.toDouble() / fadeSamples.toDouble()
            val gain = (0.5 - 0.5 * kotlin.math.cos(Math.PI * t)).toFloat()
            scaleSample(pcm, i, gain)
            scaleSample(pcm, totalSamples - 1 - i, gain)
        }
    }

    private fun scaleSample(pcm: ByteArray, sampleIndex: Int, gain: Float) {
        val bi = sampleIndex * 2
        val lo = pcm[bi].toInt() and 0xFF
        val hi = pcm[bi + 1].toInt()
        val s = (hi shl 8) or lo
        val scaled = (s * gain).toInt().coerceIn(-32768, 32767)
        pcm[bi] = (scaled and 0xFF).toByte()
        pcm[bi + 1] = ((scaled shr 8) and 0xFF).toByte()
    }

    private fun playPcmStream(pcm: ByteArray, sampleRate: Int) {
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf * 2, 8192))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return

        currentTrack = track
        runCatching {
            track.play()
            val chunk = 4096
            var offset = 0
            while (offset < pcm.size && currentTrack === track) {
                val len = minOf(chunk, pcm.size - offset)
                track.write(pcm, offset, len)
                offset += len
            }
            Thread.sleep(180L)
        }
        if (currentTrack === track) stop()
    }
}
