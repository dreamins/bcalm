package com.example.anxietytracker

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Identity of a medication by name: trimmed and case-insensitive; a blank or missing name is [MED_FALLBACK_NAME]. */
fun medId(name: String?): String = (name?.trim()?.takeIf { it.isNotEmpty() } ?: MED_FALLBACK_NAME).lowercase()

/** One stretch of days on one dose: first to last day an entry carried it; [stopped] = day of the first later entry without the medication. */
data class MedRun(val dose: String, val from: LocalDate, val to: LocalDate, val stopped: LocalDate?)

/** Runs of one medication (by name, spelled as most recently entered), oldest first; a restart simply adds more runs. */
data class MedHistory(val name: String, val runs: List<MedRun>)

/**
 * Medication history derived from [entries] alone. Entries are walked in time order; a medication starts at the first
 * entry carrying it with a dose and stays on until the first later entry that does not carry it ("stopped" on that
 * entry's day). Days without any entry never end anything. A dose change within a period starts a new run. Medications
 * are matched by name ([medId]), ordered by their first appearance. Empty when no entry has a dosed medication.
 */
fun medHistory(entries: List<Entry>): List<MedHistory> {
    class Acc(var name: String) { val runs = ArrayList<MedRun>(); var open = false }
    val accs = LinkedHashMap<String, Acc>()
    for (e in entries.sortedBy { it.ts }) {
        val day = e.dateTime.toLocalDate()
        val carried = e.meds.filter { it.dose != null }.associateBy { it.id }
        for ((id, m) in carried) {
            val a = accs.getOrPut(id) { Acc(m.groupName) }
            a.name = m.groupName
            val label = m.doseLabel!!
            val last = a.runs.lastOrNull()
            if (a.open && last != null && last.dose == label) a.runs[a.runs.lastIndex] = last.copy(to = day)
            else a.runs += MedRun(label, day, day, null).also { a.open = true }
        }
        for ((id, a) in accs) if (a.open && id !in carried) {
            a.runs[a.runs.lastIndex] = a.runs.last().copy(stopped = day)
            a.open = false
        }
    }
    return accs.values.map { MedHistory(it.name, it.runs) }
}

private val MED_DAY_FMT = DateTimeFormatter.ofPattern("MMM d", Locale.getDefault())

/**
 * One display line, e.g. "Lexapro: 5 mg Sep 2 – Oct 10 · 10 mg since Oct 11" or
 * "Methylphenidate: 20 mg Nov 3 – Dec 1, stopped Dec 2". A run still on gets "since <date>"; a one-day run shows one date.
 */
fun MedHistory.line(): String = name + ": " + runs.joinToString(" · ") { r ->
    val a = r.from.format(MED_DAY_FMT)
    val range = when {
        r.stopped == null && r === runs.last() -> "since $a"
        r.from == r.to -> a
        else -> "$a – ${r.to.format(MED_DAY_FMT)}"
    }
    "${r.dose} $range" + (r.stopped?.let { ", stopped ${it.format(MED_DAY_FMT)}" } ?: "")
}

/**
 * Previously used medications that can be restarted: for each named medication in [entries] whose id is not in
 * [activeIds], the Med of its latest dosed entry (name, unit, last dose), most recently used first.
 */
fun pastMeds(entries: List<Entry>, activeIds: Set<String>): List<Med> =
    entries.sortedByDescending { it.ts }.flatMap { e -> e.meds.filter { it.dose != null && !it.name.isNullOrBlank() } }
        .distinctBy { it.id }.filter { it.id !in activeIds }
