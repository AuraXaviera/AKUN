package id.pribadi.akun

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.testing.WorkManagerTestInitHelper
import id.pribadi.akun.core.text
import id.pribadi.akun.reminder.NotificationPrivacy
import id.pribadi.akun.security.ClipboardGuard
import id.pribadi.akun.ui.MainActivity
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
import java.time.Duration

/** One test per app defect found in the 2026-12 audit. */
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    shadows = [ShadowAkunNative::class],
    instrumentedPackages = ["id.pribadi.akun.core"]
)
class AuditRegressionTest {

    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        ShadowAkunNative.reset()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        // The startup provider that normally does this does not run under Robolectric.
        val owner = ProcessLifecycleOwner.Companion
        owner.javaClass.methods.first { it.name.startsWith("init") }.invoke(owner, app)
    }

    /** The process lifecycle counts open activities across tests, so none may be left behind. */
    @After
    fun tearDown() {
        opened.forEach { it.close() }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
    }

    private val opened = ArrayList<ActivityController<MainActivity>>()

    private fun launch(intent: Intent? = null) =
        Robolectric.buildActivity(MainActivity::class.java, intent).also(opened::add).setup()

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun openApp(intent: Intent? = null): ActivityController<MainActivity> {
        val c = launch(intent)
        c.get().repo.unlockWithPassphrase(ByteArray(10))
        idle()
        assertEquals(View.VISIBLE, c.get().binding.unlockedShell.visibility)
        return c
    }

    private fun views(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    private fun MainActivity.sheetTexts() =
        views(binding.sheetBodyContainer).filterIsInstance<TextView>().map { it.text.toString() }

    private fun MainActivity.revealPassword() {
        ShadowAkunNative.data["detail"] = """{"id":"r","record_type":"credential","title":"T","revision":1,
            "credential":{"service_name":"S","email_or_username":"u@x","has_password":true}}"""
        openRecordDetailSheet("r")
        idle()
        views(binding.sheetBodyContainer).filterIsInstance<TextView>()
            .first { it.text.toString() == getString(R.string.action_reveal) }.performClick()
        assertTrue("hunter2" in sheetTexts())
    }

    @Test
    fun jsonNullIsEmptyText() {
        assertEquals("", JSONObject("""{"iccid":null}""").text("iccid"))
    }

    @Test
    fun vaultLocksInBackgroundAndHidesEverything() {
        val c = openApp()
        val a = c.get()
        a.revealPassword()
        c.pause().stop()
        assertFalse("hidden as soon as the app is left", "hunter2" in a.sheetTexts())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(3))
        assertFalse(a.repo.isUnlocked)
        assertTrue(ShadowAkunNative.calls.any { it.first == "lock" })
        c.start().resume()
        idle()
        assertEquals(View.GONE, a.binding.unlockedShell.visibility)
        assertEquals(View.VISIBLE, a.binding.lockScreen.root.visibility)
        assertEquals(View.GONE, a.binding.sheetOverlay.visibility)
        assertTrue("lists with decrypted titles are gone", a.supportFragmentManager.fragments.isEmpty())

        a.repo.unlockWithPassphrase(ByteArray(10))
        idle()
        assertEquals(4, a.supportFragmentManager.fragments.size)
    }

    @Test
    fun shortTripsOutsideTheAppDoNotLock() {
        val c = openApp()
        c.pause().stop()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(60))
        c.start().resume()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(10))
        assertTrue("never locks while in use", c.get().repo.isUnlocked)
    }

    @Test
    fun rotationKeepsTheTabAndOneSetOfScreens() {
        val c = openApp(Intent().putExtra(NotificationPrivacy.EXTRA_TARGET_TAB, "expiring"))
        fun shown() = c.get().supportFragmentManager.fragments.filterNot { it.isHidden }.map { it.tag }
        assertEquals(listOf("expiring"), shown())
        c.get().selectTab("bridge")
        c.recreate()
        idle()
        assertEquals(4, c.get().supportFragmentManager.fragments.size)
        assertEquals("the old notification does not take over", listOf("bridge"), shown())
        c.get().selectTab("settings")
        assertEquals(listOf("settings"), shown())
    }

    @Test
    fun editingSendsClearedFieldsAndLeavesUntouchedOnesOut() {
        val a = openApp().get()
        a.openRecordEditorSheet(
            JSONObject(
                """{"id":"r","record_type":"esim","title":"My SIM","notes":"","esim":{"carrier_name":"by.U",
                "phone_number_e164":"+6285155501999","iccid":"89","expiry_local_date":null},
                "linked_account":{"email_or_username":"a@b.com"}}"""
            )
        )
        a.binding.sheetBodyContainer.findViewById<EditText>(R.id.editEditorDomain).setText("")
        a.binding.btnSheetPrimary.performClick()
        val sent = JSONObject(ShadowAkunNative.calls.last { it.first == "upsert" }.second)
        assertEquals("", sent.getString("iccid"))
        assertEquals("", sent.getString("expiry_local_date"))
        assertFalse("unchanged link is left alone", sent.has("linked_email"))
        assertFalse("custom title is kept", sent.has("title"))
    }

    @Test
    fun rejectedPcUpdatesCanBeReviewed() {
        ShadowAkunNative.data["conflicts"] =
            """{"conflicts":[],"rejected":[{"reject_id":"j1","label":"by.U","error_message":"Bad number."}]}"""
        val a = openApp().get()
        a.selectTab("bridge")
        val box = a.findViewById<ViewGroup>(R.id.conflictsContainer)
        assertEquals(View.VISIBLE, box.visibility)
        assertEquals("1", a.binding.badgeTabBridge.text.toString())
        views(box).filterIsInstance<TextView>()
            .first { it.text.toString() == a.getString(R.string.action_save_as_note) }.performClick()
        val sent = JSONObject(ShadowAkunNative.calls.last { it.first == "resolve" }.second)
        assertEquals("j1", sent.getString("conflict_id"))
        assertEquals("save_rejected_as_note", sent.getString("resolution"))
    }

    @Test
    fun firstRunOffersRestore() {
        ShadowAkunNative.data["initEnv"] = """{"vault_exists":false}"""
        val a = launch().get()
        assertEquals(View.VISIBLE, a.binding.lockScreen.btnRestoreBackup.visibility)
    }

    @Test
    fun clipboardIsClearedAfterSwitchingToAnotherApp() {
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        ClipboardGuard.hasFocus = true
        ClipboardGuard.copySensitive(app, "Password", "hunter2", 30)
        ClipboardGuard.hasFocus = false
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertNull(cm.primaryClip)

        // While AKUN has focus it can look first, so an unrelated copy survives.
        ClipboardGuard.hasFocus = true
        ClipboardGuard.copySensitive(app, "Password", "hunter2", 30)
        cm.setPrimaryClip(ClipData.newPlainText("", "shopping list"))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31))
        assertEquals("shopping list", cm.primaryClip?.getItemAt(0)?.text.toString())
    }

    @Test
    fun lockscreenPrivacySettingChangesTheNotification() {
        fun build(private: Boolean) =
            NotificationPrivacy.buildPrivacyRedactedExpiryNotification(app, 2, false, private)
        val hidden = build(true)
        assertEquals(android.app.Notification.VISIBILITY_PRIVATE, hidden.visibility)
        val public = hidden.publicVersion.extras.getCharSequence("android.text").toString()
        assertFalse(public.contains("2"))
        assertEquals(android.app.Notification.VISIBILITY_PUBLIC, build(false).visibility)
    }
}
