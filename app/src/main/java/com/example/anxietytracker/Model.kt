package com.example.anxietytracker

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Partner: 0 = good, 1 = neutral, 2 = tense. Booleans/ints are null when unset. */
data class Draft(
    val anxiety: Int? = null,
    val caffeine: Boolean? = null,
    val food: Boolean? = null,
    val exercise: Boolean? = null,
    val exerciseDay: Long = 0,
    val partner: Int? = null,
    val wakeMin: Int? = null,   // minutes since midnight
    val wakeDay: Long = 0,
    val sleep: Int? = null,
    val sleepDay: Long = 0,
    val nightSweats: Boolean? = null,   // describes last night; logged in the morning
    val nightSweatsDay: Long = 0,
    val alcohol: Boolean? = null,       // describes today (the record day)
    val alcoholDay: Long = 0,
    val cannabis: Boolean? = null,      // describes today (the record day)
    val cannabisDay: Long = 0,
) {
    /**
     * Daily fields whose last-set date isn't today reset for the new day. exercise, wakeMin and sleep
     * become null (unset). nightSweats, alcohol and cannabis become `false` (No) if the user has ever
     * answered them (their *Day != 0), so a quiet day needs no tap; a never-used field stays null.
     * "Yes" never carries over. A carried No looks like a tapped No; tapping Yes sets the *Day to today.
     */
    fun normalized(today: Long = LocalDate.now().toEpochDay()): Draft = copy(
        exercise = if (exerciseDay == today) exercise else null,
        wakeMin = if (wakeDay == today) wakeMin else null,
        sleep = if (sleepDay == today) sleep else null,
        nightSweats = if (nightSweatsDay == today) nightSweats else if (nightSweatsDay != 0L) false else null,
        alcohol = if (alcoholDay == today) alcohol else if (alcoholDay != 0L) false else null,
        cannabis = if (cannabisDay == today) cannabis else if (cannabisDay != 0L) false else null,
    )
}

/** Most medications tracked at once. */
const val MAX_MEDS = 4

/** One medication as recorded on an entry; [time] = minutes since midnight taken. */
data class Med(val name: String? = null, val dose: Double? = null, val unit: String? = null, val time: Int? = null) {
    val isBlank: Boolean get() = name == null && dose == null && unit == null && time == null
    /** e.g. "5 mg"; null when no dose was recorded. */
    val doseLabel: String? get() = dose?.let { fmtDose(it, unit) } ?: unit
    /** e.g. "Lexapro 10 mg"; null when there is neither name nor dose. */
    val label: String? get() = listOfNotNull(name, doseLabel).joinToString(" ").ifBlank { null }
    /** Name used to group a medication's doses in Insights. */
    val groupName: String get() = name?.trim()?.takeIf { it.isNotEmpty() } ?: MED_FALLBACK_NAME
    /** Case-insensitive identity of the medication across entries and settings (see [medId]). */
    val id: String get() = medId(name)
}

const val MED_FALLBACK_NAME = "Medication"

/** Legacy single-medication fields -> list of 0 or 1 medication. */
fun legacyMeds(dose: Double?, time: Int?, unit: String?, name: String?): List<Med> =
    Med(name, dose, unit, time).let { if (it.isBlank) emptyList() else listOf(it) }

/**
 * Compact text form of [meds] for entries.txt and the CSV `meds` column: meds joined by ';', each as
 * name:dose:unit:time (time = minutes since midnight), every part URL-encoded and empty when unset.
 */
fun encodeMeds(meds: List<Med>): String = meds.joinToString(";") { m ->
    listOf(m.name ?: "", m.dose?.let { fmtNum(it) } ?: "", m.unit ?: "", m.time?.toString() ?: "").joinToString(":") { enc(it) }
}

/** Inverse of [encodeMeds]; empty for blank or unreadable text. Trailing blank meds are dropped. */
fun decodeMeds(s: String?): List<Med> {
    if (s.isNullOrBlank()) return emptyList()
    return s.split(';').take(MAX_MEDS).map { part ->
        val f = part.split(':').map { dec(it) }
        Med(f.getOrNull(0)?.ifBlank { null }, f.getOrNull(1)?.replace(',', '.')?.toDoubleOrNull(),
            f.getOrNull(2)?.ifBlank { null }, f.getOrNull(3)?.toIntOrNull()?.takeIf { it in 0..1439 })
    }.dropLastWhile { it.isBlank }
}

private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8")
private fun dec(s: String) = try { java.net.URLDecoder.decode(s, "UTF-8") } catch (e: Exception) { s }

/**
 * Source of truth for medication is [meds] (index = settings slot, so a blank med may precede others);
 * medDose/medTime/medUnit/medName mirror meds[0], which is all that older versions knew.
 */
data class Entry(
    val ts: Long,
    val anxiety: Int?,
    val caffeine: Boolean?,
    val food: Boolean?,
    val exercise: Boolean?,
    val partner: Int?,
    val wakeMin: Int?,
    val sleep: Int?,
    val causes: List<String> = emptyList(),
    val meds: List<Med> = emptyList(),
    val nightSweats: Boolean? = null,
    val alcohol: Boolean? = null,
    val cannabis: Boolean? = null,
    val offsetMin: Int? = null,   // UTC offset (minutes) where it was logged; null = device zone
    val joy: Int? = null,         // 1..5, optional: how much a positive moment landed (no carry-over)
    val after: Int? = null,       // 1..10, optional: anxiety re-rated after a coping tool
    val tools: List<String> = emptyList(),   // coping tools used: "card", "breathe", "ground"
    val source: String = SOURCE_MANUAL,      // SOURCE_MANUAL | SOURCE_PROMPTED | SOURCE_FOLLOWUP | SOURCE_RECALLED
    val promptId: String? = null,            // PromptRec.id when answered from a prompted check-in
) {
    val medDose: Double? get() = meds.firstOrNull()?.dose
    val medTime: Int? get() = meds.firstOrNull()?.time
    val medUnit: String? get() = meds.firstOrNull()?.unit
    val medName: String? get() = meds.firstOrNull()?.name
    /** e.g. "5 mg" (first medication); null when no dose was recorded. */
    val medLabel: String? get() = meds.firstOrNull()?.doseLabel
    val dateTime: LocalDateTime
        get() = LocalDateTime.ofInstant(Instant.ofEpochMilli(ts),
            offsetMin?.let { ZoneOffset.ofTotalSeconds(it * 60) } ?: ZoneId.systemDefault())

    val hourOfDay: Float get() = dateTime.let { it.hour + it.minute / 60f }

    /** Hours after waking (0..20); null without a wake time or when later than 20 h. */
    val hoursSinceWake: Float?
        get() {
            val w = wakeMin ?: return null
            val dt = dateTime
            var m = dt.hour * 60 + dt.minute - w
            if (m < -60) m += 1440 else if (m < 0) return 0f
            return (m / 60f).takeIf { it <= 20f }
        }
}

const val SOURCE_MANUAL = "manual"
const val SOURCE_PROMPTED = "prompted"
const val SOURCE_FOLLOWUP = "followup"
const val SOURCE_RECALLED = "recalled"   // logged afterwards for an earlier time today

fun Entry.isPrompted() = source == SOURCE_PROMPTED
fun Entry.isFollowup() = source == SOURCE_FOLLOWUP
/** Logged by the user (not a random check-in, not a follow-up). */
fun Entry.isManual() = source == SOURCE_MANUAL
/** Added later for an earlier time today: a curve point, but not a baseline, spike or check-in value. */
fun Entry.isRecalled() = source == SOURCE_RECALLED

/** Stored/CSV source text -> known source; anything else (or null) is manual. */
fun parseSource(s: String?): String = when (s?.trim()?.lowercase()) {
    SOURCE_PROMPTED -> SOURCE_PROMPTED; SOURCE_FOLLOWUP -> SOURCE_FOLLOWUP; SOURCE_RECALLED -> SOURCE_RECALLED; else -> SOURCE_MANUAL
}

const val PROMPT_PENDING = "pending"
const val PROMPT_ANSWERED = "answered"
const val PROMPT_SKIPPED = "skipped"
const val PROMPT_EXPIRED = "expired"

/** Merge precedence: answered > skipped > expired > pending. */
fun promptRank(status: String) = when (status) {
    PROMPT_ANSWERED -> 3; PROMPT_SKIPPED -> 2; PROMPT_EXPIRED -> 1; else -> 0
}

/** One scheduled check-in prompt; [window] is the 0-based daily window index. */
data class PromptRec(val id: String, val scheduledTs: Long, val window: Int, val status: String, val answeredTs: Long? = null)

/** Follow-up prompts have window >= 10 (10 + k); random check-ins use windows 0..2. */
const val FOLLOWUP_WINDOW = 10
fun PromptRec.isFollowup() = window >= 3

/** Follow-up id: "f" + local yyyyMMddHHmm of the spike + "-" + k, e.g. "f202610291430-1". */
fun followupId(spike: LocalDateTime, k: Int) = "f" + spike.format(DateTimeFormatter.ofPattern("yyyyMMddHHmm")) + "-" + k

/** e.g. promptId(2026-10-29, 1) = "p20261029-1". */
fun promptId(date: LocalDate, window: Int) = "p" + date.format(DateTimeFormatter.BASIC_ISO_DATE) + "-" + window

/** Per-cause calm card: a thought, one small step, and whether to offer support options. */
data class CauseCard(val thought: String = "", val todo: String = "", val heavy: Boolean = false)

/** Support settings keys, in CSV order. */
val SUPPORT_KEYS = listOf("crisisLabel", "crisisNumber", "personLabel", "personNumber", "customStep")

/** Medication settings keys, in CSV order. */
val MED_KEYS = listOf("name", "unit", "usualTime", "dose")

/** '#med' key for setting [key] of medication [i] (0-based): plain "name" for the first, "name.1".."name.3" for the others. */
fun medKey(key: String, i: Int) = if (i == 0) key else "$key.$i"

/** Inverse of [medKey]: (setting key, medication index), or null for an unknown key (older apps skip these too). */
fun parseMedKey(k: String): Pair<String, Int>? {
    val base = k.substringBefore('.')
    val i = if ('.' in k) k.substringAfter('.').toIntOrNull() ?: return null else 0
    return if (base in MED_KEYS && i in 0 until MAX_MEDS && (i != 0 || '.' !in k)) base to i else null
}

/** Calm cards and support contacts, carried in the CSV as '#' rows after the entries. */
data class CsvSettings(val cards: Map<String, CauseCard> = emptyMap(), val support: Map<String, String> = emptyMap(),
                       val prompts: List<PromptRec> = emptyList(),
                       /** Medication settings by [medKey] (name, unit, usualTime as HH:mm, dose); only keys that are set. */
                       val med: Map<String, String> = emptyMap())

/** UTC offset in minutes of the device zone at [ts]. */
fun localOffsetMin(ts: Long): Int =
    ZoneId.systemDefault().rules.getOffset(Instant.ofEpochMilli(ts)).totalSeconds / 60

/** Stored/CSV form (lowercase, keep stable). */
val PARTNER_LABELS = listOf("good", "neutral", "tense")

/** Display form used in the UI. */
val PARTNER_DISPLAY = listOf("Good", "Neutral", "Tense")

fun fmtMin(m: Int) = "%02d:%02d".format(m / 60, m % 60)

/** 5.0 -> "5", 7.5 -> "7.5". */
fun fmtNum(d: Double): String = java.math.BigDecimal.valueOf(d).stripTrailingZeros().toPlainString()

fun fmtDose(d: Double, unit: String?) = fmtNum(d) + (unit?.takeIf { it.isNotBlank() }?.let { " $it" } ?: "")

private val DOSE_RE = Regex("""^\s*(\d+(?:[.,]\d+)?)\s*(.*?)\s*$""")

/**
 * Splits a dose label into number and unit: "5mg" -> (5.0, "mg"), "7,5 mg" -> (7.5, "mg"), "10" -> (10.0, null).
 * Older versions stored free text; anything without a leading number is kept whole as the unit.
 */
fun parseDose(s: String?): Pair<Double?, String?> {
    if (s.isNullOrBlank()) return null to null
    val m = DOSE_RE.matchEntire(s) ?: return null to s.trim()
    val n = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: return null to s.trim()
    return n to m.groupValues[2].ifBlank { null }
}

val MED_UNITS = listOf("mg", "mcg", "g", "mL", "IU", "units", "drops", "tablets")

/** Maps any stored/typed unit text ("5 mg", "MG", "ug", "IU") to one of [MED_UNITS]; unknown -> "mg". */
fun normalizeMedUnit(s: String?): String {
    val u = (parseDose(s).second ?: s ?: "").trim().lowercase()
    return when (u) {
        "mg" -> "mg"
        "mcg", "µg", "μg", "ug" -> "mcg"
        "g", "gram", "grams" -> "g"
        "ml" -> "mL"
        "iu" -> "IU"
        "unit", "units" -> "units"
        "drop", "drops" -> "drops"
        "tab", "tabs", "tablet", "tablets" -> "tablets"
        else -> "mg"
    }
}

fun Entry.summary(): String {
    fun yn(b: Boolean?) = when (b) { true -> "Yes"; false -> "No"; null -> "-" }
    return buildString {
        append("Anxiety ${anxiety ?: "-"}")
        if (joy != null) append("  Joy $joy")
        append("  Caf ${yn(caffeine)}  Food ${yn(food)}  Ex ${yn(exercise)}")
        append("\nPartner ${partner?.let { PARTNER_DISPLAY[it] } ?: "-"}")
        append("  Wake ${wakeMin?.let { fmtMin(it) } ?: "-"}  Sleep ${sleep ?: "-"}")
        for (m in meds) if (m.doseLabel != null || m.time != null)
            append("\nMed ${listOfNotNull(m.name, m.doseLabel ?: "-").joinToString(" ")} ${m.time?.let { fmtMin(it) } ?: ""}")
        if (causes.isNotEmpty()) append("\n" + causes.joinToString(", "))
    }
}

object Csv {
    private val dt = DateTimeFormatter.ISO_LOCAL_DATE_TIME
    private val d = DateTimeFormatter.ISO_LOCAL_DATE
    private val t = DateTimeFormatter.ofPattern("HH:mm:ss")
    const val HEADER =
        "timestamp,date,time,anxiety,caffeine,food_3h,exercise_today,partner,wake_time,sleep_quality,med_dose,med_time,causes,med_unit,med_name,night_sweats,alcohol,cannabis,utc_offset,joy,after,tools,source,prompt_id,meds"

    private fun b(v: Boolean?) = when (v) { true -> "1"; false -> "0"; null -> "" }

    fun build(entries: List<Entry>, settings: CsvSettings = CsvSettings()): String = buildString {
        append(HEADER).append('\n')
        for (e in entries.sortedBy { it.ts }) {
            val x = e.dateTime.withNano(0)
            append(listOf(
                x.format(dt), x.format(d), x.format(t),
                e.anxiety?.toString() ?: "", b(e.caffeine), b(e.food), b(e.exercise),
                e.partner?.let { PARTNER_LABELS[it] } ?: "",
                e.wakeMin?.let { fmtMin(it) } ?: "",
                e.sleep?.toString() ?: "",
                e.medDose?.let { fmtNum(it) } ?: "",
                e.medTime?.let { fmtMin(it) } ?: "",
                e.causes.joinToString(";").replace(",", " "),
                e.medUnit?.replace(",", " ") ?: "",
                e.medName?.replace(",", " ") ?: "",
                b(e.nightSweats), b(e.alcohol), b(e.cannabis),
                e.offsetMin?.toString() ?: "",
                e.joy?.toString() ?: "",
                e.after?.toString() ?: "",
                e.tools.joinToString(";"),
                e.source, e.promptId?.replace(",", " ") ?: "", encodeMeds(e.meds),
            ).joinToString(","))
            append('\n')
        }
        for (p in settings.prompts.sortedBy { it.scheduledTs }) {
            val at = Instant.ofEpochMilli(p.scheduledTs).atZone(ZoneId.systemDefault()).toOffsetDateTime().withNano(0)
            append("#prompt,${p.id.replace(",", " ")},${at.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)},${p.status},${p.window}\n")
        }
        for ((name, c) in settings.cards)
            append("#card,${enc(name)},${enc(c.thought)},${enc(c.todo)},${if (c.heavy) "1" else "0"}\n")
        for (k in SUPPORT_KEYS) settings.support[k]?.let { append("#support,$k,${enc(it)}\n") }
        for (i in 0 until MAX_MEDS) for (k in MED_KEYS) settings.med[medKey(k, i)]?.let { append("#med,${medKey(k, i)},${enc(it)}\n") }
    }

    private val PCT = Regex("%[0-9A-Fa-f]{2}")

    /**
     * Text of an unquoted '#' field: percent-decoded when it has %XX sequences or looks fully encoded
     * (no spaces, '+' between words); otherwise taken literally, so hand-typed text with '+' or '%' survives.
     */
    private fun smartDec(s: String): String {
        val encoded = PCT.containsMatchIn(s) || (s.none { it.isWhitespace() } && s.drop(1).dropLast(1).contains('+'))
        return if (encoded) dec(s) else s
    }

    /** Strips one wrapping pair of double quotes, or a lone leading/trailing one left by quote-then-encode tools. */
    private fun unquote(s: String): String {
        var t = s.trim()
        t = when {
            t.length >= 2 && t.startsWith("\"") && t.endsWith("\"") -> t.substring(1, t.length - 1)
            t.startsWith("\"") -> t.substring(1)
            t.endsWith("\"") -> t.dropLast(1)
            else -> t
        }
        return t.trim()
    }

    /** Splits a '#' row on commas, honouring double quotes ("" = literal quote); returns (text, wasQuoted). */
    private fun splitHash(line: String): List<Pair<String, Boolean>> {
        val out = ArrayList<Pair<String, Boolean>>()
        val sb = StringBuilder()
        var quoted = false
        var inQ = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                inQ && ch == '"' && line.getOrNull(i + 1) == '"' -> { sb.append('"'); i++ }
                inQ && ch == '"' -> inQ = false
                inQ -> sb.append(ch)
                ch == '"' && sb.isBlank() -> { inQ = true; quoted = true; sb.clear() }
                ch == ',' -> { out += (if (quoted) sb.toString() else sb.toString().trim()) to quoted; sb.clear(); quoted = false }
                quoted -> {}   // stray text after a closing quote is ignored
                else -> sb.append(ch)
            }
            i++
        }
        out += (if (quoted) sb.toString() else sb.toString().trim()) to quoted
        return out
    }

    /** Reads the '#card' / '#support' rows of [build] output, or of a hand-edited file; empty when there are none. */
    fun parseSettings(text: String): CsvSettings {
        val cards = LinkedHashMap<String, CauseCard>()
        val support = LinkedHashMap<String, String>()
        val prompts = LinkedHashMap<String, PromptRec>()
        val med = LinkedHashMap<String, String>()
        for (line in text.removePrefix("\uFEFF").lines().map { it.trim() }) {
            if (!line.startsWith("#")) continue
            val f = splitHash(line)
            fun v(i: Int) = f[i].let { (x, q) -> unquote(if (q) x else smartDec(x)) }
            when (f[0].first) {
                "#card" -> if (f.size >= 4) {
                    val name = v(1).trim()
                    if (name.isNotEmpty()) cards[name] = CauseCard(v(2), v(3), f.getOrNull(4)?.first?.trim() == "1")
                }
                "#prompt" -> if (f.size >= 5) {
                    val id = f[1].first
                    val ts = try { java.time.OffsetDateTime.parse(f[2].first).toInstant().toEpochMilli() } catch (e: Exception) { null }
                    val w = f[4].first.toIntOrNull()
                    val st = f[3].first.lowercase()
                    if (id.isNotEmpty() && ts != null && w != null && st in listOf(PROMPT_PENDING, PROMPT_ANSWERED, PROMPT_SKIPPED, PROMPT_EXPIRED)) {
                        val old = prompts[id]
                        if (old == null || promptRank(st) > promptRank(old.status)) prompts[id] = PromptRec(id, ts, w, st)
                    }
                }
                "#support" -> if (f.size >= 3 && f[1].first in SUPPORT_KEYS) support[f[1].first] = v(2)
                "#med" -> if (f.size >= 3 && parseMedKey(f[1].first) != null) med[f[1].first] = v(2)
            }
        }
        return CsvSettings(cards, support, prompts.values.toList(), med)
    }

    /** Parses [build] output (any historical column set, matched by header name); null if no timestamp column. */
    fun parse(text: String): List<Entry>? {
        val lines = text.removePrefix("\uFEFF").lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        val head = lines.firstOrNull()?.split(",")?.map { it.trim().lowercase() } ?: return null
        if ("timestamp" !in head) return null
        val out = ArrayList<Entry>()
        for (line in lines.drop(1)) {
            val f = line.split(",").map { it.trim() }
            fun col(n: String) = head.indexOf(n).let { if (it >= 0) f.getOrNull(it) else null }?.ifEmpty { null }
            fun bool(n: String) = when (col(n)) { "1" -> true; "0" -> false; else -> null }
            fun min(n: String) = col(n)?.split(":")?.let { (it.getOrNull(0)?.toIntOrNull() ?: return@let null) * 60 + (it.getOrNull(1)?.toIntOrNull() ?: 0) }
            val off = col("utc_offset")?.toIntOrNull()
            val ts = try {
                val ldt = LocalDateTime.parse(col("timestamp") ?: continue, dt)
                if (off != null) ldt.toInstant(ZoneOffset.ofTotalSeconds(off * 60)).toEpochMilli()
                else ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            } catch (e: Exception) { continue }
            val (dose, legacyUnit) = parseDose(col("med_dose"))
            out += Entry(
                ts, col("anxiety")?.toIntOrNull(), bool("caffeine"), bool("food_3h"), bool("exercise_today"),
                col("partner")?.lowercase()?.let { PARTNER_LABELS.indexOf(it) }?.takeIf { it >= 0 },
                min("wake_time"), col("sleep_quality")?.toIntOrNull(),
                col("causes")?.split(";")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
                decodeMeds(col("meds")).ifEmpty { legacyMeds(dose, min("med_time"), col("med_unit") ?: legacyUnit, col("med_name")) },
                bool("night_sweats"), bool("alcohol"), bool("cannabis"), off ?: localOffsetMin(ts),
                col("joy")?.toIntOrNull()?.takeIf { it in 1..5 },
                col("after")?.toIntOrNull()?.takeIf { it in 1..10 },
                col("tools")?.split(";")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList(),
                parseSource(col("source")),
                col("prompt_id"),
            )
        }
        return out
    }
}
