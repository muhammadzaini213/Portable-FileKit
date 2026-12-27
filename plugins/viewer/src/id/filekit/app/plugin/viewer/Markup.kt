package id.filekit.app.plugin.viewer

/**
 * Reads the XML, XHTML and CSS of a book. Books are full of small mistakes that stop a strict parser
 * in the middle of a chapter; this one goes on. It loads nothing: a DTD or an entity of the file is
 * never looked at.
 */
internal object Markup {

    interface Events {
        /** Names are in small letters and without a namespace. [closed]: `<br/>`, there is no [end]. */
        fun start(name: String, attributes: Map<String, String>, closed: Boolean)
        fun end(name: String)
        fun text(text: String)
    }

    fun read(text: String, events: Events) {
        var at = 0
        while (at < text.length) {
            val open = text.indexOf('<', at)
            if (open < 0) return events.text(plain(text.substring(at)))
            if (open > at) events.text(plain(text.substring(at, open)))
            val next = text.getOrElse(open + 1) { ' ' }
            at = when {
                text.startsWith("<!--", open) -> after(text, "-->", open + 4)
                text.startsWith("<![CDATA[", open) -> {
                    val end = text.indexOf("]]>", open).let { if (it < 0) text.length else it }
                    events.text(text.substring(open + 9, end))
                    minOf(text.length, end + 3)
                }
                next == '!' -> afterDoctype(text, open)
                next == '?' -> after(text, "?>", open)
                next == '/' -> {
                    val end = after(text, ">", open)
                    events.end(local(text.substring(open + 2, end).trimEnd('>').trim()))
                    end
                }
                next.isLetter() || next == '_' -> tag(text, open + 1, events)
                else -> { events.text("<"); open + 1 }
            }
        }
    }

    private fun after(text: String, what: String, from: Int) = text.indexOf(what, from).let { if (it < 0) text.length else it + what.length }

    private fun afterDoctype(text: String, from: Int): Int {
        val end = after(text, ">", from)
        // Only up to there: a file of nothing but these would be searched to its end for each of them.
        val inside = (from until end).firstOrNull { text[it] == '[' }
        return if (inside == null) end else after(text, ">", after(text, "]", inside))
    }

    private fun tag(text: String, from: Int, events: Events): Int {
        var at = from
        while (at < text.length && !text[at].isWhitespace() && text[at] != '>' && text[at] != '/') at++
        val name = local(text.substring(from, at))
        val attributes = HashMap<String, String>()
        var closed = false
        while (at < text.length && text[at] != '>') {
            val c = text[at]
            if (c.isWhitespace() || c == '/' || c == '=') { closed = c == '/'; at++; continue }
            closed = false
            val key = at
            while (at < text.length && !text[at].isWhitespace() && text[at] !in "=>/") at++
            val full = text.substring(key, at)
            while (at < text.length && text[at].isWhitespace()) at++
            var value = ""
            if (at < text.length && text[at] == '=') {
                at++
                while (at < text.length && text[at].isWhitespace()) at++
                val quote = text.getOrElse(at) { ' ' }
                val start: Int
                if (quote == '"' || quote == '\'') {
                    start = ++at
                    at = text.indexOf(quote, at).let { if (it < 0) text.length else it }
                    value = plain(text.substring(start, at))
                    at++
                } else {
                    start = at
                    while (at < text.length && !text[at].isWhitespace() && text[at] != '>') at++
                    value = plain(text.substring(start, at))
                }
            }
            // href wins over xlink:href, type over epub:type.
            if (':' !in full || local(full) !in attributes) attributes[local(full)] = value
        }
        events.start(name, attributes, closed)
        at = minOf(text.length, at + 1)
        // What stands in these is not markup.
        if (!closed && (name == "style" || name == "script")) {
            val end = text.indexOf("</$name", at, ignoreCase = true).let { if (it < 0) text.length else it }
            events.text(text.substring(at, end))
            return end
        }
        return at
    }

    private fun local(name: String) = name.substringAfterLast(':').lowercase()

    /** Replaces the entities; one that is not known stays as it is. */
    fun plain(text: String): String {
        if ('&' !in text) return text
        val out = StringBuilder(text.length)
        var at = 0
        while (at < text.length) {
            val c = text[at]
            val end = if (c == '&') (at + 1..minOf(at + 12, text.lastIndex)).firstOrNull { text[it] == ';' } else null
            val found = if (end != null && end >= at + 2) entity(text.substring(at + 1, end)) else null
            if (end != null && found != null) { out.append(found); at = end + 1 } else { out.append(c); at++ }
        }
        return out.toString()
    }

    private fun entity(name: String): String? {
        if (name[0] != '#') return NAMED[name]
        val code = if (name.getOrNull(1) == 'x' || name.getOrNull(1) == 'X') name.drop(2).toIntOrNull(16) else name.drop(1).toIntOrNull()
        // Zero and lone surrogates are no text.
        return code?.takeIf { it in 1..0x10FFFF && it !in 0xD800..0xDFFF }?.let { String(Character.toChars(it)) }
    }

    private val NAMED = HashMap<String, String>().apply {
        val latin = "nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr deg plusmn sup2 sup3 acute " +
            "micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil " +
            "Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute " +
            "Ucirc Uuml Yacute THORN szlig agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute " +
            "icirc iuml eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml"
        latin.split(' ').forEachIndexed { i, name -> put(name, (160 + i).toChar().toString()) }
        putAll(mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "ndash" to "–", "mdash" to "—",
            "lsquo" to "‘", "rsquo" to "’", "sbquo" to "‚", "ldquo" to "“", "rdquo" to "”", "bdquo" to "„", "hellip" to "…",
            "bull" to "•", "dagger" to "†", "Dagger" to "‡", "permil" to "‰", "prime" to "′", "Prime" to "″", "lsaquo" to "‹",
            "rsaquo" to "›", "euro" to "€", "trade" to "™", "minus" to "−", "OElig" to "Œ", "oelig" to "œ", "Scaron" to "Š",
            "scaron" to "š", "Yuml" to "Ÿ", "ensp" to "\u2002", "emsp" to "\u2003", "thinsp" to "\u2009", "zwnj" to "\u200C",
            "zwj" to "\u200D", "larr" to "←", "rarr" to "→", "infin" to "∞", "ne" to "≠", "le" to "≤", "ge" to "≥"))
    }

    // --- CSS -------------------------------------------------------------------------

    enum class Align { START, CENTER, END }

    /** What a rule says about the few things that carry meaning in a text; null: nothing. */
    class Rule(val bold: Boolean?, val italic: Boolean?, val align: Align?, val hidden: Boolean?) {
        val empty get() = bold == null && italic == null && align == null && hidden == null

        /** This rule and then [later], as one. */
        fun then(later: Rule) = Rule(later.bold ?: bold, later.italic ?: italic, later.align ?: align, later.hidden ?: hidden)
    }

    /** Adds [rule] for [key] after what [into] says already. */
    fun add(into: MutableMap<String, Rule>, key: String, rule: Rule) { into[key] = into[key]?.then(rule) ?: rule }

    /** Adds the rules for `tag`, `.class` and `tag.class` to [into]; every other selector is left out. */
    fun css(text: String, into: MutableMap<String, Rule>) {
        val css = text.replace(Regex("/\\*[\\s\\S]*?(\\*/|$)"), " ")
        var at = 0
        while (true) {
            val open = css.indexOf('{', at)
            if (open < 0) return
            val selector = css.substring(at, open).substringAfterLast(';').substringAfterLast('}').trim()
            if (selector.startsWith("@")) { // @media, @font-face: not for this screen
                var depth = 1
                at = open + 1
                while (at < css.length && depth > 0) when (css[at++]) { '{' -> depth++; '}' -> depth-- }
                continue
            }
            val end = css.indexOf('}', open).let { if (it < 0) css.length else it }
            val rule = rule(css.substring(open + 1, end))
            if (!rule.empty) for (one in selector.split(',').map { it.trim() }) {
                if (SIMPLE.matches(one)) add(into, one.substringBefore('.').lowercase() + one.drop(one.substringBefore('.').length), rule)
            }
            at = minOf(css.length, end + 1)
        }
    }

    fun rule(declarations: String): Rule {
        var bold: Boolean? = null
        var italic: Boolean? = null
        var align: Align? = null
        var hidden: Boolean? = null
        for (one in declarations.split(';')) {
            val value = one.substringAfter(':', "").substringBefore('!').trim().lowercase()
            when (one.substringBefore(':').trim().lowercase()) {
                "font-weight" -> bold = value == "bold" || value == "bolder" || (value.toIntOrNull() ?: 0) >= 600
                "font-style" -> italic = value == "italic" || value == "oblique"
                "text-align" -> align = when (value) { "center" -> Align.CENTER; "right", "end" -> Align.END; else -> Align.START }
                "display" -> hidden = value == "none"
            }
        }
        return Rule(bold, italic, align, hidden)
    }

    private val SIMPLE = Regex("[A-Za-z][A-Za-z0-9]*(\\.[\\w-]+)?|\\.[\\w-]+")
}
