package dev.aiphone

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.*
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import kotlin.concurrent.thread

class AudioDevice(
    private val context: Context,
    private val capture: (Int, ByteArray) -> Unit,
    private val fail: (Int) -> Unit
) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { change ->
            if (change == AudioManager.AUDIOFOCUS_LOSS ||
                change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) fail(R.string.error_focus)
        }.build()
    @Volatile private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var worker: Thread? = null
    private var speakerRequested = false
    @Volatile private var running = false

    private fun format(rate: Int, mask: Int) = AudioFormat.Builder()
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(mask).build()

    fun start() {
        check(context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        if (manager.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            fail(R.string.error_focus)
            return
        }
        // Voice communication otherwise defaults to the telephone earpiece.
        val speaker = manager.availableCommunicationDevices.first {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        }
        speakerRequested = manager.setCommunicationDevice(speaker)
        check(speakerRequested)
        val mono = AudioFormat.CHANNEL_IN_MONO
        val minimum = AudioRecord.getMinBufferSize(16000, mono, AudioFormat.ENCODING_PCM_16BIT)
        check(minimum > 0)
        val mic = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setAudioFormat(format(16000, mono)).setBufferSizeInBytes(maxOf(6400, minimum)).build()
        record = mic
        if (AcousticEchoCanceler.isAvailable()) {
            aec = AcousticEchoCanceler.create(mic.audioSessionId)
            aec?.enabled = true
        }
        val out = AudioFormat.CHANNEL_OUT_MONO
        val size = AudioTrack.getMinBufferSize(48000, out, AudioFormat.ENCODING_PCM_16BIT)
        check(size > 0)
        track = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(format(48000, out)).setBufferSizeInBytes(maxOf(size, 7680))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
        // Let short replies start before filling the whole streaming buffer.
        if (BuildConfig.DEBUG) {
            track!!.addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener { output ->
                android.util.Log.d("AIPhoneAudio", "Playback device type: ${output.routedDevice?.type}")
            }, android.os.Handler(context.mainLooper))
        }
        track!!.setStartThresholdInFrames(1)
        track!!.play()
        mic.startRecording()
        check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
        running = true
        worker = thread(name = "phone-mic") {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val pcm = ByteArray(640)
            try {
                while (running) {
                    var offset = 0
                    while (running && offset < pcm.size) {
                        val n = mic.read(pcm, offset, pcm.size - offset, AudioRecord.READ_BLOCKING)
                        check(n > 0)
                        offset += n
                    }
                    if (running) capture(0, pcm)
                }
            } catch (_: Exception) {
                if (running) fail(R.string.error_capture)
            }
        }
    }

    fun position() = track!!.playbackHeadPosition.toLong() and 0xffffffffL

    fun silenced() = manager.isMicrophoneMute || record?.activeRecordingConfiguration?.isClientSilenced == true

    fun play(bytes: ByteArray) = track!!.write(bytes, 0, bytes.size, AudioTrack.WRITE_NON_BLOCKING)

    fun flush() {
        track!!.apply { pause(); flush(); play() }
    }

    fun close() {
        running = false
        try {
            runCatching { record?.stop() }
            worker?.join(1000)
            aec?.release()
            record?.release()
            track?.release()
        } finally {
            if (speakerRequested) manager.clearCommunicationDevice()
            manager.abandonAudioFocusRequest(focus)
        }
    }
}
