package com.example.anxietytracker

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.LocalDate

data class SyncState(val time: Long, val message: String)

/** A medication as set in Settings (unit is one of [MED_UNITS]; dose = current dose, null = none). */
data class MedSetting(val name: String, val unit: String, val usualTime: Int?, val dose: Double?) {
    /** Same identity as [Med.id], so entries are matched to settings by name, never by slot. */
    val id: String get() = medId(name)
}

/** Draft + settings in SharedPreferences; entries in a simple line file. */
object Store {
    private lateinit var prefs: SharedPreferences
    private lateinit var file: File
    private lateinit var appCtx: Context
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries: StateFlow<List<Entry>> = _entries
    private lateinit var promptFile: File
    private val _prompts = MutableStateFlow<List<PromptRec>>(emptyList())
    val prompts: StateFlow<List<PromptRec>> = _prompts

    @Synchronized
    fun init(ctx: Context) {
        if (::prefs.isInitialized) return
        val app = ctx.applicationContext
        appCtx = app
        prefs = app.getSharedPreferences("draft", Context.MODE_PRIVATE)
        file = File(app.filesDir, "entries.txt")
        _entries.value = readFile()
        promptFile = File(app.filesDir, "prompts.txt")
        _prompts.value = readPrompts()
        loadCauses()
        loadMedDose()
        loadCards()
        _syncUri.value = prefs.getString("syncUri", null)
        _syncState.value = SyncState(prefs.getLong("syncTime", 0L), prefs.getString("syncMsg", "") ?: "")
    }

    // ---- draft ----
    fun loadDraft(): Draft {
        fun i(k: String) = if (prefs.contains(k)) prefs.getInt(k, 0) else null
        fun b(k: String) = i(k)?.let { it == 1 }
        return Draft(
            anxiety = i("anxiety"), caffeine = b("caffeine"), food = b("food"),
            exercise = b("exercise"), exerciseDay = prefs.getLong("exerciseDay", 0),
            partner = i("partner"),
            wakeMin = i("wakeMin"), wakeDay = prefs.getLong("wakeDay", 0),
            sleep = i("sleep"), sleepDay = prefs.getLong("sleepDay", 0),
            nightSweats = b("nightSweats"), nightSweatsDay = prefs.getLong("nightSweatsDay", 0),
            alcohol = b("alcohol"), alcoholDay = prefs.getLong("alcoholDay", 0),
            cannabis = b("cannabis"), cannabisDay = prefs.getLong("cannabisDay", 0),
        ).normalized()
    }

    fun saveDraft(d: Draft) {
        val e = prefs.edit()
        fun put(k: String, v: Int?) { if (v == null) e.remove(k) else e.putInt(k, v) }
        put("anxiety", d.anxiety); put("caffeine", d.caffeine?.let { if (it) 1 else 0 })
        put("food", d.food?.let { if (it) 1 else 0 })
        put("exercise", d.exercise?.let { if (it) 1 else 0 })
        put("nightSweats", d.nightSweats?.let { if (it) 1 else 0 })
        put("alcohol", d.alcohol?.let { if (it) 1 else 0 })
        put("cannabis", d.cannabis?.let { if (it) 1 else 0 })
        put("partner", d.partner); put("wakeMin", d.wakeMin); put("sleep", d.sleep)
        e.putLong("exerciseDay", d.exerciseDay).putLong("wakeDay", d.wakeDay)
            .putLong("sleepDay", d.sleepDay).putLong("nightSweatsDay", d.nightSweatsDay)
            .putLong("alcoholDay", d.alcoholDay).putLong("cannabisDay", d.cannabisDay).apply()
    }

    // ---- "Today" card open/closed choice (valid for the day it was made) ----
    fun loadTodayOpen(): Boolean? =
        if (prefs.getLong("todayOpenDay", -1L) == today() && prefs.contains("todayOpen"))
            prefs.getBoolean("todayOpen", false) else null

    fun saveTodayOpen(open: Boolean) {
        prefs.edit().putLong("todayOpenDay", today()).putBoolean("todayOpen", open).apply()
    }

    // ---- settings ----
    // ---- prompted check-ins: on/off, three windows (minutes of day), pause (epoch day prompts resume on; 0 = not paused) ----
    var promptsOn: Boolean
        get() = prefs.getBoolean("promptsOn", true)
        set(v) { prefs.edit().putBoolean("promptsOn", v).apply() }
    var promptsPausedUntil: Long
        get() = prefs.getLong("promptsPausedUntil", 0L)
        set(v) { prefs.edit().putLong("promptsPausedUntil", v).apply() }
    var followupsOn: Boolean
        get() = prefs.getBoolean("followupsOn", true)
        set(v) { prefs.edit().putBoolean("followupsOn", v).apply() }
    var promptsMigrated: Boolean
        get() = prefs.getBoolean("promptsMigrated", false)
        set(v) { prefs.edit().putBoolean("promptsMigrated", v).apply() }
    var introSeenVersion: Long
        get() = prefs.getLong("introSeenVersion", 0L)
        set(v) { prefs.edit().putLong("introSeenVersion", v).apply() }
    fun promptWindow(w: Int): Pair<Int, Int> =
        prefs.getInt("promptStart$w", Prompts.DEFAULTS[w].first) to prefs.getInt("promptEnd$w", Prompts.DEFAULTS[w].second)
    fun setPromptWindow(w: Int, start: Int, end: Int) {
        prefs.edit().putInt("promptStart$w", start).putInt("promptEnd$w", end).apply()
    }

    var chartView: Int  // 0 = time of day, 1 = since waking, 2 = over time
        get() = prefs.getInt("chartView3", 0)
        set(v) { prefs.edit().putInt("chartView3", v).apply() }

    var chartModeled: Boolean  // time of day / since waking: modeled curve (true) or logged averages
        get() = prefs.getBoolean("chartModeled", true)
        set(v) { prefs.edit().putBoolean("chartModeled", v).apply() }

    // ---- Drive/CSV sync target (a SAF document uri) and last result ----
    private val _syncUri = MutableStateFlow<String?>(null)
    val syncUri: StateFlow<String?> = _syncUri
    private val _syncState = MutableStateFlow(SyncState(0L, ""))
    val syncState: StateFlow<SyncState> = _syncState

    /** Hash of the exact bytes the app last wrote to the sync file; a different hash in the file means it was edited elsewhere. */
    var syncHash: String?
        get() = prefs.getString("syncHash", null)
        set(v) { prefs.edit().apply { if (v == null) remove("syncHash") else putString("syncHash", v) }.apply() }

    fun setSyncUri(uri: String?) {
        _syncUri.value = uri
        val e = prefs.edit().remove("syncHash")
        if (uri == null) e.remove("syncUri") else e.putString("syncUri", uri)
        e.apply()
        setSyncResult("")
    }

    /** Records the outcome of the latest sync attempt (empty message = nothing synced yet). */
    fun setSyncResult(msg: String) {
        val st = SyncState(if (msg.isEmpty()) 0L else System.currentTimeMillis(), msg)
        _syncState.value = st
        prefs.edit().putLong("syncTime", st.time).putString("syncMsg", st.message).apply()
    }

    // ---- medication: name/unit/usual time set in Settings; dose picked on the Log screen ----
    // Med 1 keeps the original prefs keys (medName, medUnit, medUsualTime, medDoseNum); meds 2..4 use "<key>_<index>".
    // "medCount" (default 1, max MAX_MEDS) says how many slots are shown.
    private fun mk(base: String, i: Int) = if (i == 0) base else "${base}_$i"
    private fun medCount() = prefs.getInt("medCount", 1).coerceIn(1, MAX_MEDS)

    private fun readMed(i: Int) = MedSetting(
        prefs.getString(mk("medName", i), "") ?: "",
        normalizeMedUnit(prefs.getString(mk("medUnit", i), null)),
        if (prefs.contains(mk("medUsualTime", i))) prefs.getInt(mk("medUsualTime", i), 0) else null,
        prefs.getString(mk("medDoseNum", i), null)?.toDoubleOrNull())

    /** Configured medications (always at least one slot, possibly blank). Doses carry over day to day until changed. */
    private val _meds = MutableStateFlow<List<MedSetting>>(emptyList())
    val meds: StateFlow<List<MedSetting>> = _meds
    private fun reloadMeds() { _meds.value = List(medCount()) { readMed(it) } }

    private fun editMed(i: Int, sync: Boolean = true, f: android.content.SharedPreferences.Editor.() -> Unit) {
        if (i !in 0 until medCount()) return
        prefs.edit().apply(f).apply()
        reloadMeds()
        if (sync) CsvSync.enqueueIfEnabled(appCtx)
    }
    fun setMedName(i: Int, v: String) = editMed(i) { putString(mk("medName", i), clean(v)) }
    fun setMedUnit(i: Int, v: String) = editMed(i) { putString(mk("medUnit", i), normalizeMedUnit(v)) }
    /** Usual time taken, minutes since midnight (null = none). */
    fun setMedUsualTime(i: Int, v: Int?) = editMed(i) { if (v == null) remove(mk("medUsualTime", i)) else putInt(mk("medUsualTime", i), v) }
    /** Current dose (null = none); recorded with every entry. */
    fun setMedDose(i: Int, v: Double?) = editMed(i) { if (v == null) remove(mk("medDoseNum", i)) else putString(mk("medDoseNum", i), fmtNum(v)) }

    /** Adds an empty medication slot; false at [MAX_MEDS]. */
    fun addMed(): Boolean {
        val n = medCount()
        if (n >= MAX_MEDS) return false
        prefs.edit().putInt("medCount", n + 1).apply()
        reloadMeds()
        return true
    }

    /**
     * Stops medication [i]: with several medications its slot is removed and the later ones shift up (entries are
     * matched to settings by name, so history is unaffected); a lone medication keeps its name, unit and usual time
     * and only loses its dose, so new entries stop carrying it and restarting is just entering a dose.
     */
    fun stopMed(i: Int): () -> Unit {
        val n = medCount()
        val before = _meds.value
        val undo = { setAllMeds(before) }
        if (i !in 0 until n) return undo
        if (n == 1) {
            prefs.edit().remove("medDoseNum").apply()
            reloadMeds()
            _supportVersion.value += 1
            CsvSync.enqueueIfEnabled(appCtx)
            return undo
        }
        val e = prefs.edit()
        for (j in i until n) for (k in listOf("medName", "medUnit", "medUsualTime", "medDoseNum")) {
            val v = if (j + 1 < n) prefs.all[mk(k, j + 1)] else null
            when (v) {
                is Int -> e.putInt(mk(k, j), v)
                is String -> e.putString(mk(k, j), v)
                else -> e.remove(mk(k, j))
            }
        }
        e.putInt("medCount", n - 1).apply()
        reloadMeds()
        CsvSync.enqueueIfEnabled(appCtx)
        return undo
    }

    /** Writes [list] back as the complete medication settings (used to undo [stopMed]). */
    private fun setAllMeds(list: List<MedSetting>) {
        val e = prefs.edit().putInt("medCount", list.size.coerceIn(1, MAX_MEDS))
        list.take(MAX_MEDS).forEachIndexed { i, m ->
            e.putString(mk("medName", i), m.name).putString(mk("medUnit", i), m.unit)
            if (m.usualTime == null) e.remove(mk("medUsualTime", i)) else e.putInt(mk("medUsualTime", i), m.usualTime)
            if (m.dose == null) e.remove(mk("medDoseNum", i)) else e.putString(mk("medDoseNum", i), fmtNum(m.dose))
        }
        e.apply()
        reloadMeds()
        _supportVersion.value += 1
        CsvSync.enqueueIfEnabled(appCtx)
    }

    /** Restarts a previously used medication [m] (name, unit, last dose): reuses a lone stopped slot, else adds one. */
    fun restartMed(m: Med): Boolean {
        val n = medCount()
        val i = if (n == 1 && readMed(0).dose == null) 0 else n
        if (i >= MAX_MEDS) return false
        val e = prefs.edit()
        e.putInt("medCount", maxOf(n, i + 1))
        e.putString(mk("medName", i), clean(m.name ?: ""))
        e.putString(mk("medUnit", i), normalizeMedUnit(m.unit))
        if (m.dose != null) e.putString(mk("medDoseNum", i), fmtNum(m.dose)) else e.remove(mk("medDoseNum", i))
        e.remove(mk("medUsualTime", i))
        e.apply()
        reloadMeds()
        _supportVersion.value += 1
        CsvSync.enqueueIfEnabled(appCtx)
        return true
    }

    /** Medication settings for the CSV ('#med' rows, keys per [medKey]); unset values are omitted. */
    private fun medCsv(): Map<String, String> = buildMap {
        _meds.value.forEachIndexed { i, m ->
            m.name.takeIf { it.isNotBlank() }?.let { put(medKey("name", i), it) }
            if (prefs.contains(mk("medUnit", i)) || m.dose != null) put(medKey("unit", i), m.unit)
            m.usualTime?.let { put(medKey("usualTime", i), fmtMin(it)) }
            m.dose?.let { put(medKey("dose", i), fmtNum(it)) }
        }
    }

    /**
     * Applies one '#med' value for medication [i] (same normalization as the setters, never enqueues a sync).
     * Slots beyond the current count are added on a change. With [onlyIfUnset] a value already set locally is kept.
     * Returns true if it changed.
     */
    private fun applyMed(key: String, raw: String, onlyIfUnset: Boolean, i: Int = 0): Boolean {
        if (i !in 0 until MAX_MEDS) return false
        val cur = if (i < medCount()) readMed(i) else MedSetting("", "mg", null, null)
        val isUnitSet = i < medCount() && prefs.contains(mk("medUnit", i))
        val e = prefs.edit()
        when (key) {
            "name" -> {
                val nv = clean(raw)
                if (nv.isEmpty() || (onlyIfUnset && cur.name.isNotBlank()) || cur.name == nv) return false
                e.putString(mk("medName", i), nv)
            }
            "unit" -> {
                val nv = normalizeMedUnit(raw)
                if ((onlyIfUnset && isUnitSet) || (isUnitSet && cur.unit == nv)) return false
                e.putString(mk("medUnit", i), nv)
            }
            "usualTime" -> {
                val parts = raw.trim().split(":")
                val h = parts.getOrNull(0)?.toIntOrNull() ?: return false
                val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
                val nv = (h * 60 + m).takeIf { h in 0..23 && m in 0..59 } ?: return false
                if ((onlyIfUnset && cur.usualTime != null) || cur.usualTime == nv) return false
                e.putInt(mk("medUsualTime", i), nv)
            }
            "dose" -> {
                val nv = raw.trim().replace(',', '.').toDoubleOrNull()?.takeIf { it >= 0 } ?: return false
                if ((onlyIfUnset && cur.dose != null) || cur.dose == nv) return false
                e.putString(mk("medDoseNum", i), fmtNum(nv))
            }
            else -> return false
        }
        if (i >= medCount()) e.putInt("medCount", i + 1)
        e.apply()
        reloadMeds()
        return true
    }

    /** Applies a '#med' map keyed by [medKey]; true if anything changed. */
    private fun applyMedMap(med: Map<String, String>, onlyIfUnset: Boolean): Boolean {
        var changed = false
        for ((k, v) in med) parseMedKey(k)?.let { (key, i) -> if (applyMed(key, v, onlyIfUnset, i)) changed = true }
        return changed
    }

    /**
     * Old CSVs have no '#med' rows: fill still-unset medication settings from the most recent entries. Each entry
     * medication goes to the slot with the same name (else the first nameless slot, else a new one), never by index.
     */
    private fun fillMedFromEntries(): Boolean {
        var changed = false
        fun slotFor(m: Med): Int = _meds.value.indexOfFirst { it.id == m.id && (m.name != null || it.name.isBlank()) }
            .takeIf { it >= 0 } ?: _meds.value.indexOfFirst { it.name.isBlank() && it.dose == null }.takeIf { it >= 0 && m.name != null }
            ?: if (m.name == null) 0 else medCount()
        val es = _entries.value
        es.filter { e -> e.meds.any { it.name != null || it.unit != null || it.dose != null } }.maxByOrNull { it.ts }?.meds?.forEach { m ->
            if (m.isBlank) return@forEach
            val i = slotFor(m)
            m.name?.let { if (applyMed("name", it, true, i)) changed = true }
            m.unit?.let { if (applyMed("unit", it, true, i)) changed = true }
            m.dose?.let { if (applyMed("dose", fmtNum(it), true, i)) changed = true }
            m.time?.let { if (applyMed("usualTime", fmtMin(it), true, i)) changed = true }
        }
        return changed
    }

    /** Earlier versions kept free-text doses ("10 mg") in Settings; turn the current one into number + unit. */
    private fun loadMedDose() {
        if (prefs.contains("medCurrentDose") || prefs.contains("doses")) {
            val (n, curUnit) = parseDose(prefs.getString("medCurrentDose", null))
            val unit = curUnit ?: prefs.getString("doses", "")!!.split("\n")
                .map { parseDose(it) }.firstOrNull { it.first != null && it.second != null }?.second
            val e = prefs.edit().remove("medCurrentDose").remove("doses")
            if (n != null && !prefs.contains("medDoseNum")) e.putString("medDoseNum", fmtNum(n))
            if (unit != null && !prefs.contains("medUnit")) e.putString("medUnit", normalizeMedUnit(unit))
            e.apply()
        }
        // Unit used to be free text; "5 mg" typed there means a dose of 5 mg.
        prefs.getString("medUnit", null)?.let { raw ->
            val n = parseDose(raw).first
            if (n != null && !prefs.contains("medDoseNum")) prefs.edit().putString("medDoseNum", fmtNum(n)).apply()
            if (raw != normalizeMedUnit(raw)) prefs.edit().putString("medUnit", normalizeMedUnit(raw)).apply()
        }
        reloadMeds()
    }

    private fun clean(s: String) = s.trim().replace(Regex("[;|,\n]"), " ").take(30)

    // ---- causes list (presets + custom; user can remove any) ----
    val PRESET_CAUSES = listOf("Relationship", "Work", "Money", "Health worry", "Conflict",
        "Social", "News/phone", "Deadline", "No clear reason")
    private val _causeList = MutableStateFlow<List<String>>(emptyList())
    val causeList: StateFlow<List<String>> = _causeList

    private fun loadCauses() {
        val raw = prefs.getString("causeList", null)
        _causeList.value = raw?.split("\n")?.filter { it.isNotBlank() } ?: PRESET_CAUSES
    }
    private fun saveCauses(l: List<String>) {
        _causeList.value = l
        prefs.edit().putString("causeList", l.joinToString("\n")).apply()
    }
    fun addCause(name: String) {
        val n = name.trim().replace(Regex("[;|,\n]"), " ").take(30)
        if (n.isNotEmpty() && _causeList.value.none { it.equals(n, true) }) saveCauses(_causeList.value + n)
    }
    /** Adds causes found in imported entries that the list lacks (one write); returns how many. */
    fun restoreCauses(list: List<Entry>): Int {
        val have = _causeList.value.mapTo(HashSet()) { it.lowercase() }
        val add = list.flatMap { it.causes }.map { it.trim() }.filter { it.isNotEmpty() && have.add(it.lowercase()) }
        if (add.isNotEmpty()) saveCauses(_causeList.value + add)
        return add.size
    }
    fun removeCause(name: String) {
        saveCauses(_causeList.value - name)
        setCard(name, CauseCard())
    }

    // ---- calm cards (per cause) and support contacts: prefs; not in entries.txt, but carried in the CSV as '#' rows ----
    private val _cards = MutableStateFlow<Map<String, CauseCard>>(emptyMap())
    val cards: StateFlow<Map<String, CauseCard>> = _cards

    private fun loadCards() {
        _cards.value = _causeList.value.mapNotNull { c ->
            val card = CauseCard(prefs.getString("card.thought.$c", "") ?: "",
                prefs.getString("card.todo.$c", "") ?: "", prefs.getBoolean("card.heavy.$c", false))
            if (card == CauseCard()) null else c to card
        }.toMap()
    }

    /** Saves the calm card for [name]; a blank card removes it. */
    fun setCard(name: String, card: CauseCard) {
        applyCard(name, card)
        CsvSync.enqueueIfEnabled(appCtx)
    }

    private fun applyCard(name: String, card: CauseCard) {
        val c = card.copy(thought = card.thought.trim(), todo = card.todo.trim())
        val e = prefs.edit().remove("card.thought.$name").remove("card.todo.$name").remove("card.heavy.$name")
        if (c == CauseCard()) {
            _cards.value = _cards.value - name
        } else {
            if (c.thought.isNotEmpty()) e.putString("card.thought.$name", c.thought)
            if (c.todo.isNotEmpty()) e.putString("card.todo.$name", c.todo)
            if (c.heavy) e.putBoolean("card.heavy.$name", true)
            _cards.value = _cards.value + (name to c)
        }
        e.apply()
    }

    // ---- support contacts (Settings); label + number, plus a free-text step ----
    var crisisLabel: String
        get() = prefs.getString("crisisLabel", "Crisis line") ?: ""
        set(v) { prefs.edit().putString("crisisLabel", v.trim().take(30)).apply(); CsvSync.enqueueIfEnabled(appCtx) }
    var crisisNumber: String
        get() = prefs.getString("crisisNumber", "988") ?: ""
        set(v) { prefs.edit().putString("crisisNumber", v.trim().take(30)).apply(); CsvSync.enqueueIfEnabled(appCtx) }
    var personLabel: String
        get() = prefs.getString("personLabel", "") ?: ""
        set(v) { prefs.edit().putString("personLabel", v.trim().take(30)).apply(); CsvSync.enqueueIfEnabled(appCtx) }
    var personNumber: String
        get() = prefs.getString("personNumber", "") ?: ""
        set(v) { prefs.edit().putString("personNumber", v.trim().take(30)).apply(); CsvSync.enqueueIfEnabled(appCtx) }
    var customStep: String
        get() = prefs.getString("customStep", "") ?: ""
        set(v) { prefs.edit().putString("customStep", v.trim().take(80)).apply(); CsvSync.enqueueIfEnabled(appCtx) }

    /** Cards and support values for the CSV; defaults (and blanks) are included so a cleared field restores as cleared. */
    fun csvSettings() = CsvSettings(_cards.value, mapOf("crisisLabel" to crisisLabel, "crisisNumber" to crisisNumber,
        "personLabel" to personLabel, "personNumber" to personNumber, "customStep" to customStep), _prompts.value, medCsv())

    /**
     * Restores cards and support values from an imported CSV without overwriting local edits:
     * a card only where the cause has none, a support field only where it is blank. Returns cards restored.
     */
    fun restoreSettings(s: CsvSettings): Int {
        var n = 0
        for ((name, c) in s.cards) {
            if (name in _cards.value || c == CauseCard()) continue
            addCause(name)
            setCard(name, c); n++
        }
        s.support["crisisLabel"]?.takeIf { crisisLabel.isBlank() }?.let { crisisLabel = it }
        s.support["crisisNumber"]?.takeIf { crisisNumber.isBlank() }?.let { crisisNumber = it }
        s.support["personLabel"]?.takeIf { personLabel.isBlank() }?.let { personLabel = it }
        s.support["personNumber"]?.takeIf { personNumber.isBlank() }?.let { personNumber = it }
        s.support["customStep"]?.takeIf { customStep.isBlank() }?.let { customStep = it }
        var medChanged = false
        if (applyMedMap(s.med, true)) medChanged = true
        if (s.med.isEmpty() && fillMedFromEntries()) medChanged = true   // old CSV without '#med' rows
        if (medChanged) { _supportVersion.value += 1; CsvSync.enqueueIfEnabled(appCtx) }
        return n
    }

    /** Bumped when a merge/restore changes the support or medication fields, so Settings can reload them. */
    private val _supportVersion = MutableStateFlow(0)
    val supportVersion: StateFlow<Int> = _supportVersion

    private val SUPPORT_LIMITS = mapOf("crisisLabel" to 30, "crisisNumber" to 30, "personLabel" to 30,
        "personNumber" to 30, "customStep" to 80)

    /**
     * Merges a sync file edited elsewhere into local data; the file wins. Entries match by timestamp second
     * (the CSV has no milliseconds): unknown ones are added, differing ones replaced (local ts kept). Cards in the
     * file overwrite local ones (cause added if missing); support and medication fields present in the file overwrite local ones.
     * Local-only data is kept. Does not enqueue a sync. Returns true if anything changed.
     */
    @Synchronized
    fun mergeFromFile(list: List<Entry>, s: CsvSettings): Boolean {
        var changed = false
        if (list.isNotEmpty()) {
            val bySec = HashMap<Long, MutableList<Entry>>()
            _entries.value.forEach { bySec.getOrPut(it.ts / 1000) { ArrayList() }.add(it) }
            val replaced = HashMap<Long, Entry>()
            val added = ArrayList<Entry>()
            for (fe in list) {
                val local = bySec[fe.ts / 1000]?.let { if (it.isEmpty()) null else it.removeAt(0) }
                if (local == null) added += fe
                else if (Csv.build(listOf(local)) != Csv.build(listOf(fe))) replaced[local.ts] = fe.copy(ts = local.ts)
            }
            if (added.isNotEmpty() || replaced.isNotEmpty()) {
                _entries.value = (_entries.value.map { replaced[it.ts] ?: it } + added).sortedBy { it.ts }
                writeFile()
                BcalmWidget.refresh(appCtx)
                changed = true
            }
            if (restoreCauses(list) > 0) changed = true
        }
        if (s.prompts.isNotEmpty()) {
            val cur = LinkedHashMap<String, PromptRec>()
            _prompts.value.forEach { cur[it.id] = it }
            var pc = false
            for (fp in s.prompts) {
                val lp = cur[fp.id]
                if (lp == null) { cur[fp.id] = fp; pc = true }
                else if (promptRank(fp.status) > promptRank(lp.status)) { cur[fp.id] = fp.copy(answeredTs = fp.answeredTs ?: lp.answeredTs); pc = true }
            }
            if (pc) { _prompts.value = cur.values.sortedBy { it.scheduledTs }; writePrompts(); changed = true }
        }
        for ((name, c) in s.cards) {
            if (c == CauseCard()) continue
            val key = _causeList.value.firstOrNull { it.equals(name, true) }
                ?: name.also { saveCauses(_causeList.value + it); changed = true }
            val nc = c.copy(thought = c.thought.trim(), todo = c.todo.trim())
            if (_cards.value[key] != nc) { applyCard(key, nc); changed = true }
        }
        var supportChanged = false
        for ((k, v) in s.support) {
            val nv = v.trim().take(SUPPORT_LIMITS[k] ?: continue)
            val cur = when (k) {
                "crisisLabel" -> crisisLabel; "crisisNumber" -> crisisNumber; "personLabel" -> personLabel
                "personNumber" -> personNumber; else -> customStep
            }
            if (cur != nv) { prefs.edit().putString(k, nv).apply(); supportChanged = true }
        }
        if (supportChanged) { _supportVersion.value += 1; changed = true }
        var medChanged = false
        if (applyMedMap(s.med, false)) medChanged = true
        if (s.med.isEmpty() && list.isNotEmpty() && fillMedFromEntries()) medChanged = true   // old file without '#med' rows
        if (medChanged) { _supportVersion.value += 1; changed = true }
        return changed
    }

    // ---- prompted check-ins log (prompts.txt: id|scheduledTs|window|status|answeredTs) ----
    @Synchronized
    fun upsertPrompt(rec: PromptRec) {
        _prompts.value = (_prompts.value.filter { it.id != rec.id } + rec).sortedBy { it.scheduledTs }
        writePrompts()
        CsvSync.enqueueIfEnabled(appCtx)
    }

    /** Sets the status of prompt [id] (no-op if unknown); [answeredTs] replaces the stored one only when non-null. */
    @Synchronized
    fun setPromptStatus(id: String, status: String, answeredTs: Long? = null) {
        val p = _prompts.value.firstOrNull { it.id == id } ?: return
        upsertPrompt(p.copy(status = status, answeredTs = answeredTs ?: p.answeredTs))
    }

    @Synchronized
    fun removePrompt(id: String) {
        if (_prompts.value.none { it.id == id }) return
        _prompts.value = _prompts.value.filter { it.id != id }
        writePrompts()
        CsvSync.enqueueIfEnabled(appCtx)
    }

    /** Turns "pending" prompts scheduled more than 60 minutes before [now] into "expired". */
    @Synchronized
    fun expireStale(now: Long = System.currentTimeMillis()) {
        if (_prompts.value.none { it.status == PROMPT_PENDING && now - it.scheduledTs > 60 * 60_000L }) return
        _prompts.value = _prompts.value.map {
            if (it.status == PROMPT_PENDING && now - it.scheduledTs > 60 * 60_000L) it.copy(status = PROMPT_EXPIRED) else it
        }
        writePrompts()
        CsvSync.enqueueIfEnabled(appCtx)
    }

    private fun writePrompts() {
        val tmp = File(promptFile.parentFile, "prompts.tmp")
        tmp.writeText(_prompts.value.joinToString("\n") { listOf(it.id, it.scheduledTs, it.window, it.status, it.answeredTs ?: "").joinToString("|") })
        tmp.renameTo(promptFile)
    }

    private fun readPrompts(): List<PromptRec> {
        if (!promptFile.exists()) return emptyList()
        return promptFile.readLines().mapNotNull { line ->
            val p = line.split("|")
            if (p.size < 4 || p[0].isBlank()) return@mapNotNull null
            PromptRec(p[0], p[1].toLongOrNull() ?: return@mapNotNull null, p[2].toIntOrNull() ?: return@mapNotNull null,
                p[3], p.getOrNull(4)?.toLongOrNull())
        }.sortedBy { it.scheduledTs }
    }

    // ---- calm card dismissals: entry timestamps, trimmed to the last day ----
    fun dismissedCalm(): Set<Long> {
        val cutoff = System.currentTimeMillis() - 24 * 3_600_000L
        return (prefs.getString("calmDismissed", "") ?: "").split(",").mapNotNull { it.toLongOrNull() }
            .filter { it > cutoff }.toSet()
    }
    fun dismissCalm(ts: Long) {
        prefs.edit().putString("calmDismissed", (dismissedCalm() + ts).joinToString(",")).apply()
    }

    // ---- entries ----
    fun entryFrom(d: Draft, causes: List<String> = emptyList(), ts: Long = System.currentTimeMillis(), offsetMin: Int? = localOffsetMin(ts), joy: Int? = null): Entry {
        val n = d.normalized()
        return Entry(ts, n.anxiety, n.caffeine, n.food, n.exercise, n.partner, n.wakeMin, n.sleep, causes,
            _meds.value.map { m -> Med(m.name.ifBlank { null }.takeIf { m.dose != null }, m.dose, m.unit.takeIf { m.dose != null }, m.usualTime) }
                .dropLastWhile { it.isBlank }, n.nightSweats, n.alcohol, n.cannabis, offsetMin, joy)
    }

    @Synchronized
    fun add(e: Entry) {
        _entries.value = (_entries.value + e).sortedBy { it.ts }
        writeFile()
        CsvSync.enqueueIfEnabled(appCtx)
        BcalmWidget.refresh(appCtx)
    }

    /** Adds entries whose timestamp is not present yet; returns how many were added. */
    @Synchronized
    fun importEntries(list: List<Entry>): Int {
        val have = _entries.value.mapTo(HashSet()) { it.ts }
        val fresh = list.filter { have.add(it.ts) }
        if (fresh.isEmpty()) return 0
        _entries.value = (_entries.value + fresh).sortedBy { it.ts }
        writeFile()
        CsvSync.enqueueIfEnabled(appCtx)
        BcalmWidget.refresh(appCtx)
        return fresh.size
    }

    /** Re-rates anxiety on the entry at [ts] (any age) and notes the coping [tool] used, if any. */
    @Synchronized
    fun setAfter(ts: Long, after: Int?, tool: String?) {
        val e = _entries.value.firstOrNull { it.ts == ts } ?: return
        update(e.copy(after = after, tools = if (tool == null || tool in e.tools) e.tools else e.tools + tool))
    }

    /** Replaces the entry with the same timestamp (no-op if it no longer exists). */
    @Synchronized
    fun update(e: Entry) {
        if (_entries.value.none { it.ts == e.ts }) return
        _entries.value = _entries.value.map { if (it.ts == e.ts) e else it }
        writeFile()
        CsvSync.enqueueIfEnabled(appCtx)
        BcalmWidget.refresh(appCtx)
    }

    @Synchronized
    fun delete(e: Entry) {
        _entries.value = _entries.value.filter { it.ts != e.ts }
        writeFile()
        CsvSync.enqueueIfEnabled(appCtx)
        BcalmWidget.refresh(appCtx)
    }

    /** Saves the carried-over draft as a new entry. */
    fun logDraft(ctx: Context): Entry {
        val e = entryFrom(loadDraft())
        add(e)
        return e
    }

    /** Widget tap: log [n] with all other values carried over (no causes); same path as logDraft. */
    fun quickLog(ctx: Context, n: Int): Entry {
        val d = loadDraft().copy(anxiety = n)
        saveDraft(d)
        val ts = maxOf(System.currentTimeMillis(), (_entries.value.lastOrNull()?.ts ?: 0L) + 1)
        val e = entryFrom(d, emptyList(), ts)
        add(e)   // persists, enqueues CsvSync and refreshes the widget
        Prompts.startFollowups(ctx, e)   // no-op unless e is a spike
        return e
    }

    fun today() = LocalDate.now().toEpochDay()

    private fun writeFile() {
        val tmp = File(file.parentFile, "entries.tmp")
        tmp.writeText(_entries.value.joinToString("\n") { e ->
            fun n(v: Int?) = v?.toString() ?: ""
            fun bb(v: Boolean?) = v?.let { if (it) "1" else "0" } ?: ""
            listOf(e.ts.toString(), n(e.anxiety), bb(e.caffeine), bb(e.food), bb(e.exercise),
                n(e.partner), n(e.wakeMin), n(e.sleep), e.causes.joinToString(";"),
                e.medDose?.let { fmtNum(it) } ?: "", n(e.medTime), e.medUnit ?: "", e.medName ?: "", bb(e.nightSweats), bb(e.alcohol), bb(e.cannabis), n(e.offsetMin), n(e.joy),
                n(e.after), e.tools.joinToString(";"), e.source, e.promptId ?: "", encodeMeds(e.meds)).joinToString("|")
        })
        tmp.renameTo(file)
    }

    private fun readFile(): List<Entry> {
        if (!file.exists()) return emptyList()
        return file.readLines().mapNotNull { line ->
            val p = line.split("|")
            if (p.size < 8) return@mapNotNull null
            val ts = p[0].toLongOrNull() ?: return@mapNotNull null
            fun i(s: String) = s.toIntOrNull()
            // Older lines have a free-text dose ("10 mg") in field 9 and no field 11.
            // Field 22 (meds) is newer still; without it the single medication comes from fields 9-12.
            val (dose, legacyUnit) = parseDose(p.getOrNull(9))
            Entry(ts, i(p[1]), i(p[2])?.let { it == 1 }, i(p[3])?.let { it == 1 },
                i(p[4])?.let { it == 1 }, i(p[5]), i(p[6]), i(p[7]),
                p.getOrNull(8)?.split(";")?.filter { it.isNotBlank() } ?: emptyList(),
                decodeMeds(p.getOrNull(22)).ifEmpty {
                    legacyMeds(dose, p.getOrNull(10)?.let { i(it) },
                        p.getOrNull(11)?.takeIf { it.isNotBlank() } ?: legacyUnit, p.getOrNull(12)?.takeIf { it.isNotBlank() })
                },
                p.getOrNull(13)?.let { i(it) }?.let { it == 1 },
                p.getOrNull(14)?.let { i(it) }?.let { it == 1 },
                p.getOrNull(15)?.let { i(it) }?.let { it == 1 },
                p.getOrNull(16)?.let { i(it) } ?: localOffsetMin(ts),
                p.getOrNull(17)?.let { i(it) }?.takeIf { it in 1..5 },
                p.getOrNull(18)?.let { i(it) }?.takeIf { it in 1..10 },
                p.getOrNull(19)?.split(";")?.filter { it.isNotBlank() } ?: emptyList(),
                parseSource(p.getOrNull(20)),
                p.getOrNull(21)?.takeIf { it.isNotBlank() })
        }.sortedBy { it.ts }
    }
}
