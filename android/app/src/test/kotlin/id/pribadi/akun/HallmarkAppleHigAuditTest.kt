package id.pribadi.akun

import android.app.Notification
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.test.core.app.ApplicationProvider
import id.pribadi.akun.reminder.NotificationPrivacy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.pow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HallmarkAppleHigAuditTest {

    private fun relativeLuminance(color: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(Color.red(color)) +
            0.7152 * channel(Color.green(color)) +
            0.0722 * channel(Color.blue(color))
    }

    private fun contrastRatio(fg: Int, bg: Int): Double {
        val l1 = relativeLuminance(fg)
        val l2 = relativeLuminance(bg)
        val hi = maxOf(l1, l2)
        val lo = minOf(l1, l2)
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun verifyPaletteContrast(ctx: Context, modeName: String) {
        val paper = ContextCompat.getColor(ctx, R.color.akun_paper)
        val paper2 = ContextCompat.getColor(ctx, R.color.akun_paper_2)
        val paper3 = ContextCompat.getColor(ctx, R.color.akun_paper_3)
        val ink = ContextCompat.getColor(ctx, R.color.akun_ink)
        val ink2 = ContextCompat.getColor(ctx, R.color.akun_ink_2)
        val muted = ContextCompat.getColor(ctx, R.color.akun_muted)
        val accent = ContextCompat.getColor(ctx, R.color.akun_accent)
        val accentInk = ContextCompat.getColor(ctx, R.color.akun_accent_ink)
        val focusRing = ContextCompat.getColor(ctx, R.color.akun_focus_ring)
        val statusOk = ContextCompat.getColor(ctx, R.color.akun_status_ok)
        val statusWarn = ContextCompat.getColor(ctx, R.color.akun_status_warn)
        val statusUrgent = ContextCompat.getColor(ctx, R.color.akun_status_urgent)

        // Hallmark Gates 7a/7b: zero pure #000000 or #FFFFFF
        listOf(paper, paper2, paper3, ink, ink2, accentInk).forEach { c ->
            assertNotEquals("$modeName must not use #000000", Color.BLACK, c)
            assertNotEquals("$modeName must not use #FFFFFF", Color.WHITE, c)
        }

        // WCAG 2.1 AA >= 4.5:1 for all text & semantic tokens (Hallmark 40/41 & Apple HIG accessibility.md)
        assertTrue("$modeName ink/paper", contrastRatio(ink, paper) >= 4.5)
        assertTrue("$modeName ink/paper2", contrastRatio(ink, paper2) >= 4.5)
        assertTrue("$modeName ink/paper3", contrastRatio(ink, paper3) >= 4.5)
        assertTrue("$modeName ink2/paper2 >= 7:1 Apple dark-mode goal", contrastRatio(ink2, paper2) >= 7.0)
        assertTrue("$modeName ink2/paper3", contrastRatio(ink2, paper3) >= 4.5)
        assertTrue("$modeName accentInk/accent", contrastRatio(accentInk, accent) >= 4.5)
        assertTrue("$modeName accent/paper", contrastRatio(accent, paper) >= 4.5)
        assertTrue("$modeName accent/paper2", contrastRatio(accent, paper2) >= 4.5)
        assertTrue("$modeName accent/paper3", contrastRatio(accent, paper3) >= 4.5)
        assertTrue("$modeName statusOk/paper3", contrastRatio(statusOk, paper3) >= 4.5)
        assertTrue("$modeName statusWarn/paper3", contrastRatio(statusWarn, paper3) >= 4.5)
        assertTrue("$modeName statusUrgent/paper3", contrastRatio(statusUrgent, paper3) >= 4.5)

        // UI borders/focus rings >= 3.0:1
        assertTrue("$modeName muted/paper2", contrastRatio(muted, paper2) >= 3.0)
        assertTrue("$modeName focusRing/paper", contrastRatio(focusRing, paper) >= 3.0)
    }

    @Test
    fun hmkLayout03_lightAndDarkTokensPassWcagContrastAndZeroPureAbsolutes() {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val lightCfg = Configuration(base.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_NO
        }
        val darkCfg = Configuration(base.resources.configuration).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
        }
        verifyPaletteContrast(base.createConfigurationContext(lightCfg), "Light")
        verifyPaletteContrast(base.createConfigurationContext(darkCfg), "Dark")
    }

    @Test
    fun hmkType02_and_higA11y_tabularNumeralsAndMinBodySize() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.setTheme(R.style.Theme_Akun)
        val inflater = LayoutInflater.from(ctx)

        val lockView = inflater.inflate(R.layout.view_lock_screen, null)
        val errorSlot = lockView.findViewById<TextView>(R.id.txtLockError)
        // Finish F14: reserved 1lh minimum height prevents layout jump on validation error
        assertTrue(errorSlot.minHeight > 0)

        val rowView = inflater.inflate(R.layout.item_ledger_row, null)
        val title = rowView.findViewById<TextView>(R.id.txtRowTitle)
        val trailing = rowView.findViewById<TextView>(R.id.txtRowTrailing)
        // Apple HIG accessibility.md > Vision: 17sp mobile default body
        assertTrue("Body text must be >= 17sp", title.textSize >= 17f)
        // Hallmark Finish F6: tabular numerals on expiry/phone trailing text
        assertEquals("tnum", trailing.fontFeatureSettings)

        val expRow = inflater.inflate(R.layout.item_expiry_row, null)
        val countdown = expRow.findViewById<TextView>(R.id.txtExpCountdown)
        assertEquals("tnum", countdown.fontFeatureSettings)

        // Settings screen must NOT include a redundant app-specific theme switcher (Apple HIG dark-mode.md)
        val settingsView = inflater.inflate(R.layout.fragment_settings, null)
        val allText = collectAllText(settingsView).lowercase()
        assertFalse("Must follow system Dark Mode without app theme switch", allText.contains("dark mode"))
    }

    @Test
    fun andSch01_lockedNotificationIsVisibilityPrivateWithZeroSecrets() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val notif = NotificationPrivacy.buildPrivacyRedactedExpiryNotification(ctx, itemCount = 2, urgent = true)
        assertTrue(notif.visibility == Notification.VISIBILITY_PRIVATE)
        val title = notif.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = notif.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
        assertTrue(title.contains("AKUN"))
        assertTrue(text.contains("2 tracked subscriptions"))
        assertFalse(text.contains("Ghost VPN"))
        assertFalse(text.contains("gmail"))
        assertFalse(text.contains("·"))
        assertFalse(text.contains("—"))
    }

    private fun collectAllText(v: View): String {
        val sb = StringBuilder()
        if (v is TextView) sb.append(v.text).append(' ')
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                sb.append(collectAllText(v.getChildAt(i)))
            }
        }
        return sb.toString()
    }
}
