package com.jondude1.cleardash.data

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.jondude1.cleardash.ClearDashApp
import com.jondude1.cleardash.R
import com.jondude1.cleardash.companion.Companion
import com.jondude1.cleardash.ui.MainActivity

/** Keeps the data hub alive while the phone screen is off. */
class DataService : Service() {
    private var holding = false

    /**
     * Wake-word handoff: the Atlas app (a different app on the same phone) sends this
     * broadcast when it hears "Atlas" in the car, and the companion starts listening.
     * Exported on purpose — it must be reachable cross-app; it only starts a
     * conversation, nothing sensitive rides on it.
     */
    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == com.jondude1.cleardash.companion.Companion.ACTION_WAKE) {
                Log.i("DataService", "WAKE broadcast — starting conversation")
                com.jondude1.cleardash.companion.Companion.startConversation()
            }
        }
    }
    private var wakeRegistered = false

    override fun onCreate() {
        super.onCreate()
        com.jondude1.cleardash.companion.Companion.start(this)
        try {
            ContextCompat.registerReceiver(
                this, wakeReceiver, IntentFilter(com.jondude1.cleardash.companion.Companion.ACTION_WAKE),
                ContextCompat.RECEIVER_EXPORTED,
            )
            wakeRegistered = true
        } catch (e: Exception) {
            Log.w("DataService", "Could not register WAKE receiver: ${e.message}")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
                startForeground(1, n, types)
            } else {
                startForeground(1, n)
            }
        } catch (e: Exception) {
            // Missing permission or background-start restriction: keep running without it.
            Log.w("DataService", "startForeground failed: ${e.message}")
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
                }
            } catch (_: Exception) {
            }
        }
        active = true
        if (!holding) {
            holding = true
            DataHub.acquire()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        active = false
        if (wakeRegistered) {
            try { unregisterReceiver(wakeReceiver) } catch (_: Exception) {}
            wakeRegistered = false
        }
        com.jondude1.cleardash.companion.Companion.stop()
        if (holding) {
            holding = false
            DataHub.release()
        }
        super.onDestroy()
    }

    companion object {
        @Volatile var active = false
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, ClearDashApp.CH_SERVICE)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("ClearDash is live")
            .setContentText("Reading GPS, OBD and tires")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
