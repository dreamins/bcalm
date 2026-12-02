package com.example.anxietytracker

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Top of the y axis shared by the anxiety charts: ceil(max(5, p95 of [values] + 1)), clamped to 5..10. The bottom is
 * always 0. With no values the result is 5.
 */
fun yTop(values: List<Double>): Float =
    ceil(maxOf(5.0, percentile(values, 95.0) + 1.0)).coerceIn(5.0, 10.0).toFloat()

/** Whole-number gridline values below [top], at most 3 (step = ceil(top / 3)): 5 -> 2, 4; 8 -> 3, 6; 10 -> 4, 8. */
fun yTicks(top: Float): List<Int> {
    val k = ceil(top / 3f).toInt()
    return (k..top.toInt() step k).toList()
}

/** Monday of the ISO week containing [d]. */
fun weekStart(d: LocalDate): LocalDate = d.minusDays(d.dayOfWeek.value - 1L)

/** Weekly means (Monday start, oldest first) of per-day values [daily]: mean of that week's day values, weeks with >= 3 days only. */
fun weeklyMeans(daily: Map<LocalDate, Double>): List<Pair<LocalDate, Double>> =
    daily.entries.groupBy({ weekStart(it.key) }, { it.value })
        .filter { it.value.size >= 3 }.toSortedMap().map { (w, v) -> w to v.average() }

private fun f1(v: Double) = "%.1f".format(v)

private fun fmtH(min: Double) = "${f1(min / 60.0)} h"

/** "<phrase> you rate" lead-in for a factor row label; the sentence is "<phrase> you rate 0.4 higher." */
private fun factorPhrase(label: String): String = when (label) {
    "After caffeine" -> "After caffeine"
    "Food in last 3h" -> "Within 3 h of eating"
    "Exercised that day" -> "On days you exercise"
    "Alcohol days" -> "On days you drink"
    "Day after alcohol" -> "The day after drinking"
    "Cannabis days" -> "On days you use cannabis"
    "Day after cannabis" -> "The day after cannabis"
    "Partner tense vs good" -> "When things are tense with your partner"
    else -> if (label.startsWith("Poor sleep")) "After poor sleep" else label
}

/**
 * Plain-language conclusions for the top of the Patterns screen, each present only when its data clears its rule.
 * [entries] = rated entries in the range, [history] = all entries (for the logging caveat), [factors] = factor rows
 * as shown (already past [FACTOR_MIN_N]), [answered] of [total] = resolved check-in prompts in the range.
 *  - Trend: needs >= 3 weeks in [weeklyMeans] of [model]'s daily means. Compares the peak week before the last
 *    (else the first week, when the peak is not >= 0.4 above the last) with the last week; values are prompted
 *    check-in means when both weeks have >= 5 check-ins, else the curve means. |change| < 0.4 reads "held steady".
 *  - Spikes: >= 2 weeks in [Recovery.weeks] and some spikes: average spikes per week, the latest weekly recovery
 *    median (else the overall median) and ", down from"/", up from" the earliest weekly one when it differs by >= 25%.
 *  - Hardest time: the [Insights.hard] label.
 *  - Factor: the row with the largest |diff|, only when >= 0.3.
 *  - Logging caveat: manual entries per day in the last 14 days < 60% of the prior 14 days (needs >= 28 days of
 *    history) and check-in answer rate < 70%.
 */
fun whatChanged(
    entries: List<Entry>, history: List<Entry>, model: CurveModel, recovery: Recovery, ins: Insights,
    factors: List<DiffRow>, answered: Int, total: Int, today: LocalDate = LocalDate.now(),
): List<String> {
    val out = ArrayList<String>()
    val md = DateTimeFormatter.ofPattern("MMM d", Locale.getDefault())

    var dropped = false
    val weeks = weeklyMeans(model.dailyMean)
    if (weeks.size >= 3) {
        val last = weeks.last()
        val peak = weeks.dropLast(1).maxByOrNull { it.second }!!
        val from = if (peak.second - last.second >= 0.4) peak else weeks.first()
        val prompted = entries.filter { it.anxiety != null && it.isPrompted() }.groupBy { weekStart(it.dateTime.toLocalDate()) }
        val pf = prompted[from.first].orEmpty()
        val pl = prompted[last.first].orEmpty()
        val usePrompted = pf.size >= 5 && pl.size >= 5
        val a = if (usePrompted) pf.map { it.anxiety!!.toDouble() }.average() else from.second
        val b = if (usePrompted) pl.map { it.anxiety!!.toDouble() }.average() else last.second
        val whenLast = if (last.first == weekStart(today)) "this week" else "in the week of ${last.first.format(md)}"
        dropped = a - b >= 0.4
        out += if (abs(b - a) < 0.4) "Your weekly average has held steady around ${f1(b)}."
        else "Your weekly average went from ${f1(a)} (week of ${from.first.format(md)}) to ${f1(b)} $whenLast."
    }

    val ws = recovery.weeks
    if (ws.size >= 2 && ws.sumOf { it.spikes } > 0) {
        val n = maxOf(1, Math.round(ws.sumOf { it.spikes }.toDouble() / ws.size).toInt())
        val rec = ws.mapNotNull { it.medianRecoveryMin }
        val now = if (rec.size >= 2) rec.last() else recovery.medianMin ?: rec.lastOrNull()
        var s = "About $n ${if (n == 1) "spike" else "spikes"} a week."
        if (now != null) {
            s += " You get back to baseline in about ${fmtH(now)}"
            if (rec.size >= 2 && abs(rec.last() - rec.first()) >= 0.25 * rec.first())
                s += if (rec.last() < rec.first()) ", down from ${fmtH(rec.first())}" else ", up from ${fmtH(rec.first())}"
            s += "."
        }
        out += s
    }

    ins.hard?.let { out += "Hardest time: ${it.label}." }

    factors.maxByOrNull { abs(it.diff) }?.takeIf { abs(it.diff) >= 0.3 }?.let {
        out += "${factorPhrase(it.label)} you rate ${f1(abs(it.diff))} ${if (it.diff > 0) "higher" else "lower"}."
    }

    val manual = history.filter { it.isManual() }.groupingBy { it.dateTime.toLocalDate() }.eachCount()
    val oldest = history.minOfOrNull { it.dateTime.toLocalDate() }
    if (oldest != null && !oldest.isAfter(today.minusDays(27)) && total > 0) {
        val recent = (0L until 14L).sumOf { manual[today.minusDays(it)] ?: 0 }
        val prior = (14L until 28L).sumOf { manual[today.minusDays(it)] ?: 0 }
        if (dropped && prior > 0 && recent < 0.6 * prior && answered < 0.7 * total)
            out += "You're logging less, so some of this drop may just be fewer check-ins on good days."
    }

    return if (out.isEmpty()) listOf("Not enough data yet to say what changed.") else out
}
