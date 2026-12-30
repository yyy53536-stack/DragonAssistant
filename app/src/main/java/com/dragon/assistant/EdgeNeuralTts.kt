package com.dragon.assistant

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

object EdgeNeuralTts {

    private const val HOST = "api.msedgeservices.com"
    private const val PORT = 443
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    private const val CHROMIUM_MAJOR_VERSION = "143"
    private const val WIN_EPOCH_OFFSET_SEC = 11644473600L

    data class SynthesisResult(
        val audioMp3: ByteArray?,
        val error: String?
    )

    fun synthesize(
        text: String,
        voiceName: String = "ar-JO-TaimNeural",
        ratePercent: Int = 0,
        pitchHz: Int = 0
    ): SynthesisResult {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return SynthesisResult(null, "النص فارغ")

        val connectionId = UUID.randomUUID().toString().replace("-", "")
        val secMsGec = generateSecMsGec()
        val path = "/tts/cognitiveservices/websocket/v1" +
            "?Ocp-Apim-Subscription-Key=$TRUSTED_CLIENT_TOKEN" +
            "&ConnectionId=$connectionId" +
            "&Sec-MS-GEC=$secMsGec" +
            "&Sec-MS-GEC-Version=1-$CHROMIUM_FULL_VERSION"

        var socket: SSLSocket? = null
        return try {
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            socket = (factory.createSocket(HOST, PORT) as SSLSocket).apply {
                soTimeout = 15000
                try {
                    val params = sslParameters
                    params.serverNames = listOf(SNIHostName(HOST))
                    sslParameters = params
                } catch (_: Exception) {
                }
                startHandshake()
            }

            val input = socket.inputStream
            val output = socket.outputStream

            val wsKeyBytes = ByteArray(16)
            SecureRandom().nextBytes(wsKeyBytes)
            val wsKey = Base64.encodeToString(wsKeyBytes, Base64.NO_WRAP)

            val handshake = buildString {
                append("GET ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(HOST).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("Pragma: no-cache\r\n")
                append("Cache-Control: no-cache\r\n")
                append("Origin: chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold\r\n")
                append("Accept-Language: ar,en-US;q=0.9,en;q=0.8\r\n")
                append("User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) ")
                append("AppleWebKit/537.36 (KHTML, like Gecko) ")
                append("Chrome/").append(CHROMIUM_MAJOR_VERSION).append(".0.0.0 ")
                append("Safari/537.36 Edg/").append(CHROMIUM_MAJOR_VERSION).append(".0.0.0\r\n")
                append("\r\n")
            }
            output.write(handshake.toByteArray(Charsets.UTF_8))
            output.flush()

            val responseHeader = readHttpHeaders(input)
            val statusLine = responseHeader.lineSequence().firstOrNull().orEmpty()
            if (!statusLine.contains("101")) {
                val codeMatch = Regex("HTTP/\\d\\.\\d\\s+(\\d+)").find(statusLine)?.groupValues?.get(1)
                val label = if (codeMatch != null) "HTTP $codeMatch" else statusLine.take(50)
                return SynthesisResult(null, "رفض اتصال Edge ($label)")
            }

            val timestamp = isoTimestamp()
            val configMsg = "X-Timestamp:$timestamp\r\n" +
                "Content-Type:application/json; charset=utf-8\r\n" +
                "Path:speech.config\r\n\r\n" +
                """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
            sendTextFrame(output, configMsg)

            val safeRate = ratePercent.coerceIn(-40, 50)
            val safePitch = pitchHz.coerceIn(-40, 40)
            val rateStr = if (safeRate >= 0) "+${safeRate}%" else "${safeRate}%"
            val pitchStr = if (safePitch >= 0) "+${safePitch}Hz" else "${safePitch}Hz"
            val escapedText = escapeXml(cleanText)
            val requestId = UUID.randomUUID().toString().replace("-", "")

            val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='ar-SY'>" +
                "<voice name='$voiceName'>" +
                "<prosody pitch='$pitchStr' rate='$rateStr' volume='+0%'>$escapedText</prosody>" +
                "</voice></speak>"

            val ssmlMsg = "X-RequestId:$requestId\r\n" +
                "Content-Type:application/ssml+xml\r\n" +
                "X-Timestamp:${timestamp}Z\r\n" +
                "Path:ssml\r\n\r\n" +
                ssml
            sendTextFrame(output, ssmlMsg)

            val audioOut = ByteArrayOutputStream()
            val fragText = ByteArrayOutputStream()
            val fragBin = ByteArrayOutputStream()
            var fragOpcode = 0
            var framesRead = 0

            while (framesRead < 400) {
                val frame = readFrame(input) ?: break
                framesRead++

                val effectiveOpcode = if (frame.opcode == 0) fragOpcode else frame.opcode
                when (frame.opcode) {
                    8 -> break // Close frame
                    9 -> { // Ping -> Pong
                        sendControlFrame(output, 10, frame.payload)
                        continue
                    }
                    10 -> continue // Pong
                    1 -> {
                        fragOpcode = 1
                        fragText.write(frame.payload)
                        if (frame.fin) {
                            val msg = fragText.toString("UTF-8")
                            fragText.reset()
                            fragOpcode = 0
                            if (msg.contains("Path:turn.end")) break
                        }
                    }
                    2 -> {
                        fragOpcode = 2
                        fragBin.write(frame.payload)
                        if (frame.fin) {
                            val data = fragBin.toByteArray()
                            fragBin.reset()
                            fragOpcode = 0
                            extractAudioBytes(data)?.let { audioOut.write(it) }
                        }
                    }
                    0 -> {
                        if (effectiveOpcode == 1) {
                            fragText.write(frame.payload)
                            if (frame.fin) {
                                val msg = fragText.toString("UTF-8")
                                fragText.reset()
                                fragOpcode = 0
                                if (msg.contains("Path:turn.end")) break
                            }
                        } else if (effectiveOpcode == 2) {
                            fragBin.write(frame.payload)
                            if (frame.fin) {
                                val data = fragBin.toByteArray()
                                fragBin.reset()
                                fragOpcode = 0
                                extractAudioBytes(data)?.let { audioOut.write(it) }
                            }
                        }
                    }
                }
            }

            runCatching { sendControlFrame(output, 8, ByteArray(0)) }

            val bytes = audioOut.toByteArray()
            if (bytes.size < 256) {
                SynthesisResult(null, "لم تصل بيانات صوت من Edge")
            } else {
                SynthesisResult(bytes, null)
            }
        } catch (e: Exception) {
            SynthesisResult(null, "Edge: ${e.message?.take(70) ?: "خطأ اتصال"}")
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun extractAudioBytes(frameData: ByteArray): ByteArray? {
        if (frameData.size < 2) return null
        val headerLen = ((frameData[0].toInt() and 0xFF) shl 8) or (frameData[1].toInt() and 0xFF)
        val audioStart = 2 + headerLen
        if (audioStart >= frameData.size) return null
        val headerText = String(frameData, 2, minOf(headerLen, frameData.size - 2), Charsets.UTF_8)
        if (!headerText.contains("Path:audio")) return null
        return frameData.copyOfRange(audioStart, frameData.size)
    }

    private fun readHttpHeaders(input: InputStream): String {
        val out = ByteArrayOutputStream()
        var state = 0
        while (out.size() < 16384) {
            val b = input.read()
            if (b == -1) break
            out.write(b)
            when (state) {
                0 -> if (b == '\r'.code) state = 1
                1 -> state = if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> state = if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) break else state = if (b == '\r'.code) 1 else 0
            }
        }
        return out.toString("UTF-8")
    }

    private data class WsFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readFrame(input: InputStream): WsFrame? {
        val b0 = input.read()
        if (b0 == -1) return null
        val b1 = input.read()
        if (b1 == -1) return null

        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var payloadLen = (b1 and 0x7F).toLong()

        if (payloadLen == 126L) {
            val ext = readExactly(input, 2) ?: return null
            payloadLen = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
        } else if (payloadLen == 127L) {
            val ext = readExactly(input, 8) ?: return null
            var len = 0L
            for (i in 0 until 8) {
                len = (len shl 8) or (ext[i].toLong() and 0xFFL)
            }
            payloadLen = len
        }

        if (payloadLen < 0 || payloadLen > 4 * 1024 * 1024) return null

        val maskKey = if (masked) readExactly(input, 4) ?: return null else null
        val payload = readExactly(input, payloadLen.toInt()) ?: return null
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return WsFrame(fin, opcode, payload)
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray? {
        val buf = ByteArray(count)
        var read = 0
        while (read < count) {
            val n = input.read(buf, read, count - read)
            if (n <= 0) return null
            read += n
        }
        return buf
    }

    private fun sendTextFrame(output: OutputStream, text: String) {
        sendMaskedFrame(output, 1, text.toByteArray(Charsets.UTF_8))
    }

    private fun sendControlFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        sendMaskedFrame(output, opcode, payload)
    }

    private fun sendMaskedFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        val out = ByteArrayOutputStream()
        out.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len < 126 -> out.write(0x80 or len)
            len < 65536 -> {
                out.write(0x80 or 126)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(0x80 or 127)
                val l = len.toLong()
                for (i in 7 downTo 0) {
                    out.write(((l shr (i * 8)) and 0xFFL).toInt())
                }
            }
        }
        val mask = ByteArray(4)
        SecureRandom().nextBytes(mask)
        out.write(mask)
        for (i in payload.indices) {
            out.write((payload[i].toInt() xor mask[i % 4].toInt()) and 0xFF)
        }
        output.write(out.toByteArray())
        output.flush()
    }

    private fun generateSecMsGec(): String {
        val unixSec = System.currentTimeMillis() / 1000L
        var ticks = unixSec + WIN_EPOCH_OFFSET_SEC
        ticks -= ticks % 300L
        val ticks100ns = ticks * 10_000_000L
        val raw = "$ticks100ns$TRUSTED_CLIENT_TOKEN"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.US_ASCII))
        return digest.joinToString("") { "%02X".format(it) }
    }

    private fun isoTimestamp(): String {
        val fmt = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    private fun escapeXml(input: String): String {
        return input
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }
}
