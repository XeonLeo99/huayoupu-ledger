package net.ankio.ledger.capture

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.*
import net.ankio.ledger.core.Capture
import net.ankio.ledger.core.NotificationBillParser
import net.ankio.ledger.core.NotificationProfitParser
import net.ankio.ledger.core.Source
import net.ankio.ledger.data.PendingValuations
import net.ankio.ledger.data.RecurringPlans
import net.ankio.ledger.ledger

/** Optional, read-only fallback for payments that never expose a success page. */
class PaymentNotificationService : NotificationListenerService() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    override fun onListenerConnected() { connected=true;ServiceStatusNotification.sync(this);ledger.changed() }
    override fun onListenerDisconnected() { connected=false;ServiceStatusNotification.sync(this);ledger.changed() }

    override fun onNotificationPosted(sbn:StatusBarNotification) {
        val channel=ChannelSettings.Channel.NOTIFICATION
        val channels=ledger.channels
        val supportsBill=NotificationBillParser.supports(sbn.packageName)
        val supportsProfit=NotificationProfitParser.supports(sbn.packageName)
        if(!channels.enabled(channel) || (!supportsBill && !supportsProfit) ||
            sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY!=0)return
        if(!connected) {
            if(!channels.permitted(channel))return
            connected=true
        }
        val generation=channels.generation(channel)
        val now=System.currentTimeMillis()
        if(sbn.postTime !in (now-300_000)..(now+10_000))return
        val extras=sbn.notification.extras
        val title=extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()?.take(160).orEmpty()
        val subText=extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim()?.take(160).orEmpty()
        val bigText=extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()?.take(1200).orEmpty()
        val plainText=extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()?.take(1200).orEmpty()
        val extraLines=extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
            ?.mapNotNull { it?.toString()?.trim()?.takeIf(String::isNotBlank)?.take(300) }
            .orEmpty()
        val text=buildList {
            if(title.isNotBlank()) add(title)
            if(subText.isNotBlank()) add(subText)
            if(bigText.isNotBlank()) add(bigText)
            if(plainText.isNotBlank()) add(plainText)
            addAll(extraLines)
        }.distinct().joinToString("\n").take(2000)
        if(text.isBlank())return
        val bill=if(supportsBill) NotificationBillParser.parse(sbn.packageName,text,sbn.postTime) else null
        if(bill!=null) {
            val eventKey="notification:"+java.util.UUID.nameUUIDFromBytes(
                listOf(sbn.key,sbn.postTime,bill.amountCents,bill.merchant,bill.transactionId).joinToString("\u0000").toByteArray())
            val evidence="扣款 ¥"+net.ankio.ledger.core.Money.format(requireNotNull(bill.amountCents))
            scope.launch {
                val allowed=(connected || channels.permitted(channel)) && channels.enabled(channel) && channels.generation(channel)==generation && channels.permitted(channel)
                if(!allowed)return@launch
                if(runCatching { RecurringPlans(ledger.store).matchAndRecordNotification(bill,text,eventKey) }.getOrDefault(false)) {
                    ledger.executionLog.event("notification","sip","matched_transfer",org.json.JSONObject().put("package",sbn.packageName))
                    ledger.changed()
                    return@launch
                }
                val ingested=ledger.coordinator.acceptRecognition(Capture(Source.NOTIFICATION,sbn.packageName,evidence,sbn.postTime),bill,eventKey=eventKey,requireReview=true) {
                    (connected || channels.permitted(channel)) && channels.enabled(channel) && channels.generation(channel)==generation && channels.permitted(channel)
                }
                ledger.executionLog.event("notification","bill",ingested.javaClass.simpleName,org.json.JSONObject().put("package",sbn.packageName))
            }
            return
        }
        val profit=if(supportsProfit) NotificationProfitParser.parse(sbn.packageName,text,sbn.postTime) else null
        if(profit!=null) {
            scope.launch {
                if(!(connected || channels.permitted(channel)) || !channels.enabled(channel) || channels.generation(channel)!=generation || !channels.permitted(channel))return@launch
                val staged=PendingValuations(ledger.store).stage(
                    sbn.packageName,
                    profit.providerLabel,
                    profit.deltaCents,
                    profit.occurredAt,
                    profit.summary,
                )
                ledger.executionLog.event("notification","profit",if(staged!=null)"staged" else "duplicate",org.json.JSONObject().put("package",sbn.packageName))
                if(staged!=null) ledger.changed()
            }
            return
        }
        ledger.executionLog.event("notification","parse","ignored",org.json.JSONObject().put("package",sbn.packageName).put("textLength",text.length))
    }
    override fun onDestroy() { connected=false;ServiceStatusNotification.sync(this);scope.cancel();super.onDestroy() }

    companion object {
        @Volatile internal var connected=false
            private set
    }
}
