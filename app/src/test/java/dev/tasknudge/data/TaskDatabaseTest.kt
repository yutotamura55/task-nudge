package dev.tasknudge.data

import android.app.Application
import androidx.room.Room
import dev.tasknudge.core.ReminderSettings
import dev.tasknudge.reminders.*
import java.time.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaskDatabaseTest {
    private lateinit var db: TaskDatabase
    private lateinit var repository: TaskRepository
    private var zone = ZoneId.of("Asia/Tokyo")
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), TaskDatabase::class.java).addCallback(TaskDatabase.initializeDefaults).allowMainThreadQueries().build()
        repository = ReminderEngine(db, Clock.fixed(Instant.parse("2026-10-01T12:00:00Z"), ZoneOffset.UTC), { zone }, SilentGateway(), SilentScheduler()).repository
    }
    @After fun close() { db.close() }
    @Test fun emptyDatabaseEmitsDefaults() = runTest {
        val snapshot = repository.snapshots.first()
        assertTrue(snapshot.tasks.isEmpty())
        assertEquals(ReminderSettings(), snapshot.settings)
        assertFalse(snapshot.permissionRequested)
    }
    @Test fun duplicateSameDayCompletionIsIgnored() = runTest {
        val id = repository.saveTask(null, " 首のストレッチ ")
        repository.completeTask(id); repository.completeTask(id)
        val task = repository.snapshots.first().tasks.single()
        assertEquals("首のストレッチ", task.title)
        assertEquals(1, task.completions.size)
        assertEquals(LocalDate.parse("2026-10-01"), task.completions.single().localDate)
    }
    @Test fun hourlyTaskRecordsMultipleCompletionsOnOneDateAfterItsInterval() = runTest {
        var current = Instant.parse("2026-10-01T01:00:00Z")
        val clock = object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC
            override fun withZone(zone: ZoneId): Clock = this
            override fun instant(): Instant = current
        }
        val repo = ReminderEngine(db, clock, { zone }, SilentGateway(), SilentScheduler()).repository
        val id = repo.saveTask(null, "水を飲む", recurrenceHours = 2)
        repo.completeTask(id)
        current = current.plus(Duration.ofHours(1))
        repo.completeTask(id)
        assertEquals(1, repo.snapshots.first().tasks.single().completions.size)
        current = current.plus(Duration.ofHours(1))
        repo.completeTask(id)
        val task = repo.snapshots.first().tasks.single()
        assertEquals(2, task.recurrenceHours)
        assertEquals(2, task.completions.size)
        assertEquals(1, task.completions.map { it.localDate }.distinct().size)
    }
    @Test fun editsAndArchivePreserveHistoryAndOriginalDay() = runTest {
        val id = repository.saveTask(null, "首")
        repository.completeTask(id)
        zone = ZoneId.of("Pacific/Kiritimati")
        repository.saveTask(id, "首を伸ばす", 3)
        repository.setArchived(id, true)
        val task = repository.snapshots.first().tasks.single()
        assertTrue(task.archived)
        assertEquals(3, task.recurrenceDays)
        assertEquals(LocalDate.parse("2026-10-01"), task.completions.single().localDate)
    }
    @Test fun invalidInputsNeverWrite() = runTest {
        for (title in listOf(" ", "a".repeat(101))) {
            try { repository.saveTask(null, title); fail("invalid title accepted") } catch (_: IllegalArgumentException) { }
        }
        try { repository.saveTask(null, "首", 0); fail("invalid interval accepted") } catch (_: IllegalArgumentException) { }
        try { repository.saveTask(null, "首", recurrenceHours = 0); fail("invalid hourly interval accepted") } catch (_: IllegalArgumentException) { }
        try { repository.saveSettings(ReminderSettings(startHour = 22)); fail("invalid hours accepted") } catch (_: IllegalArgumentException) { }
        assertTrue(repository.snapshots.first().tasks.isEmpty())
        assertEquals(ReminderSettings(), repository.snapshots.first().settings)
    }
    @Test fun sqliteUniqueConstraintRejectsDuplicateOutsideRepository() = runTest {
        val id = repository.saveTask(null, "首")
        assertTrue(db.dao().insertCompletion(CompletionEntity(taskId = id, completedAt = 1, localDate = "2026-10-01")) > 0)
        assertEquals(-1L, db.dao().insertCompletion(CompletionEntity(taskId = id, completedAt = 1, localDate = "2026-10-01")))
        assertEquals(1, repository.snapshots.first().tasks.single().completions.size)
    }
    @Test fun diskReopenRetainsTasksCompletionAndSettings() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val name = "task2-persistence.db"
        context.deleteDatabase(name)
        fun open() = Room.databaseBuilder(context, TaskDatabase::class.java, name).addMigrations(TaskDatabase.MIGRATION_1_2, TaskDatabase.MIGRATION_2_3, TaskDatabase.MIGRATION_3_4).addCallback(TaskDatabase.initializeDefaults).allowMainThreadQueries().build()
        try {
            var stored = open()
            try {
                val repo = ReminderEngine(stored, gateway = SilentGateway(), scheduler = SilentScheduler()).repository
                val id = repo.saveTask(null, "腰", 3); repo.completeTask(id)
                repo.saveSettings(ReminderSettings(8, 23, 15)); repo.recordPermissionRequest()
            } finally { stored.close() }
            stored = open()
            try {
                val snapshot = ReminderEngine(stored, gateway = SilentGateway(), scheduler = SilentScheduler()).repository.snapshots.first()
                assertEquals("腰", snapshot.tasks.single().title)
                assertEquals(1, snapshot.tasks.single().completions.size)
                assertEquals(ReminderSettings(8, 23, 15), snapshot.settings)
                assertTrue(snapshot.permissionRequested)
            } finally { stored.close() }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun versionOneDatabaseKeepsTaskAndVisibleNotificationDuringUpgrade() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val name = "task-nudge-migration-1-2.db"
        context.deleteDatabase(name)
        val old = context.openOrCreateDatabase(name, Application.MODE_PRIVATE, null)
        try {
            old.execSQL("CREATE TABLE tasks (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, title TEXT NOT NULL, recurrenceDays INTEGER NOT NULL, createdAt INTEGER NOT NULL, archived INTEGER NOT NULL, snoozedUntil INTEGER)")
            old.execSQL("CREATE TABLE completions (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, taskId INTEGER NOT NULL, completedAt INTEGER NOT NULL, localDate TEXT NOT NULL, FOREIGN KEY(taskId) REFERENCES tasks(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
            old.execSQL("CREATE INDEX index_completions_taskId ON completions (taskId)")
            old.execSQL("CREATE UNIQUE INDEX index_completions_taskId_localDate ON completions (taskId, localDate)")
            old.execSQL("CREATE TABLE reminder_state (id INTEGER NOT NULL, activeTaskId INTEGER, activeToken TEXT, activeLocalDate TEXT, preparedAt INTEGER, deliveredAt INTEGER, lastNotifiedAt INTEGER, PRIMARY KEY(id))")
            old.execSQL("CREATE TABLE reminder_settings (id INTEGER NOT NULL, startHour INTEGER NOT NULL, endHour INTEGER NOT NULL, intervalMinutes INTEGER NOT NULL, permissionRequested INTEGER NOT NULL, PRIMARY KEY(id))")
            old.execSQL("INSERT INTO tasks VALUES (7, '首', 1, 100, 0, NULL)")
            old.execSQL("INSERT INTO reminder_state VALUES (1, 7, 'old-token', '2026-10-01', 200, 200, 200)")
            old.execSQL("INSERT INTO reminder_settings VALUES (1, 9, 21, 15, 1)")
            old.version = 1
        } finally { old.close() }
        try {
            val upgraded = Room.databaseBuilder(context, TaskDatabase::class.java, name)
                .addMigrations(TaskDatabase.MIGRATION_1_2, TaskDatabase.MIGRATION_2_3, TaskDatabase.MIGRATION_3_4)
                .allowMainThreadQueries().build()
            try {
                assertEquals("首", upgraded.dao().task(7)?.title)
                assertEquals(15, upgraded.dao().settings().intervalMinutes)
                assertEquals(200L, upgraded.dao().state().lastNotifiedAt)
                assertEquals("old-token", upgraded.dao().activeReminders().single().token)
                assertEquals(1, upgraded.dao().activeReminders().single().notificationId)
            } finally { upgraded.close() }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun versionTwoDatabaseKeepsHistoryAndAllowsAnotherSameDayCompletion() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val name = "task-nudge-migration-2-3.db"
        context.deleteDatabase(name)
        val old = context.openOrCreateDatabase(name, Application.MODE_PRIVATE, null)
        try {
            old.execSQL("CREATE TABLE tasks (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, title TEXT NOT NULL, recurrenceDays INTEGER NOT NULL, createdAt INTEGER NOT NULL, archived INTEGER NOT NULL, snoozedUntil INTEGER)")
            old.execSQL("CREATE TABLE completions (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, taskId INTEGER NOT NULL, completedAt INTEGER NOT NULL, localDate TEXT NOT NULL, FOREIGN KEY(taskId) REFERENCES tasks(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
            old.execSQL("CREATE INDEX index_completions_taskId ON completions (taskId)")
            old.execSQL("CREATE UNIQUE INDEX index_completions_taskId_localDate ON completions (taskId, localDate)")
            old.execSQL("CREATE TABLE reminder_state (id INTEGER NOT NULL, lastNotifiedAt INTEGER, PRIMARY KEY(id))")
            old.execSQL("CREATE TABLE active_reminders (notificationId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, taskId INTEGER NOT NULL, token TEXT NOT NULL, localDate TEXT NOT NULL, preparedAt INTEGER NOT NULL, deliveredAt INTEGER, FOREIGN KEY(taskId) REFERENCES tasks(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
            old.execSQL("CREATE INDEX index_active_reminders_taskId ON active_reminders (taskId)")
            old.execSQL("CREATE UNIQUE INDEX index_active_reminders_token ON active_reminders (token)")
            old.execSQL("CREATE TABLE reminder_settings (id INTEGER NOT NULL, startHour INTEGER NOT NULL, endHour INTEGER NOT NULL, intervalMinutes INTEGER NOT NULL, permissionRequested INTEGER NOT NULL, PRIMARY KEY(id))")
            old.execSQL("INSERT INTO tasks VALUES (7, '水を飲む', 1, 100, 0, NULL)")
            old.execSQL("INSERT INTO completions VALUES (1, 7, 1000, '2026-10-01')")
            old.execSQL("INSERT INTO reminder_state VALUES (1, NULL)")
            old.execSQL("INSERT INTO reminder_settings VALUES (1, 9, 21, 30, 0)")
            old.version = 2
        } finally { old.close() }
        try {
            val upgraded = Room.databaseBuilder(context, TaskDatabase::class.java, name)
                .addMigrations(TaskDatabase.MIGRATION_2_3, TaskDatabase.MIGRATION_3_4).allowMainThreadQueries().build()
            try {
                val task = upgraded.dao().taskWithCompletions(7)!!
                assertNull(task.task.recurrenceHours)
                assertEquals(1, task.completions.size)
                assertTrue(upgraded.dao().insertCompletion(CompletionEntity(taskId = 7, completedAt = 2000, localDate = "2026-10-01")) > 0)
                assertEquals(2, upgraded.dao().taskWithCompletions(7)!!.completions.size)
            } finally { upgraded.close() }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun versionThreeDatabaseKeepsTasksAsOrdinaryTasks() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val name = "task-nudge-migration-3-4.db"
        context.deleteDatabase(name)
        val old = context.openOrCreateDatabase(name, Application.MODE_PRIVATE, null)
        try {
            old.execSQL(
                "CREATE TABLE tasks (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, title TEXT NOT NULL, " +
                    "recurrenceDays INTEGER NOT NULL, recurrenceHours INTEGER, createdAt INTEGER NOT NULL, " +
                    "archived INTEGER NOT NULL, snoozedUntil INTEGER)",
            )
            old.execSQL("CREATE TABLE completions (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, taskId INTEGER NOT NULL, completedAt INTEGER NOT NULL, localDate TEXT NOT NULL, FOREIGN KEY(taskId) REFERENCES tasks(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
            old.execSQL("CREATE INDEX index_completions_taskId ON completions (taskId)")
            old.execSQL(
                "CREATE UNIQUE INDEX index_completions_taskId_localDate_completedAt " +
                    "ON completions (taskId, localDate, completedAt)",
            )
            old.execSQL("CREATE TABLE reminder_state (id INTEGER NOT NULL, lastNotifiedAt INTEGER, PRIMARY KEY(id))")
            old.execSQL("CREATE TABLE active_reminders (notificationId INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, taskId INTEGER NOT NULL, token TEXT NOT NULL, localDate TEXT NOT NULL, preparedAt INTEGER NOT NULL, deliveredAt INTEGER, FOREIGN KEY(taskId) REFERENCES tasks(id) ON UPDATE NO ACTION ON DELETE CASCADE)")
            old.execSQL("CREATE INDEX index_active_reminders_taskId ON active_reminders (taskId)")
            old.execSQL("CREATE UNIQUE INDEX index_active_reminders_token ON active_reminders (token)")
            old.execSQL("CREATE TABLE reminder_settings (id INTEGER NOT NULL, startHour INTEGER NOT NULL, endHour INTEGER NOT NULL, intervalMinutes INTEGER NOT NULL, permissionRequested INTEGER NOT NULL, PRIMARY KEY(id))")
            old.execSQL("INSERT INTO tasks VALUES (7, '水を飲む', 1, 2, 100, 0, NULL)")
            old.execSQL("INSERT INTO completions VALUES (1, 7, 1000, '2026-10-01')")
            old.execSQL("INSERT INTO reminder_state VALUES (1, NULL)")
            old.execSQL("INSERT INTO reminder_settings VALUES (1, 9, 21, 30, 0)")
            old.version = 3
        } finally { old.close() }
        try {
            val upgraded = Room.databaseBuilder(context, TaskDatabase::class.java, name)
                .addMigrations(TaskDatabase.MIGRATION_3_4).allowMainThreadQueries().build()
            try {
                val task = upgraded.dao().taskWithCompletions(7)!!
                assertFalse(task.task.nightOnly)
                assertEquals(2, task.task.recurrenceHours)
                assertEquals(1, task.completions.size)
            } finally { upgraded.close() }
        } finally { context.deleteDatabase(name) }
    }
    @Test fun settingsAndPermissionPersistAcrossEngineRecreation() = runTest {
        repository.saveSettings(ReminderSettings(8, 23, 60)); repository.recordPermissionRequest()
        val reloaded = ReminderEngine(db, gateway = SilentGateway(), scheduler = SilentScheduler()).repository.snapshots.first()
        assertEquals(ReminderSettings(8, 23, 60), reloaded.settings)
        assertTrue(reloaded.permissionRequested)
    }
}
private class SilentGateway : NotificationGateway {
    override fun canNotify() = false
    override fun activeTokens(): Map<Int, String> = emptyMap()
    override fun post(notificationId: Int, taskId: Long, token: String, title: String) = Unit
    override fun cancel(notificationId: Int) = Unit
}
private class SilentScheduler : ReminderScheduler {
    override fun ensureRecurringEvaluation() = Unit
    override fun requestEvaluation(delay: Duration) = Unit
    override fun scheduleWhileIdle(at: Instant) = Unit
}
