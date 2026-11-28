package com.osama.netshare

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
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
        val list = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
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
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locOn = try {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) { true }
        if (!locOn) {
            Toast.makeText(this, R.string.location_off, Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, R.string.perm_needed, Toast.LENGTH_LONG).show()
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

    private fun refreshUi() {
        val running = HotspotService.running
        binding.tvStatus.text = if (running) getString(R.string.status_running) else getString(R.string.status_stopped)
        binding.tvSsid.text = HotspotService.ssid.ifEmpty { "—" }
        binding.tvPass.text = HotspotService.passphrase.ifEmpty { "—" }
        binding.tvProxy.text = if (running && HotspotService.proxyHost.isNotEmpty()) {
            "${HotspotService.proxyHost}:${HotspotService.PROXY_PORT}"
        } else "—"
        binding.btnToggle.text = if (running) getString(R.string.stop_share) else getString(R.string.start_share)

        val err = HotspotService.error
        if (err.isNotEmpty() && err != lastErrorShown) {
            lastErrorShown = err
            val msg = when (err) {
                "perm_needed" -> getString(R.string.perm_needed)
                else -> getString(R.string.hotspot_failed)
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }

        val list = HotspotService.devices
        binding.tvEmpty.visibility = if (list.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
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
            b.tvIp.text = d.ip
            b.tvMac.text = d.mac
            val quotaText = if (d.quotaMb > 0) DeviceStore.formatBytes(d.quotaMb * 1024L * 1024L) else "بلا حد"
            b.tvUsage.text = "المستخدم: ${DeviceStore.formatBytes(d.usedBytes)} / الحصة: $quotaText"
            b.pbUsage.progress = if (d.quotaMb > 0) {
                ((d.usedBytes * 100) / (d.quotaMb * 1024L * 1024L)).toInt().coerceIn(0, 100)
            } else 0
            b.tvState.text = when {
                d.blocked -> "محظور"
                d.overQuota -> "تجاوز الحصة"
                else -> ""
            }
            b.btnQuota.setOnClickListener { onQuota(d) }
        }
    }
}
