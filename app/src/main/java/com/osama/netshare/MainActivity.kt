package com.osama.netshare

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.osama.netshare.databinding.ActivityMainBinding
import com.osama.netshare.databinding.DialogQuotaBinding
import com.osama.netshare.databinding.ItemDeviceBinding

/**
 * v2.0: يستخدم نقطة اتصال الهاتف النظامية نفسها — الاسم وكلمة المرور كما هي
 * في إعدادات الهاتف. التطبيق لا يستطيع تشغيلها بنفسه (أندرويد لا يسمح بذلك)،
 * فيفتح صفحة إعداداتها بضغطة واحدة، ثم يراقب الأجهزة ويحسب استهلاكها.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: DeviceStore
    private val adapter = DeviceAdapter { showQuotaDialog(it) }
    private val refreshHandler = Handler(Looper.getMainLooper())
    private var lastErrorShown = ""

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { tryStartSharing() }

    private val refreshRunnable = object : Runnable {
        override fun run() {
            refreshUi()
            refreshHandler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = DeviceStore(this)

        binding.rvDevices.layoutManager = LinearLayoutManager(this)
        binding.rvDevices.adapter = adapter

        binding.btnToggle.setOnClickListener {
            if (HotspotService.running) {
                startService(Intent(this, HotspotService::class.java).apply {
                    action = HotspotService.ACTION_STOP
                })
            } else {
                requestPermsAndStart()
            }
        }

        binding.btnHotspotSettings.setOnClickListener { openHotspotSettings() }

        binding.btnCopyProxy.setOnClickListener {
            val proxy = binding.tvProxy.text.toString()
            if (proxy.isBlank() || proxy == "—") return@setOnClickListener
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("proxy", proxy))
            Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshHandler.post(refreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        refreshHandler.removeCallbacks(refreshRunnable)
    }

    private fun neededPermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun requestPermsAndStart() {
        val missing = neededPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            tryStartSharing()
        } else {
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private fun tryStartSharing() {
        if (!HotspotService.isHotspotOn(this)) {
            Toast.makeText(this, R.string.hotspot_needed, Toast.LENGTH_LONG).show()
            openHotspotSettings()
            return
        }
        lastErrorShown = ""
        val intent = Intent(this, HotspotService::class.java).apply {
            action = HotspotService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun openHotspotSettings() {
        val tether = Intent("android.settings.TETHER_SETTINGS")
        val fallback = Intent(Settings.ACTION_WIRELESS_SETTINGS)
        try {
            if (tether.resolveActivity(packageManager) != null) startActivity(tether)
            else startActivity(fallback)
        } catch (_: Exception) {
            try { startActivity(fallback) } catch (_: Exception) {}
        }
    }

    private fun isMobileDataOn(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val caps = cm.getNetworkCapabilities(cm.activeNetwork)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) { false }
    }

    private fun refreshUi() {
        val running = HotspotService.running
        val hotspotOn = if (running) HotspotService.hotspotOn else HotspotService.isHotspotOn(this)
        val dataOn = isMobileDataOn()

        binding.tvHotspotState.text = if (hotspotOn) getString(R.string.hotspot_on) else getString(R.string.hotspot_off)
        binding.tvHotspotState.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (hotspotOn) R.color.chip_green else R.color.chip_gray)
        )
        binding.tvDataState.text = if (dataOn) getString(R.string.data_on) else getString(R.string.data_off)
        binding.tvDataState.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (dataOn) R.color.chip_green else R.color.chip_red)
        )
        binding.btnHotspotSettings.visibility = if (hotspotOn) View.GONE else View.VISIBLE

        binding.tvProxy.text = if (running && HotspotService.proxyHost.isNotEmpty()) {
            "${HotspotService.proxyHost}:${HotspotService.PROXY_PORT}"
        } else "—"
        binding.btnToggle.text = if (running) getString(R.string.stop_share) else getString(R.string.start_share)

        val err = HotspotService.error
        if (err.isNotEmpty() && err != lastErrorShown) {
            lastErrorShown = err
            val msg = when (err) {
                "proxy_failed" -> getString(R.string.proxy_failed)
                else -> getString(R.string.hotspot_failed)
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }

        val list = HotspotService.devices
        binding.tvEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        adapter.submit(list)
    }

    private fun showQuotaDialog(device: DeviceInfo) {
        val db = DialogQuotaBinding.inflate(LayoutInflater.from(this))
        db.tvDeviceInfo.text = "${device.ip} — ${device.mac}"
        db.etQuota.setText(if (device.quotaMb > 0) device.quotaMb.toString() else "0")
        db.cbBlock.isChecked = device.blocked

        db.btnReset.setOnClickListener {
            store.resetUsed(device.mac)
            Toast.makeText(this, "تم تصفير الاستهلاك", Toast.LENGTH_SHORT).show()
        }

        AlertDialog.Builder(this)
            .setView(db.root)
            .setPositiveButton(R.string.save) { _, _ ->
                val mb = db.etQuota.text.toString().toLongOrNull() ?: 0L
                store.setQuotaMb(device.mac, mb)
                store.setBlocked(device.mac, db.cbBlock.isChecked)
                refreshUi()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private class DeviceAdapter(
        private val onQuota: (DeviceInfo) -> Unit
    ) : RecyclerView.Adapter<DeviceAdapter.Holder>() {

        private var items: List<DeviceInfo> = emptyList()

        fun submit(list: List<DeviceInfo>) {
            items = list
            notifyDataSetChanged()
        }

        class Holder(val b: ItemDeviceBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val b = ItemDeviceBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return Holder(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val d = items[position]
            val b = holder.b
            val ctx = holder.itemView.context
            b.tvIp.text = d.ip
            b.tvMac.text = d.mac
            val quotaText = if (d.quotaMb > 0) DeviceStore.formatBytes(d.quotaMb * 1024L * 1024L) else "بلا حد"
            b.tvUsage.text = "المستخدم: ${DeviceStore.formatBytes(d.usedBytes)} / الحصة: $quotaText"
            b.tvRemaining.text = if (d.quotaMb > 0) {
                "المتبقي: ${DeviceStore.formatBytes(d.remainingBytes)}"
            } else "المتبقي: بلا حد"
            val pct = if (d.quotaMb > 0) {
                ((d.usedBytes * 100) / (d.quotaMb * 1024L * 1024L)).toInt().coerceIn(0, 100)
            } else 0
            b.pbUsage.progress = pct
            val barColor = when {
                d.blocked || d.overQuota -> ContextCompat.getColor(ctx, R.color.bar_red)
                pct >= 70 -> ContextCompat.getColor(ctx, R.color.bar_amber)
                else -> ContextCompat.getColor(ctx, R.color.bar_green)
            }
            b.pbUsage.progressTintList = ColorStateList.valueOf(barColor)
            b.tvState.text = when {
                d.blocked -> "محظور"
                d.overQuota -> "انتهت الحصة"
                pct >= 70 && d.quotaMb > 0 -> "قاربت على الانتهاء"
                else -> ""
            }
            b.btnQuota.setOnClickListener { onQuota(d) }
        }
    }
}
