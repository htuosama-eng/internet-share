package com.osama.netshare

import java.io.File

data class ArpEntry(val ip: String, val mac: String, val iface: String)

object ArpScanner {

    /** يقرأ جدول ARP للنظام ويعيد الأجهزة المتصلة (إدخالات مكتملة فقط). */
    fun scan(): List<ArpEntry> {
        val out = mutableListOf<ArpEntry>()
        try {
            val lines = File("/proc/net/arp").readLines()
            for (line in lines.drop(1)) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size < 6) continue
                val ip = parts[0]
                val flags = parts[2]
                val mac = parts[3].uppercase()
                val iface = parts[5]
                if (flags != "0x2") continue
                if (mac == "00:00:00:00:00:00") continue
                out.add(ArpEntry(ip, mac, iface))
            }
        } catch (_: Exception) {
        }
        return out
    }
}
