package fr.izly.qrhelper

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

enum class TxKind { PAYMENT, TOPUP }

/** One line of the account history. [cents] is signed: negative = payment, positive = top-up / refund. */
data class Transaction(val at: Long, val label: String, val cents: Long, val status: String?)

/** Result of [IzlyClient.fetchHistory]. [partial] = one of the two lists (payments / top-ups) could not be read. */
data class HistoryResult(val balance: BalanceResult?, val items: List<Transaction>, val partial: Boolean)

/**
 * Parser for the portal's history fragments.
 *
 * Sources (see README "Historique"): GET /Home/GetPayments and GET /Home/GetTopups (XHR) return an HTML fragment,
 * one `<li class="list-group-item">` per operation with `.operation-type` (label), `.oeration-date` (sic, the portal
 * has that typo; "dd/MM/yyyy HH:mm"), `.operation-amount` ("1,50" / "-1,50 €") and a `.badge` (status, e.g. "Succès").
 * This was NOT verified live (no credentials), hence the fallbacks: other class names, table rows, a plain-text scan,
 * and JSON arrays. Unreadable non-empty input throws [IzlyException] instead of silently returning nothing.
 */
object HistoryParser {
    const val MAX_ITEMS = 50

    private val liRe = Regex("""<li\b[^>]*class\s*=\s*["'][^"']*list-group-item[^"']*["'][^>]*>[\s\S]*?</li>""", RegexOption.IGNORE_CASE)
    private val trRe = Regex("""<tr\b[^>]*>[\s\S]*?</tr>""", RegexOption.IGNORE_CASE)
    private val dateRe = Regex("""(\d{1,2})/(\d{1,2})/(\d{4})(?:\D{1,6}?(\d{1,2})[:hH](\d{2})(?::(\d{2}))?)?""")
    private val moneyRe = Regex("""[+\-−–]?\s*\d[\d\s\u00A0\u202F.]*[,.]\d{1,2}\s*(?:€|&euro;|EUR)?|[+\-−–]?\s*\d+\s*€""")
    private val moneyLineRe = Regex("""^[+\-−–]?\s*\d[\d\s\u00A0\u202F.]*(?:[,.]\d{1,2})?\s*€?$""")

    private val labelClasses = listOf("operation-type", "operation-label", "operation-title", "operation-name", "operation-description", "operation-libelle")
    private val dateClasses = listOf("oeration-date", "operation-date", "operation-time", "operation-datetime")
    private val amountClasses = listOf("operation-amount", "operation-montant", "operation-value")

    fun parse(body: String, kind: TxKind): List<Transaction> {
        val t = body.trim()
        if (t.equals("SessionExpired", ignoreCase = true) ||
            (t.contains("name=\"Password\"", ignoreCase = true) && t.contains("Logon", ignoreCase = true))
        ) throw IzlyException("Session expirée.")

        val items: List<Transaction> = if (t.startsWith("[") || t.startsWith("{")) {
            parseJson(t, kind)
        } else {
            var blocks = liRe.findAll(t).map { it.value }.toList()
            var r = blocks.mapNotNull { parseBlock(it, kind) }
            if (r.isEmpty()) {
                blocks = trRe.findAll(t).map { it.value }.filter { dateRe.containsMatchIn(it) }.toList()
                r = blocks.mapNotNull { parseBlock(it, kind) }
            }
            if (r.isEmpty()) r = parseTextScan(t, kind)
            r
        }
        if (items.isEmpty() && !looksEmpty(t)) throw IzlyException("Historique illisible.")
        return items
    }

    /** True when the page is a legitimate "no operations" answer. */
    private fun looksEmpty(body: String): Boolean {
        val text = htmlText(body)
        return text.isBlank() || text == "[]" || text == "{}" ||
            Regex("aucun|pas d.op[ée]ration|no (operation|transaction)", RegexOption.IGNORE_CASE).containsMatchIn(text)
    }

    /** Payments first become negative, top-ups positive, unless the text carries the opposite explicit sign for a refund. */
    internal fun signed(text: String, kind: TxKind): Long? {
        val cleaned = text.replace('−', '-').replace('–', '-')
        val abs = kotlin.math.abs(IzlyClient.parseAmount(cleaned) ?: return null)
        val explicitPlus = cleaned.trim().startsWith("+")
        val explicitMinus = cleaned.trim().startsWith("-")
        return when (kind) {
            TxKind.PAYMENT -> if (explicitPlus) abs else -abs
            TxKind.TOPUP -> if (explicitMinus) -abs else abs
        }
    }

    fun parseDate(text: String): Long? {
        val m = dateRe.find(text) ?: return null
        return try {
            val c = Calendar.getInstance(QrPolicy.PARIS, Locale.ROOT)
            c.isLenient = false
            c.clear()
            c.set(
                m.groupValues[3].toInt(), m.groupValues[2].toInt() - 1, m.groupValues[1].toInt(),
                m.groupValues[4].ifEmpty { "0" }.toInt(), m.groupValues[5].ifEmpty { "0" }.toInt(),
                m.groupValues[6].ifEmpty { "0" }.toInt()
            )
            c.timeInMillis
        } catch (_: Exception) { null }
    }

    private fun byClass(block: String, classes: List<String>): String? {
        for (cls in classes) {
            val re = Regex("""<(\w+)\b[^>]*class\s*=\s*["'][^"']*\b${Regex.escape(cls)}\b[^"']*["'][^>]*>([\s\S]*?)</\1>""", RegexOption.IGNORE_CASE)
            val v = re.find(block)?.groupValues?.get(2)?.let { htmlText(it) }
            if (!v.isNullOrBlank()) return v
        }
        return null
    }

    private fun parseBlock(block: String, kind: TxKind): Transaction? {
        val dateText = byClass(block, dateClasses)
        val at = (dateText?.let { parseDate(it) }) ?: parseDate(htmlText(block)) ?: return null
        val amountText = byClass(block, amountClasses)
        val cents = (amountText?.let { signed(it, kind) })
            ?: moneyRe.find(htmlText(block).replace(dateRe, " "))?.value?.let { signed(it, kind) }
            ?: return null
        val status = byClass(block, listOf("badge"))
        var label = byClass(block, labelClasses)
        if (label == null) {
            // Fallback: first text chunk that is neither the date, the amount nor the status.
            label = htmlChunks(block).firstOrNull { c ->
                !dateRe.containsMatchIn(c) && !moneyLineRe.matches(c) && c != status && !c.contains("€")
            }
        }
        return Transaction(at, cleanLabel(label), cents, status?.takeIf { it.isNotBlank() })
    }

    /** Last-resort scan: lines of text; a line with a date starts an entry, the next lines give amount and label. */
    private fun parseTextScan(html: String, kind: TxKind): List<Transaction> {
        val lines = htmlChunks(html)
        val out = ArrayList<Transaction>()
        var i = 0
        while (i < lines.size) {
            val at = if (dateRe.containsMatchIn(lines[i])) parseDate(lines[i]) else null
            if (at == null) { i++; continue }
            var j = i + 1
            var cents: Long? = null
            var label: String? = null
            var status: String? = null
            // the date line itself may also carry the label ("09/12/2026 12:30 RU Mouffetard")
            lines[i].replace(dateRe, "").trim().takeIf { it.length > 1 && !it.contains("€") }?.let { label = it }
            while (j < lines.size && !dateRe.containsMatchIn(lines[j])) {
                val l = lines[j]
                if (cents == null && (l.contains("€") || moneyLineRe.matches(l) && l.any { it.isDigit() } && Regex("[,.]\\d{1,2}").containsMatchIn(l))) {
                    cents = signed(l, kind)
                } else if (label == null && l.length > 1) label = l
                else if (status == null && l.length in 2..20) status = l
                j++
            }
            if (cents != null) out.add(Transaction(at, cleanLabel(label), cents, status))
            i = j
        }
        return out
    }

    private fun parseJson(text: String, kind: TxKind): List<Transaction> {
        val arr: JSONArray = try {
            if (text.startsWith("[")) JSONArray(text) else {
                val o = JSONObject(text)
                if (o.has("ErrorMessage") || o.has("Code")) throw IzlyException(
                    if (o.optInt("Code") in 140..141) "Session expirée." else "Historique illisible."
                )
                o.keys().asSequence().map { o.opt(it) }.filterIsInstance<JSONArray>().firstOrNull() ?: JSONArray()
            }
        } catch (e: IzlyException) { throw e } catch (_: Exception) { throw IzlyException("Historique illisible.") }
        val out = ArrayList<Transaction>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val dateRaw = listOf("Date", "date", "OperationDate", "DateOperation", "Time", "datetime").firstNotNullOfOrNull { k -> o.opt(k)?.toString()?.takeIf { it.isNotBlank() && it != "null" } }
            val at = dateRaw?.let { jsonDate(it) } ?: continue
            val amountRaw = listOf("Amount", "amount", "Montant", "montant", "Value").firstNotNullOfOrNull { k -> o.opt(k)?.toString()?.takeIf { it.isNotBlank() && it != "null" } } ?: continue
            val cents = signed(amountRaw, kind) ?: continue
            val label = listOf("Label", "label", "Title", "Libelle", "libelle", "Name", "Description", "Type").firstNotNullOfOrNull { k -> o.opt(k)?.toString()?.takeIf { it.isNotBlank() && it != "null" } }
            val status = listOf("Status", "status", "State").firstNotNullOfOrNull { k -> o.opt(k)?.toString()?.takeIf { it.isNotBlank() && it != "null" } }
            out.add(Transaction(at, cleanLabel(label), cents, status))
        }
        return out
    }

    private fun jsonDate(raw: String): Long? {
        parseDate(raw)?.let { return it }
        Regex("""/Date\((-?\d+)""").find(raw)?.let { return it.groupValues[1].toLong() }
        return try {
            java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try { java.time.LocalDateTime.parse(raw).atZone(java.time.ZoneId.of("Europe/Paris")).toInstant().toEpochMilli() } catch (_: Exception) { null }
        }
    }

    private fun cleanLabel(l: String?): String = l?.replace(Regex("\\s+"), " ")?.trim()?.removeSuffix("-")?.trim().takeUnless { it.isNullOrEmpty() } ?: "Opération"

    /** Merge payment and top-up lists, newest first, no exact duplicates, capped to [limit]. */
    fun merge(lists: List<List<Transaction>>, limit: Int = MAX_ITEMS): List<Transaction> =
        lists.flatten().distinct().sortedByDescending { it.at }.take(limit)

    private fun decode(s: String): String = s
        .replace("&nbsp;", " ").replace("&#160;", " ").replace("&euro;", "€").replace("&#8364;", "€")
        .replace("&eacute;", "é").replace("&egrave;", "è").replace("&agrave;", "à").replace("&ccedil;", "ç")
        .replace("&#x2B;", "+").replace("&#43;", "+").replace("&#39;", "'").replace("&#x27;", "'")
        .replace("&quot;", "\"").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")

    internal fun htmlText(fragment: String): String =
        decode(fragment.replace(Regex("<[^>]*>"), " ")).replace(Regex("\\s+"), " ").trim()

    /** Text pieces in document order (tags are separators). */
    private fun htmlChunks(fragment: String): List<String> =
        fragment.replace(Regex("<(script|style)[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<[^>]*>"), "\n").let { decode(it) }
            .split('\n').map { it.replace(Regex("\\s+"), " ").trim() }.filter { it.isNotEmpty() }
}

/** Serialisation of a history list (cache file + tests). */
object HistoryCodec {
    fun encode(items: List<Transaction>): String {
        val a = JSONArray()
        items.forEach { a.put(JSONObject().put("t", it.at).put("l", it.label).put("c", it.cents).apply { it.status?.let { s -> put("s", s) } }) }
        return a.toString()
    }

    fun decode(json: String?): List<Transaction>? {
        if (json == null) return null
        return try {
            val a = JSONArray(json)
            (0 until a.length()).map {
                val o = a.getJSONObject(it)
                Transaction(o.getLong("t"), o.getString("l"), o.getLong("c"), if (o.has("s")) o.getString("s") else null)
            }
        } catch (_: Exception) { null }
    }
}

data class CachedHistory(val items: List<Transaction>, val fetchedAt: Long)

/**
 * History cache in its OWN private prefs file ("izly_history_cache"), per account id.
 * No credentials; AccountStore / BalanceStore / QrStore are untouched.
 */
class HistoryStore(private val prefs: SharedPreferences) {
    constructor(ctx: Context) : this(ctx.getSharedPreferences("izly_history_cache", Context.MODE_PRIVATE))

    fun get(id: String): CachedHistory? {
        val items = HistoryCodec.decode(prefs.getString("items_$id", null)) ?: return null
        return CachedHistory(items, prefs.getLong("at_$id", 0L))
    }

    fun put(id: String, items: List<Transaction>, at: Long = System.currentTimeMillis()) {
        prefs.edit().putString("items_$id", HistoryCodec.encode(items)).putLong("at_$id", at).apply()
    }

    fun remove(id: String) { prefs.edit().remove("items_$id").remove("at_$id").apply() }
}
