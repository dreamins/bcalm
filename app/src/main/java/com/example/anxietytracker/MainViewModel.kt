package com.example.anxietytracker

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/** Outcome of tapping a number: a message for the snackbar and a way to undo it. */
class LogResult(val message: String, val undo: () -> Unit)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    init { Store.init(app) }

    companion object {
        /** After logging, further edits on the Log screen update that entry for this long. */
        const val EDIT_WINDOW_MS = 2 * 60 * 1000L
    }

    private val _draft = MutableStateFlow(Store.loadDraft())
    val draft: StateFlow<Draft> = _draft
    private val _causes = MutableStateFlow<Set<String>>(emptySet())
    val selectedCauses: StateFlow<Set<String>> = _causes
    val entries = Store.entries
    val causeList = Store.causeList
    val meds = Store.meds
    val cards = Store.cards

    /** The entry just logged and still open for edits (null = next number tap creates a new entry). */
    private val _active = MutableStateFlow<Entry?>(null)
    val activeEntry: StateFlow<Entry?> = _active
    private var expireJob: Job? = null

    /** Minute of today picked with "Earlier today…": the next anxiety tap logs a recalled entry at that time (null = off). */
    private val _recalledMin = MutableStateFlow<Int?>(null)
    val recalledMin: StateFlow<Int?> = _recalledMin
    fun setRecalled(min: Int?) { _recalledMin.value = min }

    /** Snackbar messages for entries logged by a non-anxiety change (shown by the Log screen). */
    private val _logEvents = MutableSharedFlow<LogResult>(extraBufferCapacity = 8)
    val logEvents: SharedFlow<LogResult> = _logEvents.asSharedFlow()

    /** User's explicit open/closed choice for the "Today" card today (null = automatic). */
    private val _todayOpen = MutableStateFlow(Store.loadTodayOpen())
    val todayOpen: StateFlow<Boolean?> = _todayOpen

    /** Re-read draft (applies the midnight reset) e.g. on resume. */
    fun refresh() {
        _draft.value = Store.loadDraft()
        _todayOpen.value = Store.loadTodayOpen()
    }

    fun setTodayOpen(open: Boolean) {
        Store.saveTodayOpen(open)
        _todayOpen.value = open
    }

    fun update(f: (Draft) -> Draft) {
        liveActive()
        val prevDraft = _draft.value
        val prevCauses = _causes.value
        val d = f(prevDraft)
        _draft.value = d
        Store.saveDraft(d)
        afterChange(prevDraft, prevCauses)
    }
    fun setCaffeine(v: Boolean?) = update { it.copy(caffeine = v) }
    fun setFood(v: Boolean?) = update { it.copy(food = v) }
    fun setExercise(v: Boolean?) = update { it.copy(exercise = v, exerciseDay = Store.today()) }
    fun setPartner(v: Int?) = update { it.copy(partner = v) }
    fun setWake(v: Int?) = update { it.copy(wakeMin = v, wakeDay = Store.today()) }
    fun setSleep(v: Int?) = update { it.copy(sleep = v, sleepDay = Store.today()) }
    fun setNightSweats(v: Boolean?) = update { it.copy(nightSweats = v, nightSweatsDay = Store.today()) }
    fun setAlcohol(v: Boolean?) = update { it.copy(alcohol = v, alcoholDay = Store.today()) }
    fun setCannabis(v: Boolean?) = update { it.copy(cannabis = v, cannabisDay = Store.today()) }
    fun setMedDose(i: Int, v: Double?) {
        Store.setMedDose(i, v)   // a setting only: neither logs an entry nor touches an open one
    }

    fun toggleCause(c: String) {
        liveActive()
        val prevCauses = _causes.value
        _causes.value = prevCauses.let { if (c in it) it - c else it + c }
        afterChange(_draft.value, prevCauses)
    }
    fun addCause(c: String) {
        liveActive()
        val prevCauses = _causes.value
        Store.addCause(c)
        _causes.value = prevCauses + c.trim().replace(Regex("[;|,\n]"), " ").take(30)
        afterChange(_draft.value, prevCauses)
    }
    fun removeCause(c: String) {
        Store.removeCause(c)
        _causes.value = _causes.value - c
        syncActive()   // list management only: updates an open entry but never logs a new one
    }

    // ---- tap-to-log ----

    private fun orderedCauses(): List<String> = Store.causeList.value.filter { it in _causes.value }

    private fun newTs(): Long {
        val last = Store.entries.value.lastOrNull()?.ts ?: 0L
        return maxOf(System.currentTimeMillis(), last + 1)
    }

    /** The open entry, or null if the window is closed or the entry was deleted meanwhile. */
    private fun liveActive(): Entry? {
        val a = _active.value ?: return null
        // Re-read from the store so after/tools set meanwhile (setAfter) are never lost when the entry is rebuilt.
        val cur = Store.entries.value.firstOrNull { it.ts == a.ts } ?: run { closeWindow(); return null }
        return cur
    }

    private fun arm(e: Entry) {
        _active.value = e
        expireJob?.cancel()
        expireJob = viewModelScope.launch {
            delay(EDIT_WINDOW_MS)
            finishWindow()
        }
    }

    private fun finishWindow() {
        _active.value = null
        _causes.value = emptySet()   // causes describe that moment; they do not carry over
    }

    /** Closes the edit window now (e.g. when the app goes to the background). */
    fun closeWindow() {
        expireJob?.cancel()
        expireJob = null
        finishWindow()
    }

    fun onAppStopped() = closeWindow()

    private fun commit(e: Entry) {
        Store.update(e)
        arm(e)
    }

    /** Re-saves the open entry with the current draft + causes (keeps its timestamp and anxiety value). */
    private fun syncActive() {
        val a = liveActive() ?: return
        commit(Store.entryFrom(_draft.value.copy(anxiety = a.anxiety), orderedCauses(), a.ts, a.offsetMin, a.joy).copy(after = a.after, tools = a.tools, source = a.source, promptId = a.promptId))
    }

    /** A non-anxiety change was made: update the open entry, or log a new one without anxiety. */
    private fun afterChange(prevDraft: Draft, prevCauses: Set<String>) {
        if (liveActive() != null) { syncActive(); return }
        val e = Store.entryFrom(_draft.value.copy(anxiety = null), orderedCauses(), newTs())
        Store.add(e)
        arm(e)
        _logEvents.tryEmit(LogResult("Logged without anxiety level") {
            Store.delete(e)
            if (_active.value?.ts == e.ts) {
                expireJob?.cancel()
                expireJob = null
                _active.value = null
            }
            _causes.value = prevCauses
            restoreDraft(prevDraft)
        })
    }

    private fun restoreDraft(d: Draft) {
        _draft.value = d
        Store.saveDraft(d)
    }

    /** A number was tapped: log a new entry, or update the one logged moments ago. */
    fun tapAnxiety(n: Int): LogResult? {
        _recalledMin.value?.let { return tapRecalled(it, n) }
        val prevDraft = _draft.value
        val a = liveActive()
        if (a != null && a.anxiety == n) {
            arm(a)   // same number again: nothing to change, just keep the window open
            return null
        }
        val d = prevDraft.copy(anxiety = n)
        _draft.value = d
        Store.saveDraft(d)
        val ts = a?.ts ?: newTs()
        val e = Store.entryFrom(d, orderedCauses(), ts, if (a != null) a.offsetMin else localOffsetMin(ts), a?.joy)
            .copy(after = a?.after, tools = a?.tools ?: emptyList(), source = a?.source ?: SOURCE_MANUAL, promptId = a?.promptId)
        val hist = Store.entries.value
        val spike = isSpike(hist, e) && (a == null || !isSpike(hist, a))   // starts a follow-up series (manual entries only)
        if (a == null) {
            Store.add(e)
            arm(e)
            if (spike) Prompts.startFollowups(getApplication(), e)
            return LogResult("Logged $n") {
                if (spike) Prompts.cancelFollowups(getApplication(), e)
                Store.delete(e)
                expireJob?.cancel()
                expireJob = null
                _active.value = null
                restoreDraft(prevDraft)
            }
        }
        commit(e)
        if (spike) Prompts.startFollowups(getApplication(), e)
        return LogResult(if (a.anxiety == null) "Logged $n" else "Updated to $n") {
            if (spike) Prompts.cancelFollowups(getApplication(), e)
            if (_active.value?.ts == a.ts) commit(a)
            restoreDraft(prevDraft)
        }
    }

    /**
     * Logs [n] for minute [min] of today as a new recalled entry (same draft fields as a normal log). It never becomes the
     * open entry, starts no follow-ups and does not open the calm card; the recalled time is cleared afterwards.
     */
    private fun tapRecalled(min: Int, n: Int): LogResult {
        var ts = java.time.LocalDate.now().atTime(min / 60, min % 60).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        if (ts >= System.currentTimeMillis()) { _recalledMin.value = null; return LogResult("Pick a time earlier today") {} }
        while (Store.entries.value.any { it.ts == ts }) ts += 1000
        val prevDraft = _draft.value
        val prevCauses = _causes.value
        val d = prevDraft.copy(anxiety = n)
        _draft.value = d
        Store.saveDraft(d)
        val e = Store.entryFrom(d, orderedCauses(), ts, localOffsetMin(ts)).copy(source = SOURCE_RECALLED)
        Store.add(e)
        _recalledMin.value = null
        if (_active.value == null) _causes.value = emptySet()   // causes describe that moment; no open entry to keep them for
        return LogResult("Logged $n for ${fmtMin(min)}") {
            Store.delete(e)
            _recalledMin.value = min
            if (_active.value == null) _causes.value = prevCauses
            restoreDraft(prevDraft)
        }
    }

    /**
     * Highest manual spike (see [isSpike]) in the 8 h before [e] when [e] is at least 2 below it AND strictly lower than the
     * most recent manual rating in that window (so a rise after the drop, e.g. 8, 3, then 6, does not count), else null
     * ("what helped?" trigger).
     */
    fun spikeBefore(e: Entry): Int? {
        val a = e.anxiety ?: return null
        val all = Store.entries.value
        val prior = all.filter { it.isManual() && it.ts < e.ts && e.ts - it.ts <= 8 * 3_600_000L && it.anxiety != null }
        val sp = prior.filter { isSpike(all, it) }.maxOfOrNull { it.anxiety!! } ?: return null
        val last = prior.maxByOrNull { it.ts }?.anxiety
        if (last != null && a >= last) return null
        return sp.takeIf { a <= it - 2 }
    }

    /** Up to 8 calming causes: negative curve-pattern diff first (most negative first), then frequent on entries with anxiety <= 3. */
    fun calmingCauses(): List<String> {
        val all = Store.entries.value
        val list = Store.causeList.value
        val out = ArrayList<String>()
        buildCurve(all).patterns.causes.filter { it.diff < 0 }.sortedBy { it.diff }.forEach { if (it.label in list) out += it.label }
        all.filter { (it.anxiety ?: 99) <= 3 }.flatMap { it.causes.distinct() }.groupingBy { it }.eachCount().entries
            .sortedByDescending { it.value }.forEach { if (it.key in list && it.key !in out) out += it.key }
        return out.take(8)
    }

    /** Adds [c] to the cause list (like the Log screen) without selecting it anywhere; returns the cleaned name. */
    fun addCauseOnly(c: String): String {
        Store.addCause(c)
        val n = c.trim().replace(Regex("[;|,\n]"), " ").take(30)
        return Store.causeList.value.firstOrNull { it.equals(n, true) } ?: ""
    }

    /** Saves "what helped" causes and joy on the entry at [ts] (keeps the open entry in sync). */
    fun saveHelped(ts: Long, causes: List<String>, joy: Int?) {
        val cur = Store.entries.value.firstOrNull { it.ts == ts } ?: return
        val e = cur.copy(causes = Store.causeList.value.filter { it in causes } + causes.filter { it !in Store.causeList.value },
            joy = joy ?: cur.joy)
        if (_active.value?.ts == ts) { _causes.value = e.causes.toSet(); commit(e) } else Store.update(e)
    }

    /**
     * One-tap answer to check-in [id] with [n]: logs a new entry from the current draft (daily fields carried over, no causes)
     * marked as prompted, marks the prompt answered and leaves the entry open for edits like a manual log.
     * Returns null if the prompt is no longer pending.
     */
    fun answerPrompt(id: String, n: Int): Entry? {
        val p = Store.prompts.value.firstOrNull { it.id == id } ?: return null
        if (p.status != PROMPT_PENDING) return null
        val d = _draft.value.copy(anxiety = n)
        _draft.value = d
        Store.saveDraft(d)
        _causes.value = emptySet()
        val fu = p.isFollowup()
        val e = Store.entryFrom(d, emptyList(), newTs()).copy(source = if (fu) SOURCE_FOLLOWUP else SOURCE_PROMPTED, promptId = id)
        Store.add(e)
        Store.setPromptStatus(id, PROMPT_ANSWERED, System.currentTimeMillis())
        Prompts.cancelNotification(getApplication(), p.window)
        // Back near baseline: the rest of this follow-up series is no longer needed.
        if (fu && n <= currentBaseline(Store.entries.value).at(e.minuteOfDay().toDouble()) + 1.0) Prompts.endSeries(getApplication(), id)
        arm(e)
        return e
    }

    /**
     * A joy number was tapped (1..5). With an open entry it sets that entry's joy (the same number again clears it);
     * otherwise it logs a new entry with joy and no anxiety. Joy is never part of the carried-over draft.
     */
    fun tapJoy(n: Int): LogResult? {
        val a = liveActive()
        if (a == null) {
            val e = Store.entryFrom(_draft.value.copy(anxiety = null), orderedCauses(), newTs(), joy = n)
            Store.add(e)
            arm(e)
            return LogResult("Logged joy $n") {
                Store.delete(e)
                if (_active.value?.ts == e.ts) {
                    expireJob?.cancel()
                    expireJob = null
                    _active.value = null
                }
            }
        }
        val newJoy = if (a.joy == n) null else n
        commit(Store.entryFrom(_draft.value.copy(anxiety = a.anxiety), orderedCauses(), a.ts, a.offsetMin, newJoy).copy(after = a.after, tools = a.tools, source = a.source, promptId = a.promptId))
        return LogResult(if (newJoy == null) "Joy cleared" else "Joy set to $newJoy") {
            if (_active.value?.ts == a.ts) commit(a)
        }
    }

    /** Records the re-rated anxiety (and coping tool) on the entry at [ts]; keeps the open entry in sync. */
    fun setAfter(ts: Long, after: Int?, tool: String?) {
        Store.setAfter(ts, after, tool)
        if (_active.value?.ts == ts) _active.value = Store.entries.value.firstOrNull { it.ts == ts }
    }

    fun delete(e: Entry) = Store.delete(e)
    fun restore(e: Entry) = Store.add(e)
}
