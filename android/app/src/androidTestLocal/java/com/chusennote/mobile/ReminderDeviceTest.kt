package com.chusennote.mobile

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import com.chusennote.engine.EngineClock
import com.chusennote.engine.EngineError
import com.chusennote.engine.EngineNetwork
import com.chusennote.engine.JSONValue
import com.chusennote.engine.SimpleDate
import com.chusennote.local.LocalBackend
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.URLEncoder

/**
 * Reminders on a real device: state with a reminder due today is saved where
 * the app keeps it, then the app's own alarm receiver must post the
 * notification and set the alarm for the next reminder.
 */
@RunWith(AndroidJUnit4::class)
class ReminderDeviceTest {
    @get:Rule
    val notifications: GrantPermissionRule =
        if (Build.VERSION.SDK_INT >= 33) GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS) else GrantPermissionRule.grant()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    private class CannedPage(val url: String, val html: String) : EngineNetwork {
        override fun requestHTML(url: String, params: List<Pair<String, String>>): String =
            if (params.isEmpty() && url == this.url) html else throw EngineError("unreachable: $url")

        override fun requestJSON(url: String, headers: Map<String, String>, jsonBody: JSONValue?): JSONValue =
            throw EngineError("no JSON in tests")
    }

    private fun japanese(date: SimpleDate): String {
        val weekday = "月火水木金土日"[(date.ordinal - 1).mod(7)]
        return "${date.year}年${date.month}月${date.day}日（$weekday）"
    }

    private fun post(backend: LocalBackend, path: String, fields: Map<String, String>) =
        backend.respond("POST", path, fields.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" })

    @Test
    fun alarmReceiverPostsDueRemindersAndSetsTheNextAlarm() {
        EngineClock.override = null
        val today = EngineClock.today
        val url = "https://official.example/reminder-test"
        // A round whose results are tomorrow (a reminder due today) and whose
        // general sale is in 20 days (a reminder 13 days from now).
        val html = """
            <html><head><title>Reminder Test Musical</title></head><body>
            <h1>Reminder Test Musical</h1>
            <p>公演期間：${japanese(today.adding(40))}～${japanese(today.adding(50))}</p>
            <p>会場 東京 Example Theatre</p>
            <p>【オフィシャル先行】受付期間：${japanese(today.adding(-5))}12:00～${japanese(today.adding(-2))}23:59 抽選結果：${japanese(today.adding(1))}</p>
            <p>一般発売 ${japanese(today.adding(20))}</p>
            </body></html>
        """.trimIndent()

        // The app's own backend and file, reading canned pages. (The app can
        // already be running one: Android sends a fresh install
        // BOOT_COMPLETED when it first starts.)
        val file = File(File(context.filesDir, "chusennote"), "local.json")
        file.delete()
        val setup = LocalBackend(file, CannedPage(url, html), AlarmReminders(context))
        Standalone.replaceForTesting(setup)
        val watchId = JSONValueId(post(setup, "/api/watchlist", mapOf("keyword" to "Reminder Test Musical")))
        post(setup, "/api/sources", mapOf("watch" to watchId, "url" to url, "label" to "Official"))
        post(setup, "/api/run", mapOf("kind" to "event"))
        post(setup, "/api/subscriptions", mapOf("watch" to watchId, "scope" to "event_all", "channels" to "feed,push", "lead_days" to "7,1,0"))
        assertTrue("subscribing schedules the sale reminder", alarmIsSet())

        val manager = context.getSystemService(NotificationManager::class.java)!!
        manager.cancelAll()
        // Fire the alarm the way AlarmManager does: a broadcast to the receiver.
        context.sendBroadcast(Intent(context, ReminderReceiver::class.java))
        val deadline = System.currentTimeMillis() + 15_000
        var titles = emptyList<String>()
        while (System.currentTimeMillis() < deadline) {
            titles = manager.activeNotifications.mapNotNull { it.notification.extras.getCharSequence("android.title")?.toString() }
            if (titles.any { it.startsWith("Lottery results announced in 1 day") }) break
            Thread.sleep(250)
        }
        assertTrue(
            "notifications: $titles; recorded: ${setup.state.notifications.map { it.title }}",
            titles.any { it.startsWith("Lottery results announced in 1 day") },
        )
        assertTrue("the next reminder is scheduled", alarmIsSet())
        assertNotNull("state was saved", file.takeIf { it.exists() })
    }

    private fun alarmIsSet(): Boolean = PendingIntent.getBroadcast(
        context, 0, Intent(context, ReminderReceiver::class.java), PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
    ) != null

    @Suppress("FunctionName")
    private fun JSONValueId(json: String): String = org.json.JSONObject(json).getInt("id").toString()
}
