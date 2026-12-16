package com.k2fsa.sherpa.onnx.tts.engine

import android.media.AudioFormat
import com.k2fsa.sherpa.onnx.GenerationConfig
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/*
https://developer.android.com/reference/java/util/Locale#getISO3Language()
https://developer.android.com/reference/java/util/Locale#getISO3Country()

eng, USA,
eng, USA, POSIX
eng,
eng, GBR
afr,
afr, NAM
afr, ZAF
agq
agq, CMR
aka,
aka, GHA
amh,
amh, ETH
ara,
ara, 001
ara, ARE
ara, BHR,
deu
deu, AUT
deu, BEL
deu, CHE
deu, ITA
deu, ITA
deu, LIE
deu, LUX
spa,
spa, 419
spa, ARG,
spa, BRA
fra,
fra, BEL,
fra, FRA,

E  Failed to check TTS data, no activity found for Intent
{ act=android.speech.tts.engine.CHECK_TTS_DATA pkg=com.k2fsa.sherpa.chapter5 })

E Failed to get default language from engine com.k2fsa.sherpa.chapter5
Engine failed voice data integrity check (null return)com.k2fsa.sherpa.chapter5
Failed to get default language from engine com.k2fsa.sherpa.chapter5

*/

class TtsService : TextToSpeechService() {
    private val stopRequested = AtomicBoolean(false)

    override fun onCreate() {
        Log.i(TAG, "onCreate tts service")
        super.onCreate()

        // see https://github.com/Miserlou/Android-SDK-Samples/blob/master/TtsEngine/src/com/example/android/ttsengine/RobotSpeakTtsService.java#L68
        onLoadLanguage(TtsEngine.lang, "", "")
        if (TtsEngine.lang2 != null) {
            onLoadLanguage(TtsEngine.lang2, "", "")
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy tts service")
        super.onDestroy()
    }

    // Pali (pli) is not among Android's locales (Locale.getAvailableLocales()), so the default
    // onGetVoices() finds no voice at all for this engine, and no app asks for "pli": apps such as
    // T2S ask for the device's or the text's language and get LANG_NOT_SUPPORTED ("Speech engine
    // is not responding"). Its one voice takes a request in any language and reads it as Pali.
    private fun isPali(): Boolean = TtsEngine.lang == "pli"

    private fun supports(lang: String): Boolean =
        lang == TtsEngine.lang || lang == TtsEngine.lang2 || isPali()

    // https://developer.android.com/reference/kotlin/android/speech/tts/TextToSpeechService#onislanguageavailable
    override fun onIsLanguageAvailable(_lang: String?, _country: String?, _variant: String?): Int {
        val lang = _lang ?: ""

        if (supports(lang)) {
            return TextToSpeech.LANG_AVAILABLE
        }

        return TextToSpeech.LANG_NOT_SUPPORTED
    }

    // The engine's own voice, for a language Android has no locale for (see isPali).
    override fun onGetVoices(): List<Voice> {
        if (!isPali()) {
            return super.onGetVoices()
        }
        return listOfNotNull(TtsEngine.lang, TtsEngine.lang2).map {
            val locale = Locale(it)
            Voice(locale.toLanguageTag(), locale, Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, false, emptySet())
        }
    }

    // TextToSpeech.setLanguage() takes the voice of this name from onGetVoices(): for any language, that one voice.
    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? {
        if (!isPali()) {
            return super.onGetDefaultVoiceNameFor(lang, country, variant)
        }
        return Locale(TtsEngine.lang!!).toLanguageTag()
    }

    override fun onGetLanguage(): Array<String> {
        return arrayOf(TtsEngine.lang!!, "", "")
    }

    // https://developer.android.com/reference/kotlin/android/speech/tts/TextToSpeechService#onLoadLanguage(kotlin.String,%20kotlin.String,%20kotlin.String)
    override fun onLoadLanguage(_lang: String?, _country: String?, _variant: String?): Int {
        Log.i(TAG, "onLoadLanguage: $_lang, $_country")
        val lang = _lang ?: ""

        return if (supports(lang)) {
            Log.i(TAG, "creating tts, lang :$lang")
            TtsEngine.createTts(application)
            TextToSpeech.LANG_AVAILABLE
        } else {
            Log.i(TAG, "lang $lang not supported, tts engine lang: ${TtsEngine.lang}, ${TtsEngine.lang2}")
            TextToSpeech.LANG_NOT_SUPPORTED
        }
    }

    override fun onStop() {
        stopRequested.set(true)
    }

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (request == null || callback == null) return

        // Reset for this request. Native inference itself is not interruptible,
        // but streamed audio is discarded as soon as Android requests a stop.
        stopRequested.set(false)

        val language = request.language
        val country = request.country
        val variant = request.variant
        val text = request.charSequenceText.toString()
        val rate = runCatching { request.speechRate }.getOrDefault(-1)
        val engineSpeed = if (rate > 0) {
            (rate / 100.0f).coerceIn(MIN_TTS_SPEED, MAX_TTS_SPEED)
        } else {
            TtsEngine.speed
        }

        if (onIsLanguageAvailable(language, country, variant) == TextToSpeech.LANG_NOT_SUPPORTED) {
            callback.error()
            callback.done()
            return
        }

        try {
            val tts = TtsEngine.tts ?: throw IllegalStateException("TTS engine has not been initialized")
            val startStatus = callback.start(tts.sampleRate(), AudioFormat.ENCODING_PCM_16BIT, 1)
            if (startStatus != TextToSpeech.SUCCESS) {
                callback.error()
                return
            }
            if (stopRequested.get() || text.isBlank()) return

            val genConfig = GenerationConfig(sid = TtsEngine.speakerId, speed = engineSpeed)
            var genText = text
            if (TtsEngine.usePhonemize) {
                genConfig.phonemeCodepoints = TtsEngine.phonemize(text)
                genText = ""
            }

            val maxBytes = callback.maxBufferSize
            val chunkBytes = maxBytes - (maxBytes % 2)
            if (chunkBytes < 2) {
                throw IllegalStateException("TTS callback buffer too small: $maxBytes")
            }
            val samplesPerChunk = chunkBytes / 2
            var streamedSamples = 0
            var deliveryFailed = false

            Log.i(TAG, "Starting callback-streamed synthesis: chars=${text.length}, speed=$engineSpeed")

            // Deliver each native audio chunk immediately instead of waiting for
            // generateWithConfig() to finish building the complete audio buffer.
            tts.generateWithConfigAndCallback(genText, genConfig) { samples ->
                if (stopRequested.get() || deliveryFailed) {
                    0
                } else if (samples.isEmpty()) {
                    1
                } else {
                    var sampleOffset = 0
                    var keepGoing = true

                    while (sampleOffset < samples.size && keepGoing && !stopRequested.get()) {
                        val sampleCount = minOf(samplesPerChunk, samples.size - sampleOffset)
                        val byteCount = sampleCount * 2
                        val pcmBuffer = ByteArray(byteCount)

                        for (i in 0 until sampleCount) {
                            val normalized = samples[sampleOffset + i].coerceIn(-1.0f, 1.0f)
                            val pcm = (normalized * 32767.0f).toInt()
                            val out = i * 2
                            pcmBuffer[out] = (pcm and 0xff).toByte()
                            pcmBuffer[out + 1] = ((pcm shr 8) and 0xff).toByte()
                        }

                        val status = callback.audioAvailable(pcmBuffer, 0, byteCount)
                        if (status != TextToSpeech.SUCCESS) {
                            Log.i(TAG, "Android TTS stopped accepting streamed audio: status=$status")
                            deliveryFailed = true
                            keepGoing = false
                        } else {
                            sampleOffset += sampleCount
                        }
                    }

                    if (keepGoing && !stopRequested.get()) {
                        streamedSamples += samples.size
                        1
                    } else {
                        0
                    }
                }
            }

            Log.i(TAG, "Callback-streamed audio delivered: samples=$streamedSamples")
            if (deliveryFailed || (streamedSamples == 0 && !stopRequested.get())) {
                callback.error()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Callback-streamed TTS synthesis failed", e)
            callback.error()
        } finally {
            // Android requires done() after start() and/or error(), including stop paths.
            callback.done()
        }
    }
}
