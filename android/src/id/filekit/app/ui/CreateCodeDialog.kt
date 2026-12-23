package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import id.filekit.app.R
import id.filekit.app.core.codes.CodeFile
import id.filekit.app.core.codes.CodeFormat
import id.filekit.app.core.codes.CodeProblem
import id.filekit.app.core.codes.CodeStyle
import id.filekit.app.core.codes.Codes
import id.filekit.app.core.codes.Ecc

/**
 * Create QR codes and barcodes (spec/CODES.md): what goes in, the look, and the file. One code,
 * or many from a list. [onCreate] gets (name, content) pairs and the style.
 */
class CreateCodeDialog(
    private val activity: Activity,
    private val onCreate: (codes: List<Pair<String, String>>, style: CodeStyle) -> Unit,
) {
    private enum class Kind(val label: Int) {
        TEXT(R.string.codes_type_text), LINK(R.string.codes_type_link), WIFI(R.string.codes_type_wifi),
        CONTACT(R.string.codes_type_contact), EMAIL(R.string.codes_type_email), PHONE(R.string.codes_type_phone),
    }

    private val darks = listOf(0xFF000000, 0xFF1B3A6B, 0xFF1E5631, 0xFF7A1F1F, 0xFFFED001).map { it.toInt() }
    private val lights = listOf(0xFFFFFFFF, 0xFFFFF6C2, 0xFFECECEA, 0xFF000000).map { it.toInt() }
    private val sizes = listOf(300, 600, 1200, 2400)

    fun show() {
        var format = CodeFormat.QR
        var kind = Kind.TEXT
        var ecc = Ecc.M
        var size = 600
        var dark = darks[0]
        var light = lights[0]
        var file = CodeFile.PNG
        var security = "WPA"

        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(4), activity.dp(20), activity.dp(8))
        }
        val preview = ImageView(activity).apply { adjustViewBounds = true }
        val problem = TextView(activity).apply {
            textSize = 13f
            setTextColor(activity.color(R.color.error))
            visibility = View.GONE
        }
        val contrast = TextView(activity).apply {
            text = activity.getString(R.string.codes_low_contrast)
            textSize = 13f
            setTextColor(activity.color(R.color.error))
            visibility = View.GONE
        }
        lateinit var refresh: () -> Unit
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refresh()
        }
        fun field(hint: Int, type: Int = InputType.TYPE_CLASS_TEXT, lines: Int = 1) = EditText(activity).apply {
            this.hint = activity.getString(hint)
            inputType = type
            if (lines > 1) { minLines = lines; gravity = Gravity.TOP } else setSingleLine()
            setTextColor(activity.color(R.color.text))
            addTextChangedListener(watcher)
        }
        val text = field(R.string.codes_text, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, 2)
        val url = field(R.string.codes_url, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val ssid = field(R.string.codes_ssid)
        val password = field(R.string.codes_password, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        val hidden = Switch(activity).apply { this.text = activity.getString(R.string.codes_hidden); setTextColor(activity.color(R.color.text)); setOnCheckedChangeListener { _, _ -> refresh() } }
        val name = field(R.string.codes_name)
        val phone = field(R.string.codes_phone, InputType.TYPE_CLASS_PHONE)
        val email = field(R.string.codes_email_to, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val org = field(R.string.codes_org)
        val subject = field(R.string.codes_subject)
        val message = field(R.string.codes_body, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, 2)
        val number = field(R.string.codes_number)
        val list = field(R.string.codes_list_hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, 4)
        val csv = Switch(activity).apply { this.text = activity.getString(R.string.codes_csv); setTextColor(activity.color(R.color.text)); setOnCheckedChangeListener { _, _ -> refresh() } }
        val many = Switch(activity).apply { this.text = activity.getString(R.string.codes_many); setTextColor(activity.color(R.color.text)) }
        val securityChips = activity.chipGroup(listOf("WPA", "WEP", activity.getString(R.string.codes_wifi_open)), 0) {
            security = listOf("WPA", "WEP", "nopass")[it]
            refresh()
        }
        val wifiGroup = listOf(ssid, password, securityChips, hidden)
        val groups = mapOf(
            Kind.TEXT to listOf<View>(text), Kind.LINK to listOf(url), Kind.WIFI to wifiGroup,
            Kind.CONTACT to listOf(name, phone, email, org), Kind.EMAIL to listOf(email, subject, message), Kind.PHONE to listOf(phone),
        )
        val fields = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val kindChips = activity.chipGroup(Kind.entries.map { activity.getString(it.label) }, 0) { kind = Kind.entries[it]; refresh() }
        val eccLabel = activity.sectionLabel(activity.getString(R.string.codes_ecc))
        val eccChips = activity.chipGroup(listOf("L 7 %", "M 15 %", "Q 25 %", "H 30 %"), 1) { ecc = Ecc.entries[it]; refresh() }

        /** (name, content) of every code, or the problem to show. */
        fun codes(): List<Pair<String, String>> {
            if (many.isChecked) return Codes.list(list.text.toString(), csv.isChecked)
            if (format.bars) return listOf("" to number.text.toString().trim())
            val content = when (kind) {
                Kind.TEXT -> text.text.toString()
                Kind.LINK -> url.text.toString().trim().let { if (it.isEmpty()) "" else Codes.link(it) }
                Kind.WIFI -> if (ssid.text.isBlank()) "" else Codes.wifi(ssid.text.toString(), password.text.toString(), security, hidden.isChecked)
                Kind.CONTACT -> if (name.text.isBlank()) "" else Codes.contact(name.text.toString().trim(), phone.text.toString().trim(), email.text.toString().trim(), org.text.toString().trim())
                Kind.EMAIL -> if (email.text.isBlank()) "" else Codes.email(email.text.toString().trim(), subject.text.toString(), message.text.toString())
                Kind.PHONE -> if (phone.text.isBlank()) "" else Codes.phone(phone.text.toString())
            }
            val label = when (kind) {
                Kind.WIFI -> ssid.text.toString()
                Kind.CONTACT -> name.text.toString()
                else -> ""
            }
            return listOf(label.trim() to content)
        }

        fun problemText(e: CodeProblem) = when (e.code) {
            "empty" -> activity.getString(R.string.codes_problem_empty)
            "digits" -> activity.getString(R.string.codes_problem_digits)
            "length" -> activity.getString(R.string.codes_problem_length, e.detail.toInt(), e.detail.toInt() + 1)
            "check" -> activity.getString(R.string.codes_problem_check, e.detail)
            "chars" -> activity.getString(R.string.codes_problem_chars, e.detail)
            else -> activity.getString(R.string.codes_problem_too_long)
        }

        /** The first problem in the codes, with its line when there are many. */
        fun check(all: List<Pair<String, String>>): String? {
            if (all.isEmpty()) return activity.getString(R.string.codes_problem_empty)
            all.forEachIndexed { i, (_, content) ->
                try { Codes.prepare(content, format) } catch (e: CodeProblem) {
                    return if (all.size > 1 || many.isChecked) activity.getString(R.string.codes_problem_line, i + 1, problemText(e)) else problemText(e)
                }
            }
            return null
        }

        refresh = {
            number.hint = activity.getString(if (format == CodeFormat.CODE128 || format == CodeFormat.CODE39) R.string.codes_text else R.string.codes_number)
            val wanted = when {
                many.isChecked -> listOf(list, csv)
                format.bars -> listOf(number)
                else -> groups.getValue(kind)
            }
            // Only when they change: a field that is taken out while somebody types loses the keyboard.
            if (wanted != List(fields.childCount, fields::getChildAt)) {
                fields.removeAllViews()
                wanted.forEach(fields::addView)
            }
            kindChips.visibility = if (format.bars || many.isChecked) View.GONE else View.VISIBLE
            eccLabel.visibility = if (format.bars) View.GONE else View.VISIBLE
            eccChips.visibility = eccLabel.visibility
            contrast.visibility = if (Codes.hardToScan(dark, light)) View.VISIBLE else View.GONE
            val all = codes()
            val wrong = if (all.all { it.second.isEmpty() }) null else check(all)
            problem.text = wrong
            problem.visibility = if (wrong == null) View.GONE else View.VISIBLE
            val first = all.firstOrNull { it.second.isNotEmpty() }
            val shown = if (wrong != null || first == null) null else runCatching {
                val m = Codes.modules(first.second, format, ecc)
                val scale = Codes.scale(m, activity.dp(220))
                Bitmap.createBitmap(Codes.pixels(m, scale, dark, light), m.width * scale, m.height * scale, Bitmap.Config.ARGB_8888)
            }.getOrNull()
            preview.setImageBitmap(shown)
            preview.visibility = if (shown == null) View.GONE else View.VISIBLE
        }
        many.setOnCheckedChangeListener { _, _ -> refresh() }

        val formatLabels = listOf(activity.getString(R.string.code_qr), "EAN-13", "EAN-8", "UPC-A", "Code 128", "Code 39")
        body.addView(activity.sectionLabel(activity.getString(R.string.codes_kind)))
        body.addView(activity.chipGroup(formatLabels, 0) { format = CodeFormat.entries[it]; refresh() })
        body.addView(activity.sectionLabel(activity.getString(R.string.codes_content)))
        body.addView(kindChips)
        body.addView(fields)
        body.addView(many)
        body.addView(problem)
        body.addView(preview, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = activity.dp(8)
        })
        body.addView(eccLabel)
        body.addView(eccChips)
        body.addView(activity.sectionLabel(activity.getString(R.string.codes_size)))
        body.addView(activity.chipGroup(sizes.map { "$it px" }, 1) { size = sizes[it] })
        body.addView(activity.sectionLabel(activity.getString(R.string.codes_dark)))
        body.addView(activity.chipGroup(listOf(R.string.colour_black, R.string.colour_navy, R.string.colour_green, R.string.colour_maroon, R.string.colour_gold).map(activity::getString), 0) { dark = darks[it]; refresh() })
        body.addView(activity.sectionLabel(activity.getString(R.string.codes_light)))
        body.addView(activity.chipGroup(listOf(R.string.colour_white, R.string.colour_cream, R.string.colour_grey, R.string.colour_black).map(activity::getString), 0) { light = lights[it]; refresh() })
        body.addView(contrast)
        body.addView(activity.sectionLabel(activity.getString(R.string.codes_save_as)))
        body.addView(activity.chipGroup(listOf("PNG", "SVG", "PDF"), 0) { file = CodeFile.entries[it] })
        refresh()

        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.tool_create_code)
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton(R.string.codes_create, null)
            .setNegativeButton(android.R.string.cancel, null)
            .show()
        // Stays open while something is wrong.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val all = codes().filter { many.isChecked.not() || it.second.isNotEmpty() }
            val wrong = check(all)
            if (wrong != null) {
                problem.text = wrong
                problem.visibility = View.VISIBLE
                return@setOnClickListener
            }
            dialog.dismiss()
            onCreate(all, CodeStyle(format, ecc, size, dark, light, file))
        }
    }
}
