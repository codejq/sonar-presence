package com.sonarpresence.recorder

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.File
import kotlin.concurrent.thread

/** Plays a saved float32 recording through the speaker. */
class WavPlayer(private val onEnd: () -> Unit) {
    @Volatile private var playing = false
    private var worker: Thread? = null

    val isPlaying get() = playing

    fun play(file: File) {
        stop()
        playing = true
        worker = thread(name = "wav-player") {
            try {
                WavStream(file).use { wav ->
                    val minBuf = AudioTrack.getMinBufferSize(wav.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
                    val track = AudioTrack.Builder()
                        .setAudioAttributes(AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                        .setAudioFormat(AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(wav.sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                        .setBufferSizeInBytes(maxOf(minBuf, 16384))
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                    try {
                        track.play()
                        val buf = FloatArray(4096)
                        while (playing) {
                            val n = wav.read(buf)
                            if (n <= 0) break
                            track.write(buf, 0, n, AudioTrack.WRITE_BLOCKING)
                        }
                        if (playing) track.stop() else track.pause()
                    } finally {
                        track.release()
                    }
                }
            } catch (e: Exception) {
                // unreadable file: just end
            } finally {
                playing = false
                onEnd()
            }
        }
    }

    fun stop() {
        playing = false
        worker?.join(1000)
        worker = null
    }
}
