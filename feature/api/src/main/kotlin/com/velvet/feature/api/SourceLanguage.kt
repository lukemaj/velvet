package com.velvet.feature.api

import com.velvet.core.model.tracks.LanguageCodes
import java.util.Locale

private val FLAG_TABLE: Array<String?> = arrayOfNulls<String>(26 * 26).apply {
    val entries = "JP:ja DE:de AT:de RU:ru GB:en US:en AU:en FR:fr IT:it ES:es MX:es AR:es PT:pt BR:pt PL:pl KR:ko CN:zh TW:zh HK:zh UA:uk TR:tr NL:nl SE:sv NO:no DK:da FI:fi CZ:cs HU:hu GR:el RO:ro IL:he SA:ar IN:hi TH:th VN:vi ID:id HR:hr SK:sk BG:bg RS:sr"
    for (e in entries.split(' ')) this[(e[0] - 'A') * 26 + (e[1] - 'A')] = e.substring(3)
}

private fun parseCodeTable(spec: String): Map<String, String> = buildMap {
    for (t in spec.split(' ')) {
        val cut = t.indexOf(':')
        if (cut > 0) put(t.substring(0, cut), t.substring(cut + 1))
        else put(t, LanguageCodes.normalize(t) ?: t.lowercase(Locale.ENGLISH))
    }
}

private val UPPER_3 = parseCodeTable(
    "JPN JAP:ja RUS GER DEU ENG ITA FRE FRA VFF:fr VFQ:fr SPA ESP:es POR POL KOR CHI ZHO CMN YUE UKR TUR NLD DUT SWE NOR NOB NNO DAN FIN CZE CES HUN GRE ELL RON RUM HEB ARA HIN THA VIE IND HRV SLK SLO BUL SRP",
)

private val AUDIO_2 = parseCodeTable(
    "EN JA JP:ja DE FR ES IT PT PL RU KO KR:ko ZH CN:zh NO NB NN SV DA FI NL CS SK HU RO EL HE AR HI TH VI ID UA:uk TR HR BG SR",
)

private val FULL_NAMES: Map<String, String> = buildMap {
    for (code in AUDIO_2.values.distinct()) {
        val name = Locale(code).getDisplayLanguage(Locale.ENGLISH).lowercase(Locale.ENGLISH)
        if (name.length >= 4) put(name, code)
    }
    putAll(parseCodeTable("deutsch:de italiano:it francais:fr français:fr truefrench:fr espanol:es español:es castellano:es latino:es portugues:pt português:pt polski:pl lektor:pl mandarin:zh cantonese:yue bokmal:no bokmål:no nynorsk:no"))
}

private const val LIST_SEPS = " \t,/+-._"
private const val QUAL_SEPS = " \t.-_"

fun parseSourceLanguages(vararg fields: String?): Set<String> {
    var found: LinkedHashSet<String>? = null
    for (field in fields) {
        if (field.isNullOrBlank()) continue
        val parsed = parseSourceLanguages(field)
        if (parsed.isNotEmpty()) {
            if (found == null) found = LinkedHashSet(parsed) else found.addAll(parsed)
        }
    }
    return found ?: emptySet()
}

fun parseSourceLanguages(text: String): Set<String> {
    val n = text.length
    if (n == 0) return emptySet()
    var explicit: LinkedHashSet<String>? = null
    var bare: LinkedHashSet<String>? = null
    var hasSub = false
    fun addExplicit(pos: Int, allowTwo: Boolean) {
        scanExplicitAudioList(text, pos, allowTwo, explicit ?: LinkedHashSet<String>().also { explicit = it })
    }
    var i = 0
    while (i < n) {
        if (isRegionalIndicator(text, i)) {
            while (isRegionalIndicator(text, i) && isRegionalIndicator(text, i + 2)) {
                if (!hasSub) flagAt(text, i)?.let { (bare ?: LinkedHashSet<String>().also { bare = it }) += it }
                i += 4
            }
            if (isRegionalIndicator(text, i)) i += 2
            continue
        }
        if (!text[i].isLetterOrDigit()) { i++; continue }
        val start = i
        var hasDigit = false
        var allUpper = true
        while (i < n && text[i].isLetterOrDigit()) {
            val ch = text[i++]
            if (ch.isDigit()) { hasDigit = true; allUpper = false } else if (ch !in 'A'..'Z') allUpper = false
        }
        val len = i - start
        if (isSubSuffix(text, start, i) || (len == 6 && text.regionMatches(start, "vostfr", 0, 6, true))) hasSub = true
        if (len == 5 && text.regionMatches(start, "audio", 0, 5, true)) {
            val j = skipSpace(text, i)
            if (j < n && text[j] in ":=") addExplicit(j + 1, true)
        } else if (
            (len == 9 && text.regionMatches(start, "dualaudio", 0, 9, true)) ||
            (len == 10 && text.regionMatches(start, "multiaudio", 0, 10, true))
        ) {
            val k = skipSpace(text, i)
            addExplicit(if (k < n && text[k] in ":=") k + 1 else i, true)
        } else if ((len == 4 && text.regionMatches(start, "dual", 0, 4, true)) || (len == 5 && text.regionMatches(start, "multi", 0, 5, true))) {
            var j = i
            while (j < n && text[j] in " \t._-") j++
            if (j + 5 <= n && text.regionMatches(j, "audio", 0, 5, true) && (j + 5 == n || !text[j + 5].isLetterOrDigit())) {
                val k = skipSpace(text, j + 5)
                addExplicit(if (k < n && text[k] in ":=") k + 1 else j + 5, true)
            } else if (len == 5) {
                val k = skipSpace(text, i)
                val delim = k < n && text[k] in ":="
                addExplicit(if (delim) k + 1 else i, delim)
            }
        }
        if (!hasSub && !hasDigit) {
            lookupWord(text, start, i, allUpper, false)?.let { (bare ?: LinkedHashSet<String>().also { bare = it }) += it }
        }
    }
    if (hasSub) return explicit ?: emptySet()
    return when {
        explicit == null -> bare ?: emptySet()
        bare == null -> explicit!!
        else -> explicit!!.apply { addAll(bare!!) }
    }
}

private fun isRegionalIndicator(text: String, pos: Int): Boolean =
    pos + 1 < text.length && text[pos] == '\uD83C' && text[pos + 1] in '\uDDE6'..'\uDDFF'

private fun flagAt(text: String, pos: Int): String? {
    if (!isRegionalIndicator(text, pos) || !isRegionalIndicator(text, pos + 2)) return null
    val a = text[pos + 1].code - 0xDDE6
    val b = text[pos + 3].code - 0xDDE6
    return FLAG_TABLE[a * 26 + b]
}

private fun skipSpace(text: String, from: Int): Int {
    var i = from
    while (i < text.length && (text[i] == ' ' || text[i] == '\t')) i++
    return i
}

private fun subSuffixLen(text: String, start: Int, end: Int): Int {
    val len = end - start
    if (len < 3) return 0
    return when (text[end - 1].lowercaseChar()) {
        'b' -> if (text.regionMatches(end - 3, "sub", 0, 3, true)) 3 else 0
        's' -> when {
            len >= 9 && text.regionMatches(end - 9, "subtitles", 0, 9, true) -> 9
            len >= 4 && text.regionMatches(end - 4, "subs", 0, 4, true) -> 4
            else -> 0
        }
        'd' -> when {
            len >= 9 && text.regionMatches(end - 9, "subtitled", 0, 9, true) -> 9
            len >= 6 && text.regionMatches(end - 6, "subbed", 0, 6, true) -> 6
            else -> 0
        }
        'e' -> if (len >= 8 && text.regionMatches(end - 8, "subtitle", 0, 8, true)) 8 else 0
        else -> 0
    }
}

private fun isSubSuffix(text: String, start: Int, end: Int): Boolean = subSuffixLen(text, start, end) > 0

private fun isHardOrSoft(text: String, start: Int, len: Int): Boolean =
    len == 4 && (text.regionMatches(start, "hard", 0, 4, true) || text.regionMatches(start, "soft", 0, 4, true))

private fun lookupWord(text: String, start: Int, end: Int, allUpper: Boolean, allowTwo: Boolean): String? {
    val len = end - start
    if (len == 3 && allUpper) return UPPER_3[text.substring(start, end)]
    if (allowTwo && len == 2 && allUpper) return AUDIO_2[text.substring(start, end)]
    if (len in 4..10) return FULL_NAMES[text.substring(start, end).lowercase(Locale.ENGLISH)]
    return null
}

private fun scanExplicitAudioList(text: String, startIndex: Int, allowTwo: Boolean, into: MutableSet<String>) {
    val n = text.length
    var pos = startIndex
    var count = 0
    var lastWasFlag = false
    while (pos < n) {
        val sepStart = pos
        while (pos < n && text[pos] in LIST_SEPS) pos++
        val hasSep = pos > sepStart
        if (pos >= n) break
        val flag = flagAt(text, pos)
        if (flag != null) {
            if (!hasSep && count > 0 && !lastWasFlag) break
            pos += 4
            if (nextIsSubQualifier(text, pos, allowAdjacent = true)) break
            into += flag; count++; lastWasFlag = true; continue
        }
        if ((!hasSep && count > 0) || !text[pos].isLetter()) break
        val ws = pos
        var allUpper = true
        while (pos < n && text[pos].isLetterOrDigit()) { if (text[pos++] !in 'A'..'Z') allUpper = false }
        val lang = lookupWord(text, ws, pos, allUpper, allowTwo) ?: break
        if (nextIsSubQualifier(text, pos, allowAdjacent = false)) break
        into += lang; count++; lastWasFlag = false
    }
}

private fun isQualifyingSubWord(text: String, start: Int, end: Int): Boolean {
    val suf = subSuffixLen(text, start, end)
    if (suf == 0) return false
    val prefixLen = (end - start) - suf
    return prefixLen == 0 || isHardOrSoft(text, start, prefixLen)
}

private fun nextIsSubQualifier(text: String, fromIndex: Int, allowAdjacent: Boolean): Boolean {
    val n = text.length
    var i = fromIndex
    while (i < n && text[i] in QUAL_SEPS) i++
    if ((!allowAdjacent && i == fromIndex) || i >= n || !text[i].isLetter()) return false
    val start = i
    while (i < n && text[i].isLetterOrDigit()) i++
    if (isQualifyingSubWord(text, start, i)) return true
    if (isHardOrSoft(text, start, i - start)) {
        var j = i
        while (j < n && text[j] in QUAL_SEPS) j++
        if (j > i && j < n && text[j].isLetter()) {
            val s2 = j
            while (j < n && text[j].isLetterOrDigit()) j++
            return isQualifyingSubWord(text, s2, j)
        }
    }
    return false
}

internal fun sourceLanguageRank(source: SourceOption, originalLanguage: String?): Int {
    val orig = LanguageCodes.normalize(originalLanguage) ?: return 0
    if (source.languages.any { LanguageCodes.same(it, orig) }) return 2
    if (source.languages.isEmpty()) return if (orig == "en") 2 else 1
    return 0
}
