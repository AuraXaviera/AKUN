package id.pribadi.akun.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.autofill.AutofillManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import id.pribadi.akun.R
import id.pribadi.akun.core.SecretBuffer
import id.pribadi.akun.core.userMessage
import id.pribadi.akun.databinding.FragmentSettingsBinding
import id.pribadi.akun.databinding.SheetChangePassphraseBinding
import id.pribadi.akun.databinding.SheetSettingsPickerBinding
import id.pribadi.akun.databinding.SheetWipeConfirmBinding
import id.pribadi.akun.reminder.ExpiryScheduler
import id.pribadi.akun.security.WindowSecurity
import id.pribadi.akun.ui.components.AkunMotion
import id.pribadi.akun.ui.components.VaulSheetController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Arrays

class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private var suppressCallbacks = false

    private val autoLockChoices
        get() = listOf(0L, 30_000L, 120_000L, 300_000L).map { it to autoLockLabel(it) }
    private val clipboardChoices
        get() = listOf(15, 30, 60, 0).map { it to clipboardLabel(it) }
    private val leadDaysChoices
        get() = listOf("30,7,3,1,0", "7,3,1,0", "3,1,0", "1,0").map { it to leadDaysLabel(it) }

    private fun autoLockLabel(ms: Long): String = when {
        ms <= 0L -> getString(R.string.time_immediate)
        ms < 60_000L -> getString(R.string.time_seconds, (ms / 1000L).toInt())
        else -> getString(R.string.time_minutes, (ms / 60_000L).toInt())
    }

    private fun clipboardLabel(sec: Int): String =
        if (sec <= 0) getString(R.string.state_off) else getString(R.string.time_seconds, sec)

    private fun leadDaysLabel(csv: String): String =
        getString(R.string.lead_days, csv.split(',').joinToString(", ") { it.trim() })

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val act = activity as? MainActivity ?: return
        val prefs = act.repo.prefs

        listOf(
            binding.cardSettingsSecurity,
            binding.cardSettingsReminders,
            binding.cardSettingsVault
        ).forEach { card ->
            card.clipToOutline = true
            AkunMotion.applyLightCardElevation(card)
        }

        binding.rowAutoLock.setOnClickListener {
            AkunHaptics.selection(it)
            showOptionPickerSheet(
                act = act,
                title = getString(R.string.setting_auto_lock),
                options = autoLockChoices,
                selectedValue = prefs.autoLockTimeoutMs
            ) { chosen ->
                prefs.autoLockTimeoutMs = chosen
                refreshData()
            }
        }

        binding.switchBiometric.setOnCheckedChangeListener { btn, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            AkunHaptics.selection(btn)
            if (checked) {
                act.repo.bioManager.authenticateForEnroll(
                    activity = act,
                    title = getString(R.string.bio_prompt_title),
                    subtitle = getString(R.string.bio_enroll_subtitle),
                    negativeText = getString(R.string.action_cancel),
                    onAuthenticated = { cipher ->
                        val dekRes = act.repo.exportDekForBio()
                        dekRes.onSuccess { buf ->
                            val saved = buf.use {
                                runCatching { act.repo.bioManager.saveWrappedDek(cipher, it.bytes()) }
                            }
                            showStatus(
                                getString(if (saved.isSuccess) R.string.msg_bio_enabled else R.string.msg_bio_failed)
                            )
                            refreshData()
                        }.onFailure {
                            showStatus(getString(R.string.msg_bio_failed))
                            refreshData()
                        }
                    },
                    onError = { msg ->
                        if (msg.isNotBlank()) showStatus(msg)
                        refreshData()
                    }
                )
            } else {
                act.repo.bioManager.clearEnrollment()
                showStatus(getString(R.string.msg_bio_disabled))
                refreshData()
            }
        }

        binding.switchFlagSecure.setOnCheckedChangeListener { btn, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            AkunHaptics.selection(btn)
            prefs.flagSecureEnabled = checked
            WindowSecurity.apply(act, checked)
        }

        binding.rowClipboardClear.setOnClickListener {
            AkunHaptics.selection(it)
            showOptionPickerSheet(
                act = act,
                title = getString(R.string.setting_clipboard_clear),
                options = clipboardChoices,
                selectedValue = prefs.clipboardClearSec
            ) { chosen ->
                prefs.clipboardClearSec = chosen
                refreshData()
            }
        }

        binding.rowAutofill.setOnClickListener {
            AkunHaptics.selection(it)
            openAutofillSettings()
        }

        binding.rowLeadDays.setOnClickListener {
            AkunHaptics.selection(it)
            showOptionPickerSheet(
                act = act,
                title = getString(R.string.setting_lead_times),
                options = leadDaysChoices,
                selectedValue = prefs.leadDaysCsv
            ) { chosen ->
                prefs.leadDaysCsv = chosen
                act.repo.syncSettingsToCore()
                ExpiryScheduler.enqueueImmediateSweep(act)
                refreshData()
            }
        }

        binding.switchLockscreenPrivate.setOnCheckedChangeListener { btn, checked ->
            if (suppressCallbacks) return@setOnCheckedChangeListener
            AkunHaptics.selection(btn)
            prefs.lockscreenPrivate = checked
            act.repo.syncSettingsToCore()
        }

        binding.rowNotificationSettings.setOnClickListener {
            AkunHaptics.selection(it)
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, requireContext().packageName)
            }
            startActivity(intent)
        }

        binding.rowExportVault.setOnClickListener {
            AkunHaptics.selection(it)
            act.launchVaultExportSaf()
        }

        binding.rowChangePassphrase.setOnClickListener {
            AkunHaptics.selection(it)
            showChangePassphraseSheet(act)
        }

        binding.rowWipeVault.setOnClickListener {
            AkunHaptics.reject(it)
            showWipeVaultSheet(act)
        }

        refreshData()
    }

    fun showStatus(msg: String) {
        if (_binding != null) {
            binding.txtSettingsStatus.text = msg
        }
    }

    fun refreshData() {
        if (_binding == null) return
        val act = activity as? MainActivity ?: return
        val prefs = act.repo.prefs
        suppressCallbacks = true
        binding.txtAutoLockValue.text =
            autoLockLabel(prefs.autoLockTimeoutMs)
        binding.switchBiometric.isEnabled = act.repo.bioManager.isStrongBiometricAvailable()
        binding.switchBiometric.setChecked(act.repo.bioManager.hasEnrolledWrap(), animate = false)
        binding.switchFlagSecure.setChecked(prefs.flagSecureEnabled, animate = false)
        binding.txtClipboardValue.text =
            clipboardLabel(prefs.clipboardClearSec)
        binding.txtLeadDaysValue.text =
            leadDaysLabel(prefs.leadDaysCsv)
        binding.txtAutofillValue.setText(if (isAutofillOn()) R.string.state_on else R.string.state_off)
        binding.switchLockscreenPrivate.setChecked(prefs.lockscreenPrivate, animate = false)
        suppressCallbacks = false
    }

    private fun autofillManager(): AutofillManager? =
        requireContext().getSystemService(AutofillManager::class.java)?.takeIf { it.isAutofillSupported }

    private fun isAutofillOn(): Boolean = autofillManager()?.hasEnabledAutofillServices() == true

    /** Android itself asks the user to confirm the choice. */
    private fun openAutofillSettings() {
        if (isAutofillOn()) {
            showStatus(getString(R.string.msg_autofill_on))
            return
        }
        try {
            if (autofillManager() == null) throw ActivityNotFoundException()
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE,
                    Uri.parse("package:${requireContext().packageName}")
                )
            )
        } catch (_: ActivityNotFoundException) {
            showStatus(getString(R.string.msg_autofill_unavailable))
        }
    }

    private fun <T> showOptionPickerSheet(
        act: MainActivity,
        title: String,
        options: List<Pair<T, String>>,
        selectedValue: T,
        onSelected: (T) -> Unit
    ) {
        val ctx = requireContext()
        val sheet = SheetSettingsPickerBinding.inflate(LayoutInflater.from(ctx))
        val container = sheet.pickerOptionsContainer
        container.clipToOutline = true
        AkunMotion.applyLightCardElevation(container)

        val padMd = resources.getDimensionPixelSize(R.dimen.space_md)
        val padSm = resources.getDimensionPixelSize(R.dimen.space_sm)
        val checkSize = (resources.displayMetrics.density * 20f).toInt()
        val rowMinH = (resources.displayMetrics.density * 52f).toInt()
        val hairline = resources.getDimensionPixelSize(R.dimen.hairline)

        options.forEachIndexed { idx, (value, label) ->
            if (idx > 0) {
                val divider = View(ctx).apply {
                    setBackgroundColor(ContextCompat.getColor(ctx, R.color.akun_rule_subtle))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        hairline
                    ).apply { marginStart = padMd }
                }
                container.addView(divider)
            }
            val isSelected = value == selectedValue
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = rowMinH
                background = ContextCompat.getDrawable(ctx, R.drawable.bg_row_selectable)
                isClickable = true
                isFocusable = true
                setPadding(padMd, padSm, padMd, padSm)
                setOnClickListener {
                    AkunHaptics.selection(it)
                    onSelected(value)
                    act.dismissSheet()
                }
            }
            val tvLabel = TextView(
                ctx,
                null,
                0,
                if (isSelected) R.style.Akun_Text_BodyEmphasized else R.style.Akun_Text_Body
            ).apply {
                text = label
                fontFeatureSettings = "tnum"
                setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (isSelected) R.color.akun_accent else R.color.akun_ink
                    )
                )
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val checkIcon = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(checkSize, checkSize).apply {
                    marginStart = padSm
                }
                setImageResource(R.drawable.ic_check)
                setColorFilter(ContextCompat.getColor(ctx, R.color.akun_accent))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                visibility = if (isSelected) View.VISIBLE else View.INVISIBLE
            }
            row.addView(tvLabel)
            row.addView(checkIcon)
            container.addView(row)
        }

        act.presentSheet(
            title = title,
            primaryLabel = null,
            contentView = sheet.root,
            detent = VaulSheetController.Detent.MEDIUM
        )
    }

    private fun showChangePassphraseSheet(act: MainActivity) {
        val ctx = requireContext()
        val sheet = SheetChangePassphraseBinding.inflate(LayoutInflater.from(ctx))
        var curVisible = false
        var newVisible = false

        fun toggleVisibility(
            edit: android.widget.EditText,
            btn: android.widget.ImageButton,
            visible: Boolean
        ) {
            val sel = edit.selectionEnd.coerceAtLeast(0)
            edit.inputType = if (visible) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            edit.typeface = Typeface.SANS_SERIF
            edit.setSelection(sel.coerceAtMost(edit.text?.length ?: 0))
            btn.setImageResource(if (visible) R.drawable.ic_eye_off else R.drawable.ic_eye)
        }

        sheet.btnToggleCurrentPass.setOnClickListener {
            AkunHaptics.selection(it)
            curVisible = !curVisible
            toggleVisibility(sheet.editCurrentPassphrase, sheet.btnToggleCurrentPass, curVisible)
        }
        sheet.btnToggleNewPass.setOnClickListener {
            AkunHaptics.selection(it)
            newVisible = !newVisible
            toggleVisibility(sheet.editNewPassphrase, sheet.btnToggleNewPass, newVisible)
        }

        act.presentSheet(
            title = getString(R.string.setting_change_passphrase),
            primaryLabel = getString(R.string.action_save),
            contentView = sheet.root,
            detent = VaulSheetController.Detent.MEDIUM
        ) {
            sheet.txtChangePassError.text = ""
            val oldB = SecretBuffer.extractAndClearEditable(sheet.editCurrentPassphrase.text)
            val newB = SecretBuffer.extractAndClearEditable(sheet.editNewPassphrase.text)
            if (oldB.isEmpty()) {
                Arrays.fill(oldB, 0.toByte())
                Arrays.fill(newB, 0.toByte())
                AkunHaptics.reject(sheet.editCurrentPassphrase)
                AkunMotion.shakeReject(sheet.root)
                sheet.txtChangePassError.text = getString(R.string.err_passphrase_empty)
                return@presentSheet
            }
            if (SecretBuffer.charCount(newB) < MainActivity.MIN_PASSPHRASE_CHARS) {
                Arrays.fill(oldB, 0.toByte())
                Arrays.fill(newB, 0.toByte())
                AkunHaptics.reject(sheet.editNewPassphrase)
                AkunMotion.shakeReject(sheet.root)
                sheet.txtChangePassError.text = getString(R.string.err_passphrase_short)
                return@presentSheet
            }
            val save = act.binding.btnSheetPrimary
            save.isEnabled = false
            act.lifecycleScope.launch {
                // Deriving both keys takes a moment, so keep it off the main thread.
                val env = withContext(Dispatchers.IO) { act.repo.changePassphrase(oldB, newB) }
                save.isEnabled = true
                if (env.ok) {
                    AkunHaptics.confirm(save)
                    if (sheet.root.isAttachedToWindow) act.dismissSheet()
                    showStatus(act.getString(R.string.msg_passphrase_updated))
                } else {
                    AkunHaptics.reject(save)
                    AkunMotion.shakeReject(sheet.root)
                    sheet.txtChangePassError.text =
                        env.userMessage(act, R.string.msg_passphrase_update_failed)
                }
            }
        }
    }

    private fun showWipeVaultSheet(act: MainActivity) {
        val ctx = requireContext()
        val sheet = SheetWipeConfirmBinding.inflate(LayoutInflater.from(ctx))
        AkunMotion.attachPressScale(sheet.btnConfirmWipe)

        sheet.btnConfirmWipe.setOnClickListener {
            val typed = sheet.editWipeConfirm.text?.toString()?.trim() ?: ""
            if (typed == getString(R.string.wipe_word)) {
                AkunHaptics.impact(it)
                act.wipeVaultAndRelock()
            } else {
                AkunHaptics.reject(it)
                AkunMotion.shakeReject(sheet.editWipeConfirm)
                sheet.txtWipeError.text = getString(R.string.err_wipe_confirm)
            }
        }

        act.presentSheet(
            title = getString(R.string.wipe_confirm_title),
            primaryLabel = null,
            contentView = sheet.root,
            detent = VaulSheetController.Detent.MEDIUM
        )
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
