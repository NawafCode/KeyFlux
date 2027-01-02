package com.keyflux.util

import java.util.regex.Pattern

// Paste sanitizer: clean text right before it enters the field.
//
// Pure string logic so the rules are unit tested; TextMacroHooker feeds it every
// commitText. Only the link itself is rewritten: a bracket, a comma or the next
// table cell touching it is the user's text and always stays.

object PasteSanitizer {

    const val PREF_KEY = "keyflux_paste_sanitize"

    // No "ref" or "source" here: sites also use them to choose what a page shows,
    // such as a Git branch.
    private val TRACKING_PARAMS = setOf(
        "fbclid", "gclid", "dclid", "msclkid", "mc_cid", "mc_eid",
        "si", "igshid", "ocid", "campaign_id", "affiliate_id", "trk", "cmp", "sc_cid",
        "wt_mc", "mkt_tok", "wickedid", "spm", "scm", "smid"
    )

    // A Pattern, not a Regex: one matcher walks the whole text, while Regex.find
    // hands Android a fresh copy of it for every link.
    private val SCHEME = Pattern.compile("https?://", Pattern.CASE_INSENSITIVE)

    // Besides letters and digits, what a link can end with. Any other character
    // there is punctuation of the sentence around it.
    private const val LINK_END = "/=-_&#%+)]}"

    // A tracking param with other characters in it has text glued to its value.
    private val PLAIN_PARAM = Regex("""[A-Za-z0-9%._~+=@:/!$*-]*""")

    // amazon.tld/dp/ASIN, gp/product/ASIN or the mobile gp/aw/d/ASIN, with an
    // optional language and product name in front. Anything after the ASIN is junk.
    private val AMAZON = Regex(
        """https?://(?:www\.)?amazon\.([a-z.]+)(/-/[a-z]{2}(?:_[a-z]{2})?)?(?:/[^/?#]+)?""" +
            """/(?:dp|gp/product|gp/aw/d)/([A-Z0-9]{7,12})(?:[/?#][A-Za-z0-9%._~+=@:/!$*&?#-]*)?""",
        RegexOption.IGNORE_CASE
    )

    // Collapse mid-line runs of spaces/tabs without stripping leading indentation
    // on multiline pastes (code blocks, lists).
    private val INLINE_WHITESPACE = Regex("""(?<=[^ \t\r\n])[ \t]{2,}""")
    private val SINGLE_LINE_WHITESPACE = Regex("""[ \t]{2,}""")
    private val BLANK_LINES = Regex("""(\r?\n){3,}""")

    fun sanitize(input: CharSequence): CharSequence {
        if (input.isEmpty()) return input
        val text = input.toString()

        // fast path: nothing a rule would touch
        if (!text.contains("http", ignoreCase = true) && !text.contains("  ") &&
            !text.contains('\t') && !text.contains("\n\n\n")
        ) return input

        var cleaned = cleanLinks(text)
        cleaned = if ('\n' in cleaned) {
            INLINE_WHITESPACE.replace(cleaned, " ")
        } else {
            SINGLE_LINE_WHITESPACE.replace(cleaned, " ")
        }
        cleaned = BLANK_LINES.replace(cleaned, "\n\n")
        return if (cleaned == text) input else cleaned
    }

    private fun cleanLinks(text: String): String {
        val scheme = SCHEME.matcher(text)
        val out = StringBuilder(text.length)
        var copied = 0
        while (scheme.find(copied)) {
            val start = scheme.start()
            val end = linkEnd(text, start)
            out.append(text, copied, start).append(cleanLink(text.substring(start, end)))
            copied = end
        }
        return out.append(text, copied, text.length).toString()
    }

    private fun linkEnd(text: String, start: Int): Int {
        var end = start
        var open = 0
        while (end < text.length) {
            val c = text[end]
            if (c.isWhitespace() || c in "\"'<>") break
            if (c in "([{") open++
            // Closes a bracket that was opened in front of the link.
            if (c in ")]}" && --open < 0) break
            end++
        }
        // Stops at the "//" of the scheme at the latest.
        while (!text[end - 1].isLetterOrDigit() && text[end - 1] !in LINK_END) end--
        return end
    }

    private fun cleanLink(link: String): String {
        val product = AMAZON.matchEntire(link) ?: return stripParams(link)
        val (tld, language, asin) = product.destructured
        return "https://www.amazon.$tld$language/dp/$asin"
    }

    fun stripParams(url: String): String {
        val q = url.indexOf('?')
        if (q < 0) return url
        val hash = url.indexOf('#', q)
        val queryEnd = if (hash >= 0) hash else url.length
        val query = url.substring(q + 1, queryEnd)
        val kept = query.split('&').filter { p ->
            p.isNotEmpty() && !(isTracking(p.substringBefore('=')) && PLAIN_PARAM.matches(p))
        }
        val base = url.substring(0, q)
        val fragment = if (hash >= 0) url.substring(hash) else ""
        return if (kept.isEmpty()) base + fragment else base + "?" + kept.joinToString("&") + fragment
    }

    private fun isTracking(name: String): Boolean {
        val n = name.lowercase().trim()
        return n.startsWith("utm_") || n in TRACKING_PARAMS
    }
}
