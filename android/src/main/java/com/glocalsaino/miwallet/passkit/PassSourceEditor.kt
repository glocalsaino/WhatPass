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
        val numericFields: List<Field> get() = fields.filter { it.number != null }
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
     * Saves [newValue] in [field], keeping every other value of the form as it was,
     * then reloads the editor and returns what the server stored.
     */
    fun save(client: OkHttpClient, form: EditorForm, field: Field, newValue: String, editorUrl: String): EditorForm {
        val body = MultipartBody.Builder().setType(MultipartBody.FORM).apply {
            for ((name, value) in form.params) {
                addFormDataPart(name, if (name == field.name) newValue else value)
            }
        }.build()
        val response = client.newCall(Request.Builder().url(form.actionUrl).post(body).build()).execute()
        val html = response.body?.string().orEmpty()
        if (!response.isSuccessful) throw EditorException(errorMessage(html) ?: "HTTP ${response.code}")
        return load(client, editorUrl)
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
                        params += name to decodeEntities(g[4])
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

    internal fun decodeEntities(s: String): String =
        s.replace(Regex("&(#x[0-9a-fA-F]+|#\\d+|amp|lt|gt|quot|apos|nbsp);")) { m ->
            when (val e = m.groupValues[1]) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> " "
                else -> {
                    val code = if (e.startsWith("#x")) e.substring(2).toIntOrNull(16) else e.substring(1).toIntOrNull()
                    code?.let { String(Character.toChars(it)) } ?: m.value
                }
            }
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
