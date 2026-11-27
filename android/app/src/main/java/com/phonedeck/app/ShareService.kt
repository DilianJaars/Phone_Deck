package com.phonedeck.app

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Display
import okhttp3.*
import org.json.JSONObject
import org.webrtc.*
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

/** Screen capture + signalling + WebRTC. Never log codes, messages, typed text or frames here. */
class ShareService : Service() {
    companion object {
        const val START = "start"
        const val STOP = "stop"
        const val ALLOW = "allow"
        const val DENY = "deny"
        var running = false
        var pending = false
        var code: String? = null
        var status = "Not sharing"
        var listener: (() -> Unit)? = null
    }

    private val main = Handler(Looper.getMainLooper())
    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private var socket: WebSocket? = null
    private var egl: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var helper: SurfaceTextureHelper? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var peer: PeerConnection? = null
    private var channel: DataChannel? = null
    private val pendingIce = mutableListOf<IceCandidate>()
    private var remoteSet = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            START -> if (!running) start(intent)
            ALLOW -> if (pending) decide("allow", "Connecting…")
            DENY -> if (pending) decide("deny", "Waiting for laptop")
            else -> stopSelf()
        }
        if (!running) stopSelf()
        return START_NOT_STICKY
    }

    private fun decide(type: String, newStatus: String) {
        pending = false
        send(JSONObject().put("type", type))
        update(newStatus)
    }

    @Suppress("DEPRECATION")
    private fun start(intent: Intent) {
        val url = intent.getStringExtra("url") ?: return
        val permission: Intent = (if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra("projection", Intent::class.java)
        } else intent.getParcelableExtra("projection")) ?: return

        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("sharing", "Screen sharing", NotificationManager.IMPORTANCE_LOW))
        manager.createNotificationChannel(NotificationChannel("requests", "Connection requests", NotificationManager.IMPORTANCE_HIGH))

        // The foreground notification must exist before the projection is used.
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification("Starting…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(1, notification("Starting…"))
        running = true

        try {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(applicationContext).createInitializationOptions()
            )
            val eglBase = EglBase.create().also { egl = it }
            factory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
                .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
                .createPeerConnectionFactory()
            val screen = ScreenCapturerAndroid(permission, object : MediaProjection.Callback() {
                override fun onStop() { main.post { stopSelf() } }
            })
            capturer = screen
            helper = SurfaceTextureHelper.create("capture", eglBase.eglBaseContext)
            source = factory!!.createVideoSource(true)
            screen.initialize(helper, applicationContext, source!!.capturerObserver)
            val size = captureSize()
            screen.startCapture(size.x, size.y, 30)
            track = factory!!.createVideoTrack("screen", source)
        } catch (e: Exception) {
            stopSelf()
            running = false
            return
        }
        connect(url)
    }

    @Suppress("DEPRECATION")
    private fun captureSize(): Point {
        val real = Point()
        getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(real)
        val scale = minOf(1f, 1280f / maxOf(real.x, real.y))
        return Point((real.x * scale).toInt() and 1.inv(), (real.y * scale).toInt() and 1.inv())
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val size = captureSize()
        capturer?.changeCaptureFormat(size.x, size.y, 30) // handles rotation
    }

    private fun connect(url: String) {
        update("Connecting to server…")
        socket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(JSONObject().put("type", "host").toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                main.post { if (running) try { handle(JSONObject(text)) } catch (e: Exception) { endSession() } }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = lost()
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost()
        })
    }

    /** No silent reconnect: if the server goes away, sharing stops. */
    private fun lost() {
        main.post {
            if (running) {
                android.widget.Toast.makeText(this, "PhoneDeck lost the server. Sharing stopped.", android.widget.Toast.LENGTH_LONG).show()
                stopSelf()
            }
        }
    }

    private fun handle(m: JSONObject) {
        when (m.getString("type")) {
            "code" -> { closePeer(); pending = false; code = m.getString("code"); update("Waiting for laptop") }
            "request" -> { pending = true; update("A laptop wants to connect") }
            "request-cancelled" -> { pending = false; update("Waiting for laptop") }
            "start" -> { code = null; startPeer(m) }
            "viewer-left" -> { closePeer(); update("Laptop disconnected") }
            "answer" -> peer?.setRemoteDescription(object : Sdp() {
                override fun onSetSuccess() {
                    main.post {
                        remoteSet = true
                        pendingIce.forEach { peer?.addIceCandidate(it) }
                        pendingIce.clear()
                    }
                }
            }, SessionDescription(SessionDescription.Type.ANSWER, m.getString("sdp")))
            "ice" -> {
                val c = m.getJSONObject("candidate")
                val ice = IceCandidate(c.optString("sdpMid"), c.optInt("sdpMLineIndex"), c.getString("candidate"))
                if (remoteSet) peer?.addIceCandidate(ice) else pendingIce.add(ice)
            }
        }
    }

    private fun startPeer(m: JSONObject) {
        closePeer()
        val servers = m.getJSONArray("iceServers")
        val ice = (0 until servers.length()).map {
            val s = servers.getJSONObject(it)
            PeerConnection.IceServer.builder(s.getString("urls"))
                .setUsername(s.optString("username"))
                .setPassword(s.optString("credential"))
                .createIceServer()
        }
        val config = PeerConnection.RTCConfiguration(ice).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val connection = factory!!.createPeerConnection(config, object : PeerConnection.Observer {
            override fun onIceCandidate(c: IceCandidate) {
                send(JSONObject().put("type", "ice").put("candidate", JSONObject()
                    .put("sdpMid", c.sdpMid).put("sdpMLineIndex", c.sdpMLineIndex).put("candidate", c.sdp)))
            }
            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                main.post {
                    if (newState == PeerConnection.PeerConnectionState.CONNECTED) update("A laptop is viewing your screen")
                    if (newState == PeerConnection.PeerConnectionState.FAILED) endSession()
                }
            }
            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(d: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return endSession()
        peer = connection
        connection.addTrack(track, listOf("phonedeck"))
        channel = connection.createDataChannel("control", DataChannel.Init()).also { dc ->
            dc.registerObserver(object : DataChannel.Observer {
                override fun onBufferedAmountChange(previous: Long) {}
                override fun onStateChange() {}
                override fun onMessage(buffer: DataChannel.Buffer) {
                    if (buffer.binary || buffer.data.remaining() > 4096) return
                    val bytes = ByteArray(buffer.data.remaining()).also { buffer.data.get(it) }
                    main.post { if (channel === dc) control(String(bytes, Charsets.UTF_8)) }
                }
            })
        }
        connection.createOffer(object : Sdp() {
            override fun onCreateSuccess(description: SessionDescription) {
                main.post {
                    if (peer !== connection) return@post
                    connection.setLocalDescription(Sdp(), description)
                    send(JSONObject().put("type", "offer").put("sdp", description.description))
                }
            }
        }, MediaConstraints())
    }

    private fun control(text: String) {
        val service = ControlService.instance ?: return reply("control-off")
        try {
            val m = JSONObject(text)
            fun n(key: String) = m.getDouble(key).toFloat().coerceIn(0f, 1f)
            when (m.getString("t")) {
                "tap" -> service.gesture(n("x"), n("y"), n("x"), n("y"), 50)
                "long" -> service.gesture(n("x"), n("y"), n("x"), n("y"), 700)
                "swipe" -> service.gesture(n("x1"), n("y1"), n("x2"), n("y2"), m.getLong("ms").coerceIn(60, 2000))
                "key" -> service.key(m.getString("k"))
                "text" -> if (!service.type(m.getString("s").take(500))) reply("no-field")
            }
        } catch (e: Exception) {
            // Bad message: ignore it, and don't log it.
        }
    }

    private fun reply(text: String) {
        channel?.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false))
    }

    private fun send(json: JSONObject) { socket?.send(json.toString()) }

    private fun endSession() {
        closePeer()
        send(JSONObject().put("type", "kick")) // server replies with a fresh code
    }

    private fun closePeer() {
        channel?.unregisterObserver()
        channel?.dispose()
        channel = null
        peer?.dispose()
        peer = null
        pendingIce.clear()
        remoteSet = false
    }

    private fun update(newStatus: String) {
        status = newStatus
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(1, notification(newStatus))
        if (pending) manager.notify(2, requestNotification()) else manager.cancel(2)
        listener?.invoke()
    }

    private fun action(name: String) = PendingIntent.getService(
        this, name.hashCode(), Intent(this, ShareService::class.java).setAction(name), PendingIntent.FLAG_IMMUTABLE
    )

    private fun open() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun button(label: String, name: String) =
        Notification.Action.Builder(null, label, action(name))
            .apply { if (Build.VERSION.SDK_INT >= 31 && name == ALLOW) setAuthenticationRequired(true) }
            .build()

    private fun notification(text: String) = Notification.Builder(this, "sharing")
        .setSmallIcon(R.drawable.ic_deck)
        .setContentTitle("PhoneDeck is sharing your screen")
        .setContentText(text)
        .setContentIntent(open())
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .addAction(button("Stop", STOP))
        .build()

    private fun requestNotification() = Notification.Builder(this, "requests")
        .setSmallIcon(R.drawable.ic_deck)
        .setContentTitle("Allow laptop connection?")
        .setContentText("Only allow if you just entered the code yourself.")
        .setContentIntent(open())
        .addAction(button("Allow", ALLOW))
        .addAction(button("Deny", DENY))
        .build()

    override fun onDestroy() {
        running = false
        pending = false
        code = null
        status = "Not sharing"
        socket?.close(1000, null)
        closePeer()
        try { capturer?.stopCapture() } catch (e: Exception) {}
        capturer?.dispose()
        track?.dispose()
        source?.dispose()
        helper?.dispose()
        factory?.dispose()
        egl?.release()
        client.dispatcher.executorService.shutdown()
        getSystemService(NotificationManager::class.java).cancel(2)
        listener?.invoke()
        super.onDestroy()
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
