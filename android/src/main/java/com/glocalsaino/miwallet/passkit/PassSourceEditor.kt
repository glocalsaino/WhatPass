package com.glocalsaino.miwallet.passkit

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.math.BigDecimal

/**
 * Reads and writes the fields of a single PassSource pass through the pass editor page
 * (`/pass/editor.php`), authorised with the template's edit code (psEditCode).
 *
 * The editor only shows the fields the template marks as "shown in the editor", and only
 * when the edit code is right, so the account clientHash is never needed in the app.
 * Saving through the editor also pushes the update to the devices that hold the pass.
 */
object PassSourceEditor {

    data class Field(
        val label: String,
        /** Form field name, e.g. psForm_0_structure_headerFields_PUNTOS_value */
        val name: String,
        val value: String
    ) {
        val number: BigDecimal? get() = parseNumber(value)
        /** API path without the psForm_N_ prefix, e.g. structure_headerFields_PUNTOS_value */
        val path: String get() = name.replace(Regex("^psForm_\\d+_"), "")
    }

    data class EditorForm(
        val actionUrl: String,
        /** Every value the form would submit, in document order. */
        val params: List<Pair<String, String>>,
        /** Text fields the operator can see, with their labels. */
        val fields: List<Field>
    ) {
        /** Fields holding a number (points), excluding the movement history and customer fields. */
        val numericFields: List<Field>
            get() {
                val special = setOfNotNull(historyField(this)?.name, customerField(this)?.name)
                return fields.filter { it.number != null && it.name !in special }
            }
    }

    class EditorException(message: String) : Exception(message)

    fun editorUrl(scanUrl: String, hashedSerialNumber: String, templateId: String?, editCode: String): String {
        val base = scanUrl.toHttpUrlOrNull() ?: throw EditorException("Invalid scan URL")
        return base.newBuilder()
            .encodedPath("/pass/editor.php")
            .query(null)
            .addQueryParameter("hashedSerialNumber", hashedSerialNumber)
            .apply { if (!templateId.isNullOrEmpty()) addQueryParameter("templateId", templateId) }
            .addQueryParameter("psEditCode", editCode)
            .build()
            .toString()
    }

    /** Downloads the editor page. Throws [EditorException] if the code is not accepted. */
    fun load(client: OkHttpClient, editorUrl: String): EditorForm {
        val response = client.newCall(Request.Builder().url(editorUrl).build()).execute()
        val html = response.body?.string().orEmpty()
        return parse(html, editorUrl)
            ?: throw EditorException(errorMessage(html) ?: "No editable fields")
    }

    /**
     * Saves the [changes] (form field name -> new value), keeping every other value of the
     * form as it was, and returns what the server stored: PassSource answers the save with the
     * editor page itself, so no reload is needed (it is only done if the answer has no form).
     */
    fun save(client: OkHttpClient, form: EditorForm, changes: Map<String, String>, editorUrl: String): EditorForm {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            for ((name, value) in form.params) addFormDataPart(name, changes[name] ?: value)
        }.build()
        val response = client.newCall(Request.Builder().url(form.actionUrl).post(body).build()).execute()
        val html = response.body?.string().orEmpty()
        if (!response.isSuccessful) throw EditorException(errorMessage(html) ?: "HTTP ${response.code}")
        return parse(html, editorUrl) ?: load(client, editorUrl)
    }

    /**
     * True when the server could not be reached at all: no connection, DNS or TLS failure, or
     * a connect timeout (an IP blocked by the operator usually just never answers). A read
     * timeout after connecting is not this: it is what slow pass-download URLs do.
     */
    fun isServerUnreachable(e: Throwable): Boolean = when (e) {
        is java.net.ConnectException,
        is java.net.UnknownHostException,
        is java.net.NoRouteToHostException,
        is javax.net.ssl.SSLException -> true
        is java.net.SocketTimeoutException -> e.message?.contains("connect", ignoreCase = true) == true
        else -> false
    }

    // ── Movement history kept on the card ──────────────────────────────────

    /** Field keys (structure_<x>Fields_<KEY>_value) the app writes the last movements to. */
    private val HISTORY_KEYS = setOf("MOVIMIENTOS", "HISTORIAL", "MOVEMENTS", "HISTORY")
    const val HISTORY_MAX_LINES = 10

    fun fieldKey(field: Field): String =
        Regex("""Fields_(.+)_value$""").find(field.path)?.groupValues?.get(1) ?: field.path

    fun historyField(form: EditorForm): Field? =
        form.fields.firstOrNull { fieldKey(it).uppercase() in HISTORY_KEYS }

    /** Field keys of the customer name the operator can fill in (identifies the card in the history). */
    private val CUSTOMER_KEYS = setOf("CLIENTE", "CUSTOMER")

    fun customerField(form: EditorForm): Field? =
        form.fields.firstOrNull { fieldKey(it).uppercase() in CUSTOMER_KEYS }

    /** Puts [line] first and keeps at most [HISTORY_MAX_LINES] lines. */
    fun prependHistory(current: String, line: String): String =
        (listOf(line) + current.split("\n").map { it.trimEnd() }.filter { it.isNotBlank() })
            .take(HISTORY_MAX_LINES)
            .joinToString("\n")

    /** "25/12/26 18:40  +2.5 → 6.5" (with the field label first when [label] is given). */
    fun historyLine(time: String, label: String?, delta: BigDecimal, after: BigDecimal): String {
        val sign = if (delta.signum() > 0) "+" else ""
        val prefix = if (label.isNullOrBlank()) "" else "$label "
        return "$time  $prefix$sign${formatNumber(delta)} → ${formatNumber(after)}"
    }

    // ── Parsing ────────────────────────────────────────────────────────────

    private val formRegex = Regex(
        """<form\b([^>]*)>(.*?)</form>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val tokenRegex = Regex(
        """<label\b[^>]*>(.*?)</label>|<input\b([^>]*)>|<textarea\b([^>]*)>(.*?)</textarea>|<select\b([^>]*)>(.*?)</select>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val attrRegex = Regex("""([\w-]+)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val optionRegex = Regex(
        """<option\b([^>]*)>(.*?)</option>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )

    /** Returns the PassSource editor form in [html], or null if there is none. */
    fun parse(html: String, pageUrl: String): EditorForm? {
        for (formMatch in formRegex.findAll(html)) {
            val inner = formMatch.groupValues[2]
            if (!inner.contains("name=\"psForm\"", ignoreCase = true)) continue

            val formAttrs = attributes(formMatch.groupValues[1])
            val action = resolve(pageUrl, formAttrs["action"].orEmpty()) ?: continue

            val params = mutableListOf<Pair<String, String>>()
            val fields = mutableListOf<Field>()
            var pendingLabel: String? = null

            for (token in tokenRegex.findAll(inner)) {
                val g = token.groupValues
                when {
                    token.value.startsWith("<label", ignoreCase = true) ->
                        pendingLabel = decodeEntities(stripTags(g[1])).trim()

                    token.value.startsWith("<input", ignoreCase = true) -> {
                        val a = attributes(g[2])
                        val name = a["name"] ?: continue
                        val value = a["value"].orEmpty()
                        when (a["type"]?.lowercase() ?: "text") {
                            "file", "button", "reset", "image" -> {}
                            "checkbox", "radio" -> if (a.containsKey("checked")) params += name to value
                            "submit" -> params += name to value
                            "hidden" -> params += name to value
                            else -> {
                                params += name to value
                                fields += Field(pendingLabel ?: name, name, value)
                                pendingLabel = null
                            }
                        }
                    }

                    token.value.startsWith("<textarea", ignoreCase = true) -> {
                        val name = attributes(g[3])["name"] ?: continue
                        val value = decodeEntities(g[4])
                        params += name to value
                        fields += Field(pendingLabel ?: name, name, value)
                        pendingLabel = null
                    }

                    else -> { // select
                        val name = attributes(g[5])["name"] ?: continue
                        val options = optionRegex.findAll(g[6]).toList()
                        val chosen = options.firstOrNull { attributes(it.groupValues[1]).containsKey("selected") }
                            ?: options.firstOrNull()
                        if (chosen != null) {
                            val oa = attributes(chosen.groupValues[1])
                            params += name to (oa["value"] ?: decodeEntities(stripTags(chosen.groupValues[2])).trim())
                        }
                        pendingLabel = null
                    }
                }
            }
            return EditorForm(action, params, fields)
        }
        return null
    }

    /** The PassSource error text ("You do not have access to this pass."), if any. */
    fun errorMessage(html: String): String? =
        Regex("""<code>(.*?)</code>""", RegexOption.DOT_MATCHES_ALL).find(html)
            ?.groupValues?.get(1)?.let { decodeEntities(stripTags(it)).trim() }
            ?.takeIf { it.isNotEmpty() }

    private fun attributes(tag: String): Map<String, String> {
        val map = attributeRegexMatches(tag).toMutableMap()
        // Boolean attributes without a value (checked, selected)
        Regex("""\s(checked|selected)(?=[\s/>]|$)""", RegexOption.IGNORE_CASE).findAll(" $tag")
            .forEach { map.putIfAbsent(it.groupValues[1].lowercase(), "") }
        return map
    }

    private fun attributeRegexMatches(tag: String): Map<String, String> =
        attrRegex.findAll(tag).associate { m ->
            m.groupValues[1].lowercase() to decodeEntities(m.groups[2]?.value ?: m.groups[3]?.value.orEmpty())
        }

    private fun resolve(pageUrl: String, action: String): String? {
        val base = pageUrl.toHttpUrlOrNull() ?: return null
        if (action.isEmpty()) return base.toString()
        return base.resolve(action)?.toString()
    }

    private fun stripTags(s: String) = s.replace(Regex("<[^>]*>"), "")

    // Named entities PassSource's editor uses (PHP htmlentities: the HTML 4 set, minus Greek)
    private val LATIN1_NAMES = ("nbsp iexcl cent pound curren yen brvbar sect uml copy ordf laquo not shy reg macr " +
        "deg plusmn sup2 sup3 acute micro para middot cedil sup1 ordm raquo frac14 frac12 frac34 iquest " +
        "Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave Iacute Icirc Iuml " +
        "ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig " +
        "agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml " +
        "eth ntilde ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml").split(" ")

    private val NAMED_ENTITIES: Map<String, Int> =
        LATIN1_NAMES.withIndex().associate { (i, name) -> name to 160 + i } + mapOf(
            "amp" to 38, "lt" to 60, "gt" to 62, "quot" to 34, "apos" to 39,
            "OElig" to 338, "oelig" to 339, "Scaron" to 352, "scaron" to 353, "Yuml" to 376, "fnof" to 402,
            "circ" to 710, "tilde" to 732, "ensp" to 8194, "emsp" to 8195, "thinsp" to 8201,
            "zwnj" to 8204, "zwj" to 8205, "lrm" to 8206, "rlm" to 8207, "ndash" to 8211, "mdash" to 8212,
            "lsquo" to 8216, "rsquo" to 8217, "sbquo" to 8218, "ldquo" to 8220, "rdquo" to 8221, "bdquo" to 8222,
            "dagger" to 8224, "Dagger" to 8225, "bull" to 8226, "hellip" to 8230, "permil" to 8240,
            "prime" to 8242, "Prime" to 8243, "lsaquo" to 8249, "rsaquo" to 8250, "oline" to 8254,
            "frasl" to 8260, "euro" to 8364, "trade" to 8482, "larr" to 8592, "uarr" to 8593, "rarr" to 8594,
            "darr" to 8595, "harr" to 8596, "crarr" to 8629, "lArr" to 8656, "uArr" to 8657, "rArr" to 8658,
            "dArr" to 8659, "hArr" to 8660, "minus" to 8722, "ne" to 8800, "le" to 8804, "ge" to 8805,
            "infin" to 8734, "loz" to 9674, "spades" to 9824, "clubs" to 9827, "hearts" to 9829, "diams" to 9830
        )

    /** Decodes HTML character references in one pass ("&amp;rarr;" stays "&rarr;"). */
    internal fun decodeEntities(s: String): String =
        s.replace(Regex("&(#[xX][0-9a-fA-F]+|#\\d+|[A-Za-z][A-Za-z0-9]*);")) { m ->
            val e = m.groupValues[1]
            val code = when {
                e.startsWith("#x") || e.startsWith("#X") -> e.substring(2).toIntOrNull(16)
                e.startsWith("#") -> e.substring(1).toIntOrNull()
                else -> NAMED_ENTITIES[e]
            }
            if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else m.value
        }

    // ── Numbers ────────────────────────────────────────────────────────────

    /** Parses "12", "-3", "+2,5", "2.5". Returns null for anything else (or empty). */
    fun parseNumber(text: String): BigDecimal? {
        val t = text.trim().replace(" ", "").removePrefix("+").replace(',', '.')
        if (!Regex("""-?(\d+(\.\d*)?|\.\d+)""").matches(t)) return null
        return t.toBigDecimalOrNull()
    }

    /** "2.50" -> "2.5", "3.0" -> "3", never scientific notation. */
    fun formatNumber(n: BigDecimal): String {
        val s = n.stripTrailingZeros()
        return (if (s.scale() < 0) s.setScale(0) else s).toPlainString()
    }
}
