package com.osama.netshare

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class DeviceInfo(
    val ip: String,
    val mac: String,
    val usedBytes: Long,
    val quotaMb: Long,
    val blocked: Boolean
) {
    val overQuota: Boolean get() = quotaMb > 0 && usedBytes >= quotaMb * 1024L * 1024L
}

class HotspotService : Service() {

    companion object {
        const val ACTION_START = "com.osama.netshare.START"
        const val ACTION_STOP = "com.osama.netshare.STOP"
        const val PROXY_PORT = 8888
        private const val CHANNEL_ID = "netshare"
        private const val NOTIF_ID = 1

        @Volatile var running: Boolean = false
        @Volatile var ssid: String = ""
        @Volatile var passphrase: String = ""
        @Volatile var proxyHost: String = ""
        @Volatile var error: String = ""
        @Volatile var devices: List<DeviceInfo> = emptyList()
    }

    private lateinit var store: DeviceStore
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var proxy: ProxyServer? = null
    private val handler = Handler(Looper.getMainLooper())
    private val ipToMac = ConcurrentHashMap<String, String>()
    private val pendingByIp = ConcurrentHashMap<String, AtomicLong>()

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            pollOnce()
            handler.postDelayed(this, 3000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = DeviceStore(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSharing()
                return START_NOT_STICKY
            }
            else -> {
                if (!running) startSharing()
                return START_NOT_STICKY
            }
        }
    }

    private fun startSharing() {
        error = ""
        createChannel()
        startForeground(NOTIF_ID, buildNotification(0))
        running = true
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        try {
            wifi.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = res
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        try {
                            val cfg = res.softApConfiguration
                            ssid = cfg?.ssid ?: ""
                            passphrase = cfg?.passphrase ?: ""
                        } catch (_: Exception) {
                            fallbackConfig(res)
                        }
                    } else {
                        fallbackConfig(res)
                    }
                    proxyHost = findApIp()
                    startProxy()
                    handler.post(pollRunnable)
                    updateNotification()
                }

                override fun onStopped() {
                    stopSharing()
                }

                override fun onFailed(reason: Int) {
                    error = "hotspot_failed"
                    stopSharing()
                }
            }, Handler(Looper.getMainLooper()))
        } catch (e: SecurityException) {
            error = "perm_needed"
            stopSharing()
        } catch (_: Exception) {
            error = "hotspot_failed"
            stopSharing()
        }
    }

    @Suppress("DEPRECATION")
    private fun fallbackConfig(res: WifiManager.LocalOnlyHotspotReservation) {
        try {
            val cfg = res.wifiConfiguration
            ssid = (cfg?.SSID ?: "").trim('"')
            passphrase = cfg?.preSharedKey ?: ""
        } catch (_: Exception) {
        }
    }

    private fun startProxy() {
        proxy = ProxyServer(PROXY_PORT, object : ProxyServer.TrafficListener {
            override fun onBytes(ip: String, bytes: Long) {
                pendingByIp.getOrPut(ip) { AtomicLong(0) }.addAndGet(bytes)
            }

            override fun isAllowed(ip: String): Boolean {
                val mac = ipToMac[ip] ?: return true
                if (store.isBlocked(mac)) return false
                val quotaMb = store.getQuotaMb(mac)
                if (quotaMb <= 0) return true
                val used = store.getUsedBytes(mac) + (pendingByIp[ip]?.get() ?: 0L)
                return used < quotaMb * 1024L * 1024L
            }
        })
        try {
            proxy?.start()
        } catch (_: Exception) {
            error = "hotspot_failed"
        }
    }

    private fun pollOnce() {
        val entries = ArpScanner.scan()
        for (e in entries) ipToMac[e.ip] = e.mac
        // ترحيل الاستهلاك المعلّق إلى السجل الدائم حسب MAC.
        val it = pendingByIp.entries.iterator()
        while (it.hasNext()) {
            val en = it.next()
            val mac = ipToMac[en.key]
            val bytes = en.value.getAndSet(0)
            if (mac != null && bytes > 0) store.addUsedBytes(mac, bytes)
        }
        devices = entries.map { e ->
            val used = store.getUsedBytes(e.mac) + (pendingByIp[e.ip]?.get() ?: 0L)
            DeviceInfo(e.ip, e.mac, used, store.getQuotaMb(e.mac), store.isBlocked(e.mac))
        }
        updateNotification()
    }

    private fun stopSharing() {
        handler.removeCallbacks(pollRunnable)
        try { reservation?.close() } catch (_: Exception) {}
        reservation = null
        try { proxy?.stop() } catch (_: Exception) {}
        proxy = null
        // ترحيل أي استهلاك متبقٍ.
        for ((ip, counter) in pendingByIp) {
            val mac = ipToMac[ip]
            val bytes = counter.getAndSet(0)
            if (mac != null && bytes > 0) store.addUsedBytes(mac, bytes)
        }
        running = false
        devices = emptyList()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    private fun findApIp(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            var fallback = ""
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    val host = addr.hostAddress ?: continue
                    if (host.contains(":")) continue
                    if (ni.name == "ap0") return host
                    if (fallback.isEmpty() && host.startsWith("192.168.")) fallback = host
                }
            }
            if (fallback.isNotEmpty()) return fallback
        } catch (_: Exception) {
        }
        return "192.168.43.1"
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "مشاركة الإنترنت", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(count: Int): Notification {
        val open = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("مشاركة الإنترنت تعمل")
            .setContentText(if (count > 0) "$count أجهزة متصلة" else "بانتظار اتصال الأجهزة")
            .setSmallIcon(R.drawable.ic_bolt)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification() {
        if (!running) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(devices.size))
    }

    override fun onDestroy() {
        handler.removeCallbacks(pollRunnable)
        try { reservation?.close() } catch (_: Exception) {}
        try { proxy?.stop() } catch (_: Exception) {}
        running = false
        super.onDestroy()
    }
}
