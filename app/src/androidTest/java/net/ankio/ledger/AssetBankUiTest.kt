package net.ankio.ledger

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.core.app.ApplicationProvider
import androidx.lifecycle.Lifecycle
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import net.ankio.ledger.ui.MainActivity
import net.ankio.ledger.capture.ServiceStatusNotification
import net.ankio.ledger.core.*
import net.ankio.ledger.data.LedgerAccount
import net.ankio.ledger.data.LedgerRecord
import net.ankio.ledger.data.PendingValuations
import net.ankio.ledger.data.RecurringPlans
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AssetBankUiTest {
    @Test fun blankNameAndMissingBalanceExplainTheirRequiredFields() {
        val app=ApplicationProvider.getApplicationContext<LedgerApp>();val before=app.store.accounts().map { it.id }.toSet()
        try { ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val ui=WebUiProbe(scenario);ui.ready();ui.run("go('assets');document.querySelector('#add-account').click();document.querySelector('#account-kind').value='wechat';document.querySelector('#account-kind').dispatchEvent(new Event('change'));document.querySelector('#account-name').value='';document.querySelector('#account-amount').value='';document.querySelector('#account-form').requestSubmit()")
            ui.await("document.querySelector('#account-name').getAttribute('aria-invalid')==='true'")
            assertEquals("请输入账户名称",ui.text("document.querySelector('#account-name-error').textContent"))
            ui.run("document.querySelector('#account-name').value='微信';document.querySelector('#account-form').requestSubmit()")
            ui.await("document.querySelector('#account-amount').getAttribute('aria-invalid')==='true'")
            assertEquals("请输入余额，可填 0",ui.text("document.querySelector('#account-amount-error').textContent"))
            ui.run("document.querySelector('#account-amount').value='0';document.querySelector('#account-form').requestSubmit()")
            ui.await("!document.querySelector('#sheet').open")
            val saved=app.store.accounts().last { it.kind=="wechat" && it.amountCents==0L }
            assertEquals("微信",saved.name)
            for((kind,name) in listOf("bank_ccb" to "建设银行","custom" to "其他账户")) {
                ui.run("editAccount();document.querySelector('#account-kind').value='${if(kind.startsWith("bank_"))"bank" else kind}';document.querySelector('#account-kind').dispatchEvent(new Event('change'));document.querySelector('#account-bank').value='$kind';document.querySelector('#account-bank').dispatchEvent(new Event('change'));document.querySelector('#account-amount').value='oops';document.querySelector('#account-form').requestSubmit()")
                ui.await("document.querySelector('#account-amount').getAttribute('aria-invalid')==='true'")
                assertEquals(before.size+if(kind=="bank_ccb")1 else 2,app.store.accounts().size)
                ui.run("document.querySelector('#account-amount').value='12.34';document.querySelector('#account-form').requestSubmit()")
                ui.await("!document.querySelector('#sheet').open")
                assertEquals(name,app.store.accounts().last { it.kind==kind && it.id !in before }.name)
            }
        } } finally {app.store.accounts().filter { it.id !in before }.forEach { app.store.deleteAccount(it.id) };app.changed()}
    }
    @Test fun pausedActivityDoesNotRebuildInvisibleLedgerOnRevision() {
        val app=ApplicationProvider.getApplicationContext<LedgerApp>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web=WebUiProbe(scenario);web.ready()
            web.run("window.__backgroundRefreshes=0;window.__originalLedgerEvent=LedgerUI.event;LedgerUI.event=function(type,data){if(type==='refresh')window.__backgroundRefreshes++;return window.__originalLedgerEvent(type,data)}")
            var activity:MainActivity?=null
            scenario.onActivity { activity=it }
            scenario.moveToState(Lifecycle.State.CREATED)
            val latch=java.util.concurrent.CountDownLatch(1)
            var count=""
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                activity!!.webView.evaluateJavascript("window.__backgroundRefreshes=0",null)
            }
            app.changed();android.os.SystemClock.sleep(300)
            androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
                activity!!.webView.evaluateJavascript("window.__backgroundRefreshes") { count=it;latch.countDown() }
            }
            assertTrue(latch.await(5,java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("0",count)
            scenario.moveToState(Lifecycle.State.RESUMED)
            web.await("window.__backgroundRefreshes>0")
        }
    }

    @Test fun selectedBankPersistsThroughEditorAndShowsOfflineLogo() {
        val app=ApplicationProvider.getApplicationContext<LedgerApp>()
        var id=0L
        try { ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web=WebUiProbe(scenario);web.ready()
            web.run("go('assets');document.querySelector('#add-account').click()")
            web.await("!!document.querySelector('#account-form')")
            web.run("document.querySelector('#account-kind').value='bank';document.querySelector('#account-kind').dispatchEvent(new Event('change'));document.querySelector('#account-bank').value='bank_bocom';document.querySelector('#account-bank').dispatchEvent(new Event('change'));document.querySelector('#account-name').value='界面测试交通卡';document.querySelector('#account-amount').value='123.45';document.querySelector('#account-form').requestSubmit()")
            web.await("accounts.some(a=>a.name==='界面测试交通卡'&&a.kind==='bank_bocom')")
            id=web.value("accounts.find(a=>a.name==='界面测试交通卡').id").toLong()
            web.await("document.querySelector('[data-account=\"$id\"] .account-bank-logo')?.naturalWidth>0")
            web.run("editAccount($id)")
            assertEquals("bank_bocom",web.text("document.querySelector('#account-bank').value"))
            web.await("document.querySelector('[data-account-kind=bank]').classList.contains('selected')")
        } } finally { if(id>0)app.store.deleteAccount(id);app.changed() }
    }

    @Test fun bankSelectionIsDependentAndPreservesCustomName() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web=WebUiProbe(scenario);web.ready()
            web.run("go('assets');editAccount();document.querySelector('#account-kind').value='bank';document.querySelector('#account-kind').dispatchEvent(new Event('change'))")
            web.await("document.querySelector('#account-bank') && !document.querySelector('#account-bank-field').hidden")
            assertEquals("15",web.value("document.querySelector('#account-bank').options.length"))
            web.run("document.querySelector('#account-bank').value='bank_icbc';document.querySelector('#account-bank').dispatchEvent(new Event('change'))")
            assertEquals("工商银行",web.text("document.querySelector('#account-name').value"))
            web.run("document.querySelector('#account-name').value='工资卡';document.querySelector('#account-bank').value='bank_ccb';document.querySelector('#account-bank').dispatchEvent(new Event('change'))")
            assertEquals("工资卡",web.text("document.querySelector('#account-name').value"))
            web.run("document.querySelector('#account-kind').value='cash';document.querySelector('#account-kind').dispatchEvent(new Event('change'))")
            assertEquals("true",web.value("document.querySelector('#account-bank-field').hidden"))
        }
    }

    @Test fun directionPrecedesCurrencyInEditorAndLedger() {
        val app=ApplicationProvider.getApplicationContext<LedgerApp>()
        val now=System.currentTimeMillis()
        val record=app.store.saveEdited(LedgerRecord(capture=Capture(Source.MANUAL,"manual","",now),
            bill=ParsedBill(2250,Direction.EXPENSE,"符号测试057","餐饮",now,null,true,"",true),state=RecordState.POSTED))
        try { ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val web=WebUiProbe(scenario);web.ready();web.run("newDraft();updateAmountSign()")
            assertEquals("− ¥",web.text("document.querySelector('#amount-sign').textContent"))
            web.run("go('ledger');query='符号测试057';month=localMonth(Date.now());filter='expense';viewKey='';refresh()")
            assertEquals("− ¥ 22.5",web.text("document.querySelector('.entry-amount').textContent"))
            web.run("showCategoryDetails('餐饮','expense')")
            assertEquals("− ¥ 22.5",web.text("document.querySelector('[data-category-record=\"${record.id}\"] strong').textContent"))
            app.store.saveEdited(record.copy(bill=record.bill.copy(direction=Direction.INCOME)));app.changed()
            web.run("closeSheet();filter='income';viewKey='';refresh()")
            assertEquals("+ ¥ 22.5",web.text("document.querySelector('.entry-amount').textContent"))
        } } finally { app.store.delete(record.id);app.changed() }
    }

    @Test fun pendingValuationConfirmFloatingSipPlanAndSnapshotPrefillWorkInWebUi() {
        val app = ApplicationProvider.getApplicationContext<LedgerApp>()
        val bank = app.store.saveAccount(LedgerAccount(name = "招行Ui", kind = "bank_cmb", amountCents = 100_000))
        val invest = app.store.saveAccount(LedgerAccount(name = "财富基金Ui", kind = "invest", amountCents = 50_000))
        val pending = PendingValuations(app.store).stage(
            PaymentApps.ALIPAY, "支付宝", 2550L, System.currentTimeMillis(), "收益播报 +¥25.50",
        )!!
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario); web.ready()
                web.run("go('assets');refresh();AccountExperience.assets()")
                web.await("!!document.querySelector('[data-pending-confirm=\"${pending.uid}\"]')")
                web.run("document.querySelector('[data-pending-acc=\"${pending.uid}\"]').value='${invest.uid}';document.querySelector('[data-pending-confirm=\"${pending.uid}\"]').click()")
                web.await("!document.querySelector('#pending-valuations-card')")
                assertEquals(52_550L, app.store.getAccount(invest.id)!!.amountCents)

                web.run("document.querySelector('#recurring-entry').click()")
                web.await("!!document.querySelector('#new-recurring-plan')")
                web.run("document.querySelector('#new-recurring-plan').click()")
                web.await("!!document.querySelector('#rec-match-notif')")
                web.run("document.querySelector('#rec-match-notif').click()")
                web.await("!document.querySelector('#rec-keywords-wrap').hidden && document.querySelector('#rec-schedule-wrap').hidden")
                web.run("document.querySelector('#rec-name').value='实扣Ui测试';document.querySelector('#rec-from').value='${bank.uid}';document.querySelector('#rec-to').value='${invest.uid}';document.querySelector('#rec-keywords').value='沪深300';document.querySelector('#rec-amount').value='250';document.querySelector('#recurring-form').requestSubmit()")
                web.await("recurringPlans.some(p=>p.name==='实扣Ui测试'&&p.matchByNotification===true)")
                val savedPlan = RecurringPlans(app.store).list().single { it.name == "实扣Ui测试" }
                assertTrue(savedPlan.matchByNotification)
                assertEquals("沪深300", savedPlan.matchKeywords)
                assertEquals(25_000L, savedPlan.amountCents)

                web.run("closeSheet();document.querySelector('[data-account=\"${invest.id}\"]').click()")
                web.await("!!document.querySelector('#account-calibrate')")
                web.run("document.querySelector('#account-calibrate').click()")
                web.await("!!document.querySelector('#val-ocr-btn')")
                web.run("LedgerUI.event('wealthSnapshot',{accountUid:'${invest.uid}',marketValue:'530.00',dailyDelta:'4.50'})")
                assertEquals("4.50", web.text("document.querySelector('#val-input').value"))
                assertTrue(web.text("document.querySelector('#val-note').value").contains("530.00"))
            }
        } finally {
            PendingValuations(app.store).list().forEach { PendingValuations(app.store).dismiss(it.uid) }
            RecurringPlans(app.store).list().filter { it.name == "实扣Ui测试" }.forEach { RecurringPlans(app.store).delete(it.uid) }
            app.store.deleteAccount(invest.id)
            app.store.deleteAccount(bank.id)
            app.changed()
        }
    }

    @Test fun runtimeHideFromRecentsAndStatusBarNotificationToggleAndPublish() {
        val app = ApplicationProvider.getApplicationContext<LedgerApp>()
        val manager = app.getSystemService(NotificationManager::class.java)
        val activityManager = app.getSystemService(ActivityManager::class.java)
        val prevHide = app.channels.hideFromRecents()
        val prevStatus = app.channels.statusNotification()
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val web = WebUiProbe(scenario); web.ready()
                web.run("go('settings')")
                web.await("document.querySelector('#settings').classList.contains('mobile-active') && !!document.querySelector('#toggle-hide-recents') && !!document.querySelector('#toggle-status-notif')")
                assertEquals("true", web.value("document.querySelector('#settings .payment-settings')?.classList.contains('notification-settings')"))
                assertFalse("!/(OCR|识别模型|API Key|远端|云端)/i.test(...) must hold",
                    web.value("Boolean(/(OCR|识别模型|API Key|远端|云端)/i.test(document.querySelector('#settings').textContent))") == "true")

                fun waitUntil(check: () -> Boolean) {
                    val deadline = android.os.SystemClock.elapsedRealtime() + 5_000
                    while (!check() && android.os.SystemClock.elapsedRealtime() < deadline) {
                        android.os.SystemClock.sleep(50)
                    }
                    assertTrue(check())
                }

                web.run("document.querySelector('#toggle-hide-recents').click()")
                web.await("document.querySelector('#toggle-hide-recents').getAttribute('aria-checked')==='true'")
                assertTrue(app.channels.hideFromRecents())
                waitUntil {
                    activityManager.appTasks.any {
                        (it.taskInfo.baseIntent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0
                    }
                }

                web.run("document.querySelector('#toggle-hide-recents').click()")
                web.await("document.querySelector('#toggle-hide-recents').getAttribute('aria-checked')==='false'")
                assertFalse(app.channels.hideFromRecents())
                waitUntil {
                    activityManager.appTasks.none {
                        (it.taskInfo.baseIntent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS) != 0
                    }
                }

                web.run("document.querySelector('#toggle-status-notif').click()")
                web.await("document.querySelector('#toggle-status-notif').getAttribute('aria-checked')==='true'")
                assertTrue(app.channels.statusNotification())
                if (manager.areNotificationsEnabled()) {
                    assertTrue(ServiceStatusNotification.publish(app, accessibilityConnected = true, notificationRunning = false))
                    waitUntil { manager.activeNotifications.any { it.id == ServiceStatusNotification.NOTIFICATION_ID } }
                    val active = manager.activeNotifications.firstOrNull { it.id == ServiceStatusNotification.NOTIFICATION_ID }?.notification
                    assertNotNull(active)
                    assertTrue(active!!.flags and Notification.FLAG_ONGOING_EVENT != 0)
                    assertEquals(ServiceStatusNotification.CHANNEL_ID, active.channelId)
                    assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(active.channelId).importance)
                    assertEquals("花有谱 · 记账服务运行中", active.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())

                    // Turn off toggle -> sync cancels status notification cleanly.
                    web.run("document.querySelector('#toggle-status-notif').click()")
                    web.await("document.querySelector('#toggle-status-notif').getAttribute('aria-checked')==='false'")
                    waitUntil { manager.activeNotifications.none { it.id == ServiceStatusNotification.NOTIFICATION_ID } }
                }
            }
        } finally {
            app.channels.setHideFromRecents(prevHide)
            app.channels.setStatusNotification(prevStatus)
            ServiceStatusNotification.sync(app)
            app.changed()
        }
    }
}
