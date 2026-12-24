package com.lokesh.tidy

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.lokesh.tidy.data.AiNoteDraft
import com.lokesh.tidy.data.AiPlanDraft
import com.lokesh.tidy.data.AiTaskDraft
import com.lokesh.tidy.data.AiUndoSummary
import com.lokesh.tidy.data.Category
import com.lokesh.tidy.data.Note
import com.lokesh.tidy.data.Repository
import com.lokesh.tidy.data.Task
import com.lokesh.tidy.reminder.Reminders
import com.lokesh.tidy.ui.Dates
import com.lokesh.tidy.ui.screens.CheckItem
import com.lokesh.tidy.ui.screens.applyChecklistValueChange
import com.lokesh.tidy.ui.screens.convertNoteToTask
import com.lokesh.tidy.ui.screens.makeEditableCheckItem
import com.lokesh.tidy.ui.screens.parseChecklist
import com.lokesh.tidy.ui.screens.serializeChecklist
import org.junit.Assert.*
import org.junit.Test
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId

class TidyLogicTest {
    private val zone = ZoneId.of("UTC")
    private fun completedAt(date: LocalDate, hour: Int = 10): Long =
        date.atTime(hour, 0).atZone(zone).toInstant().toEpochMilli()

    // ---------- Recurring tasks ----------

    @Test
    fun nextOccurrence_dailyAndWeekly() {
        val wed = LocalDate.of(2026, 11, 18)
        assertEquals(LocalDate.of(2026, 11, 19), Repository.nextOccurrence(wed, "DAILY", wed))
        assertEquals(LocalDate.of(2026, 11, 25), Repository.nextOccurrence(wed, "WEEKLY", wed))
    }

    @Test
    fun nextOccurrence_weekdaysSkipsWeekend() {
        val fri = LocalDate.of(2026, 11, 20)
        assertEquals(DayOfWeek.FRIDAY, fri.dayOfWeek)
        val next = Repository.nextOccurrence(fri, "WEEKDAYS", fri)
        assertEquals(LocalDate.of(2026, 11, 23), next)
        assertEquals(DayOfWeek.MONDAY, next.dayOfWeek)
    }

    @Test
    fun nextOccurrence_catchesUpOverdueTasksToTodayOrFuture() {
        val old = LocalDate.of(2026, 11, 10)
        val today = LocalDate.of(2026, 11, 20)
        val nextDaily = Repository.nextOccurrence(old, "DAILY", today)
        assertFalse(nextDaily.isBefore(today))
        assertEquals(today, nextDaily)

        val nextWeekly = Repository.nextOccurrence(old, "WEEKLY", today)
        assertEquals(LocalDate.of(2026, 11, 24), nextWeekly)
    }

    @Test
    fun nextOccurrence_monthlyAndYearly() {
        val jan31 = LocalDate.of(2026, 1, 31)
        assertEquals(LocalDate.of(2026, 2, 28), Repository.nextOccurrence(jan31, "MONTHLY", jan31))
        assertEquals(LocalDate.of(2027, 1, 31), Repository.nextOccurrence(jan31, "YEARLY", jan31))
    }

    // ---------- Streaks (overdue counts toward today only) ----------

    @Test
    fun streaks_emptyAndSingleToday() {
        val today = LocalDate.of(2026, 11, 20)
        assertEquals(0 to 0, Repository.streaks(emptyList(), today, zone))

        val tasks = listOf(Task(title = "A", completed = true, completedAt = completedAt(today)))
        assertEquals(1 to 1, Repository.streaks(tasks, today, zone))
    }

    @Test
    fun streaks_yesterdayOnlyStillActiveBeforeTodayCompletion() {
        val today = LocalDate.of(2026, 11, 20)
        val tasks = listOf(
            Task(title = "D1", completed = true, completedAt = completedAt(today.minusDays(2))),
            Task(title = "D2", completed = true, completedAt = completedAt(today.minusDays(1))),
        )
        assertEquals(2 to 2, Repository.streaks(tasks, today, zone))
    }

    @Test
    fun streaks_brokenIfGapBeforeYesterday() {
        val today = LocalDate.of(2026, 11, 20)
        val tasks = listOf(
            Task(title = "Old1", completed = true, completedAt = completedAt(today.minusDays(5))),
            Task(title = "Old2", completed = true, completedAt = completedAt(today.minusDays(4))),
            Task(title = "Old3", completed = true, completedAt = completedAt(today.minusDays(3))),
        )
        assertEquals(0 to 3, Repository.streaks(tasks, today, zone))
    }

    @Test
    fun streaks_overdueTaskCompletedTodayCountsTowardTodayOnly() {
        val today = LocalDate.of(2026, 11, 20)
        // Due 3 days ago, completed today -> counts for today only, not backfilling missed days
        val overdueTask = Task(
            title = "Late bill",
            dueDate = today.minusDays(3).toEpochDay(),
            completed = true,
            completedAt = completedAt(today),
        )
        assertEquals(1 to 1, Repository.streaks(listOf(overdueTask), today, zone))
    }

    // ---------- Checklist parsing & multi-line preservation ----------

    @Test
    fun checklist_serializeAndParsePreservesStatesAndMultilineItems() {
        val items = listOf(
            CheckItem(done = true, text = "Buy milk\n2 liters"),
            CheckItem(done = false, text = "Call Mom"),
            CheckItem(done = true, text = "Pack bags\nPassport\nCharger"),
        )
        val serialized = serializeChecklist(items)
        val parsed = parseChecklist(serialized)
        assertEquals(items, parsed)
    }

    @Test
    fun checklist_handlesZeroWidthMarkerWhenReturningFromSimpleText() {
        val raw = "First line\u200B\nSecond line\nThird item"
        val items = parseChecklist(raw)
        assertEquals(
            listOf(
                CheckItem(false, "First line\nSecond line"),
                CheckItem(false, "Third item"),
            ),
            items
        )
    }

    @Test
    fun checklist_blankReturnsEmpty() {
        assertTrue(parseChecklist("").isEmpty())
        assertTrue(parseChecklist("   \n  ").isEmpty())
    }

    // ---------- Reminders & Date formatting ----------

    @Test
    fun reminders_triggerTimeHandlesTimedAndAllDayTasks() {
        val day = LocalDate.of(2026, 11, 20).toEpochDay()
        val timed = Task(title = "Meeting", dueDate = day, dueTime = 14 * 60 + 30, reminderOffset = 15)
        val due = Reminders.dueTimeMillis(timed)!!
        val trigger = Reminders.triggerTime(timed)!!
        assertEquals(15 * 60_000L, due - trigger)

        val allDay = Task(title = "All day", dueDate = day, dueTime = null, reminderOffset = 0)
        assertEquals(Reminders.dueTimeMillis(allDay), Reminders.triggerTime(allDay))

        val noReminder = Task(title = "None", dueDate = day, dueTime = 600, reminderOffset = null)
        assertNull(Reminders.triggerTime(noReminder))
    }

    @Test
    fun dates_labelsAndCustomReminderFormatting() {
        assertEquals("Off", Dates.reminderLabel(null).let { if (it == "No reminder") "Off" else it })
        assertEquals("At time", Dates.reminderLabel(0))
        assertEquals("10 min before", Dates.reminderLabel(10))
        assertEquals("1 hour before", Dates.reminderLabel(60))
        assertEquals("2 hr before", Dates.reminderLabel(120))
        assertEquals("1 day before", Dates.reminderLabel(1440))
        assertEquals("3 days before", Dates.reminderLabel(4320))
        assertEquals("1h 30m before", Dates.reminderLabel(90))
        assertEquals("1d 2h 15m before", Dates.reminderLabel(1440 + 120 + 15))
        assertEquals("9:05 AM", Dates.time(9 * 60 + 5))
        assertEquals("12:00 PM", Dates.time(12 * 60))
        assertEquals("12:30 AM", Dates.time(30))
    }

    @Test
    fun checklist_backspaceOnEmptyItemMovesCursorToEndOfPreviousItem() {
        var nextId = 10L
        val items = mutableListOf(
            makeEditableCheckItem(1L, false, "First item"),
            makeEditableCheckItem(2L, false, "Second item"),
            makeEditableCheckItem(3L, false, ""),
        )
        // Simulate Backspace in empty item 3 (sentinel deleted -> empty string)
        val focusedUid = applyChecklistValueChange(items, 2, TextFieldValue("", TextRange(0))) { nextId++ }
        assertEquals(2L, focusedUid)
        assertEquals(2, items.size)
        assertEquals("Second item", items[1].cleanText)
        // Cursor must be at the very end of "Second item" (1 + length because of leading sentinel)
        assertEquals(1 + "Second item".length, items[1].tfv.selection.start)
    }

    @Test
    fun checklist_doubleEnterOnEmptyLineMovesToNewItemBelow() {
        var nextId = 10L
        val items = mutableListOf(
            makeEditableCheckItem(1L, false, "Buy milk"),
        )
        // 1st Enter at end of "Buy milk" -> adds a newline within item 0
        val afterFirstEnter = TextFieldValue("\u200BBuy milk\n", TextRange(1 + "Buy milk\n".length))
        val focus1 = applyChecklistValueChange(items, 0, afterFirstEnter) { nextId++ }
        assertNull(focus1)
        assertEquals(1, items.size)
        assertEquals("Buy milk\n", items[0].cleanText)

        // 2nd Enter on that empty line -> strips trailing newline from item 0 and creates/focuses item 1
        val afterSecondEnter = TextFieldValue("\u200BBuy milk\n\n", TextRange(1 + "Buy milk\n\n".length))
        val focus2 = applyChecklistValueChange(items, 0, afterSecondEnter) { nextId++ }
        assertEquals(10L, focus2)
        assertEquals(2, items.size)
        assertEquals("Buy milk", items[0].cleanText)
        assertEquals("", items[1].cleanText)
    }

    @Test
    fun aiPlan_parsesFencedJsonFieldsAndUndoReceipt() {
        val today = LocalDate.of(2026, 11, 22)
        val aiReply = """
            Here is your plan:
            ```json
            {"tasks":[{"title":"Study Kotlin"}]}
            ```
        """.trimIndent()

        assertEquals("""{"tasks":[{"title":"Study Kotlin"}]}""", Repository.extractJsonObjectOrArray(aiReply))
        assertEquals(LocalDate.of(2026, 11, 24).toEpochDay(), Repository.parseFlexibleDate("2026-11-24", today))
        assertEquals(today.plusDays(1).toEpochDay(), Repository.parseFlexibleDate("tomorrow", today))
        assertEquals(today.plusDays(3).toEpochDay(), Repository.parseFlexibleDate("+3d", today))
        assertNull(Repository.parseFlexibleDate("someday", today))

        assertEquals(16 * 60 + 30, Repository.parseFlexibleTime("16:30"))
        assertEquals(16 * 60 + 30, Repository.parseFlexibleTime("4:30 PM"))
        assertEquals(9 * 60, Repository.parseFlexibleTime("9:00 AM"))
        assertEquals(3, Repository.parseFlexiblePriority("high"))
        assertEquals(5, Repository.parseFlexibleNoteColor("butter"))

        val prompt = Repository.buildAiPrompt(emptyList(), today)
        assertTrue(prompt.contains("2026-11-22"))
        assertTrue(prompt.contains("\"tasks\""))
        assertTrue(prompt.contains("\"notes\""))

        val receipt = AiUndoSummary(listOf(11L, 12L), listOf(5L), listOf(3L))
        val parsedReceipt = AiUndoSummary.fromJson(receipt.toJson())
        assertEquals(receipt, parsedReceipt)
        assertEquals("2 tasks & 1 note", receipt.label())
    }

    @Test
    fun convertNoteToTask_mapsChecklistItemsToSubtasks() {
        val converted = convertNoteToTask(
            title = "Weekend Trip",
            content = "",
            isChecklist = true,
            checklistItems = listOf(CheckItem(true, "Book tickets"), CheckItem(false, "Pack bag"))
        )
        assertEquals("Weekend Trip", converted.task.title)
        assertEquals(2, converted.subtasks.size)
        assertTrue(converted.subtasks[0].done)
        assertEquals("Book tickets", converted.subtasks[0].title)
        assertFalse(converted.subtasks[1].done)
        assertEquals("Pack bag", converted.subtasks[1].title)
    }

    @Test
    fun splitLeadingEmojiAndName_extractsEmojiAndCleanListName() {
        assertEquals("" to "Personal", Repository.splitLeadingEmojiAndName("Personal"))
        assertEquals("🌿" to "Personal", Repository.splitLeadingEmojiAndName("🌿 Personal"))
        assertEquals("🌿" to "Personal", Repository.splitLeadingEmojiAndName("📌 🌿 Personal"))
        assertEquals("🍎" to "Diet Plan", Repository.splitLeadingEmojiAndName("🍎 Diet Plan"))
    }

    @Test
    fun customWeekdays_snapNextOccurrenceAndFlexibleParsing() {
        val tue = LocalDate.of(2026, 12, 22) // Tuesday (ISO 2)
        assertEquals(DayOfWeek.TUESDAY, tue.dayOfWeek)

        val mwf = Repository.parseRepeatDays("DAYS:1,3,5")
        assertEquals(setOf(1, 3, 5), mwf)
        assertEquals("DAYS:1,3,5", Repository.encodeRepeatDays(listOf(5, 1, 3, 1)))

        // Created on Tuesday -> snaps to Wednesday (Dec 23)
        val snapped = Repository.snapToSelectedDays(tue, mwf)
        assertEquals(LocalDate.of(2026, 12, 23), snapped)
        assertEquals(DayOfWeek.WEDNESDAY, snapped.dayOfWeek)

        // Completing Wednesday -> advances to Friday (Dec 25) -> then Monday (Dec 28)
        val fri = Repository.nextOccurrence(snapped, "DAYS:1,3,5", snapped)
        assertEquals(LocalDate.of(2026, 12, 25), fri)
        val mon = Repository.nextOccurrence(fri, "DAYS:1,3,5", fri)
        assertEquals(LocalDate.of(2026, 12, 28), mon)

        // Flexible AI repeat strings
        assertEquals("DAYS:1,3,5", Repository.parseFlexibleRepeat("days:mon, wed, fri"))
        assertEquals("DAYS:6,7", Repository.parseFlexibleRepeat("weekends"))
        assertEquals("Weekends", Dates.repeatLabel("DAYS:6,7"))
        assertEquals("Daily", Dates.repeatLabel("DAYS:1,2,3,4,5,6,7"))
        assertEquals("Weekdays", Dates.repeatLabel("DAYS:1,2,3,4,5"))
    }

    @Test
    fun dates_24HourTimeAndWeekStartCalculations() {
        assertEquals("4:30 PM", Dates.time(16 * 60 + 30, is24Hour = false))
        assertEquals("16:30", Dates.time(16 * 60 + 30, is24Hour = true))
        assertEquals("00:05", Dates.time(5, is24Hour = true))

        val wed = LocalDate.of(2026, 12, 23)
        assertEquals(LocalDate.of(2026, 12, 21), Dates.weekStart(wed, DayOfWeek.MONDAY))
        assertEquals(LocalDate.of(2026, 12, 20), Dates.weekStart(wed, DayOfWeek.SUNDAY))
        assertEquals(DayOfWeek.SUNDAY, Dates.orderedDaysOfWeek(DayOfWeek.SUNDAY).first())
        assertEquals(DayOfWeek.SATURDAY, Dates.orderedDaysOfWeek(DayOfWeek.SUNDAY).last())
    }

    @Test
    fun findAiPlanDuplicates_detectsMatchingTasksNotesAndChecklistStates() {
        val today = LocalDate.of(2026, 12, 23).toEpochDay()
        val cats = listOf(
            Category(id = 1L, name = "Personal", emoji = "🌿"),
            Category(id = 2L, name = "Work", emoji = "💼"),
        )
        val existingTasks = listOf(
            Task(id = 10L, title = "Morning Workout", dueDate = today, dueTime = 7 * 60, categoryId = 1L),
            Task(id = 11L, title = "Ship release", dueDate = today, dueTime = null, categoryId = 2L, completed = true, completedAt = completedAt(LocalDate.ofEpochDay(today))),
        )
        val existingNotes = listOf(
            Note(id = 20L, title = "Packing List", content = "[x] Passport\n[ ] Charger", isChecklist = true),
            Note(id = 21L, title = "Book Quote", content = "Stay hungry,\nstay foolish.", isChecklist = false),
        )

        val plan = AiPlanDraft(
            tasks = listOf(
                // Duplicate of #10 (extra whitespace, different casing, emoji prefix in list)
                AiTaskDraft(title = "  morning   workout ", dueDate = today, dueTime = 7 * 60, listName = "🌿 Personal"),
                // Duplicate of #11 (already completed today on same schedule & list)
                AiTaskDraft(title = "Ship Release", dueDate = today, dueTime = null, listName = "Work"),
                // New task (same title as #10, but scheduled for tomorrow!)
                AiTaskDraft(title = "Morning Workout", dueDate = today + 1, dueTime = 7 * 60, listName = "Personal"),
                // Intra-batch duplicate of the tomorrow task right above
                AiTaskDraft(title = "Morning Workout", dueDate = today + 1, dueTime = 7 * 60, listName = "Personal"),
            ),
            notes = listOf(
                // Duplicate of #20 even though Passport was already checked off [x] in Tidy!
                AiNoteDraft(title = "packing list", content = "[ ] Passport\n[ ] Charger", isChecklist = true),
                // Brand-new note
                AiNoteDraft(title = "Project Ideas", content = "Offline sync", isChecklist = false),
            )
        )

        val report = Repository.findAiPlanDuplicates(plan, existingTasks, existingNotes, cats, today, zone)
        assertTrue(report.hasDuplicates)
        assertEquals(setOf(0, 1, 3), report.duplicateTaskIndices)
        assertEquals(setOf(0), report.duplicateNoteIndices)
        assertEquals("3 duplicate tasks & 1 duplicate note found", report.summaryText())
    }
}
