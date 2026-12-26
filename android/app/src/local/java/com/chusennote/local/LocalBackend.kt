package com.chusennote.local

import com.chusennote.engine.AppBlocks
import com.chusennote.engine.Engine
import com.chusennote.engine.EngineClock
import com.chusennote.engine.EngineError
import com.chusennote.engine.EngineNetwork
import com.chusennote.engine.EnginePipeline
import com.chusennote.engine.EngineText
import com.chusennote.engine.EngineURL
import com.chusennote.engine.PyURL
import com.chusennote.engine.SearchAPIConfig
import com.chusennote.engine.SimpleDate
import com.chusennote.engine.WatchSourceInput
import com.chusennote.engine.pyPrefix
import com.chusennote.mobile.LocalRequests
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.util.TimeZone
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.FutureTask

/** Where reminders go: notifications in the app, a recorder in tests. */
interface ReminderScheduling {
    /** Replaces every scheduled reminder with these (soonest first). */
    fun replaceScheduled(reminders: List<ScheduledReminder>)

    fun deliverNow(title: String, body: String, identifier: String, eventId: Int?)
}

/**
 * Answers the app's `/api/...` requests on this device, with the same JSON
 * the server sends, so every screen works unchanged. Owns the saved
 * LocalState, runs checks through EnginePipeline, and keeps scheduled
 * reminders in step with subscriptions. Every call blocks.
 */
class LocalBackend(
    private val file: File?,
    private val network: EngineNetwork,
    private val reminders: ReminderScheduling,
    private val searchConfig: () -> SearchAPIConfig? = { null },
    private val versionName: String? = null,
    private val versionCode: Int? = null,
    private val clock: () -> Pair<String, SimpleDate> = { EngineClock.nowISO() to EngineClock.today },
) : LocalRequests {

    private val lock = Any()
    private val store = LocalStore(load(file))
    private val activeRuns = HashMap<String, FutureTask<List<AlertDict>>>()

    val state: LocalState get() = store.state

    private fun pipeline() = EnginePipeline(network, searchConfig())

    private val saveLock = Any()

    private fun save() {
        val target = file ?: return
        synchronized(saveLock) {
            try {
                target.parentFile?.mkdirs()
                val bytes = synchronized(lock) { store.state.toJSON().toString() }.toByteArray(Charsets.UTF_8)
                val temporary = File(target.parentFile, target.name + ".tmp")
                // Flush to disk before the rename, or a power loss or reboot
                // right after a save can leave an empty file behind.
                FileOutputStream(temporary).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                if (!temporary.renameTo(target)) {
                    target.delete()
                    temporary.renameTo(target)
                }
            } catch (_: Exception) {
                // Keep serving from memory; the next successful save catches up.
            }
        }
    }

    // MARK: Routing

    override fun respond(method: String, path: String, body: String): String {
        val mark = path.indexOf('?')
        val route = if (mark >= 0) path.substring(0, mark) else path
        val query = fields(if (mark >= 0) path.substring(mark + 1) else "")
        val form = fields(body)
        return try {
            route(method, route, query, form)
        } catch (error: LocalStoreError) {
            throw LocalRequests.LocalHttpException(400, error.message)
        } catch (error: EngineError) {
            throw LocalRequests.LocalHttpException(400, error.message)
        }
    }

    private fun fields(encoded: String): Map<String, String> {
        val fields = LinkedHashMap<String, String>()
        for (part in encoded.split("&")) {
            if (part.isEmpty()) continue
            val equals = part.indexOf('=')
            val name = decode(if (equals >= 0) part.substring(0, equals) else part)
            val value = if (equals >= 0) decode(part.substring(equals + 1)) else ""
            if (name !in fields) fields[name] = value
        }
        return fields
    }

    private fun decode(value: String): String = try {
        URLDecoder.decode(value, "UTF-8")
    } catch (_: IllegalArgumentException) {
        value
    }

    private fun flag(value: String?): Boolean = (value ?: "0").lowercase() in listOf("1", "true", "yes")

    private fun intParam(value: String?, default: Int, range: IntRange): Int =
        (value?.toIntOrNull() ?: default).coerceIn(range.first, range.last)

    private fun route(method: String, path: String, query: Map<String, String>, form: Map<String, String>): String {
        val (now, today) = clock()
        when (method to path) {
            "GET" to "/api/health" -> return synchronized(lock) { store.health(versionName, versionCode) }.toString()
            "GET" to "/api/watchlist" ->
                return synchronized(lock) { jsonArray(store.listWatches(flag(query["include_muted"]))) { it.toJSON() } }.toString()
            "GET" to "/api/events" ->
                return synchronized(lock) { jsonArray(store.eventModels(includeMuted = flag(query["include_muted"]), today = today)) { it.toJSON() } }.toString()
            "GET" to "/api/upcoming" -> return synchronized(lock) { jsonArray(store.upcomingModels(today = today)) { it.toJSON() } }.toString()
            "GET" to "/api/alerts" -> return synchronized(lock) { store.recentAlerts() }.toString()
            "GET" to "/api/notifications" -> {
                // No server records reminders on their day, so the feed does it
                // whenever the app looks.
                val recorded = synchronized(lock) { store.runNotifications(now, today) }
                if (recorded.isNotEmpty()) save()
                rescheduleReminders()
                val limit = intParam(query["limit"], 100, 1..500)
                return synchronized(lock) { jsonArray(store.notificationFeed(limit)) { it.toJSON() } }.toString()
            }
            "GET" to "/api/subscriptions" -> return synchronized(lock) { jsonArray(store.listSubscriptions()) { it.toJSON() } }.toString()
            "GET" to "/api/devices" -> return JSONArray().toString()
            "GET" to "/api/sources" ->
                return synchronized(lock) {
                    jsonArray(store.listWatchSources(includeMuted = flag(query["include_muted"]))) { store.sourceModel(it).toJSON() }
                }.toString()
            "GET" to "/api/event/search" -> {
                val keyword = EngineText.validatedKeyword(query["keyword"] ?: "")
                val limit = intParam(query["limit"], 6, 1..20)
                val results = try {
                    pipeline().searchEvents(keyword, limit)
                } catch (error: InterruptedException) {
                    throw error
                } catch (error: Exception) {
                    throw LocalStoreError("Search failed: ${error.message}")
                }
                return jsonArray(results) { JSONObject().put("title", it.title).put("url", it.url).put("snippet", it.snippet) }.toString()
            }

            "POST" to "/api/watchlist" -> {
                if (EngineText.clean(form["keyword"] ?: "").isEmpty()) throw LocalStoreError("keyword is required")
                val watch = synchronized(lock) {
                    store.addWatch(
                        keyword = form["keyword"] ?: "", kind = form["kind"] ?: Engine.WATCH_KIND_EVENT, tags = form["tags"] ?: "",
                        regions = form["regions"] ?: "", venues = form["venues"] ?: "",
                        alerts = form["alerts"] ?: Engine.DEFAULT_ALERT_PREFERENCES, now = now,
                    )
                }
                save()
                return watch.toJSON().toString()
            }
            "POST" to "/api/watchlist/remove" -> {
                val removed = synchronized(lock) { store.setWatchMuted(form["identifier"] ?: "", true, onlyIfChanged = true, now = now) }
                save()
                rescheduleReminders()
                return JSONObject().put("removed", removed).toString()
            }
            "POST" to "/api/watchlist/unmute" -> {
                val unmuted = synchronized(lock) { store.setWatchMuted(form["identifier"] ?: "", false, now = now) }
                save()
                rescheduleReminders()
                return JSONObject().put("unmuted", unmuted).toString()
            }
            "POST" to "/api/run" -> {
                val kind = form["kind"]?.ifEmpty { null }
                val alerts = runWatches(kind)
                return synchronized(lock) { jsonArray(alerts) { store.alertModel(it) } }.toString()
            }
            "POST" to "/api/event/add" -> return addEvent(form)
            "POST" to "/api/subscriptions" -> {
                val subscription = synchronized(lock) {
                    store.addSubscription(
                        watch = form["watch"] ?: "", scope = form["scope"] ?: Engine.NOTIFY_SCOPE_EVENT_ALL,
                        location = form["location"] ?: "", roundKey = form["round_key"] ?: "",
                        channels = form["channels"] ?: Engine.DEFAULT_NOTIFY_CHANNELS, leadDays = form["lead_days"] ?: "7,1,0",
                    )
                }
                save()
                rescheduleReminders()
                return subscription.toJSON().toString()
            }
            "POST" to "/api/subscriptions/remove" -> {
                val identifier = form["identifier"] ?: ""
                val removed = LocalStore.isAllDigits(identifier) && synchronized(lock) { store.removeSubscription(identifier.toIntOrNull() ?: -1) }
                save()
                rescheduleReminders()
                return JSONObject().put("removed", removed).toString()
            }
            "POST" to "/api/notifications/run" -> {
                val delivered = synchronized(lock) { store.runNotifications(now, today) }
                save()
                rescheduleReminders()
                return jsonArray(delivered) { LocalStore.feedItem(it).toJSON() }.toString()
            }
            "POST" to "/api/sources" -> {
                val source = synchronized(lock) {
                    store.addWatchSource(
                        watch = form["watch"] ?: "", url = form["url"] ?: "", label = form["label"] ?: "",
                        privateNote = !form["private_note"].isNullOrEmpty(),
                    )
                }
                save()
                return source.toJSON().toString()
            }
            "POST" to "/api/sources/remove" -> {
                val removed = synchronized(lock) { store.setSourceMuted(form["identifier"] ?: "", true, onlyIfChanged = true) }
                save()
                return JSONObject().put("removed", removed).toString()
            }
            "POST" to "/api/sources/unmute" -> {
                val unmuted = synchronized(lock) { store.setSourceMuted(form["identifier"] ?: "", false) }
                save()
                return JSONObject().put("unmuted", unmuted).toString()
            }
        }
        throw LocalRequests.LocalHttpException(404, "Not available in the standalone app.")
    }

    private fun addEvent(form: Map<String, String>): String {
        val keyword = EngineText.clean(form["keyword"] ?: "")
        val title = EngineText.clean(form["title"] ?: "")
        val url = EngineText.clean(form["url"] ?: "")
        val snippet = EngineText.clean(form["snippet"] ?: "")
        if (!EngineURL.isPublicFetch(url)) throw LocalStoreError("Pick a public credential-free HTTP(S) event page.")
        var eventKeyword = keyword.ifEmpty { title }
        if (eventKeyword.isNotEmpty()) EngineText.validatedKeyword(eventKeyword)
        val blocks: AppBlocks = try {
            pipeline().buildExactEventBlocks(eventKeyword, title, url, snippet)
        } catch (error: InterruptedException) {
            throw error
        } catch (error: Exception) {
            throw LocalStoreError("Could not read that page: ${error.message}")
        }
        if (eventKeyword.isEmpty()) {
            // A pasted URL: name the watch after the page.
            val info = blocks.generalInfo
            eventKeyword = EngineText.clean(if (info.title.isNullOrEmpty()) info.keyword else info.title!!).pyPrefix(Engine.MAX_KEYWORD_LENGTH)
            if (eventKeyword.isEmpty()) eventKeyword = PyURL.parseOrEmpty(url).netloc
        }
        val (savedNow, savedToday) = clock()
        val alerts = synchronized(lock) {
            val watch = store.addWatch(eventKeyword, Engine.WATCH_KIND_EVENT, now = savedNow)
            val saved = store.saveBlocks(blocks, watch.id, savedNow, savedToday)
            store.markWatchChecked(watch.id, savedNow)
            jsonArray(saved) { store.alertModel(it) }
        }
        save()
        rescheduleReminders()
        return JSONObject().put("added", true).put("alerts", alerts).toString()
    }

    // MARK: Checks

    /** Checks every active watch (of `kind`), saving what it finds. A second caller while a run is in progress waits for that run. */
    fun runWatches(kind: String? = null): List<AlertDict> {
        val runKey = kind ?: "all"
        val task: FutureTask<List<AlertDict>>
        val owner: Boolean
        synchronized(activeRuns) {
            val active = activeRuns[runKey]
            if (active != null) {
                task = active
                owner = false
            } else {
                task = FutureTask { performRun(kind) }
                activeRuns[runKey] = task
                owner = true
            }
        }
        if (owner) {
            try {
                task.run()
            } finally {
                synchronized(activeRuns) { activeRuns.remove(runKey) }
            }
        }
        return try {
            task.get()
        } catch (error: java.util.concurrent.ExecutionException) {
            throw error.cause ?: error
        }
    }

    /** Whether any active watch (of `kind`) has gone unchecked for `millis`. */
    fun needsCheck(kind: String? = null, millis: Long = 6L * 60 * 60 * 1000): Boolean {
        val cutoff = System.currentTimeMillis() - millis
        return synchronized(lock) { store.activeWatches(kind) }.any { watch ->
            val checked = watch.lastCheckedAt?.let { parseTimestamp(it) } ?: return@any true
            checked < cutoff
        }
    }

    private fun parseTimestamp(value: String): Long? = try {
        val format = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.ROOT)
        format.timeZone = TimeZone.getTimeZone("UTC")
        format.parse(value.take(19))?.time
    } catch (_: Exception) {
        null
    }

    private fun performRun(kind: String?): List<AlertDict> {
        val watches = synchronized(lock) { store.activeWatches(kind) }
        if (watches.isEmpty()) return emptyList()
        val pipeline = pipeline()
        val alerts = ArrayList<AlertDict>()
        val failures = ArrayList<String>()
        // A few watches at a time: each one fans out to several page fetches.
        val executor = Executors.newFixedThreadPool(3)
        try {
            val completion = ExecutorCompletionService<Pair<com.chusennote.local.LocalWatch, Result<List<AppBlocks>>>>(executor)
            val futures = ArrayList<Future<*>>()
            for (watch in watches) {
                val sources = synchronized(lock) { store.listWatchSources(watch.id) }.map { WatchSourceInput(it.label, it.url, it.privateNote) }
                futures.add(
                    completion.submit {
                        watch to runCatching {
                            if (watch.kind == Engine.WATCH_KIND_ARTIST) {
                                pipeline.buildArtistEventBlocks(watch.keyword)
                            } else {
                                listOf(pipeline.buildBlocksForWatch(watch.keyword, watch.kind, sources))
                            }
                        }
                    },
                )
            }
            repeat(watches.size) {
                val (watch, result) = try {
                    completion.take().get()
                } catch (error: InterruptedException) {
                    futures.forEach { it.cancel(true) }
                    throw error
                }
                val (now, today) = clock()
                synchronized(lock) {
                    result.onSuccess { blockList ->
                        for (blocks in blockList) {
                            val saved = store.saveBlocks(blocks, watch.id, now, today)
                            alerts += LocalStore.filterAlertsForWatch(watch, blocks, saved)
                        }
                    }.onFailure { error ->
                        if (error is InterruptedException) throw error
                        val message = error.message ?: error.javaClass.simpleName
                        failures.add("${watch.keyword}: $message")
                        alerts.add(linkedMapOf("type" to "watch_failed", "watch_id" to watch.id.toString(), "keyword" to watch.keyword, "error" to message))
                    }
                    store.markWatchChecked(watch.id, now)
                }
                save()
            }
        } finally {
            executor.shutdownNow()
        }
        rescheduleReminders()
        if (failures.size == watches.size) {
            // Nothing could be checked (offline, or search blocked): say so.
            throw LocalRequests.LocalHttpException(502, "Could not check watches. ${failures[0]}")
        }
        return alerts
    }

    /**
     * Background check: check everything, record due reminders, and tell the
     * user about new rounds and openings found while the app was closed.
     */
    fun runBackgroundCheck() {
        val alerts = try {
            runWatches()
        } catch (error: InterruptedException) {
            throw error
        } catch (_: Exception) {
            emptyList()
        }
        deliverDueReminders()
        val notable = setOf("new_lottery_round", "lottery_opened", "trade_opened", "new_ticket_link")
        val found = alerts.filter { it["type"] in notable }
        val first = found.firstOrNull() ?: return
        val label = ReadModels.humanAlertType(first["type"])
        val subject = first["round"] ?: first["label"] ?: ""
        val event = first["event"]?.let { " · $it" } ?: ""
        val more = if (found.size > 1) " (+${found.size - 1} more)" else ""
        reminders.deliverNow(label + more, subject + event, "check", null)
    }

    /** Records reminders whose day has come, shows the push ones, and schedules the next. */
    fun deliverDueReminders() {
        val (now, today) = clock()
        val due = synchronized(lock) { store.runNotifications(now, today) }
        save()
        for (item in due) {
            if ("push" !in item.channels.split(",")) continue
            reminders.deliverNow(item.title, item.body, "reminder-${item.key}", item.eventId)
        }
        rescheduleReminders()
    }

    /** Replaces scheduled reminders with the ones still ahead. */
    fun rescheduleReminders() {
        val (_, today) = clock()
        reminders.replaceScheduled(synchronized(lock) { store.futureReminders(today) })
    }

    companion object {
        fun load(file: File?): LocalState {
            if (file == null || !file.exists()) return LocalState()
            return try {
                LocalState.fromJSON(JSONObject(file.readText(Charsets.UTF_8)))
            } catch (_: Exception) {
                // Never save over data that could not be read: set it aside
                // (local.json.unreadable-<time>) and start empty.
                file.renameTo(File(file.parentFile, "${file.name}.unreadable-${System.currentTimeMillis()}"))
                LocalState()
            }
        }
    }
}
