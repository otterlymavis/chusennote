package com.chusennote.mobile

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.chusennote.engine.Engine
import com.chusennote.engine.HttpEngineNetwork
import com.chusennote.engine.SearchAPIConfig
import com.chusennote.local.LocalBackend
import com.chusennote.local.ReminderScheduling
import com.chusennote.local.ScheduledReminder
import java.io.File
import java.util.Calendar

/**
 * chusennote local: the app answers its own /api requests on the phone, so
 * it needs no server. MainActivity calls in here only through the methods
 * the server flavor's Standalone also has.
 */
object Standalone {
    @Volatile
    private var shared: LocalBackend? = null

    @JvmStatic
    fun backend(context: Context): LocalRequests = localBackend(context)

    @JvmStatic
    fun localBackend(context: Context): LocalBackend {
        shared?.let { return it }
        synchronized(this) {
            shared?.let { return it }
            val app = context.applicationContext
            val backend = LocalBackend(
                file = File(File(app.filesDir, "chusennote"), "local.json"),
                network = HttpEngineNetwork(),
                reminders = AlarmReminders(app),
                searchConfig = { SearchSettings.current(app) },
                versionName = BuildConfig.VERSION_NAME,
                versionCode = BuildConfig.VERSION_CODE,
            )
            shared = backend
            BackgroundChecks.schedule(app)
            return backend
        }
    }

    /** Tests: makes `backend` the one the app and its receivers use. */
    internal fun replaceForTesting(backend: LocalBackend) {
        synchronized(this) { shared = backend }
    }

    /**
     * Whether a tracked event has gone more than 6 hours without a check (the
     * app re-checks events when it opens; artists wait for the background job).
     */
    @JvmStatic
    fun needsCheck(context: Context): Boolean = localBackend(context).needsCheck(Engine.WATCH_KIND_EVENT)

    @JvmStatic
    fun searchProviders(): Array<String> = SearchAPIConfig.PROVIDERS.toTypedArray()

    @JvmStatic
    fun searchProviderNames(): Array<String> = SearchAPIConfig.PROVIDERS.map { PROVIDER_NAMES[it] ?: it }.toTypedArray()

    @JvmStatic
    fun searchProvider(context: Context): String = SearchSettings.provider(context)

    @JvmStatic
    fun setSearchProvider(context: Context, provider: String) = SearchSettings.setProvider(context, provider)

    @JvmStatic
    fun searchAPIKey(context: Context): String = SearchSettings.apiKey(context)

    @JvmStatic
    fun setSearchAPIKey(context: Context, key: String) = SearchSettings.setAPIKey(context, key)

    @JvmStatic
    fun searchStatus(context: Context): String {
        val config = SearchSettings.current(context) ?: return "Using built-in search."
        return "Using ${PROVIDER_NAMES[config.provider] ?: config.provider}."
    }

    private val PROVIDER_NAMES = mapOf("tavily" to "Tavily", "brave" to "Brave", "bing" to "Bing", "serpapi" to "SerpApi")
}

/**
 * The optional search API the user enters in Settings. The key is kept in
 * encrypted preferences; the provider name in plain ones.
 */
object SearchSettings {
    private const val PREFS = "chusennote_local"
    private const val SECURE_PREFS = "chusennote_local_secure"
    private const val PROVIDER = "search_provider"
    private const val API_KEY = "search_api_key"
    @Volatile
    private var memoryKey = ""

    fun provider(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PROVIDER, "tavily") ?: "tavily"

    fun setProvider(context: Context, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PROVIDER, value).apply()
    }

    fun apiKey(context: Context): String = secure(context)?.getString(API_KEY, "") ?: memoryKey

    fun setAPIKey(context: Context, value: String) {
        val trimmed = value.trim()
        val prefs = secure(context)
        if (prefs != null) prefs.edit().putString(API_KEY, trimmed).apply() else memoryKey = trimmed
    }

    fun current(context: Context): SearchAPIConfig? {
        val config = SearchAPIConfig(provider(context), apiKey(context))
        return if (config.isUsable) config else null
    }

    private fun secure(context: Context): SharedPreferences? = try {
        val key = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(
            context, SECURE_PREFS, key,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    } catch (_: Exception) {
        // Without a working keystore the key lives only in memory.
        null
    }
}

/**
 * Reminders as notifications at 9:00 on their day. One alarm is kept, for
 * the soonest reminder; when it fires, the receiver records and shows what is
 * due and sets the alarm for the next one.
 */
class AlarmReminders(private val context: Context) : ReminderScheduling {
    override fun replaceScheduled(reminders: List<ScheduledReminder>) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = PendingIntent.getBroadcast(
            context, 0, Intent(context, ReminderReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val now = System.currentTimeMillis()
        val next = reminders.asSequence().map { fireTime(it) }.filter { it > now }.minOrNull()
        if (next == null) {
            alarms.cancel(intent)
            return
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, intent)
    }

    override fun deliverNow(title: String, body: String, identifier: String, eventId: Int?) {
        ChusennoteMessagingService.showNotification(context, title, body)
    }

    private fun fireTime(reminder: ScheduledReminder): Long {
        val calendar = Calendar.getInstance()
        calendar.clear()
        calendar.set(reminder.fireDate.year, reminder.fireDate.month - 1, reminder.fireDate.day, REMINDER_HOUR, 0, 0)
        return calendar.timeInMillis
    }

    companion object {
        const val REMINDER_HOUR = 9
    }
}

/** Fires at a reminder's time (and after a reboot): shows what is due, then sets the next alarm. */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        Thread {
            try {
                Standalone.localBackend(app).deliverDueReminders()
            } catch (_: Exception) {
            } finally {
                pending.finish()
            }
        }.start()
    }
}

/** Checks every watch about every 6 hours when there is a network, like the server's scheduler. */
class BackgroundCheckService : JobService() {
    @Volatile
    private var worker: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val app = applicationContext
        worker = Thread {
            try {
                Standalone.localBackend(app).runBackgroundCheck()
            } catch (_: Exception) {
            } finally {
                jobFinished(params, false)
            }
        }.also { it.start() }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        worker?.interrupt()
        return true
    }
}

object BackgroundChecks {
    private const val JOB_ID = 6_100

    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        if (scheduler.allPendingJobs.any { it.id == JOB_ID }) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(context, BackgroundCheckService::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(6L * 60 * 60 * 1000)
            .setPersisted(true)
            .build()
        try {
            scheduler.schedule(job)
        } catch (_: Exception) {
            // Background checks are best effort; opening the app still checks.
        }
    }
}
