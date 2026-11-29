package com.osama.netshare

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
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
    val remainingBytes: Long get() = if (quotaMb > 0) {
        (quotaMb * 1024L * 1024L - usedBytes).coerceAtLeast(0L)
    } else -1L
}

/**
 * v2.0: يستخدم نقطة اتصال الهاتف نفسها (الاسم وكلمة المرور كما هي في إعدادات
 * الهاتف) — أندرويد لا يسمح لأي تطبيق بتشغيل نقطة الاتصال النظامية أو قراءة
 * كلمة مرورها، لذلك يشغّلها المستخدم بنفسه مرة واحدة من الإعدادات، والتطبيق
 * يكتفي بمراقبة الأجهزة المتصلة وحساب استهلاكها عبر البروكسي المدمج.
 */
class HotspotService : Service() {

    companion object {
        const val ACTION_START = "com.osama.netshare.START"
        const val ACTION_STOP = "com.osama.netshare.STOP"
        const val PROXY_PORT = 8888
        private const val CHANNEL_ID = "netshare"
        private const val NOTIF_ID = 1

        @Volatile var running: Boolean = false
        @Volatile var hotspotOn: Boolean = false
        @Volatile var proxyHost: String = ""
        @Volatile var error: String = ""
        @Volatile var devices: List<DeviceInfo> = emptyList()

        /** هل نقطة اتصال الهاتف تعمل؟ محاولة عبر WifiManager، وإلا عبر واجهة الشبكة. */
        fun isHotspotOn(context: Context): Boolean {
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            try {
                val m = WifiManager::class.java.getMethod("isWifiApEnabled")
                val res = m.invoke(wifi) as? Boolean
                if (res != null) return res
            } catch (_: Exception) {
            }
            return isApInterfaceUp()
        }

        private fun isApInterfaceUp(): Boolean {
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces.hasMoreElements()) {
                    val ni = ifaces.nextElement()
                    if (!ni.isUp || ni.isLoopback) continue
                    val name = ni.name ?: continue
                    if (name == "ap0" || name == "wlan1" || name.startsWith("ap")) {
                        for (addr in ni.inetAddresses) {
                            val host = addr.hostAddress ?: continue
                            if (!host.contains(":")) return true
                        }
                    }
                }
            } catch (_: Exception) {
            }
            return false
        }
    }

    private lateinit var store: DeviceStore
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
        hotspotOn = isHotspotOn(this)
        proxyHost = findApIp()
        startProxy()
        if (error.isNotEmpty()) {
            stopSharing()
            return
        }
        handler.post(pollRunnable)
        updateNotification()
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
            error = "proxy_failed"
        }
    }

    private fun pollOnce() {
        hotspotOn = isHotspotOn(this)
        if (proxyHost.isEmpty() || proxyHost == "192.168.43.1") {
            val ip = findApIp()
            if (ip.isNotEmpty()) proxyHost = ip
        }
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
        try { proxy?.stop() } catch (_: Exception) {}
        proxy = null
        // ترحيل أي استهلاك متبقٍ.
        for ((ip, counter) in pendingByIp) {
            val mac = ipToMac[ip]
            val bytes = counter.getAndSet(0)
            if (mac != null && bytes > 0) store.addUsedBytes(mac, bytes)
        }
        running = false
        hotspotOn = false
        proxyHost = ""
        devices = emptyList()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) {}
        stopSelf()
    }

    /** عنوان الهاتف على شبكة نقطة الاتصال (عادة 192.168.43.1). */
    private fun findApIp(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces()
            var fallback = ""
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name ?: continue
                for (addr in ni.inetAddresses) {
                    val host = addr.hostAddress ?: continue
                    if (host.contains(":")) continue
                    if (name == "ap0" || name == "wlan1" || name.startsWith("ap")) return host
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
        val text = when {
            !hotspotOn -> "نقطة الاتصال متوقفة — شغّلها من الإعدادات"
            count > 0 -> "$count أجهزة متصلة"
            else -> "بانتظار اتصال الأجهزة"
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("مشاركة الإنترنت تعمل")
            .setContentText(text)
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
        try { proxy?.stop() } catch (_: Exception) {}
        running = false
        super.onDestroy()
    }
}
