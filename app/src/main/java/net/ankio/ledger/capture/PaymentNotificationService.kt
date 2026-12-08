package net.ankio.ledger.capture

import android.app.Notification
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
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
        val supportsContext=NotificationBillParser.supportsCommerceContext(sbn.packageName)
        if(!channels.enabled(channel) || (!supportsBill && !supportsProfit && !supportsContext) ||
            sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY!=0)return
        if(!connected) {
            if(!channels.permitted(channel))return
            connected=true
        }
        val generation=channels.generation(channel)
        val now=System.currentTimeMillis()
        if(sbn.postTime !in (now-300_000)..(now+10_000))return
        val text=extractNotificationText(sbn.notification.extras)
        if(text.isBlank())return
        val commerceClue=if(supportsContext) NotificationBillParser.extractCommerceClue(sbn.packageName,text,sbn.postTime) else null
        if(commerceClue!=null) recentClues.record(commerceClue)
        val parsed=if(supportsBill) NotificationBillParser.parse(sbn.packageName,text,sbn.postTime) else null
        val bill=parsed?.let { raw ->
            val matched=recentClues.matchForBill(raw)
            if(matched!=null && matched.packageName!=sbn.packageName) {
                raw.copy(
                    merchant=matched.merchant,
                    category=NotificationBillParser.inferCategory(matched.merchant,raw.category),
                    reason="已关联同期「${matched.appLabel}」通知商户，请核对",
                )
            } else raw
        }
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
        if(commerceClue!=null) {
            scope.launch {
                if(!(connected || channels.permitted(channel)) || !channels.enabled(channel) || channels.generation(channel)!=generation || !channels.permitted(channel))return@launch
                val enriched=runCatching {
                    ledger.store.enrichPendingNotificationMerchant(
                        commerceClue.postedAt,
                        commerceClue.amountCents,
                        commerceClue.merchant,
                        NotificationBillParser.inferCategory(commerceClue.merchant,"其他"),
                        "已关联同期「${commerceClue.appLabel}」通知商户，请核对",
                    )
                }.getOrDefault(false)
                if(enriched) {
                    ledger.executionLog.event("notification","enrich","matched_commerce",org.json.JSONObject().put("package",sbn.packageName))
                    ledger.changed()
                }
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
    private fun extractNotificationText(extras:Bundle):String {
        val parts=mutableListOf<String>()
        fun addText(value:CharSequence?) {
            val clean=value?.toString()?.trim()?.take(1200).orEmpty()
            if(clean.isNotBlank())parts.add(clean)
        }
        addText(extras.getCharSequence(Notification.EXTRA_TITLE_BIG))
        addText(extras.getCharSequence(Notification.EXTRA_TITLE))
        addText(extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE))
        addText(extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        addText(extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
        addText(extras.getCharSequence(Notification.EXTRA_TEXT))
        addText(extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
        addText(extras.getCharSequence(Notification.EXTRA_INFO_TEXT))
        extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.forEach { addText(it) }
        for(key in listOf(Notification.EXTRA_MESSAGES,Notification.EXTRA_HISTORIC_MESSAGES)) {
            val raw=if(Build.VERSION.SDK_INT>=33) extras.getParcelableArray(key,Parcelable::class.java)
            else @Suppress("DEPRECATION") extras.getParcelableArray(key)
            raw?.filterIsInstance<Bundle>()?.takeLast(4)?.forEach { bundle ->
                val sender=bundle.getCharSequence("sender")?.toString()?.trim().orEmpty()
                val body=bundle.getCharSequence("text")?.toString()?.trim().orEmpty()
                if(sender.isNotBlank() && body.isNotBlank()) addText("$sender：$body") else addText(body)
            }
        }
        return parts.distinct().joinToString("\n").take(2000)
    }

    override fun onDestroy() { connected=false;ServiceStatusNotification.sync(this);scope.cancel();super.onDestroy() }

    companion object {
        private val recentClues=NotificationBillParser.ClueBuffer()

        @Volatile internal var connected=false
            private set
    }
}
