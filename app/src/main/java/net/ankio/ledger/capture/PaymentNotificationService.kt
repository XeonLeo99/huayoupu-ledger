package net.ankio.ledger.capture

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.*
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.NotificationBillParser
import net.ankio.ledger.core.Source
import net.ankio.ledger.ledger

/** Optional, read-only fallback for payments that never expose a success page. */
class PaymentNotificationService : NotificationListenerService() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    override fun onListenerConnected() { connected=true;ledger.changed() }
    override fun onListenerDisconnected() { connected=false;ledger.changed() }

    override fun onNotificationPosted(sbn:StatusBarNotification) {
        val channel=ChannelSettings.Channel.NOTIFICATION
        val channels=ledger.channels
        if(!connected || !channels.enabled(channel) || !NotificationBillParser.supports(sbn.packageName) ||
            sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY!=0)return
        val generation=channels.generation(channel)
        val now=System.currentTimeMillis()
        if(sbn.postTime !in (now-300_000)..(now+10_000))return
        val extras=sbn.notification.extras
        val title=extras.getCharSequence(Notification.EXTRA_TITLE)?.take(160)?.toString().orEmpty()
        val body=(extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.take(1200)?.toString().orEmpty()
        val text=listOf(title,body).filter(String::isNotBlank).joinToString("\n")
        val bill=NotificationBillParser.parse(sbn.packageName,text,sbn.postTime) ?: return
        val eventKey="notification:"+java.util.UUID.nameUUIDFromBytes(
            listOf(sbn.key,sbn.postTime,bill.amountCents,bill.merchant,bill.transactionId).joinToString("\u0000").toByteArray())
        val evidence="扣款 ¥"+net.ankio.ledger.core.Money.format(requireNotNull(bill.amountCents))
        scope.launch {
            ledger.coordinator.acceptRecognition(Capture(Source.NOTIFICATION,sbn.packageName,evidence,sbn.postTime),bill,eventKey=eventKey,requireReview=true) {
                connected && channels.enabled(channel) && channels.generation(channel)==generation && channels.permitted(channel)
            }
        }
    }
    override fun onDestroy() { connected=false;scope.cancel();super.onDestroy() }

    companion object {
        @Volatile internal var connected=false
            private set
    }
}
