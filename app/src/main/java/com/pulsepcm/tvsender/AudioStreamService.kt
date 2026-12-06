package com.pulsepcm.tvsender

import okio.ByteString.Companion.toByteString
import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min

class AudioStreamService : Service() {

    companion object {
        private const val TAG = "AudioStreamService"
        private const val CHANNEL_ID = "pulsepcm_audio_stream_channel"
        private const val NOTIFICATION_ID = 1001

        // Output specification: 16kHz, Mono, 16-bit PCM Little Endian, 20ms chunks
        private const val SAMPLE_RATE = 16000
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val MONO_CHUNK_BYTES = 640 // 16000 * 0.020 * 2 bytes

        // Reconnect & backpressure bounds
        private const val INITIAL_BACKOFF_MS = 1_000L
        private const val MAX_BACKOFF_MS = 30_000L
        private const val MAX_WS_QUEUE_BYTES = 64L * 1024L
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var streamingLoopJob: Job? = null

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "RECORD_AUDIO permission missing; stopping service.")
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification("Streaming microphone audio...")
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }

        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start foreground service: ${e.message}", e)
            stopSelf()
            return START_NOT_STICKY
        }

        if (streamingLoopJob?.isActive != true) {
            streamingLoopJob = serviceScope.launch {
                runReconnectLoop()
            }
        }

        return START_STICKY
    }

    private suspend fun runReconnectLoop() {
        var backoffMs = INITIAL_BACKOFF_MS

        while (serviceScope.isActive) {
            val serverUrl = PrefsManager.getServerUrl(applicationContext)
            var connectedSuccessfully = false

            try {
                connectedSuccessfully = streamSession(serverUrl)
            } catch (e: Exception) {
                Log.w(TAG, "Stream session error: ${e.message}")
            }

            if (!serviceScope.isActive) break

            if (connectedSuccessfully) {
                backoffMs = INITIAL_BACKOFF_MS
            }

            Log.i(TAG, "Reconnecting in ${backoffMs}ms...")
            delay(backoffMs)
            backoffMs = min(backoffMs * 2, MAX_BACKOFF_MS)
        }
    }

    @SuppressLint("MissingPermission")
    private fun createBestAudioRecord(): Pair<AudioRecord, Boolean>? {
        val sources = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                add(MediaRecorder.AudioSource.UNPROCESSED)
            }
            add(MediaRecorder.AudioSource.CAMCORDER)
            add(MediaRecorder.AudioSource.VOICE_RECOGNITION)
            add(MediaRecorder.AudioSource.MIC)
        }

        val configs = listOf(
            AudioFormat.CHANNEL_IN_STEREO to true,
            AudioFormat.CHANNEL_IN_MONO to false
        )

        for ((channelConfig, isStereo) in configs) {
            val minBufSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, channelConfig, AUDIO_FORMAT)
            if (minBufSize <= 0) continue

            val readChunkBytes = if (isStereo) MONO_CHUNK_BYTES * 2 else MONO_CHUNK_BYTES
            val bufferSize = maxOf(minBufSize * 2, readChunkBytes * 8)

            for (source in sources) {
                try {
                    val record = AudioRecord(
                        source,
                        SAMPLE_RATE,
                        channelConfig,
                        AUDIO_FORMAT,
                        bufferSize
                    )
                    if (record.state == AudioRecord.STATE_INITIALIZED) {
                        Log.i(TAG, "Initialized AudioRecord with source=$source, stereo=$isStereo")
                        return record to isStereo
                    }
                    record.release()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed source=$source stereo=$isStereo: ${e.message}")
                }
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private suspend fun streamSession(serverUrl: String): Boolean {
        val openResult = CompletableDeferred<Boolean>()
        val closedSignal = CompletableDeferred<Unit>()
        val isOpen = AtomicBoolean(false)

        val request = try {
            Request.Builder().url(serverUrl).build()
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "Invalid WebSocket URL: $serverUrl", e)
            return false
        }

        val webSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                Log.i(TAG, "WebSocket connected to $serverUrl")
                isOpen.set(true)
                openResult.complete(true)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "WebSocket closed ($code): $reason")
                isOpen.set(false)
                if (!openResult.isCompleted) openResult.complete(false)
                closedSignal.complete(Unit)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WebSocket failure: ${t.message}")
                isOpen.set(false)
                if (!openResult.isCompleted) openResult.complete(false)
                closedSignal.complete(Unit)
            }
        })

        val didOpen = try {
            openResult.await()
        } catch (e: Exception) {
            webSocket.cancel()
            return false
        }

        if (!didOpen) {
            webSocket.cancel()
            return false
        }

        val recordSetup = createBestAudioRecord()
        if (recordSetup == null) {
            Log.e(TAG, "AudioRecord failed to initialize on all sources")
            webSocket.close(1011, "AudioRecord error")
            return true
        }

        val (audioRecord, isStereo) = recordSetup
        val readChunkSize = if (isStereo) MONO_CHUNK_BYTES * 2 else MONO_CHUNK_BYTES

        try {
            audioRecord.startRecording()
            val rawBuffer = ByteArray(readChunkSize)
            val monoBuffer = ByteArray(MONO_CHUNK_BYTES)
            var offset = 0

            while (serviceScope.isActive && isOpen.get() && !closedSignal.isCompleted) {
                val read = audioRecord.read(rawBuffer, offset, readChunkSize - offset)
                if (read > 0) {
                    offset += read
                    if (offset == readChunkSize) {
                        val payload = if (isStereo) {
                            downmixStereoToMono(rawBuffer, monoBuffer)
                            monoBuffer
                        } else {
                            rawBuffer
                        }

                        if (webSocket.queueSize() <= MAX_WS_QUEUE_BYTES) {
                            val sent = webSocket.send(payload.toByteString(0, MONO_CHUNK_BYTES))
                            if (!sent) {
                                Log.w(TAG, "WebSocket send returned false; resetting session")
                                break
                            }
                        }
                        offset = 0
                    }
                } else if (read < 0) {
                    Log.e(TAG, "AudioRecord read error: $read")
                    break
                }
            }
        } finally {
            try {
                if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    audioRecord.stop()
                }
            } catch (_: IllegalStateException) {
            }
            audioRecord.release()
            webSocket.close(1000, "Session ended")
        }

        return true
    }

    private fun downmixStereoToMono(stereo: ByteArray, monoOut: ByteArray) {
        var i = 0
        var j = 0
        while (i + 3 < stereo.size && j + 1 < monoOut.size) {
            val left = ((stereo[i + 1].toInt() shl 8) or (stereo[i].toInt() and 0xFF)).toShort().toInt()
            val right = ((stereo[i + 3].toInt() shl 8) or (stereo[i + 2].toInt() and 0xFF)).toShort().toInt()
            // Pick whichever channel has stronger signal (handles dead Left or Right mic channel)
            val selected = if (abs(right) > abs(left)) right else left
            monoOut[j] = (selected and 0xFF).toByte()
            monoOut[j + 1] = ((selected shr 8) and 0xFF).toByte()
            i += 4
            j += 2
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Audio Stream Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Streams microphone audio to PulsePCM WebSocket server"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(contentText: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("PulsePCM Audio Relay")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    override fun onDestroy() {
        streamingLoopJob?.cancel()
        serviceScope.cancel()
        okHttpClient.dispatcher.executorService.shutdown()
        okHttpClient.connectionPool.evictAll()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}