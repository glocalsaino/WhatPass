package com.glocalsaino.miwallet.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Camera
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.glocalsaino.miwallet.R
import com.glocalsaino.miwallet.passkit.PassSourceEditor
import com.glocalsaino.miwallet.passkit.PointsMovementWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import java.net.SocketTimeoutException
import org.json.JSONObject
import java.util.concurrent.TimeUnit

@Suppress("DEPRECATION")
class PassReaderActivity : AppCompatActivity(), SurfaceHolder.Callback {

    companion object {
        private const val TAG = "PassReaderActivity"
        // Código de operador persistente durante la vida del proceso
        var sessionEditCode: String? = null
    }

    private var camera: Camera? = null
    private lateinit var surfaceView: SurfaceView
    private lateinit var resultOverlay: FrameLayout
    private lateinit var loadingOverlay: FrameLayout
    private lateinit var resultIcon: TextView
    private lateinit var resultText: TextView
    private val reader = MultiFormatReader().apply {
        setHints(mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true
        ))
    }
    private val handler = Handler(Looper.getMainLooper())
    private var scanning = false
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    private val requestCameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) checkEditCodeAndStart() else {
            Toast.makeText(this, getString(R.string.pass_reader_no_camera), Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_pass_reader)
        EdgeToEdge.padForSystemBars(findViewById<android.view.ViewGroup>(android.R.id.content).getChildAt(0))

        surfaceView = findViewById(R.id.scanner_surface)
        resultOverlay = findViewById(R.id.result_overlay)
        loadingOverlay = findViewById(R.id.loading_overlay)
        resultIcon = findViewById(R.id.result_icon)
        resultText = findViewById(R.id.result_text)

        surfaceView.holder.addCallback(this)

        findViewById<Button>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<Button>(R.id.btn_change_code).setOnClickListener { promptForEditCode(force = true) }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
            checkEditCodeAndStart()
        } else {
            requestCameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun checkEditCodeAndStart() {
        if (sessionEditCode == null) {
            promptForEditCode(force = false)
        } else {
            startCamera()
        }
    }

    private fun promptForEditCode(force: Boolean) {
        val input = android.widget.EditText(this).apply {
            hint = getString(R.string.pass_reader_edit_code_hint)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            setPadding(48, 24, 48, 24)
            if (!force) setText(sessionEditCode ?: "")
        }

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.pass_reader_edit_code_title))
            .setMessage(getString(R.string.pass_reader_edit_code_message))
            .setView(input)
            .setCancelable(!force || sessionEditCode == null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val code = input.text.toString().trim()
                if (code.isEmpty() && !force) {
                    sessionEditCode = null
                } else if (code.isNotEmpty()) {
                    sessionEditCode = code
                }
                startCamera()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                startCamera()
            }
            .show()
    }

    private fun startCamera() {
        try {
            camera = Camera.open()
            camera?.setDisplayOrientation(computeDisplayOrientation())
            camera?.parameters = camera?.parameters?.apply {
                val best = chooseBestPreviewSize(this)
                setPreviewSize(best.width, best.height)
                if (supportedFocusModes?.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE) == true) {
                    focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE
                } else if (supportedFocusModes?.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO) == true) {
                    focusMode = Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO
                }
            }
            camera?.setPreviewDisplay(surfaceView.holder)
            camera?.startPreview()
            scanning = true
            scheduleNextFrame()
        } catch (e: Exception) {
            Log.e(TAG, "Camera error", e)
        }
    }

    private fun chooseBestPreviewSize(params: Camera.Parameters): Camera.Size {
        val sizes = params.supportedPreviewSizes ?: return params.previewSize
        // Smallest size with at least 480×320 — enough for ZXing, faster to decode
        return sizes
            .filter { it.width >= 480 && it.height >= 320 }
            .minByOrNull { it.width * it.height }
            ?: sizes.maxByOrNull { it.width * it.height }
            ?: params.previewSize
    }

    private fun computeDisplayOrientation(): Int {
        val info = Camera.CameraInfo()
        Camera.getCameraInfo(0, info)
        @Suppress("DEPRECATION")
        val degrees = when (windowManager.defaultDisplay.rotation) {
            android.view.Surface.ROTATION_0   -> 0
            android.view.Surface.ROTATION_90  -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
        return if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT)
            (360 - (info.orientation + degrees) % 360) % 360
        else
            (info.orientation - degrees + 360) % 360
    }

    private fun scheduleNextFrame() {
        if (!scanning) return
        camera?.setOneShotPreviewCallback { data, cam ->
            // The frame may arrive after onPause/onDestroy released the camera
            // (message already queued in Camera's EventHandler) -> ignore it.
            if (cam == null || cam !== camera || !scanning || data == null) return@setOneShotPreviewCallback
            val size = try {
                cam.parameters.previewSize
            } catch (e: RuntimeException) {
                Log.w(TAG, "Preview frame after camera release, ignoring", e)
                return@setOneShotPreviewCallback
            }
            decodeFrame(data, size.width, size.height)
            if (scanning) handler.postDelayed({ scheduleNextFrame() }, 50)
        }
    }

    private fun decodeFrame(data: ByteArray, width: Int, height: Int) {
        try {
            val source = PlanarYUVLuminanceSource(data, width, height, 0, 0, width, height, false)
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val result = reader.decodeWithState(bitmap)
            val url = result.text
            Log.d(TAG, "QR detected: $url")
            if (isScanUrl(url)) {
                scanning = false
                handler.post { callScanUrl(url) }
            } else {
                Log.d(TAG, "URL does not match scan pattern, ignoring")
            }
        } catch (e: NotFoundException) {
            // sin QR en este frame, normal
        } catch (e: Exception) {
            Log.e(TAG, "Decode error", e)
        } finally {
            reader.reset()
        }
    }

    private fun isScanUrl(url: String): Boolean =
        url.startsWith("http")

    private fun callScanUrl(rawUrl: String) {
        loadingOverlay.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                // Fast path: a PassSource scan URL of a card of the last template used opens the
                // pass editor directly, saving the request that only tells us the templateId.
                if (tryEditorWithLastTemplate(rawUrl)) return@launch

                // Step 1: fetch the QR URL (may return a form asking for psEditCode)
                Log.d(TAG, "Step 1: $rawUrl")
                val r1 = httpClient.newCall(Request.Builder().url(rawUrl).build()).execute()
                val html1 = r1.body?.string() ?: ""
                Log.d(TAG, "Step 1 response (200 chars): ${html1.take(200)}")

                if (!html1.contains("psEditCode", ignoreCase = true)) {
                    val contentType = r1.headers["Content-Type"] ?: ""

                    // PassSource JSON trigger response: scan was recorded server-side, extract
                    // psDisplayURL from the trigger array and open it in the browser.
                    if (contentType.contains("application/json", ignoreCase = true)) {
                        val displayUrl = parsePassSourceDisplayUrl(html1)
                        withContext(Dispatchers.Main) {
                            if (displayUrl != null) {
                                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(displayUrl))) }
                                catch (_: Exception) {}
                            }
                            showResult(getString(R.string.pass_reader_ok), true)
                        }
                        return@launch
                    }

                    // The server redirected to an HTML display URL (e.g. a YouTube video):
                    // the scan was processed and PassSource followed up with a redirect to the
                    // content URL. Open that final URL in the browser and show success.
                    if (html1.contains("<html", ignoreCase = true) && r1.priorResponse != null) {
                        val finalUrl = r1.request.url.toString()
                        withContext(Dispatchers.Main) {
                            try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(finalUrl))) }
                            catch (_: Exception) {}
                            showResult(getString(R.string.pass_reader_ok), true)
                        }
                        return@launch
                    }

                    // pkpass or plain HTML with no redirect — this is a pass download link,
                    // not a validation endpoint the scanner is meant to handle.
                    if (contentType.contains("pkpass", ignoreCase = true) ||
                        html1.contains("<html", ignoreCase = true)
                    ) {
                        withContext(Dispatchers.Main) {
                            showResult(getString(R.string.pass_reader_is_download_url), false)
                        }
                        return@launch
                    }

                    // No form — the server returned a direct result
                    val msg = stripHtml(html1).ifEmpty {
                        if (r1.isSuccessful) getString(R.string.pass_reader_ok)
                        else getString(R.string.pass_reader_error)
                    }
                    withContext(Dispatchers.Main) { showResult(msg, r1.isSuccessful) }
                    return@launch
                }

                // Step 2: build the action URL using hidden form fields + session code
                val baseUri = android.net.Uri.parse(rawUrl)
                val actionBuilder = android.net.Uri.Builder()
                    .scheme(baseUri.scheme)
                    .authority(baseUri.authority)
                    .path(baseUri.path)

                val hashedSerial = extractInputValue(html1, "hashedSerialNumber")
                    ?: baseUri.getQueryParameter("hashedSerialNumber")
                if (!hashedSerial.isNullOrEmpty())
                    actionBuilder.appendQueryParameter("hashedSerialNumber", hashedSerial)

                val templateId = extractInputValue(html1, "templateId")
                if (!templateId.isNullOrEmpty())
                    actionBuilder.appendQueryParameter("templateId", templateId)

                actionBuilder.appendQueryParameter("psEditCode", sessionEditCode.orEmpty())

                val actionUrl = actionBuilder.build().toString()

                // With an edit code, try the PassSource pass editor first: if the template shows
                // a numeric field (e.g. points) in the editor, the operator chooses how much to add
                // or subtract, and the template's scan action is not run.
                val code = sessionEditCode
                if (!code.isNullOrEmpty() && !hashedSerial.isNullOrEmpty()) {
                    val editorUrl = PassSourceEditor.editorUrl(rawUrl, hashedSerial, templateId, code)
                    val session = EditorSession(editorUrl, baseUri.host.orEmpty(), hashedSerial, templateId, code)
                    val form = try {
                        PassSourceEditor.load(httpClient, editorUrl)
                    } catch (e: PassSourceEditor.EditorException) {
                        Log.d(TAG, "Pass editor not available: ${e.message}")
                        null
                    }
                    if (form != null && form.numericFields.isNotEmpty()) {
                        if (!templateId.isNullOrEmpty()) rememberTemplate(session.host, templateId)
                        withContext(Dispatchers.Main) { showPointsDialog(form, session) }
                        return@launch
                    }
                }

                submitScan(actionUrl)

            } catch (e: Exception) {
                val message = when {
                    // No connection at all (server down or its IP blocked by the operator)
                    isServerUnreachable(e) -> R.string.pass_reader_server_unreachable
                    // Connected, but the server was too slow to answer. This is characteristic
                    // of a pass-download URL generating/streaming a .pkpass file rather than a
                    // quick validation endpoint — direct the user to the correct scanner.
                    e is SocketTimeoutException -> R.string.pass_reader_is_download_url
                    else -> R.string.pass_reader_network_error
                }
                Log.w(TAG, "Scan request failed: $rawUrl", e)
                withContext(Dispatchers.Main) { showResult(getString(message), false) }
            }
        }
    }

    private fun isServerUnreachable(e: Throwable) = PassSourceEditor.isServerUnreachable(e)

    // ── Last PassSource template (fast path) ──────────────────────────────────

    private fun templatePrefs() = getSharedPreferences("pass_reader", MODE_PRIVATE)

    private fun rememberTemplate(host: String, templateId: String) {
        templatePrefs().edit().putString("last_template_$host", templateId).apply()
    }

    /**
     * Opens the points dialog straight from the pass editor with the last template used on this
     * host. Returns false (nothing shown) when it does not apply, so the normal scan runs.
     * Network errors are thrown: the normal scan would fail the same way.
     */
    private suspend fun tryEditorWithLastTemplate(rawUrl: String): Boolean {
        val code = sessionEditCode
        if (code.isNullOrEmpty()) return false
        val uri = Uri.parse(rawUrl)
        val host = uri.host ?: return false
        if (uri.path?.endsWith("/pass/scan.php") != true) return false
        val hashedSerial = uri.getQueryParameter("hashedSerialNumber")
        if (hashedSerial.isNullOrEmpty()) return false
        val templateId = templatePrefs().getString("last_template_$host", null) ?: return false

        val editorUrl = PassSourceEditor.editorUrl(rawUrl, hashedSerial, templateId, code)
        val form = try {
            PassSourceEditor.load(httpClient, editorUrl)
        } catch (e: PassSourceEditor.EditorException) {
            Log.d(TAG, "Last template $templateId does not open this card: ${e.message}")
            return false
        }
        if (form.numericFields.isEmpty()) return false
        val session = EditorSession(editorUrl, host, hashedSerial, templateId, code)
        withContext(Dispatchers.Main) { showPointsDialog(form, session) }
        return true
    }

    /** Step 3 of the template scan: submit the edit code; the server runs the template's scan actions. */
    private suspend fun submitScan(actionUrl: String) {
        Log.d(TAG, "Step 2: $actionUrl")
        val r2 = httpClient.newCall(Request.Builder().url(actionUrl).build()).execute()
        val html2 = r2.body?.string() ?: ""
        // If the response still contains a psEditCode form, the code was wrong/missing
        val codeRejected = html2.contains("psEditCode", ignoreCase = true)
        val success = r2.isSuccessful && !codeRejected
        val msg = stripHtml(html2).ifEmpty {
            if (success) getString(R.string.pass_reader_ok) else getString(R.string.pass_reader_error)
        }
        withContext(Dispatchers.Main) { showResult(msg, success) }
    }

    // ── Custom amount (PassSource pass editor) ──────────────────────────────

    /** Where and with which code the PassSource pass editor of the scanned card is opened. */
    private class EditorSession(
        val editorUrl: String,
        val host: String,
        val hashedSerialNumber: String,
        val templateId: String?,
        val editCode: String
    )

    private fun showPointsDialog(form: PassSourceEditor.EditorForm, session: EditorSession) {
        loadingOverlay.visibility = View.GONE
        val fields = form.numericFields
        val pad = (16 * resources.displayMetrics.density).toInt()

        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad * 3 / 2, pad, pad * 3 / 2, 0)
        }

        val fieldSpinner = android.widget.Spinner(this).apply {
            adapter = android.widget.ArrayAdapter(
                this@PassReaderActivity,
                android.R.layout.simple_spinner_dropdown_item,
                fields.map { it.label }
            )
        }
        if (fields.size > 1) layout.addView(fieldSpinner)

        // Customer name kept on the card (CLIENTE field): filled in once, shown on every scan
        val customerField = PassSourceEditor.customerField(form)
        val customerInput = customerField?.let { f ->
            layout.addView(TextView(this).apply {
                text = f.label
                textSize = 14f
            })
            android.widget.EditText(this).apply {
                setText(f.value.trim())
                hint = getString(R.string.pass_reader_points_customer_hint)
                textSize = 18f
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
                setSingleLine()
            }.also { layout.addView(it) }
        }

        val currentView = TextView(this).apply {
            textSize = 16f
            setPadding(0, pad / 2, 0, 0)
        }
        layout.addView(currentView)

        val signGroup = android.widget.RadioGroup(this).apply {
            orientation = android.widget.RadioGroup.HORIZONTAL
            setPadding(0, pad / 2, 0, 0)
        }
        val addButton = android.widget.RadioButton(this).apply {
            id = View.generateViewId()
            text = getString(R.string.pass_reader_points_add)
            textSize = 18f
        }
        val subtractButton = android.widget.RadioButton(this).apply {
            id = View.generateViewId()
            text = getString(R.string.pass_reader_points_subtract)
            textSize = 18f
            setPadding(paddingLeft, paddingTop, paddingRight + pad, paddingBottom)
        }
        signGroup.addView(addButton)
        signGroup.addView(subtractButton)
        signGroup.check(addButton.id)
        layout.addView(signGroup)

        val amountInput = android.widget.EditText(this).apply {
            hint = getString(R.string.pass_reader_points_amount_hint)
            textSize = 24f
            // Accept both "," and "." as decimal separator, with a numeric keyboard
            keyListener = android.text.method.DigitsKeyListener.getInstance("0123456789.,")
            setRawInputType(android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL)
        }
        layout.addView(amountInput)

        val previewView = TextView(this).apply {
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, pad / 2, 0, 0)
        }
        layout.addView(previewView)

        fun selectedField() = fields[fieldSpinner.selectedItemPosition.coerceIn(0, fields.lastIndex)]
        fun delta(): java.math.BigDecimal? {
            val amount = PassSourceEditor.parseNumber(amountInput.text.toString()) ?: return null
            if (amount.signum() == 0) return null
            return if (signGroup.checkedRadioButtonId == subtractButton.id) amount.abs().negate() else amount.abs()
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(selectedField().label)
            .setView(layout)
            .setPositiveButton(R.string.pass_reader_points_apply, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> resumeScanning() }
            .setOnCancelListener { resumeScanning() }
            .create()

        val normalColor = previewView.currentTextColor
        val errorColor = Color.rgb(200, 30, 30)

        fun refresh() {
            val field = selectedField()
            val current = field.number ?: java.math.BigDecimal.ZERO
            dialog.setTitle(field.label)
            currentView.text = getString(R.string.pass_reader_points_current, field.value.trim())

            // The balance can never go below zero: with no points, only adding is possible
            val canSubtract = current.signum() > 0
            subtractButton.isEnabled = canSubtract
            if (!canSubtract && signGroup.checkedRadioButtonId == subtractButton.id) signGroup.check(addButton.id)

            val d = delta()
            val result = d?.let { current + it }
            val insufficient = result != null && result.signum() < 0
            previewView.setTextColor(if (insufficient || !canSubtract) errorColor else normalColor)
            previewView.text = when {
                insufficient -> getString(R.string.pass_reader_points_insufficient, PassSourceEditor.formatNumber(current))
                result != null -> getString(R.string.pass_reader_points_new, PassSourceEditor.formatNumber(result))
                !canSubtract -> getString(R.string.pass_reader_points_no_balance)
                else -> ""
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = d != null && !insufficient
        }

        amountInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) = refresh()
        })
        signGroup.setOnCheckedChangeListener { _, _ -> refresh() }
        fieldSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) = refresh()
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

        dialog.setOnShowListener {
            refresh()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val d = delta() ?: return@setOnClickListener
                dialog.dismiss()
                applyAmount(
                    session, selectedField(), d, multipleFields = fields.size > 1,
                    customerName = customerInput?.text?.toString()?.trim()
                )
            }
            if (customerInput != null && customerInput.text.isBlank()) customerInput.requestFocus()
            else amountInput.requestFocus()
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
        dialog.show()
    }

    private fun applyAmount(
        session: EditorSession,
        field: PassSourceEditor.Field,
        delta: java.math.BigDecimal,
        multipleFields: Boolean,
        customerName: String?
    ) {
        loadingOverlay.visibility = View.VISIBLE
        lifecycleScope.launch(Dispatchers.IO) {
            // Reload right before writing so a change made meanwhile is not overwritten.
            // If this fails nothing has been sent yet: nothing changed on the card.
            val fresh = try {
                PassSourceEditor.load(httpClient, session.editorUrl)
            } catch (e: PassSourceEditor.EditorException) {
                Log.w(TAG, "Pass editor error", e)
                showResultOnMain(e.message ?: getString(R.string.pass_reader_error), false)
                return@launch
            } catch (e: Exception) {
                Log.w(TAG, "Pass editor not reachable", e)
                showResultOnMain(networkMessage(e), false)
                return@launch
            }

            val freshField = fresh.fields.firstOrNull { it.name == field.name }
            if (freshField == null) {
                showResultOnMain(getString(R.string.pass_reader_error), false)
                return@launch
            }
            val current = freshField.number ?: java.math.BigDecimal.ZERO
            val target = current + delta
            // Checked again on the fresh value: another operator may have changed it meanwhile
            if (target.signum() < 0) {
                showResultOnMain(
                    getString(R.string.pass_reader_points_insufficient, PassSourceEditor.formatNumber(current)),
                    false
                )
                return@launch
            }

            // Points, the movement line and the customer name go in the same save
            val changes = mutableMapOf(freshField.name to PassSourceEditor.formatNumber(target))
            PassSourceEditor.historyField(fresh)?.let { history ->
                val line = PassSourceEditor.historyLine(
                    historyTime(), if (multipleFields) freshField.label else null, delta, target
                )
                changes[history.name] = PassSourceEditor.prependHistory(history.value, line)
            }
            // The field cannot be left empty on PassSource: a blank name keeps what is there
            PassSourceEditor.customerField(fresh)?.let { customer ->
                if (!customerName.isNullOrBlank() && customerName != customer.value.trim())
                    changes[customer.name] = customerName
            }

            val stored: java.math.BigDecimal? = try {
                val saved = PassSourceEditor.save(httpClient, fresh, changes, session.editorUrl)
                saved.fields.firstOrNull { it.name == field.name }?.number
            } catch (e: PassSourceEditor.EditorException) {
                Log.w(TAG, "Pass editor refused the save", e)
                showResultOnMain(e.message ?: getString(R.string.pass_reader_points_not_saved), false)
                return@launch
            } catch (e: Exception) {
                // The request may or may not have reached PassSource: find out before saying anything
                Log.w(TAG, "Save interrupted, checking whether it was applied", e)
                when (val applied = checkApplied(session, field.name, current, target)) {
                    null -> {
                        showResultOnMain(getString(R.string.pass_reader_points_unconfirmed), false)
                        return@launch
                    }
                    false -> {
                        showResultOnMain(getString(R.string.pass_reader_points_not_applied), false)
                        return@launch
                    }
                    true -> target
                }
            }

            if (stored == null || stored.compareTo(target) != 0) {
                showResultOnMain(getString(R.string.pass_reader_points_not_saved), false)
                return@launch
            }

            recordMovement(session, freshField, current, delta)
            val sign = if (delta.signum() > 0) "+" else ""
            showResultOnMain(
                getString(
                    R.string.pass_reader_points_result,
                    field.label,
                    PassSourceEditor.formatNumber(current),
                    PassSourceEditor.formatNumber(target),
                    sign + PassSourceEditor.formatNumber(delta)
                ),
                true
            )
        }
    }

    /**
     * After an interrupted save, reads the card a few times: true if it holds [target]
     * (the save went through), false if it still holds [before], null if it cannot be known.
     */
    private suspend fun checkApplied(
        session: EditorSession,
        fieldName: String,
        before: java.math.BigDecimal,
        target: java.math.BigDecimal
    ): Boolean? {
        repeat(3) { attempt ->
            if (attempt > 0) kotlinx.coroutines.delay(2000)
            try {
                val value = PassSourceEditor.load(httpClient, session.editorUrl)
                    .fields.firstOrNull { it.name == fieldName }?.number ?: return null
                return when {
                    value.compareTo(target) == 0 -> true
                    value.compareTo(before) == 0 -> false
                    else -> null // changed by someone else meanwhile
                }
            } catch (e: Exception) {
                Log.w(TAG, "Check after interrupted save failed (attempt ${attempt + 1})", e)
            }
        }
        return null
    }

    private fun networkMessage(e: Throwable): String =
        getString(if (isServerUnreachable(e)) R.string.pass_reader_server_unreachable else R.string.pass_reader_network_error)

    private suspend fun showResultOnMain(message: String, success: Boolean) =
        withContext(Dispatchers.Main) { showResult(message, success) }

    /** Sends the movement to the Firebase history (in the background, retried if offline). */
    private fun recordMovement(
        session: EditorSession,
        field: PassSourceEditor.Field,
        before: java.math.BigDecimal,
        delta: java.math.BigDecimal
    ) {
        if (session.templateId.isNullOrEmpty()) return
        PointsMovementWorker.enqueue(
            applicationContext, session.host, session.hashedSerialNumber, session.templateId,
            session.editCode, field,
            PassSourceEditor.formatNumber(before), PassSourceEditor.formatNumber(delta),
            PassSourceEditor.formatNumber(before + delta)
        )
    }

    private fun historyTime(): String =
        java.text.SimpleDateFormat("dd/MM/yy HH:mm", java.util.Locale.getDefault()).format(java.util.Date())

    private fun resumeScanning() {
        loadingOverlay.visibility = View.GONE
        if (camera == null) return
        scanning = true
        scheduleNextFrame()
    }

    private fun extractInputValue(html: String, name: String): String? {
        val n = Regex.escape(name)
        Regex("""<input\b[^>]*\bname=["']$n["'][^>]*\bvalue=["']([^"']*)["']""", RegexOption.IGNORE_CASE)
            .find(html)?.let { return it.groupValues[1] }
        return Regex("""<input\b[^>]*\bvalue=["']([^"']*)["'][^>]*\bname=["']$n["']""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.get(1)
    }

    private fun parsePassSourceDisplayUrl(json: String): String? {
        if (json.isBlank()) return null
        return try {
            val triggers: List<JSONObject> = when {
                json.trimStart().startsWith("[") -> {
                    val arr = JSONArray(json)
                    (0 until arr.length()).map { arr.getJSONObject(it) }
                }
                json.trimStart().startsWith("{") -> {
                    val obj = JSONObject(json)
                    if (obj.has("triggers")) {
                        val arr = obj.getJSONArray("triggers")
                        (0 until arr.length()).map { arr.getJSONObject(it) }
                    } else listOf(obj)
                }
                else -> emptyList()
            }
            triggers.firstOrNull { t ->
                t.optString("action") == "PSActionSetValue" &&
                        t.optString("targetPath") == "psDisplayURL"
            }?.optString("value")?.takeIf { it.startsWith("http") }
        } catch (e: Exception) { null }
    }

    private fun stripHtml(html: String): String =
        html
            .replace(Regex("<title[^>]*>.*?</title>", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("<style[^>]*>.*?</style>", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("<script[^>]*>.*?</script>", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("<[^>]*>"), "")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("[>\\-<]{3,}"), "")  // decorative separators e.g. >---->--->
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun showResult(message: String, success: Boolean) {
        loadingOverlay.visibility = View.GONE
        resultIcon.text = if (success) "✓" else "✗"
        resultText.text = message
        resultOverlay.setBackgroundColor(
            if (success) Color.argb(220, 0, 150, 60) else Color.argb(220, 180, 20, 20)
        )
        resultOverlay.visibility = View.VISIBLE
        resultOverlay.setOnClickListener { dismissResult() }

        handler.postDelayed({ dismissResult() }, 5000)
    }

    private fun dismissResult() {
        handler.removeCallbacksAndMessages(null)
        resultOverlay.visibility = View.GONE
        resultOverlay.setOnClickListener(null)
        scanning = true
        scheduleNextFrame()
    }

    private fun releaseCamera() {
        val cam = camera ?: return
        camera = null
        try {
            cam.setPreviewCallback(null)
            cam.stopPreview()
        } catch (e: RuntimeException) {
            Log.w(TAG, "stopPreview failed", e)
        }
        cam.release()
    }

    override fun onDestroy() {
        scanning = false
        handler.removeCallbacksAndMessages(null)
        releaseCamera()
        super.onDestroy()
    }

    override fun onPause() {
        super.onPause()
        scanning = false
        handler.removeCallbacksAndMessages(null)
        releaseCamera()
    }

    override fun onResume() {
        super.onResume()
        if (sessionEditCode != null && resultOverlay.visibility == View.GONE) {
            startCamera()
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {
        camera?.stopPreview()
        try {
            camera?.setPreviewDisplay(holder)
            camera?.startPreview()
            scanning = true
            scheduleNextFrame()
        } catch (e: Exception) {
            Log.e(TAG, "surfaceChanged error", e)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        scanning = false
    }
}
