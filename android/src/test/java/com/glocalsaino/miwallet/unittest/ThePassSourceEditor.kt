package com.glocalsaino.miwallet.unittest

import com.glocalsaino.miwallet.passkit.PassSourceEditor
import org.assertj.core.api.Assertions.assertThat
import org.junit.Test
import java.math.BigDecimal

class ThePassSourceEditor {

    private val page = "https://www.passsource.com/pass/editor.php?hashedSerialNumber=abc%2C&templateId=1&psEditCode=x"

    // Same structure as the PassSource editor page
    private val html = """
        <h2>TEST<sub>abc,</sub></h2>
        <form method="post" action="https://www.passsource.com/pass/editor.php?hashedSerialNumber=abc%2C&amp;templateId=1&amp;psEditCode=x" enctype="multipart/form-data"><label>PUNTOS</label> <input type="text" name="psForm_0_structure_headerFields_PUNTOS_value" value="2.5" id="structure_headerFields_PUNTOS_value" /><label>NOMBRE</label> <input type="text" name="psForm_0_structure_primaryFields_NAME_value" value="Ana &amp; Co" /><div class="clear"></div><input type="submit" name="psForm_0_submit" value="Update"  /><input type="hidden" name="psForm" value="0" /></form>
    """.trimIndent()

    private val errorHtml = "<p><code>You do not have access to this pass.</code></p>"

    @Test
    fun parsesEditorForm() {
        val form = PassSourceEditor.parse(html, page)!!
        assertThat(form.actionUrl).isEqualTo(
            "https://www.passsource.com/pass/editor.php?hashedSerialNumber=abc%2C&templateId=1&psEditCode=x"
        )
        assertThat(form.fields.map { it.label }).containsExactly("PUNTOS", "NOMBRE")
        assertThat(form.fields[1].value).isEqualTo("Ana & Co")
        assertThat(form.numericFields.map { it.path }).containsExactly("structure_headerFields_PUNTOS_value")
        assertThat(form.params).contains(
            "psForm_0_submit" to "Update",
            "psForm" to "0",
            "psForm_0_structure_primaryFields_NAME_value" to "Ana & Co"
        )
    }

    @Test
    fun noFormOnErrorPage() {
        assertThat(PassSourceEditor.parse(errorHtml, page)).isNull()
        assertThat(PassSourceEditor.errorMessage(errorHtml)).isEqualTo("You do not have access to this pass.")
    }

    @Test
    fun parsesNumbers() {
        assertThat(PassSourceEditor.parseNumber("2,5")).isEqualByComparingTo("2.5")
        assertThat(PassSourceEditor.parseNumber("+3")).isEqualByComparingTo("3")
        assertThat(PassSourceEditor.parseNumber("-0.75")).isEqualByComparingTo("-0.75")
        assertThat(PassSourceEditor.parseNumber("")).isNull()
        assertThat(PassSourceEditor.parseNumber("abc")).isNull()
        assertThat(PassSourceEditor.parseNumber("1.2.3")).isNull()
    }

    @Test
    fun formatsNumbers() {
        assertThat(PassSourceEditor.formatNumber(BigDecimal("2.50"))).isEqualTo("2.5")
        assertThat(PassSourceEditor.formatNumber(BigDecimal("2.5").add(BigDecimal("2.5")))).isEqualTo("5")
        assertThat(PassSourceEditor.formatNumber(BigDecimal("100"))).isEqualTo("100")
        assertThat(PassSourceEditor.formatNumber(BigDecimal("0.1").add(BigDecimal("0.2")))).isEqualTo("0.3")
    }

    @Test
    fun buildsEditorUrl() {
        val url = PassSourceEditor.editorUrl(
            "https://www.passsource.com/pass/scan.php?hashedSerialNumber=abc,&", "abc,", "1", "x"
        )
        assertThat(url).isEqualTo(
            "https://www.passsource.com/pass/editor.php?hashedSerialNumber=abc%2C&templateId=1&psEditCode=x"
        )
    }

    @Test
    fun historyFieldIsNotOfferedAsPoints() {
        val withHistory = html.replace(
            "<div class=\"clear\">",
            "<label>MOVIMIENTOS</label><textarea name=\"psForm_0_structure_backFields_MOVIMIENTOS_value\">7</textarea><div class=\"clear\">"
        )
        val form = PassSourceEditor.parse(withHistory, page)!!
        assertThat(PassSourceEditor.historyField(form)?.path).isEqualTo("structure_backFields_MOVIMIENTOS_value")
        assertThat(form.numericFields.map { it.label }).containsExactly("PUNTOS")
        assertThat(form.params).contains("psForm_0_structure_backFields_MOVIMIENTOS_value" to "7")
    }

    @Test
    fun prependsHistoryAndKeepsTheLastLines() {
        val line = PassSourceEditor.historyLine("25/12/26 18:40", null, BigDecimal("2.5"), BigDecimal("6.5"))
        assertThat(line).isEqualTo("25/12/26 18:40  +2.5 → 6.5")
        assertThat(PassSourceEditor.historyLine("t", "PUNTOS", BigDecimal("-1"), BigDecimal("3")))
            .isEqualTo("t  PUNTOS -1 → 3")
        assertThat(PassSourceEditor.prependHistory("", line)).isEqualTo(line)
        assertThat(PassSourceEditor.prependHistory(" ", line)).isEqualTo(line)

        val old = (1..15).joinToString("\r\n") { "old $it" }
        val result = PassSourceEditor.prependHistory(old, line).split("\n")
        assertThat(result).hasSize(PassSourceEditor.HISTORY_MAX_LINES)
        assertThat(result.first()).isEqualTo(line)
        assertThat(result.last()).isEqualTo("old 9")
    }

    @Test
    fun decodesPassSourceEntities() {
        val area = html.replace(
            "<div class=\"clear\">",
            "<label>MOVIMIENTOS</label> <textarea name=\"psForm_0_structure_backFields_MOVIMIENTOS_value\">t  +0.5 &rarr; 6.1\nCaf&eacute; &euro; &amp;rarr; &unknown;</textarea><div class=\"clear\">"
        )
        val history = PassSourceEditor.historyField(PassSourceEditor.parse(area, page)!!)!!
        assertThat(history.value).isEqualTo("t  +0.5 → 6.1\nCafé € &rarr; &unknown;")
    }

    @Test
    fun customerFieldIsNotOfferedAsPoints() {
        val withCustomer = html.replace(
            "<div class=\"clear\">",
            "<label>CLIENTE</label> <input type=\"text\" name=\"psForm_0_structure_backFields_CLIENTE_value\" value=\"125\" /><div class=\"clear\">"
        )
        val form = PassSourceEditor.parse(withCustomer, page)!!
        assertThat(PassSourceEditor.customerField(form)?.value).isEqualTo("125")
        assertThat(form.numericFields.map { it.label }).containsExactly("PUNTOS")
    }

    private fun failureOf(url: String, client: okhttp3.OkHttpClient): Throwable =
        runCatching { client.newCall(okhttp3.Request.Builder().url(url).build()).execute() }
            .exceptionOrNull()!!

    @Test
    fun aServerThatNeverAnswersIsUnreachable() {
        // Non-routable address: the connection attempt just hangs, like a blocked IP
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(1, java.util.concurrent.TimeUnit.SECONDS).build()
        assertThat(PassSourceEditor.isServerUnreachable(failureOf("http://10.255.255.1/", client))).isTrue
    }

    @Test
    fun aSlowServerIsNotUnreachable() {
        java.net.ServerSocket(0).use { server ->
            // Accepts the connection but never answers
            val client = okhttp3.OkHttpClient.Builder()
                .readTimeout(1, java.util.concurrent.TimeUnit.SECONDS).build()
            val e = failureOf("http://127.0.0.1:${server.localPort}/", client)
            assertThat(e).isInstanceOf(java.net.SocketTimeoutException::class.java)
            assertThat(PassSourceEditor.isServerUnreachable(e)).isFalse
        }
    }

    @Test
    fun aRefusedConnectionIsUnreachable() {
        val port = java.net.ServerSocket(0).use { it.localPort } // closed: nothing listens there
        val e = failureOf("http://127.0.0.1:$port/", okhttp3.OkHttpClient())
        assertThat(PassSourceEditor.isServerUnreachable(e)).isTrue
    }
}
