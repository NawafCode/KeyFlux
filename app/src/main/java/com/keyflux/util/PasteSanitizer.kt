package com.keyflux.util

// Paste sanitizer: clean text right before it enters the field.
//
// Pure string logic so the rules are unit tested; TextMacroHooker feeds it every
// commitText. Tracking params are dropped by name, so "ref=" on a blog anchor is
// kept while "ref=" in a share URL goes.

object PasteSanitizer {

    const val PREF_KEY = "keyflux_paste_sanitize"

    private val TRACKING_PARAMS = setOf(
        "fbclid", "gclid", "dclid", "msclkid", "ref", "source", "mc_cid", "mc_eid",
        "si", "igshid", "ocid", "campaign_id", "affiliate_id", "trk", "cmp", "sc_cid",
        "wt_mc", "mkt_tok", "wickedid", "spm", "scm", "smid"
    )

    private val URL = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

    // amazon.tld/dp/ASIN or amazon.tld/gp/product/ASIN, anything after the ASIN is junk
    private val AMAZON = Regex(
        """https?://(?:www\.)?amazon\.([a-z.]+)/(?:dp|gp/product)/([A-Z0-9]{7,12})[^\s]*""",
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

        var cleaned = AMAZON.replace(text) { m ->
            "https://www.amazon.${m.groupValues[1]}/dp/${m.groupValues[2]}"
        }
        cleaned = URL.replace(cleaned) { m -> stripParams(m.value) }
        cleaned = if ('\n' in cleaned) {
            INLINE_WHITESPACE.replace(cleaned, " ")
        } else {
            SINGLE_LINE_WHITESPACE.replace(cleaned, " ")
        }
        cleaned = BLANK_LINES.replace(cleaned, "\n\n")
        return if (cleaned == text) input else cleaned
    }

    fun stripParams(url: String): String {
        val q = url.indexOf('?')
        if (q < 0) return url
        val hash = url.indexOf('#', q)
        val queryEnd = if (hash >= 0) hash else url.length
        val query = url.substring(q + 1, queryEnd)
        val kept = query.split('&').filter { p ->
            p.isNotEmpty() && !isTracking(p.substringBefore('='))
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
