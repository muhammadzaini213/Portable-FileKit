package id.filekit.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import id.filekit.app.R
import id.filekit.app.core.codes.Codes
import id.filekit.app.core.codes.Content
import id.filekit.app.core.codes.Found

/**
 * What was found in a picture or by the camera: each code's content in full first, then what fits
 * it. Nothing is ever opened by itself; a link shows its whole address before it opens.
 */
object CodeResults {

    fun label(activity: Activity, format: String): String = when (format) {
        "qr" -> activity.getString(R.string.code_qr)
        else -> mapOf(
            "ean13" to "EAN-13", "ean8" to "EAN-8", "upca" to "UPC-A", "upce" to "UPC-E", "code128" to "Code 128",
            "code39" to "Code 39", "code93" to "Code 93", "itf" to "ITF", "codabar" to "Codabar",
            "datamatrix" to "Data Matrix", "pdf417" to "PDF417", "aztec" to "Aztec",
        )[format] ?: format
    }

    fun show(activity: Activity, found: List<Found>, onClose: () -> Unit = {}) {
        if (found.isEmpty()) {
            Toast.makeText(activity, R.string.codes_none, Toast.LENGTH_LONG).show()
            return onClose()
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(16), activity.dp(4), activity.dp(16), activity.dp(8))
        }
        found.forEach { body.addView(card(activity, it)) }
        AlertDialog.Builder(activity)
            .setTitle(activity.resources.getQuantityString(R.plurals.codes_found, found.size, found.size))
            .setView(ScrollView(activity).apply { addView(body) })
            .setPositiveButton(R.string.codes_done, null)
            .setOnDismissListener { onClose() }
            .show()
    }

    private fun card(activity: Activity, found: Found): View = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = activity.cardBackground(activity.color(R.color.panel2))
        setPadding(activity.dp(14), activity.dp(12), activity.dp(14), activity.dp(12))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = activity.dp(8) }
        addView(TextView(activity).apply {
            text = label(activity, found.format)
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(activity.color(R.color.accent_text))
        })
        val content = Codes.classify(found.text)
        addView(TextView(activity).apply {
            text = when (content) {
                is Content.Wifi -> activity.getString(R.string.codes_wifi_line, content.ssid,
                    if (content.security == "nopass") activity.getString(R.string.codes_wifi_open) else content.security,
                    content.password.ifEmpty { "–" })
                is Content.Contact -> (listOf(content.name, content.org) + content.phones + content.emails).filter { it.isNotBlank() }.joinToString("\n")
                is Content.Email -> listOf(content.to, content.subject, content.body).filter { it.isNotBlank() }.joinToString("\n")
                else -> found.text
            }
            textSize = 15f
            setTextIsSelectable(true)
            setTextColor(activity.color(R.color.text))
            setPadding(0, activity.dp(4), 0, activity.dp(8))
        })
        val buttons = mutableListOf<Pair<Int, () -> Unit>>()
        when (content) {
            is Content.Link -> buttons += R.string.codes_open_link to { openLink(activity, content.url) }
            is Content.Wifi -> {
                buttons += R.string.codes_join_wifi to { joinWifi(activity, content) }
                if (content.password.isNotEmpty()) buttons += R.string.codes_copy_password to { copy(activity, content.password) }
            }
            is Content.Contact -> buttons += R.string.codes_add_contact to { addContact(activity, content) }
            is Content.Email -> buttons += R.string.codes_write_email to {
                start(activity, Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:" + Uri.encode(content.to, "@")))
                    .putExtra(Intent.EXTRA_SUBJECT, content.subject).putExtra(Intent.EXTRA_TEXT, content.body))
            }
            is Content.Phone -> buttons += R.string.codes_call to { start(activity, Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(content.number, "+")))) }
            is Content.Text -> Unit
        }
        buttons += R.string.codes_copy to { copy(activity, found.text) }
        buttons += R.string.share to {
            start(activity, Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, found.text), null))
        }
        // Two rows of at most three, so long words in Indonesian still fit.
        buttons.chunked(3).forEach { part ->
            val line = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            part.forEach { (label, action) -> line.addView(small(activity, activity.getString(label), action)) }
            addView(line)
        }
    }

    private fun small(activity: Activity, label: String, onClick: () -> Unit) = Button(activity).apply {
        text = label
        isAllCaps = false
        textSize = 13f
        stateListAnimator = null
        setTextColor(activity.color(R.color.accent_text))
        background = null
        minWidth = 0
        setPadding(activity.dp(6), 0, activity.dp(10), 0)
        setOnClickListener { onClick() }
    }

    fun copy(activity: Activity, text: String) {
        (activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("FileKit", text))
        Toast.makeText(activity, R.string.codes_copied, Toast.LENGTH_SHORT).show()
    }

    private fun start(activity: Activity, intent: Intent) {
        try {
            activity.startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(activity, R.string.codes_no_app, Toast.LENGTH_LONG).show()
        } catch (e: SecurityException) {
            Toast.makeText(activity, R.string.codes_no_app, Toast.LENGTH_LONG).show()
        }
    }

    private fun openLink(activity: Activity, url: String) {
        AlertDialog.Builder(activity)
            .setTitle(R.string.codes_open_link_title)
            .setMessage(url)
            .setPositiveButton(R.string.codes_open_link) { _, _ -> start(activity, Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun joinWifi(activity: Activity, wifi: Content.Wifi) {
        if (Build.VERSION.SDK_INT >= 30) {
            val suggestion = android.net.wifi.WifiNetworkSuggestion.Builder().setSsid(wifi.ssid).apply {
                when (wifi.security.uppercase()) {
                    "WPA", "WPA2" -> setWpa2Passphrase(wifi.password)
                    "SAE", "WPA3" -> setWpa3Passphrase(wifi.password)
                }
                if (wifi.hidden) setIsHiddenSsid(true)
            }
            val built = runCatching { suggestion.build() }.getOrNull()
            if (built != null) {
                return start(activity, Intent(Settings.ACTION_WIFI_ADD_NETWORKS)
                    .putParcelableArrayListExtra(Settings.EXTRA_WIFI_NETWORK_LIST, arrayListOf(built)))
            }
        }
        // Older Android, or WEP: the password goes to the clipboard and Wi-Fi settings open.
        if (wifi.password.isNotEmpty()) copy(activity, wifi.password)
        start(activity, Intent(Settings.ACTION_WIFI_SETTINGS))
    }

    private fun addContact(activity: Activity, contact: Content.Contact) {
        val intent = Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE)
            .putExtra(ContactsContract.Intents.Insert.NAME, contact.name)
        contact.phones.firstOrNull()?.let { intent.putExtra(ContactsContract.Intents.Insert.PHONE, it) }
        contact.emails.firstOrNull()?.let { intent.putExtra(ContactsContract.Intents.Insert.EMAIL, it) }
        if (contact.org.isNotEmpty()) intent.putExtra(ContactsContract.Intents.Insert.COMPANY, contact.org)
        start(activity, intent)
    }
}
