package io.github.aman99dex.relaymesh

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import io.github.aman99dex.relaymesh.core.LanTransport
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * A foreground service, because Android stops Bluetooth scans and sockets of background apps within
 * minutes, and a relay is only useful while the screen is off. Safe to start repeatedly: each start
 * adds whatever a newly granted permission or changed setting makes possible.
 */
class MeshService : Service() {
    private val app get() = application as RelayMeshApp
    private var lan: LanTransport? = null
    private var ble: BleTransport? = null
    private var dialed: Pair<String, LanTransport>? = null
    private var multicast: WifiManager.MulticastLock? = null
    /** Opening the database and the sockets is too slow for the main thread, and Room refuses it there. */
    private val worker = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        worker.execute(::addTransports)
        return START_STICKY
    }

    private fun addTransports() {
        if (lan == null) {
            // Without this lock many phones drop incoming broadcasts, and no LAN neighbour would be found.
            multicast = getSystemService(WifiManager::class.java)?.createMulticastLock("relaymesh")?.apply { acquire() }
            lan = LanTransport(LAN_PORT, discoveryPort = DISCOVERY_PORT).also {
                try { app.node.add(it) } catch (e: IOException) { Log.w("RelayMesh", "LAN transport unavailable", e) }
            }
        }
        if (dialed?.first.orEmpty() != app.lanPeer) {
            dialed?.second?.stop()
            dialed = parsePeer(app.lanPeer)?.let { app.lanPeer to LanTransport(port = null, peers = listOf(it)).also(app.node::add) }
        }
        if (ble == null && BleTransport.permitted(this)) ble = BleTransport(this).also(app.node::add)
    }

    override fun onDestroy() {
        worker.execute {
            listOfNotNull(lan, ble, dialed?.second).forEach { it.stop() }
            multicast?.release()
        }
        worker.shutdown()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(RUNNING, "Mesh running", NotificationManager.IMPORTANCE_LOW))
        val n = android.app.Notification.Builder(this, RUNNING)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Relaying messages")
            .setContentText("Looking for nearby devices")
            .setContentIntent(openApp(this))
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) else startForeground(1, n)
    }

    companion object {
        const val LAN_PORT = 47475
        const val DISCOVERY_PORT = 47474
        private const val RUNNING = "running"
        private const val MESSAGES = "messages"

        fun start(context: Context) { context.startForegroundService(Intent(context, MeshService::class.java)) }

        fun parsePeer(s: String): InetSocketAddress? {
            val port = s.substringAfterLast(':', "").toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return s.substringBeforeLast(':').takeIf { it.isNotBlank() }?.let { InetSocketAddress.createUnresolved(it, port) }
        }

        /** Says only that something arrived: the lock screen is no place for a name or a text. */
        fun notifyMessage(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(MESSAGES, "Messages", NotificationManager.IMPORTANCE_HIGH))
            nm.notify(2, android.app.Notification.Builder(context, MESSAGES)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setContentTitle("New message")
                .setAutoCancel(true)
                .setContentIntent(openApp(context))
                .build())
        }

        private fun openApp(context: Context) =
            PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    }
}
