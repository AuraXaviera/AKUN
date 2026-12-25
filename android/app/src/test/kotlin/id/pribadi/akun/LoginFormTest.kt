package id.pribadi.akun

import android.text.InputType
import id.pribadi.akun.autofill.FieldInfo
import id.pribadi.akun.autofill.LoginForm
import id.pribadi.akun.autofill.SiteMatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoginFormTest {

    private fun field(
        id: String,
        domain: String? = "github.com",
        focused: Boolean = false,
        type: String = "text",
        autocomplete: String = "",
        names: String = "",
        hints: List<String> = emptyList(),
        inputType: Int = InputType.TYPE_CLASS_TEXT
    ) = FieldInfo(id, domain, true, focused, inputType, hints, type, autocomplete, names)

    @Test
    fun findsLabelledAndUnlabelledUsernames() {
        val labelled = LoginForm.find(listOf(field("u", autocomplete = "username"), field("p", type = "password")))!!
        assertEquals("u" to "p", labelled.username to labelled.password)
        val bare = LoginForm.find(listOf(field("search"), field("x"), field("p", type = "password")))!!
        assertEquals("x" to "p", bare.username to bare.password)
    }

    @Test
    fun findsNativeAppFields() {
        val password = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val form = LoginForm.find(
            listOf(field("u", domain = null, type = ""), field("p", domain = null, type = "", inputType = password))
        )!!
        assertEquals("u" to "p", form.username to form.password)
    }

    @Test
    fun usernameOnlyStepIsOffered() {
        val form = LoginForm.find(listOf(field("e", type = "email", focused = true)))!!
        assertEquals("e", form.username)
        assertNull(form.password)
    }

    @Test
    fun ignoresFieldsThatAreNotForLoggingIn() {
        assertNull(LoginForm.find(listOf(field("q", focused = true, names = "search"))))
        assertNull(LoginForm.find(listOf(field("n", type = "password", autocomplete = "new-password"))))
        assertNull(LoginForm.find(listOf(field("c", type = "password", autocomplete = "one-time-code"))))
        assertNull(
            "a search box in use on a page that also has a login form",
            LoginForm.find(
                listOf(
                    field("q", focused = true, type = "search"),
                    field("u", autocomplete = "username"),
                    field("p", type = "password")
                )
            )
        )
    }

    @Test
    fun framesFromOtherSitesAreLeftOut() {
        val form = LoginForm.find(
            listOf(
                field("u", focused = true, autocomplete = "username"),
                field("evil", domain = "ads.example", type = "password")
            )
        )!!
        assertEquals("u", form.username)
        assertNull(form.password)
    }

    @Test
    fun onlyRealSubdomainsMatch() {
        assertTrue(SiteMatcher.matches("https://www.github.com/login", "github.com"))
        assertTrue(SiteMatcher.matches("github.com", "gist.github.com"))
        assertFalse(SiteMatcher.matches("github.com", "evilgithub.com"))
        assertFalse(SiteMatcher.matches("github.com", "github.com.evil.example"))
        assertFalse(SiteMatcher.matches("gist.github.com", "github.com"))
        assertFalse(SiteMatcher.matches("", "github.com"))
        assertFalse(SiteMatcher.matches("com", "github.com"))
    }

    @Test
    fun onlyBrowsersOnSecurePagesAreBelieved() {
        assertEquals("github.com", SiteMatcher.trustedDomain("com.android.chrome", "www.GitHub.com", true))
        assertNull(SiteMatcher.trustedDomain("com.android.chrome", "github.com", false))
        assertNull(SiteMatcher.trustedDomain("com.fake.app", "github.com", true))
        assertNull(SiteMatcher.trustedDomain("com.android.chrome", null, true))
    }
}
