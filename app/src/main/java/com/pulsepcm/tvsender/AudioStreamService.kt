package com.pulsepcm.tvsender

import okio.ByteString.Companion.toByteString
import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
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
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.min

class AudioStreamService : Service() {

    companion object {
        private const val TAG = "AudioStreamService"
        private const val CHANNEL_ID = "pulsepcm_audio_stream_channel"
        private const val NOTIFICATION_ID = 1001

        private const val SAMPLE_RATE = 16000
        private const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        private const val MONO_CHUNK_BYTES = 640
        private const val LOCAL_TCP_PORT = 8085

        private const val INITIAL_BACKOFF_MS = 500L
        private const val MAX_BACKOFF_MS = 5_000L
        private const val MAX_WS_QUEUE_BYTES = 64L * 1024L
        private const val MIC_GAIN_MULTIPLIER = 4
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var captureJob: Job? = null
    private var cloudJob: Job? = null
    private var localServerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val activeWebSocket = AtomicReference<WebSocket?>(null)
    private val localClients = CopyOnWriteArrayList<Socket>()
    private var serverSocket: ServerSocket? = null

    private val okHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .pingInterval(5, TimeUnit.SECONDS)
            .build()
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireLocks()
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PulsePCM::AudioWakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(lockMode, "PulsePCM::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Lock error: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification("Local (8085) & Cloud Relay Active")
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }

        try {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } catch (e: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (localServerJob?.isActive != true) {
            localServerJob = serviceScope.launch { runLocalTcpServer() }
        }
        if (cloudJob?.isActive != true) {
            cloudJob = serviceScope.launch { runCloudReconnectLoop() }
        }
        if (captureJob?.isActive != true) {
            captureJob = serviceScope.launch { runAudioCaptureLoop() }
        }

        return START_STICKY
    }

    private suspend fun runLocalTcpServer() {
        while (serviceScope.isActive) {
            try {
                serverSocket = ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(LOCAL_TCP_PORT)) }
                while (serviceScope.isActive) {
                    val client = serverSocket?.accept() ?: break
                    client.tcpNoDelay = true
                    localClients.add(client)
                }
            } catch (e: Exception) {
                delay(2000)
            } finally {
                try { serverSocket?.close() } catch (_: Exception) {}
            }
        }
    }

    private suspend fun runCloudReconnectLoop() {
        var backoffMs = INITIAL_BACKOFF_MS
        while (serviceScope.isActive) {
            val serverUrl = PrefsManager.getServerUrl(applicationContext)
            if (serverUrl.startsWith("ws://") || serverUrl.startsWith("wss://")) {
                val ok = connectCloudSession(serverUrl)
                backoffMs = if (ok) INITIAL_BACKOFF_MS else min(backoffMs * 2, MAX_BACKOFF_MS)
            }
            delay(backoffMs)
        }
    }

    private suspend fun connectCloudSession(serverUrl: String): Boolean {
        val closedSignal = CompletableDeferred<Unit>()
        val connected = AtomicBoolean(false)

        val request = try {
            Request.Builder().url(serverUrl).build()
        } catch (e: Exception) {
            return false
        }

        val ws = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected.set(true)
                activeWebSocket.set(webSocket)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                activeWebSocket.compareAndSet(webSocket, null)
                closedSignal.complete(Unit)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                activeWebSocket.compareAndSet(webSocket, null)
                closedSignal.complete(Unit)
            }
        })

        closedSignal.await()
        ws.cancel()
        return connected.get()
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
                    val record = AudioRecord(source, SAMPLE_RATE, channelConfig, AUDIO_FORMAT, bufferSize)
                    if (record.state == AudioRecord.STATE_INITIALIZED) return record to isStereo
                    record.release()
                } catch (_: Exception) {}
            }
        }
        return null
    }

    private suspend fun runAudioCaptureLoop() {
        while (serviceScope.isActive) {
            val setup = createBestAudioRecord()
            if (setup == null) {
                delay(2000)
                continue
            }

            val (audioRecord, isStereo) = setup
            val readChunkSize = if (isStereo) MONO_CHUNK_BYTES * 2 else MONO_CHUNK_BYTES
            val rawBuffer = ByteArray(readChunkSize)
            val monoBuffer = ByteArray(MONO_CHUNK_BYTES)
            var offset = 0

            try {
                audioRecord.startRecording()
                while (serviceScope.isActive) {
                    val read = audioRecord.read(rawBuffer, offset, readChunkSize - offset)
                    if (read > 0) {
                        offset += read
                        if (offset == readChunkSize) {
                            if (isStereo) downmixAndBoost(rawBuffer, monoBuffer) else boostMono(rawBuffer, monoBuffer)
                            broadcastAudio(monoBuffer)
                            offset = 0
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            } finally {
                try {
                    if (audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) audioRecord.stop()
                } catch (_: Exception) {}
                audioRecord.release()
            }
            delay(500)
        }
    }

    private fun broadcastAudio(pcmChunk: ByteArray) {
        // 1. Send to Cloud WebSocket if connected
        val ws = activeWebSocket.get()
        if (ws != null && ws.queueSize() <= MAX_WS_QUEUE_BYTES) {
            ws.send(pcmChunk.toByteString(0, MONO_CHUNK_BYTES))
        }

        // 2. Send to all connected Local Wi-Fi TCP clients
        for (client in localClients) {
            try {
                if (client.isClosed || !client.isConnected) {
                    localClients.remove(client)
                } else {
                    val out: OutputStream = client.getOutputStream()
                    out.write(pcmChunk)
                    out.flush()
                }
            } catch (e: Exception) {
                try { client.close() } catch (_: Exception) {}
                localClients.remove(client)
            }
        }
    }

    private fun downmixAndBoost(stereo: ByteArray, monoOut: ByteArray) {
        var i = 0
        var j = 0
        while (i + 3 < stereo.size && j + 1 < monoOut.size) {
            val left = ((stereo[i + 1].toInt() shl 8) or (stereo[i].toInt() and 0xFF)).toShort().toInt()
            val right = ((stereo[i + 3].toInt() shl 8) or (stereo[i + 2].toInt() and 0xFF)).toShort().toInt()
            val selected = if (abs(right) > abs(left)) right else left
            val boosted = (selected * MIC_GAIN_MULTIPLIER).coerceIn(-32768, 32767)
            monoOut[j] = (boosted and 0xFF).toByte()
            monoOut[j + 1] = ((boosted shr 8) and 0xFF).toByte()
            i += 4
            j += 2
        }
    }

    private fun boostMono(monoIn: ByteArray, monoOut: ByteArray) {
        var i = 0
        while (i + 1 < monoIn.size && i + 1 < monoOut.size) {
            val sample = ((monoIn[i + 1].toInt() shl 8) or (monoIn[i].toInt() and 0xFF)).toShort().toInt()
            val boosted = (sample * MIC_GAIN_MULTIPLIER).coerceIn(-32768, 32767)
            monoOut[i] = (boosted and 0xFF).toByte()
            monoOut[i + 1] = ((boosted shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Audio Stream Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Streams microphone audio locally and to cloud relay"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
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
        captureJob?.cancel()
        cloudJob?.cancel()
        localServerJob?.cancel()
        serviceScope.cancel()
        for (client in localClients) {
            try { client.close() } catch (_: Exception) {}
        }
        localClients.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        releaseLocks()
        okHttpClient.dispatcher.executorService.shutdown()
        okHttpClient.connectionPool.evictAll()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

