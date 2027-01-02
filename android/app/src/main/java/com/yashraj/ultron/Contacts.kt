package com.yashraj.ultron

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract

/** Finds people in the phone book by the name he says. Everything happens on the phone; nothing is uploaded. */
object Contacts {
    data class Entry(val id: Long, val name: String, val number: String, val mobile: Boolean = true, val primary: Boolean = false)
    /** sure = the name really matches. Otherwise these are guesses, so Ultron asks before using even a single one. */
    class Found(val people: List<Entry>, val sure: Boolean)

    private val FAMILY = listOf(
        setOf("mom", "mum", "mummy", "mommy", "maa", "ma", "mother", "amma", "aai", "mumma"),
        setOf("dad", "daddy", "papa", "pappa", "father", "baba", "pitaji", "appa"),
        setOf("brother", "bhai", "bhaiya", "bro", "dada"), setOf("sister", "didi", "sis", "tai"),
        setOf("wife", "biwi", "wifey"), setOf("husband", "hubby"),
    )

    fun words(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{M}\\p{N} ]"), " ").split(" ").filter { it.isNotBlank() }
    private fun last10(n: String) = n.filter { it.isDigit() }.takeLast(10)

    fun distance(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1); prev = t }
        }
        return d[b.length]
    }

    /** Best matches for a spoken name. Several people = the caller must ask which one. */
    fun match(spoken: String, book: List<Entry>): Found {
        var q = words(spoken); if (q.size > 1 && q[0] == "my") q = q.drop(1)
        if (q.isEmpty()) return Found(emptyList(), false)
        fun exact(w: List<String>) = book.filter { words(it.name) == w }
        fun whole(w: List<String>) = book.filter { e -> val n = words(e.name); w.all { it in n } }
        fun starts(w: List<String>) = book.filter { e -> val n = words(e.name); w.all { x -> x.length >= 3 && n.any { it.startsWith(x) } } }
        fun sure(w: List<String>) = exact(w).ifEmpty { whole(w) }.ifEmpty { starts(w) }
        var hit = sure(q)
        // "Rahul 45" or "Rahul ending 45": the answer to "which Rahul?"
        val tail = q.last()
        if (hit.isEmpty() && q.size > 1 && tail.length in 2..6 && tail.all { it.isDigit() })
            hit = sure(q.dropLast(1).filter { it != "ending" && it != "with" && it != "in" }).filter { last10(it.number).endsWith(tail) }
        if (hit.isNotEmpty()) return Found(people(hit), true)
        val family = FAMILY.firstOrNull { f -> q.size == 1 && q[0] in f }
        val near = book.filter { e ->
            val n = words(e.name)
            (family != null && n.size <= 2 && n.any { it in family }) ||
                q.all { x -> x.length >= 4 && n.any { distance(x, it) <= if (x.length >= 7) 2 else 1 } }
        }
        return Found(people(near), false)
    }

    /** One entry per person: their default number, else a mobile, else the first. The same person saved twice counts once. */
    private fun people(hits: List<Entry>): List<Entry> = hits.groupBy { it.id }.values
        .map { l -> l.firstOrNull { it.primary } ?: l.firstOrNull { it.mobile } ?: l.first() }
        .distinctBy { words(it.name) to last10(it.number) }

    /** "Rahul Sharma, Rahul Office or Rahul Gym"; people with the same name are told apart by their number's last digits. */
    fun spokenList(p: List<Entry>): String {
        val shown = p.take(4)
        val names = shown.map { e -> if (p.count { words(it.name) == words(e.name) } > 1) "${e.name} ending ${last10(e.number).takeLast(2)}" else e.name }
        val list = if (names.size == 1) names[0] else names.dropLast(1).joinToString(", ") + " or " + names.last()
        return if (p.size > shown.size) "$list, and ${p.size - shown.size} more" else list
    }

    /** "+919876543210" from any common way of writing an Indian or international number. Short codes stay as they are. */
    fun dialable(raw: String): String {
        val d = raw.filter { it.isDigit() }
        return when {
            raw.trim().startsWith("+") -> "+$d"
            d.startsWith("00") && d.length > 10 -> "+" + d.drop(2)
            d.length == 10 && d[0] in '6'..'9' -> "+91$d"
            d.length == 11 && d[0] == '0' -> "+91" + d.drop(1)
            d.length == 12 && d.startsWith("91") -> "+$d"
            else -> d
        }
    }

    fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    fun book(ctx: Context): List<Entry> {
        val p = ContactsContract.CommonDataKinds.Phone.CONTENT_URI
        val out = ArrayList<Entry>()
        ctx.contentResolver.query(p, arrayOf(ContactsContract.CommonDataKinds.Phone.CONTACT_ID, ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER, ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.IS_SUPER_PRIMARY), null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1) ?: continue; val num = c.getString(2) ?: continue
                out.add(Entry(c.getLong(0), name, num, c.getInt(3) == ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE, c.getInt(4) != 0))
            }
        }
        return out
    }

    /** The saved name for a ringing number, or null. An indexed lookup on the phone: a few milliseconds. */
    fun nameFor(ctx: Context, number: String): String? = try {
        if (!allowed(ctx) || number.count { it.isDigit() } < 5) null
        else ctx.contentResolver.query(Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number)),
            arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (_: Exception) { null }
}
