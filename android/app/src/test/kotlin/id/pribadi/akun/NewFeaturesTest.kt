package id.pribadi.akun

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Intent
import android.os.Looper
import android.service.autofill.Dataset
import android.view.View
import android.view.ViewGroup
import android.view.autofill.AutofillManager
import android.widget.EditText
import android.widget.TextView
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.testing.WorkManagerTestInitHelper
import id.pribadi.akun.autofill.AkunAutofillService
import id.pribadi.akun.autofill.AutofillPickerActivity
import id.pribadi.akun.autofill.LoginForm
import id.pribadi.akun.core.AkunEnvelope
import id.pribadi.akun.core.userMessage
import id.pribadi.akun.ui.MainActivity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [ShadowAkunNative::class],
    instrumentedPackages = ["id.pribadi.akun.core"]
)
class NewFeaturesTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val opened = ArrayList<ActivityController<*>>()

    @Before
    fun setUp() {
        ShadowAkunNative.reset()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        val owner = ProcessLifecycleOwner.Companion
        owner.javaClass.methods.first { it.name.startsWith("init") }.invoke(owner, app)
    }

    @After
    fun tearDown() {
        opened.forEach { it.close() }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun views(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    private fun texts(v: View) = views(v).filterIsInstance<TextView>().map { it.text.toString() }

    private fun openApp(): MainActivity {
        val c = Robolectric.buildActivity(MainActivity::class.java).also(opened::add).setup()
        c.get().repo.unlockWithPassphrase(ByteArray(10))
        idle()
        return c.get()
    }

    private fun lastSaved() = ShadowAkunNative.calls.lastOrNull { it.first == "upsert" }?.let { JSONObject(it.second) }

    // ---- Editor and one-time codes

    @Test
    fun generatedPasswordIsShownAndSaved() {
        val a = openApp()
        a.openRecordEditorSheet(null)
        val sheet = a.binding.sheetBodyContainer
        sheet.findViewById<EditText>(R.id.editEditorPrimary).setText("GitHub")
        sheet.findViewById<View>(R.id.btnGeneratePassword).performClick()
        val password = sheet.findViewById<EditText>(R.id.editEditorSecret).text.toString()
        assertEquals(20, password.length)
        assertEquals(View.VISIBLE, sheet.findViewById<View>(R.id.groupGeneratorOptions).visibility)
        a.binding.btnSheetPrimary.performClick()
        assertEquals(password, lastSaved()!!.getString("password_secret"))
    }

    @Test
    fun onlyUsableTwoFactorKeysAreSaved() {
        val a = openApp()
        a.openRecordEditorSheet(null)
        val sheet = a.binding.sheetBodyContainer
        sheet.findViewById<EditText>(R.id.editEditorPrimary).setText("GitHub")
        val key = sheet.findViewById<EditText>(R.id.editEditorTotp)
        key.setText("123456")
        a.binding.btnSheetPrimary.performClick()
        assertNull(lastSaved())
        assertEquals(a.getString(R.string.err_totp_key), sheet.findViewById<TextView>(R.id.txtEditorError).text)
        key.setText(" JBSW Y3DP EHPK 3PXP ")
        a.binding.btnSheetPrimary.performClick()
        assertEquals("JBSW Y3DP EHPK 3PXP", lastSaved()!!.getString("totp_secret"))
    }

    @Test
    fun oneTimeCodeRunsWhileShownAndIsHiddenAfterwards() {
        val a = openApp()
        ShadowAkunNative.data["detail"] = """{"id":"r","record_type":"credential","title":"T","revision":1,
            "credential":{"service_name":"S","email_or_username":"u@x","has_totp":true}}"""
        a.openRecordDetailSheet("r")
        idle()
        val sheet = a.binding.sheetBodyContainer
        fun codeShown() = texts(sheet).any { it.matches(Regex("\\d{6}")) }
        views(sheet).filterIsInstance<TextView>()
            .first { it.text.toString() == a.getString(R.string.action_reveal) }.performClick()
        assertTrue(codeShown())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertTrue(codeShown())
        a.dismissSheet(animated = false)
        a.openRecordDetailSheet("r")
        idle()
        assertFalse(codeShown())
    }

    // ---- Autofill

    private fun openPicker(app: String, domain: String?): ActivityController<AutofillPickerActivity> {
        val username = EditText(this.app).autofillId
        val password = EditText(this.app).autofillId
        val intent = Intent(this.app, AutofillPickerActivity::class.java)
            .putExtra(AutofillPickerActivity.EXTRA_USERNAME_ID, username)
            .putExtra(AutofillPickerActivity.EXTRA_PASSWORD_ID, password)
            .putExtra(AutofillPickerActivity.EXTRA_DOMAIN, domain)
            .putExtra(AutofillPickerActivity.EXTRA_HTTPS, true)
            .putExtra(AutofillPickerActivity.EXTRA_APP, app)
        ShadowAkunNative.data["query"] = """{"records":[
            {"id":"a","record_type":"credential","title":"Bank","service_domain":"bank.example","email_or_username":"me","has_password":true},
            {"id":"b","record_type":"credential","title":"GitHub","service_domain":"github.com","email_or_username":"me","has_password":true},
            {"id":"c","record_type":"credential","title":"No password","service_domain":"github.com","email_or_username":"me","has_password":false}]}"""
        return Robolectric.buildActivity(AutofillPickerActivity::class.java, intent).also(opened::add).setup()
    }

    private fun AutofillPickerActivity.unlock() {
        (application as AkunApp).repository.unlockWithPassphrase(ByteArray(10))
        idle()
        val list = binding.recyclerPicker
        list.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY)
        )
        list.layout(0, 0, 1000, 2000)
    }

    private fun AutofillPickerActivity.row(position: Int): View = binding.recyclerPicker.getChildAt(position)

    private fun AutofillPickerActivity.filledDataset(): Dataset? = shadowOf(this).resultIntent
        ?.getParcelableExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, Dataset::class.java)

    @Test
    fun matchingLoginIsFilledAfterUnlocking() {
        val a = openPicker("com.android.chrome", "gist.github.com").get()
        assertEquals("nothing is listed while locked", 0, a.binding.recyclerPicker.adapter!!.itemCount)
        assertFalse(ShadowAkunNative.calls.any { it.first == "query" })
        a.unlock()
        assertEquals("a login without a password is left out", 2, a.binding.recyclerPicker.childCount)
        assertTrue("the match comes first", "GitHub" in texts(a.row(0)))
        a.row(0).performClick()
        assertEquals(Activity.RESULT_OK, shadowOf(a).resultCode)
        assertNotNull(a.filledDataset())
        assertTrue(
            shadowOf(a).resultIntent
                .getBooleanExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT_EPHEMERAL_DATASET, false)
        )
        assertTrue(a.isFinishing)
    }

    @Test
    fun loginForAnotherSiteNeedsConfirmation() {
        val a = openPicker("com.android.chrome", "github.com").get()
        a.unlock()
        a.row(1).performClick()
        assertNull(a.filledDataset())
        val dialog = ShadowAlertDialog.getLatestDialog() as AlertDialog
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertNotNull(a.filledDataset())
    }

    @Test
    fun appsCannotClaimAWebsite() {
        val a = openPicker("com.fake.app", "github.com").get()
        a.unlock()
        assertFalse(a.getString(R.string.autofill_badge_match) in views(a.binding.recyclerPicker)
            .filterIsInstance<TextView>().filter { it.visibility == View.VISIBLE }.map { it.text.toString() })
        assertFalse("github.com" in a.binding.txtPickerTarget.text)
        a.row(1).performClick()
        assertNull(a.filledDataset())
    }

    @Test
    fun lockingEmptiesTheList() {
        val a = openPicker("com.android.chrome", "github.com").get()
        a.unlock()
        (a.application as AkunApp).repository.lock()
        idle()
        assertEquals(0, a.binding.recyclerPicker.adapter!!.itemCount)
        assertEquals(View.VISIBLE, a.binding.pickerLockGroup.visibility)
    }

    @Test
    fun serviceOffersAnEntryWithoutTouchingTheVault() {
        val form = LoginForm(EditText(app).autofillId, EditText(app).autofillId, "github.com", true)
        assertNotNull(AkunAutofillService.buildResponse(app, form, "com.android.chrome"))
        assertTrue(ShadowAkunNative.calls.isEmpty())
    }

    // ---- Indonesian

    @Test
    @Config(qualifiers = "in")
    fun indonesianIsUsedThroughout() {
        ShadowAkunNative.data["query"] = """{"records":[{"id":"v","record_type":"vpn_proxy","title":"VPN",
            "subtitle":"Unlinked plan","expiry_local_date":"2000-01-01"}]}"""
        val a = openApp()
        listOf("vault", "expiring", "bridge", "settings").forEach { a.selectTab(it); idle() }
        assertEquals("Brankas", a.binding.labelTabVault.text.toString())
        val shown = texts(a.binding.unlockedShell)
        assertTrue("2 mnt" in shown && "30 dtk" in shown)
        assertFalse(shown.any { "Unlinked" in it || "days" in it })
        a.openRecordEditorSheet(null)
        assertTrue("Kata sandi" in texts(a.binding.sheetBodyContainer))

        fun message(code: String, text: String) =
            AkunEnvelope(false, null, code, text).userMessage(a, R.string.err_editor_save_failed)
        assertEquals("Frasa sandi utama salah.", message("INVALID_PASSPHRASE", "Master passphrase is incorrect."))
        assertTrue(
            "\"Mail\"" in message(
                "SQLITE_CONSTRAINT_VIOLATION",
                "This account is already saved as \"Mail\". Edit that record instead."
            )
        )
        assertEquals("Data gagal disimpan.", message("INVALID_RPC_REQUEST", "Malformed recordJson."))
    }
}
