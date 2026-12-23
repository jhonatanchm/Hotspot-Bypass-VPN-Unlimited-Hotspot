package com.example.hotspot_bypass_vpn

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.*
import android.util.Log
import androidx.core.app.NotificationCompat

class HostService : Service() {

    private var proxyServer: ProxyServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private lateinit var p2pManager: WifiP2pManager
    private lateinit var p2pChannel: WifiP2pManager.Channel
    private var preferredBand = 1 // 1 = 2.4GHz, 2 = 5GHz
    private val handler = Handler(Looper.getMainLooper())

    companion object {
        var isServiceRunning = false
    }

    override fun onCreate() {
        super.onCreate()
        p2pManager = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        p2pChannel = p2pManager.initialize(applicationContext, mainLooper, null)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences("bypass_vpn_prefs", Context.MODE_PRIVATE)

        if (intent?.action == "STOP") {
            isServiceRunning = false
            prefs.edit().putBoolean("host_is_running_flag", false).apply()
            stopGroupAndService()
            return START_NOT_STICKY
        }

        val notification = createNotification("Host is active")
        startForegroundCompat(notification)
        acquireLocks()

        if (proxyServer == null) {
            proxyServer = ProxyServer()
            proxyServer?.start()
        }

        if (intent != null) {
            preferredBand = intent.getIntExtra("WIFI_BAND", prefs.getInt("last_wifi_band", 1))
            prefs.edit().putInt("last_wifi_band", preferredBand).apply()

            // Guardar si vienen en extras
            intent.getStringExtra("SSID")?.let {
                if (it.isNotBlank()) prefs.edit().putString("wifi_ssid", it).apply()
            }
            intent.getStringExtra("PASSWORD")?.let {
                if (it.length in 8..63) prefs.edit().putString("wifi_password", it).apply()
            }
        } else {
            preferredBand = prefs.getInt("last_wifi_band", 1)
        }

        isServiceRunning = true
        prefs.edit().putBoolean("host_is_running_flag", true).apply()

        // Siempre recrear el grupo para aplicar SSID/contraseña nuevos
        setupWifiDirectGroup()

        return START_STICKY
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(2, notification)
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupWifiDirectGroup() {
        // Borrar grupo anterior y esperar antes de crear el nuevo
        p2pManager.removeGroup(p2pChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                handler.postDelayed({ createGroupWithPassword(attempt = 1) }, 1500)
            }
            override fun onFailure(reason: Int) {
                handler.postDelayed({ createGroupWithPassword(attempt = 1) }, 800)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun createGroupWithPassword(attempt: Int = 1) {
        val prefs = getSharedPreferences("bypass_vpn_prefs", MODE_PRIVATE)

        var ssid = prefs.getString("wifi_ssid", "DIRECT-HotspotBypass") ?: "DIRECT-HotspotBypass"
        if (!ssid.startsWith("DIRECT-")) ssid = "DIRECT-$ssid"
        if (ssid.length > 32) ssid = ssid.substring(0, 32)

        var password = prefs.getString("wifi_password", "87654321") ?: "87654321"
        if (password.length !in 8..63) password = "87654321"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val frequency = if (preferredBand == 1) 2437 else 5180

                val config = WifiP2pConfig.Builder()
                    .setNetworkName(ssid)
                    .setPassphrase(password)
                    .setGroupOperatingFrequency(frequency)
                    .build()

                p2pManager.createGroup(p2pChannel, config, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        Log.d("HostService", "Grupo creado: $ssid")
                        updateNotification("✓ $ssid | Pass: $password")
                    }

                    override fun onFailure(reason: Int) {
                        Log.e("HostService", "createGroup falló (reason=$reason), intento=$attempt")

                        if (reason == WifiP2pManager.ERROR_BUSY || reason == WifiP2pManager.ERROR_INTERNAL_ERROR) {
                            if (attempt < 3) {
                                handler.postDelayed({ createGroupWithPassword(attempt + 1) }, 2000)
                                return
                            }
                        }
                        createLegacyGroup()
                    }
                })
                return
            } catch (e: Exception) {
                Log.e("HostService", "Builder error: ${e.message}")
            }
        }
        createLegacyGroup()
    }

    @SuppressLint("MissingPermission")
    private fun createLegacyGroup() {
        p2pManager.createGroup(p2pChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                updateNotification("✓ Sharing Active (Auto Password)")
            }
            override fun onFailure(reason: Int) {
                updateNotification("✗ Failed to create group ($reason)")
            }
        })
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d("HostService", "App swiped — scheduling restart...")
        val prefs = getSharedPreferences("bypass_vpn_prefs", Context.MODE_PRIVATE)
        val savedBand = prefs.getInt("last_wifi_band", preferredBand)
        val ssid = prefs.getString("wifi_ssid", "DIRECT-HotspotBypass")
        val password = prefs.getString("wifi_password", "87654321")

        val restartIntent = Intent(applicationContext, HostService::class.java).apply {
            putExtra("WIFI_BAND", savedBand)
            putExtra("SSID", ssid)
            putExtra("PASSWORD", password)
        }
        scheduleServiceRestart(this, restartIntent, requestCode = 1, logTag = "HostService")
        super.onTaskRemoved(rootIntent)
    }

    private fun createNotification(content: String): Notification {
        val channelId = "host_service_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(channelId, "Host Service", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }

        val stopIntent = Intent(this, HostService::class.java).apply { action = "STOP" }
        val stopPendingIntent = PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Hotspot Bypass Host")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Sharing", stopPendingIntent)
            .build()
    }

    private fun updateNotification(content: String) {
        val notification = createNotification(content)
        getSystemService(NotificationManager::class.java).notify(2, notification)
    }

    private fun acquireLocks() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BypassVPN::HostWakeLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock?.isHeld != true) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "BypassVPN::WifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun stopGroupAndService() {
        handler.removeCallbacksAndMessages(null)
        p2pManager.removeGroup(p2pChannel, null)
        stopProxyServer()
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        val prefs = getSharedPreferences("bypass_vpn_prefs", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("host_is_running_flag", false).apply()
        wakeLock?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        stopProxyServer()
        isServiceRunning = false
        super.onDestroy()
    }

    private fun stopProxyServer() {
        proxyServer?.stop()
        proxyServer = null
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
