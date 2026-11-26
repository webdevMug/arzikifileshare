package com.arziki.fileshare

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Keeps Arziki Files Share running when the app is minimized: sharing, the connection to the
 * other device and transfers all continue while the notification is showing.
 */
class KeepAliveService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val core = (application as ArzikiApp).core

        if (intent?.action == ACTION_STOP) {
            core.shutdown()
            releaseLocks()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Background activity", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = buildNotification(core.statusText())
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }

        // Keep the CPU and WiFi awake only while something is really being shared or transferred.
        if (core.sharing || core.hasActiveTransfers()) acquireLocks() else releaseLocks()
        return START_NOT_STICKY
    }

    private fun buildNotification(text: String): Notification {
        val open = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
        val openPi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = Intent(this, KeepAliveService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopAction = Notification.Action.Builder(Icon.createWithResource(this, R.drawable.ic_stat), "Stop", stopPi).build()
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Arziki Files Share")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(stopAction)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            if (wake == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val w = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "arziki:transfer")
                w.setReferenceCounted(false)
                w.acquire()
                wake = w
            }
        } catch (e: Exception) {
            // not fatal
        }
        try {
            if (wifi == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val l = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "arziki:wifi")
                l.setReferenceCounted(false)
                l.acquire()
                wifi = l
            }
        } catch (e: Exception) {
            // not fatal
        }
    }

    private fun releaseLocks() {
        try { wake?.release() } catch (e: Exception) { }
        try { wifi?.release() } catch (e: Exception) { }
        wake = null
        wifi = null
    }

    override fun onDestroy() {
        releaseLocks()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL = "background"
        const val NOTIF_ID = 1
        const val ACTION_STOP = "com.arziki.fileshare.STOP"
    }
}
