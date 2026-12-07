package dev.azula.vmhost

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * One low-importance notification per guest port the phone shows, grouped with the hosting
 * notification (compute-guest-ports D5). **Open** goes to `http://localhost:PORT/` in the
 * browser, **Close** comes back to [HostService]; a port the phone couldn't take has neither's
 * Open. Runs in `:vmhost`.
 */
internal class PortNotifier(private val ctx: Context, private val smallIcon: Int) : PortPublisherCore.Notifier {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init {
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Guest ports", NotificationManager.IMPORTANCE_LOW))
    }

    override fun show(note: PortNote) {
        val b = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(smallIcon)
            .setContentTitle(note.text)
            .setGroup(GROUP)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        if (note.canOpen) {
            val open = PendingIntent.getActivity(
                ctx, note.port, Intent(Intent.ACTION_VIEW, Uri.parse("http://localhost:${note.port}/")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            b.setContentIntent(open).setAutoCancel(false)
            b.addAction(Notification.Action.Builder(null, "Open", open).build())
        }
        // One PendingIntent per port: the data URI keeps Intent.filterEquals apart, the request code is belt and braces.
        val close = PendingIntent.getService(
            ctx, note.port,
            Intent(ctx, HostService::class.java).setAction(HostProtocol.ACTION_CLOSE_PORT)
                .setData(Uri.parse("azula-port:${note.port}")).putExtra(HostProtocol.EXTRA_PORT, note.port),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        b.addAction(Notification.Action.Builder(null, "Close", close).build())
        runCatching { nm.notify(tag(note.port), NOTIFICATION_ID, b.build()) }
    }

    override fun cancel(port: Int) {
        runCatching { nm.cancel(tag(port), NOTIFICATION_ID) }
    }

    private fun tag(port: Int) = "port-$port"

    companion object {
        const val CHANNEL_ID = "vmhost-ports"
        /** The hosting notification joins this group. */
        const val GROUP = "dev.azula.vmhost.HOSTING"
        /** Distinct from the hosting notification's 7301 and SelfGrantNotifier's 7311/7312; the tag tells ports apart. */
        private const val NOTIFICATION_ID = 7302

        /** Clears what a previous `:vmhost` process left behind when it died. */
        fun clearStale(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            runCatching {
                nm.activeNotifications.filter { it.notification.channelId == CHANNEL_ID }.forEach { nm.cancel(it.tag, it.id) }
            }
        }
    }
}
