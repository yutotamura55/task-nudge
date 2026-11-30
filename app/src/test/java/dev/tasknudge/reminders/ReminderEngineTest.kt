package dev.tasknudge.reminders

import android.app.Application
import androidx.room.Room
import dev.tasknudge.core.*
import dev.tasknudge.data.*
import java.time.*
import kotlinx.coroutines.*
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
class ReminderEngineTest {
    private lateinit var db: TaskDatabase
    private val clock = MutableClock()
    private var zone = ZoneId.of("Asia/Tokyo")
    private val gateway = FakeGateway()
    private val scheduler = FakeScheduler()
    private lateinit var engine: ReminderEngine
    private val repo get() = engine.repository
    @Before fun setup() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), TaskDatabase::class.java).addCallback(TaskDatabase.initializeDefaults).allowMainThreadQueries().build()
        engine = newEngine()
    }
    private fun newEngine() = ReminderEngine(db, clock, { zone }, gateway, scheduler)
    @After fun close() { db.close() }
    @Test fun bulkSaveCommitsEveryTaskWithOneReminderRefresh() = runTest {
        val ids = repo.saveTasks(listOf(TaskInput("首", 3), TaskInput("腕", 3)))
        assertEquals(2, ids.size)
        assertEquals(listOf("首", "腕"), repo.snapshots.first().tasks.map { it.title })
        assertEquals(listOf(3, 3), repo.snapshots.first().tasks.map { it.recurrenceDays })
        assertEquals(1, scheduler.requests)
    }
    @Test fun bulkSaveRollsBackWhenAnInsertFails() = runTest {
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_arm BEFORE INSERT ON tasks WHEN NEW.title = '腕' BEGIN SELECT RAISE(ABORT, 'rejected'); END")
        try { repo.saveTasks(listOf(TaskInput("首", 1), TaskInput("腕", 1))); fail("Expected insert failure") }
        catch (_: Exception) { }
        assertTrue(repo.snapshots.first().tasks.isEmpty())
        assertEquals(0, scheduler.requests)
    }
    @Test fun concurrentEvaluationsPostOneReminder() = runTest {
        repo.saveTask(null, "首")
        coroutineScope { repeat(10) { launch(Dispatchers.Default) { engine.evaluate() } } }
        assertEquals(1, gateway.posts)
        assertNotNull(db.dao().activeReminders().single().deliveredAt)
    }
    // Issue #83: a notification still waiting for the user's action is not repeated, and it
    // does not keep other tasks from being notified at later intervals.
    @Test fun ignoredReminderIsNotRepeatedWhileItAwaitsAction() = runTest {
        repo.saveSettings(ReminderSettings(0, 24, 15))
        val first = repo.saveTask(null, "首")
        repeat(4) {
            engine.evaluate()
            clock.advance(Duration.ofMinutes(15))
        }
        assertEquals(1, gateway.posts)
        assertEquals(listOf(first), db.dao().activeReminders().map { it.taskId })
        val second = repo.saveTask(null, "腕")
        engine.evaluate()
        assertEquals(2, gateway.posts)
        assertEquals(second, gateway.taskId)
        clock.advance(Duration.ofMinutes(15)); engine.evaluate()
        assertEquals(2, gateway.posts)
    }
    @Test fun awaitingTaskYieldsTheNextIntervalToAnotherTask() = runTest {
        repo.saveSettings(ReminderSettings(0, 24, 15))
        val first = repo.saveTask(null, "首")
        val second = repo.saveTask(null, "腕")
        engine.evaluate()
        assertEquals(first, gateway.taskId)
        clock.advance(Duration.ofMinutes(15))
        engine.evaluate()
        assertEquals(second, gateway.taskId)
    }
    @Test fun evaluationSchedulesTheNextNotificationOpportunity() = runTest {
        repo.saveSettings(ReminderSettings(9, 21, 15))
        repo.saveTask(null, "首")
        engine.evaluate()
        assertEquals(clock.instant().plus(Duration.ofMinutes(15)), scheduler.nextAlarm)
        clock.advance(Duration.ofHours(12))
        engine.evaluate()
        assertEquals(Instant.parse("2026-10-02T00:00:00Z"), scheduler.nextAlarm)
    }
    @Test fun shortIntervalsScheduleTheNextNotificationOpportunity() = runTest {
        repo.saveTask(null, "首")
        for (minutes in listOf(5, 10)) {
            repo.saveSettings(ReminderSettings(0, 24, minutes))
            engine.evaluate()
            assertEquals(clock.instant().plus(Duration.ofMinutes(minutes.toLong())), scheduler.nextAlarm)
        }
    }
    @Test fun oneDelayedEvaluationDoesNotBackfillMissedIntervals() = runTest {
        repo.saveSettings(ReminderSettings(0, 24, 15))
        repo.saveTasks(listOf(TaskInput("首", 1), TaskInput("腕", 1), TaskInput("脚", 1)))
        engine.evaluate()
        clock.advance(Duration.ofHours(3))
        engine.evaluate()
        assertEquals(2, gateway.posts)
    }
    @Test fun completingOneOfSeveralRemindersClearsOnlyThatTask() = runTest {
        repo.saveSettings(ReminderSettings(0, 24, 15))
        val first = repo.saveTask(null, "首")
        val second = repo.saveTask(null, "腕")
        engine.evaluate()
        val firstToken = gateway.visibleToken!!
        clock.advance(Duration.ofMinutes(15)); engine.evaluate()
        val secondToken = gateway.visibleToken!!
        assertEquals(2, gateway.activeCount)
        engine.handleAction(first, firstToken, ReminderAction.COMPLETE)
        assertEquals(1, gateway.activeCount)
        assertEquals(secondToken, gateway.visibleToken)
        assertEquals(1, repo.snapshots.first().tasks.first { it.id == first }.completions.size)
        assertTrue(repo.snapshots.first().tasks.first { it.id == second }.completions.isEmpty())
    }
    @Test fun concurrentCompletionsRecordOneDay() = runTest {
        val id = repo.saveTask(null, "首")
        coroutineScope { repeat(10) { launch(Dispatchers.Default) { repo.completeTask(id) } } }
        assertEquals(1, repo.snapshots.first().tasks.single().completions.size)
    }
    @Test fun hourlyTaskCanNotifyAgainAfterCompletionCooldown() = runTest {
        repo.saveSettings(ReminderSettings(0, 24, 15))
        val id = repo.saveTask(null, "水を飲む", recurrenceHours = 2)
        engine.evaluate()
        val firstToken = gateway.visibleToken!!
        engine.handleAction(id, firstToken, ReminderAction.COMPLETE)
        clock.advance(Duration.ofHours(1))
        engine.evaluate()
        assertEquals(1, gateway.posts)
        clock.advance(Duration.ofHours(1))
        engine.evaluate()
        assertEquals(2, gateway.posts)
        assertEquals(id, gateway.taskId)
    }
    @Test fun staleActionCannotCompleteOrCancelNewReminder() = runTest {
        val first = repo.saveTask(null, "首"); engine.evaluate()
        val old = gateway.visibleToken!!
        engine.handleAction(first, old, ReminderAction.SNOOZE)
        clock.advance(Duration.ofMinutes(30)); repo.saveTask(null, "腕"); engine.evaluate()
        val current = gateway.visibleToken!!
        engine.handleAction(first, old, ReminderAction.COMPLETE)
        engine.handleAction(first, old, ReminderAction.DISMISS)
        assertEquals(current, gateway.visibleToken)
        assertTrue(repo.snapshots.first().tasks.first { it.id == first }.completions.isEmpty())
    }
    @Test fun permissionDenialDoesNotConsumeCadence() = runTest {
        repo.saveTask(null, "首"); gateway.allowed = false; engine.evaluate()
        assertNull(db.dao().state().lastNotifiedAt)
        assertTrue(db.dao().activeReminders().isEmpty())
        gateway.allowed = true; engine.evaluate()
        assertEquals(1, gateway.posts)
    }
    @Test fun postFailureClearsReservationAndRetries() = runTest {
        repo.saveTask(null, "首"); gateway.failure = SecurityException("denied"); engine.evaluate()
        assertTrue(db.dao().activeReminders().isEmpty()); assertNull(db.dao().state().lastNotifiedAt)
        gateway.failure = null; engine.evaluate()
        assertNotNull(gateway.visibleToken)
        assertEquals(clock.millis(), db.dao().state().lastNotifiedAt)
    }
    @Test fun explicitPostErrorAlsoDoesNotConsumeCadence() = runTest {
        repo.saveTask(null, "首"); gateway.failure = IllegalStateException("post failed"); engine.evaluate()
        assertNull(db.dao().state().lastNotifiedAt)
        gateway.failure = null; engine.evaluate(); assertNotNull(gateway.visibleToken)
    }
    @Test fun swipeSnoozesOneDayAndDueSnoozeOutranksNormal() = runTest {
        val id = repo.saveTask(null, "首"); engine.evaluate()
        engine.handleAction(id, gateway.visibleToken!!, ReminderAction.DISMISS)
        assertNull(gateway.visibleToken)
        assertEquals(clock.instant().plusSeconds(86400), repo.snapshots.first().tasks.single().snoozedUntil)
        clock.advance(Duration.ofDays(1)); repo.saveTask(null, "腕"); engine.evaluate()
        assertEquals(id, gateway.taskId)
    }
    @Test fun notificationSnoozeExcludesTaskForOneFullDay() = runTest {
        val id = repo.saveTask(null, "首"); engine.evaluate()
        engine.handleAction(id, gateway.visibleToken!!, ReminderAction.SNOOZE)
        val deadline = clock.instant().plus(Duration.ofDays(1))
        assertEquals(deadline, repo.snapshots.first().tasks.single().snoozedUntil)
        clock.advance(Duration.ofHours(23)); engine.evaluate()
        assertNull(gateway.visibleToken)
        clock.advance(Duration.ofHours(1)); engine.evaluate()
        assertEquals(id, gateway.taskId)
    }
    @Test fun existingActiveDoesNotBlockAdditionalReminder() = runTest {
        repo.saveTask(null, "首"); engine.evaluate(); val token = gateway.visibleToken
        clock.advance(Duration.ofHours(1)); repo.saveTask(null, "腕"); engine.evaluate()
        assertNotEquals(token, gateway.visibleToken); assertEquals(2, gateway.posts)
        assertEquals(2, gateway.activeCount)
    }
    @Test fun midnightInvalidatesActiveBeforeMissingOsSnooze() = runTest {
        val id = repo.saveTask(null, "首"); engine.evaluate(); gateway.visibleToken = null
        clock.advance(Duration.ofHours(14)); engine.evaluate()
        assertTrue(db.dao().activeReminders().isEmpty())
        assertNull(repo.snapshots.first().tasks.first { it.id == id }.snoozedUntil)
    }
    // Issue #86: the clock starts at 10:00 in Tokyo; the default notification hours are 9 to 21.
    @Test fun nightOnlyTaskIsNotifiedAfterTheNotificationHoursAndItsReminderStays() = runTest {
        val night = repo.saveTask(null, "歯を磨く", nightOnly = true)
        engine.evaluate()
        assertEquals(0, gateway.posts)
        clock.advance(Duration.ofHours(12)) // 22:00
        engine.evaluate()
        assertEquals(night, gateway.taskId)
        val token = gateway.visibleToken
        // Past the end of the notification hours, the shown reminder is kept rather than replaced.
        clock.advance(Duration.ofMinutes(30)); engine.evaluate()
        assertEquals(listOf(night), db.dao().activeReminders().map { it.taskId })
        assertEquals(token, gateway.visibleToken)
        assertEquals(1, gateway.posts)
        assertEquals(0, gateway.cancels)
    }
    @Test fun ordinaryTaskKeepsTheNotificationHoursAtNight() = runTest {
        repo.saveTask(null, "首")
        clock.advance(Duration.ofHours(12)) // 22:00
        engine.evaluate()
        assertEquals(0, gateway.posts)
    }
    @Test fun nightOnlyReminderEndsAtMidnight() = runTest {
        repo.saveTask(null, "歯を磨く", nightOnly = true)
        clock.advance(Duration.ofHours(13)) // 23:00
        engine.evaluate()
        assertNotNull(gateway.visibleToken)
        clock.advance(Duration.ofHours(1)); engine.evaluate()
        assertNull(gateway.visibleToken); assertTrue(db.dao().activeReminders().isEmpty())
    }
    @Test fun evaluationOutsideHoursWakesAtNineInTheEveningForANightOnlyTask() = runTest {
        repo.saveSettings(ReminderSettings(9, 18, 30))
        val night = repo.saveTask(null, "歯を磨く", nightOnly = true)
        clock.advance(Duration.ofHours(9)) // 19:00
        engine.evaluate()
        assertEquals(Instant.parse("2026-10-01T12:00:00Z"), scheduler.nextAlarm)
        repo.setArchived(night, true)
        engine.evaluate()
        assertEquals(Instant.parse("2026-10-02T00:00:00Z"), scheduler.nextAlarm)
    }
    @Test fun evaluationAtNightKeepsTheIntervalForANightOnlyTask() = runTest {
        repo.saveTask(null, "歯を磨く", nightOnly = true)
        clock.advance(Duration.ofHours(12)) // 22:00
        engine.evaluate()
        assertEquals(clock.instant().plus(Duration.ofMinutes(30)), scheduler.nextAlarm)
    }
    @Test fun evaluationBeforeNineInTheEveningWakesAtNineForANightOnlyTask() = runTest {
        repo.saveSettings(ReminderSettings(9, 21, 120))
        repo.saveTask(null, "歯を磨く", nightOnly = true)
        clock.advance(Duration.ofMinutes(10 * 60 + 30)) // 20:30
        engine.evaluate()
        assertEquals(Instant.parse("2026-10-01T12:00:00Z"), scheduler.nextAlarm)
    }
    @Test fun nineInTheEveningWakeStillWaitsForTheGlobalInterval() = runTest {
        repo.saveSettings(ReminderSettings(9, 21, 120))
        repo.saveTask(null, "首")
        repo.saveTask(null, "歯を磨く", nightOnly = true)
        clock.advance(Duration.ofHours(10)) // 20:00
        engine.evaluate()
        assertEquals(1, gateway.posts)
        assertEquals(Instant.parse("2026-10-01T13:00:00Z"), scheduler.nextAlarm) // 22:00
    }
    @Test fun nightOnlyReminderIsReevaluatedAtMidnightWithALongInterval() = runTest {
        repo.saveSettings(ReminderSettings(9, 21, 120))
        repo.saveTask(null, "歯を磨く", nightOnly = true)
        clock.advance(Duration.ofMinutes(13 * 60 + 30)) // 23:30
        engine.evaluate()
        assertEquals(1, gateway.posts)
        assertEquals(Instant.parse("2026-10-01T15:00:00Z"), scheduler.nextAlarm)
    }
    @Test fun editingNightOnlyIsSaved() = runTest {
        val id = repo.saveTask(null, "歯を磨く", nightOnly = true)
        assertTrue(repo.snapshots.first().tasks.single().nightOnly)
        repo.saveTask(id, "歯を磨く", nightOnly = false)
        assertFalse(repo.snapshots.first().tasks.single().nightOnly)
    }
    @Test fun quietHoursInvalidateActive() = runTest {
        repo.saveTask(null, "首"); engine.evaluate()
        repo.saveSettings(ReminderSettings(11, 21, 30)); engine.evaluate()
        assertNull(gateway.visibleToken); assertTrue(db.dao().activeReminders().isEmpty())
    }
    @Test fun matchingEditsArchiveAndManualCompletionInvalidateNotification() = runTest {
        val id = repo.saveTask(null, "首"); engine.evaluate()
        repo.saveTask(id, "首を伸ばす", 2); assertNull(gateway.visibleToken)
        clock.advance(Duration.ofMinutes(30)); engine.evaluate(); assertEquals("首を伸ばす", gateway.title)
        repo.setArchived(id, true); assertNull(gateway.visibleToken)
        repo.setArchived(id, false); clock.advance(Duration.ofMinutes(30)); engine.evaluate()
        repo.completeTask(id); assertNull(gateway.visibleToken)
        assertEquals(1, repo.snapshots.first().tasks.single().completions.size)
    }
    @Test fun unknownTaskAndWrongTaskTokenDoNothing() = runTest {
        val id = repo.saveTask(null, "首"); engine.evaluate(); val token = gateway.visibleToken!!
        engine.handleAction(id + 1, token, ReminderAction.COMPLETE)
        engine.handleAction(id, "old", ReminderAction.DISMISS)
        assertEquals(token, gateway.visibleToken)
        assertTrue(repo.snapshots.first().tasks.single().completions.isEmpty())
    }
    @Test fun completeActionRecordsHistoryAndClearsSnooze() = runTest {
        val id = repo.saveTask(null, "首"); engine.evaluate()
        engine.handleAction(id, gateway.visibleToken!!, ReminderAction.COMPLETE)
        assertNull(gateway.visibleToken)
        assertEquals(1, repo.snapshots.first().tasks.single().completions.size)
        assertNull(repo.snapshots.first().tasks.single().snoozedUntil)
    }
    @Test fun restartMatchingPreparedStateFinalizesPreparedTimestamp() = runTest {
        val id = repo.saveTask(null, "首")
        reserve(id, "prepared", false); gateway.visibleToken = "prepared"
        clock.advance(Duration.ofMinutes(5)); newEngine().evaluate()
        assertEquals(Instant.parse("2026-10-01T01:00:00Z").toEpochMilli(), db.dao().state().lastNotifiedAt)
        assertEquals("prepared", gateway.visibleToken); assertEquals(0, gateway.posts)
    }
    @Test fun restartMatchingDeliveredStateKeepsReminder() = runTest {
        val id = repo.saveTask(null, "首"); reserve(id, "delivered", true); gateway.visibleToken = "delivered"
        newEngine().evaluate(); assertEquals("delivered", gateway.visibleToken); assertEquals(0, gateway.posts)
    }
    @Test fun restartPreparedWithoutOsRetriesWithoutCadenceConsumption() = runTest {
        val id = repo.saveTask(null, "首"); reserve(id, "prepared", false)
        newEngine().evaluate(); assertEquals(1, gateway.posts)
        assertNull(repo.snapshots.first().tasks.single().snoozedUntil)
    }
    @Test fun restartDeliveredWithoutOsSnoozesTask() = runTest {
        val id = repo.saveTask(null, "首"); reserve(id, "delivered", true)
        clock.advance(Duration.ofMinutes(4))
        newEngine().evaluate()
        assertNull(repo.snapshots.first().tasks.single().snoozedUntil)
        clock.advance(Duration.ofMinutes(1).plusSeconds(1))
        newEngine().evaluate(); assertEquals(0, gateway.posts)
        assertEquals(clock.instant().plusSeconds(86400), repo.snapshots.first().tasks.single().snoozedUntil)
        assertTrue(db.dao().activeReminders().isEmpty())
    }
    @Test fun restartOsOnlyCancelsOldAndPostsFresh() = runTest {
        repo.saveTask(null, "首"); gateway.visibleToken = "orphan"
        newEngine().evaluate(); assertEquals(1, gateway.cancels); assertEquals(1, gateway.posts)
        assertNotEquals("orphan", gateway.visibleToken)
    }
    @Test fun restartMismatchedTokenCancelsOsWithoutSnoozingTask() = runTest {
        val id = repo.saveTask(null, "首"); reserve(id, "database", true); gateway.visibleToken = "other"
        clock.advance(Duration.ofMinutes(30)); newEngine().evaluate()
        assertEquals(1, gateway.cancels); assertEquals(1, gateway.posts)
        assertNull(repo.snapshots.first().tasks.single().snoozedUntil)
    }
    @Test fun preparedDeleteActionConfirmsCadenceWhenOsNotificationAlreadyGone() = runTest {
        val id = repo.saveTask(null, "首"); reserve(id, "prepared", false)
        clock.advance(Duration.ofMinutes(5))
        engine.handleAction(id, "prepared", ReminderAction.DISMISS)
        assertEquals(Instant.parse("2026-10-01T01:00:00Z").toEpochMilli(), db.dao().state().lastNotifiedAt)
        assertEquals(clock.instant().plusSeconds(86400), repo.snapshots.first().tasks.single().snoozedUntil)
    }
    @Test fun manualEditOfPreparedVisibleReminderPreservesDeliveredCadence() = runTest {
        val id = repo.saveTask(null, "首"); reserve(id, "prepared", false); gateway.visibleToken = "prepared"
        repo.saveTask(id, "首を伸ばす")
        assertEquals(clock.millis(), db.dao().state().lastNotifiedAt)
        assertNull(gateway.visibleToken)
        engine.evaluate(); assertEquals(0, gateway.posts)
    }
    @Test fun yesterdayActionCannotCompleteTodayBeforePeriodicEvaluation() = runTest {
        val id = repo.saveTask(null, "首"); engine.evaluate(); val old = gateway.visibleToken!!
        clock.advance(Duration.ofHours(24))
        engine.handleAction(id, old, ReminderAction.COMPLETE)
        assertTrue(repo.snapshots.first().tasks.single().completions.isEmpty())
        assertNull(gateway.visibleToken)
        assertTrue(db.dao().activeReminders().isEmpty())
    }
    @Test fun timezoneSwitchPreservesCompletionDateAndUsesNewZoneForNextCompletion() = runTest {
        val id = repo.saveTask(null, "首"); repo.completeTask(id)
        zone = ZoneId.of("America/Los_Angeles"); repo.completeTask(id)
        assertEquals(setOf(LocalDate.parse("2026-10-01"), LocalDate.parse("2026-09-30")), repo.snapshots.first().tasks.single().completions.map { it.localDate }.toSet())
    }
    @Test fun notificationReadFailureAfterCommitStillReturnsSavedIdAndSchedulesRecovery() = runTest {
        gateway.failReadOnCall = 2 // Pre-commit reconciliation succeeds; follow-up fails.
        val id = repo.saveTask(null, "private title")
        assertEquals(id, repo.snapshots.first().tasks.single().id)
        assertEquals(1, scheduler.requests)
        gateway.failReadOnCall = null
        engine.evaluate()
        assertEquals(id, gateway.taskId)
    }
    @Test fun cancellationFailureAfterEditCommitDoesNotTurnItIntoRetryableSave() = runTest {
        val id = repo.saveTask(null, "首"); engine.evaluate()
        gateway.failCancel = true
        val requests = scheduler.requests
        assertEquals(id, repo.saveTask(id, "腕"))
        assertEquals("腕", repo.snapshots.first().tasks.single().title)
        assertEquals(requests + 1, scheduler.requests)
        gateway.failCancel = false
        engine.evaluate()
        assertNull(gateway.visibleToken)
        clock.advance(Duration.ofMinutes(30)); engine.evaluate()
        assertEquals("腕", gateway.title)
    }
    @Test fun schedulerFailureAfterCommitReturnsIdAndLaterEvaluationRecovers() = runTest {
        scheduler.failure = IllegalStateException("scheduler")
        val id = repo.saveTask(null, "首")
        assertEquals(id, repo.snapshots.first().tasks.single().id)
        scheduler.failure = null
        engine.evaluate()
        assertEquals(id, gateway.taskId)
        assertEquals(1, repo.snapshots.first().tasks.size)
    }
    @Test fun preCommitFailureDoesNotWriteAndStillFailsTheCommand() = runTest {
        gateway.failReadOnCall = 1
        try { repo.saveTask(null, "首"); fail("Expected command failure") }
        catch (_: IllegalStateException) { }
        assertTrue(repo.snapshots.first().tasks.isEmpty())
        assertEquals(0, scheduler.requests)
    }
    @Test fun cancellationAfterCommitIsPropagatedInsteadOfReportedAsSaveFailure() = runTest {
        scheduler.failure = CancellationException("cancelled")
        try { repo.saveTask(null, "首"); fail("Expected cancellation") }
        catch (_: CancellationException) { }
        assertEquals(1, repo.snapshots.first().tasks.size)
    }
    @Test fun hourlyManualCompletionIsAcceptedExactlyAtTheInterval() = runTest {
        val id = repo.saveTask(null, "水を飲む", recurrenceHours = 2)
        repo.completeTask(id)
        clock.advance(Duration.ofHours(2).minusSeconds(1)); repo.completeTask(id)
        assertEquals(1, repo.snapshots.first().tasks.single().completions.size)
        clock.advance(Duration.ofSeconds(1)); repo.completeTask(id)
        assertEquals(2, repo.snapshots.first().tasks.single().completions.size)
    }
    @Test fun dailyManualCompletionIsAcceptedOnTheNextDateBeforeRecurrenceIsDue() = runTest {
        val id = repo.saveTask(null, "首", 3)
        repo.completeTask(id)
        clock.advance(Duration.ofDays(1)); repo.completeTask(id)
        assertEquals(2, repo.snapshots.first().tasks.single().completions.size)
        engine.evaluate(); assertEquals(0, gateway.posts)
    }
    @Test fun deliveredReminderMissingFromOsSnoozesExactlyAtTheGraceBoundary() = runTest {
        val id = repo.saveTask(null, "首"); reserve(id, "delivered", true)
        clock.advance(Duration.ofMinutes(5))
        newEngine().evaluate()
        assertEquals(clock.instant().plusSeconds(86400), repo.snapshots.first().tasks.single().snoozedUntil)
        assertTrue(db.dao().activeReminders().isEmpty())
    }
    @Test fun dismissingOneTaskCancelsOnlyItsReminder() = runTest {
        repo.saveSettings(ReminderSettings(0, 24, 15))
        val first = repo.saveTask(null, "首"); val second = repo.saveTask(null, "腕")
        engine.evaluate(); val firstToken = gateway.visibleToken!!
        clock.advance(Duration.ofMinutes(15)); engine.evaluate()
        assertEquals(2, gateway.activeCount)
        engine.handleAction(first, firstToken, ReminderAction.SNOOZE)
        assertEquals(1, gateway.activeCount)
        assertEquals(listOf(second), db.dao().activeReminders().map { it.taskId })
        assertNotNull(repo.snapshots.first().tasks.first { it.id == first }.snoozedUntil)
    }
    @Test fun permissionLossDiscardsStoredRemindersWithoutSnoozing() = runTest {
        repo.saveTask(null, "首"); engine.evaluate()
        gateway.allowed = false; engine.evaluate()
        assertTrue(db.dao().activeReminders().isEmpty())
        assertNull(gateway.visibleToken)
        assertNull(repo.snapshots.first().tasks.single().snoozedUntil)
    }
    @Test fun backupRestoresTasksHistoryAndSettingsButKeepsDeviceState() = runTest {
        repo.saveSettings(ReminderSettings(8, 22, 15))
        val daily = repo.saveTask(null, "首", 2)
        repo.completeTask(daily)
        val hourly = repo.saveTask(null, "水", recurrenceHours = 3)
        repo.setArchived(hourly, true)
        repo.recordPermissionRequest()
        val backup = repo.exportBackup()
        assertEquals(listOf("首", "水"), backup.tasks.map { it.title })
        assertEquals(1, backup.tasks.first().completions.size)

        repo.saveTask(null, "消える")
        repo.saveSettings(ReminderSettings(9, 21, 30))
        repo.replaceWithBackup(backup)

        assertEquals(backup, repo.exportBackup())
        val snapshot = repo.snapshots.first()
        assertEquals(ReminderSettings(8, 22, 15), snapshot.settings)
        assertTrue(snapshot.permissionRequested)
        assertEquals(listOf(false, true), snapshot.tasks.map { it.archived })
    }
    @Test fun replacingDataCancelsRemindersForThePreviousTasks() = runTest {
        repo.saveSettings(ReminderSettings(0, 24, 15))
        repo.saveTask(null, "首"); engine.evaluate()
        assertEquals(1, gateway.activeCount)
        val restored = BackupTask("腕", 1, null, clock.instant(), false, null, emptyList())
        repo.replaceWithBackup(Backup(ReminderSettings(0, 24, 15), listOf(restored)))
        assertEquals(0, gateway.activeCount)
        assertTrue(db.dao().activeReminders().isEmpty())
        // The next reminder is for the restored task and does not reuse the old notification ID.
        clock.advance(Duration.ofMinutes(15)); engine.evaluate()
        assertEquals("腕", gateway.title)
        assertEquals(2, db.dao().activeReminders().single().notificationId)
    }
    @Test fun invalidOrFailingReplacementKeepsThePreviousData() = runTest {
        repo.saveTask(null, "首")
        val before = repo.exportBackup()
        val requests = scheduler.requests
        val task = BackupTask("腕", 1, null, clock.instant(), false, null, emptyList())
        val outOfRange = Backup(ReminderSettings(), listOf(task.copy(recurrenceDays = 0)))
        val invalid = runCatching { repo.replaceWithBackup(outOfRange) }.exceptionOrNull()
        assertEquals(BackupProblem.RECURRENCE, (invalid as InvalidBackupException).problem)
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER reject_arm BEFORE INSERT ON tasks WHEN NEW.title = '腕' BEGIN SELECT RAISE(ABORT, 'rejected'); END")
        val rejectedOnInsert = Backup(ReminderSettings(8, 22, 15), listOf(task.copy(title = "脚"), task))
        assertTrue(runCatching { repo.replaceWithBackup(rejectedOnInsert) }.isFailure)
        assertEquals(before, repo.exportBackup())
        assertEquals(requests, scheduler.requests)
    }
    // Issue #9: at most 40 reminders stay visible. The oldest is removed before the next is
    // posted, and its removal does not count as a snooze.
    @Test fun reminderAtTheVisibleLimitReplacesOnlyTheOldest() = runTest {
        postRemindersEvery15Minutes(40)
        val before = db.dao().activeReminders()
        val oldest = before.first()
        engine.evaluate()
        val after = db.dao().activeReminders()
        val newest = after.last()
        assertEquals(40, after.size)
        assertEquals(before.drop(1), after.dropLast(1))
        assertEquals(after.associate { it.notificationId to it.token }, gateway.activeTokens())
        assertEquals(
            listOf("cancel ${oldest.notificationId}", "post ${newest.notificationId}"),
            gateway.calls.takeLast(2),
        )
        assertEquals(1, gateway.cancels)
        val tasks = repo.snapshots.first().tasks
        assertTrue(tasks.all { it.snoozedUntil == null && it.completions.isEmpty() })
    }
    @Test fun reminderBelowTheVisibleLimitKeepsEveryVisibleReminder() = runTest {
        postRemindersEvery15Minutes(39)
        val before = db.dao().activeReminders()
        engine.evaluate()
        val after = db.dao().activeReminders()
        assertEquals(40, after.size)
        assertEquals(before, after.dropLast(1))
        assertEquals(after.associate { it.notificationId to it.token }, gateway.activeTokens())
        assertEquals(0, gateway.cancels)
    }
    // The OS can change between the reconcile read and the removal at the limit, for example
    // when the user swipes the oldest notification away. Only a notification still showing the
    // oldest reminder's token is cancelled.
    @Test fun oldestReminderSwipedAfterReconcileIsNotCancelledAgain() = runTest {
        assertOldestChangedAfterReconcile(replacement = null)
    }
    @Test fun oldestReminderReplacedAfterReconcileKeepsTheOtherNotification() = runTest {
        assertOldestChangedAfterReconcile(replacement = "other")
    }
    /** [replacement] is the token the OS shows instead of the oldest reminder's; null removes it. */
    private suspend fun assertOldestChangedAfterReconcile(replacement: String?) {
        postRemindersEvery15Minutes(40)
        val oldest = db.dao().activeReminders().first()
        val reconcileRead = gateway.reads + 1
        gateway.onRead = { read ->
            if (read == reconcileRead + 1) {
                if (replacement == null) remove(oldest.notificationId) else put(oldest.notificationId, replacement)
            }
        }
        engine.evaluate()
        val after = db.dao().activeReminders()
        assertEquals(40, after.size)
        assertTrue(after.none { it.notificationId == oldest.notificationId })
        assertEquals(0, gateway.cancels)
        assertEquals(41, gateway.posts)
        assertEquals(replacement, gateway.activeTokens()[oldest.notificationId])
    }
    /**
     * Posts [count] reminders, 15 minutes apart, one for each of 41 tasks, so one task is left for
     * the next evaluation. 41 of them end the same day in Tokyo.
     */
    private suspend fun postRemindersEvery15Minutes(count: Int) {
        repo.saveSettings(ReminderSettings(0, 24, 15))
        repo.saveTasks(List(41) { TaskInput("タスク$it", 1) })
        repeat(count) {
            engine.evaluate()
            clock.advance(Duration.ofMinutes(15))
        }
        assertEquals(count, db.dao().activeReminders().size)
        assertEquals(count, gateway.activeCount)
        assertEquals(0, gateway.cancels)
    }
    private suspend fun reserve(id: Long, token: String, delivered: Boolean) {
        db.dao().insertActiveReminder(ActiveReminderEntity(taskId = id, token = token, localDate = "2026-10-01", preparedAt = clock.millis(), deliveredAt = if (delivered) clock.millis() else null))
        if (delivered) db.dao().saveState(ReminderStateEntity(lastNotifiedAt = clock.millis()))
    }
}
private class MutableClock(var now: Instant = Instant.parse("2026-10-01T01:00:00Z")) : Clock() {
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant() = now
    fun advance(duration: Duration) { now = now.plus(duration) }
}
private class FakeGateway : NotificationGateway {
    var allowed = true
    private val visible = mutableMapOf<Int, String>()
    var visibleToken: String?
        get() = visible.values.lastOrNull()
        set(value) { visible.clear(); if (value != null) visible[1] = value }
    val activeCount get() = visible.size
    var posts = 0
    var cancels = 0
    var taskId: Long? = null
    var title: String? = null
    var failure: RuntimeException? = null
    override fun canNotify() = allowed
    var failReadOnCall: Int? = null
    var reads = 0
    var failCancel = false
    /** Changes what the OS shows just before the given read returns. */
    var onRead: (MutableMap<Int, String>.(read: Int) -> Unit)? = null
    /** Posts and cancels in call order, for example "cancel 1" then "post 41". */
    val calls = mutableListOf<String>()
    override fun activeTokens(): Map<Int, String> {
        reads++
        if (reads == failReadOnCall) error("notification read")
        onRead?.invoke(visible, reads)
        return visible.toMap()
    }
    override fun post(notificationId: Int, taskId: Long, token: String, title: String) {
        failure?.let { throw it }; posts++; visible[notificationId] = token; this.taskId = taskId; this.title = title
        calls += "post $notificationId"
    }
    override fun cancel(notificationId: Int) {
        if (failCancel) error("cancel"); cancels++; visible.remove(notificationId); calls += "cancel $notificationId"
    }
}
private class FakeScheduler : ReminderScheduler {
    var requests = 0
    var failure: RuntimeException? = null
    var nextAlarm: Instant? = null
    override fun ensureRecurringEvaluation() = Unit
    override fun requestEvaluation(delay: Duration) { requests++; failure?.let { throw it } }
    override fun scheduleWhileIdle(at: Instant) { nextAlarm = at }
}
