package id.pribadi.akun.autofill

import android.app.assist.AssistStructure
import android.os.Build
import android.text.InputType
import android.view.View
import android.view.autofill.AutofillId
import java.net.URI
import java.util.Locale

/** The parts of an on-screen text field that decide whether it is a login field. */
data class FieldInfo<T>(
    val id: T,
    val domain: String?,
    val https: Boolean,
    val focused: Boolean,
    val inputType: Int,
    val hints: List<String>,
    val htmlType: String,
    val htmlAutocomplete: String,
    val names: String
)

/** Username and password fields that sit on the same page or frame. */
data class LoginForm<T>(
    val username: T?,
    val password: T?,
    val domain: String?,
    val https: Boolean
) {
    companion object {
        private val USERNAME_HINTS = setOf("username", "emailaddress", "email", "newusername")
        private val USERNAME_NAME = Regex("user|e-?mail|login", RegexOption.IGNORE_CASE)
        private val TEXT_TYPES = setOf("", "text", "email", "tel")

        /**
         * Finds the login fields among [fields], given in screen order. Only fields from the same
         * domain as the one in use count, so an embedded frame cannot collect a password meant
         * for the page around it.
         */
        fun <T> find(fields: List<FieldInfo<T>>): LoginForm<T>? {
            val anchor = fields.firstOrNull { it.focused }
                ?: fields.firstOrNull(::isPassword)
                ?: fields.firstOrNull(::isUsername)
                ?: return null
            val same = fields.filter { it.domain == anchor.domain && it.https == anchor.https }

            val password = anchor.takeIf(::isPassword) ?: same.firstOrNull(::isPassword)
            val username = anchor.takeIf(::isUsername)
                ?: same.firstOrNull(::isUsername)
                // Many pages do not label the field, but it nearly always comes right before the password.
                ?: password?.let { p -> same.takeWhile { it !== p }.lastOrNull(::isPlainText) }
            if (password == null && username == null) return null
            // Some other field, such as a search box or a one-time code, is in use.
            if (anchor.focused && anchor !== password && anchor !== username) return null
            return LoginForm(username?.id, password?.id, anchor.domain, anchor.https)
        }

        private fun autocomplete(f: FieldInfo<*>) = f.htmlAutocomplete.lowercase(Locale.ROOT).split(' ')

        private fun isPassword(f: FieldInfo<*>): Boolean {
            if (autocomplete(f).any { it == "new-password" || it == "one-time-code" }) return false
            if (f.hints.any { it.equals("newPassword", true) || it.contains("otp", true) }) return false
            if (f.hints.any { it.equals(View.AUTOFILL_HINT_PASSWORD, true) }) return true
            if (f.htmlType.isNotEmpty()) return f.htmlType.equals("password", true)
            val variation = f.inputType and InputType.TYPE_MASK_VARIATION
            return f.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
                (variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)
        }

        private fun isPlainText(f: FieldInfo<*>): Boolean =
            !isPassword(f) &&
                f.htmlType.lowercase(Locale.ROOT) in TEXT_TYPES &&
                autocomplete(f).none { it == "one-time-code" || it == "new-password" } &&
                f.inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_DATETIME

        private fun isUsername(f: FieldInfo<*>): Boolean {
            if (!isPlainText(f)) return false
            return f.hints.any { it.lowercase(Locale.ROOT) in USERNAME_HINTS } ||
                autocomplete(f).any { it == "username" || it == "email" } ||
                f.htmlType.equals("email", true) ||
                USERNAME_NAME.containsMatchIn(f.names)
        }

        fun fromStructure(structure: AssistStructure): LoginForm<AutofillId>? {
            val out = ArrayList<FieldInfo<AutofillId>>()
            for (i in 0 until structure.windowNodeCount) {
                collect(structure.getWindowNodeAt(i).rootViewNode, null, true, out)
            }
            return find(out)
        }

        private fun collect(
            node: AssistStructure.ViewNode,
            parentDomain: String?,
            parentHttps: Boolean,
            out: MutableList<FieldInfo<AutofillId>>
        ) {
            val ownDomain = node.webDomain?.takeIf { it.isNotBlank() }
            val domain = ownDomain ?: parentDomain
            val https = when {
                ownDomain == null -> parentHttps
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> node.webScheme == "https"
                // Android 8 does not report the scheme, so the picker warns that it is unknown.
                else -> false
            }
            val id = node.autofillId
            if (id != null && node.autofillType == View.AUTOFILL_TYPE_TEXT &&
                node.visibility == View.VISIBLE && node.isEnabled
            ) {
                val attributes = node.htmlInfo?.attributes.orEmpty()
                fun attribute(name: String) =
                    attributes.firstOrNull { it.first.equals(name, true) }?.second.orEmpty()
                out.add(
                    FieldInfo(
                        id = id,
                        domain = domain,
                        https = https,
                        focused = node.isFocused,
                        inputType = node.inputType,
                        hints = node.autofillHints?.toList().orEmpty(),
                        htmlType = attribute("type"),
                        htmlAutocomplete = attribute("autocomplete"),
                        names = listOf(attribute("name"), attribute("id"), node.idEntry.orEmpty(), node.hint.orEmpty())
                            .joinToString(" ")
                    )
                )
            }
            for (i in 0 until node.childCount) collect(node.getChildAt(i), domain, https, out)
        }
    }
}

/** Decides which saved logins belong to a website. */
object SiteMatcher {
    /**
     * Browsers whose reported address is believed. Any other app could claim to show any website,
     * so its request never counts as a match and the user has to pick the record.
     */
    private val BROWSERS = setOf(
        "com.android.chrome", "com.chrome.beta", "com.chrome.dev", "com.chrome.canary",
        "org.mozilla.firefox", "org.mozilla.firefox_beta", "org.mozilla.fenix", "org.mozilla.focus",
        "com.microsoft.emmx", "com.sec.android.app.sbrowser", "com.brave.browser",
        "com.opera.browser", "com.vivaldi.browser", "com.duckduckgo.mobile.android"
    )

    fun trustedDomain(packageName: String, domain: String?, https: Boolean): String? =
        if (https && packageName in BROWSERS) domain?.let(::hostOf) else null

    /** Host name in a saved website field, which may also be a full address. Null if there is none. */
    fun hostOf(saved: String): String? {
        val text = saved.trim()
        if (text.isEmpty()) return null
        val host = try {
            URI(if ("://" in text) text else "https://$text").host
        } catch (_: Exception) {
            null
        }
        return host?.lowercase(Locale.ROOT)?.removePrefix("www.")?.trimEnd('.')?.takeIf { '.' in it }
    }

    /** True for the saved host itself and its subdomains. */
    fun matches(savedDomain: String, pageHost: String): Boolean {
        val saved = hostOf(savedDomain) ?: return false
        return pageHost == saved || pageHost.endsWith(".$saved")
    }
}
