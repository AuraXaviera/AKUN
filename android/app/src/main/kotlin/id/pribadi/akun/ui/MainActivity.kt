package id.pribadi.akun.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import id.pribadi.akun.AkunApp
import id.pribadi.akun.R
import id.pribadi.akun.bridge.BridgeController
import id.pribadi.akun.core.AkunEnvelope
import id.pribadi.akun.core.SecretBuffer
import id.pribadi.akun.core.VaultRepository
import id.pribadi.akun.core.text
import id.pribadi.akun.core.userMessage
import id.pribadi.akun.databinding.ActivityMainBinding
import id.pribadi.akun.databinding.SheetRecordDetailBinding
import id.pribadi.akun.databinding.SheetRecordEditorBinding
import id.pribadi.akun.reminder.ExpiryScheduler
import id.pribadi.akun.reminder.NotificationPrivacy
import id.pribadi.akun.security.ClipboardGuard
import id.pribadi.akun.security.PasswordGenerator
import id.pribadi.akun.security.Totp
import id.pribadi.akun.security.WindowSecurity
import id.pribadi.akun.ui.components.AkunMotion
import id.pribadi.akun.ui.components.IosSegmentedControl
import id.pribadi.akun.ui.components.SquircleIconBadgeView
import id.pribadi.akun.ui.components.VaulSheetController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.LocalDate
import java.util.Arrays

class MainActivity : FragmentActivity() {

    lateinit var binding: ActivityMainBinding
        private set

    val repo: VaultRepository
        get() = (application as AkunApp).repository

    private lateinit var sheetController: VaulSheetController

    private var activeTab: String = "vault"
    private var pendingRouteTab: String? = null
    private var lockPassVisible = false
    private var isFirstRunCreate = false

    /** Backup chosen on the first-run screen. While set, the lock screen asks for its passphrase. */
    private var pendingRestoreUri: Uri? = null
    private var lockBusy = false

    /** One entry per secret on screen. Each zeroes its buffer and puts the mask back. */
    private val visibleSecrets = mutableListOf<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    // Looked up by tag, because Android recreates the fragments itself after a rotation.
    private val vaultFragment get() = tabFragment<VaultHomeFragment>("vault")
    private val expiringFragment get() = tabFragment<ExpiringFragment>("expiring")
    private val bridgeFragment get() = tabFragment<BridgeFragment>("bridge")
    private val settingsFragment get() = tabFragment<SettingsFragment>("settings")

    private inline fun <reified T : Fragment> tabFragment(tag: String): T? =
        supportFragmentManager.findFragmentByTag(tag) as? T

    private val lockListener: (Boolean) -> Unit = { unlocked ->
        if (!unlocked) {
            clearSensitiveUi()
            renderLockOrUnlockedState()
        } else if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            onVaultUnlocked()
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        updateBridgeNoNotifBanner()
        expiringFragment?.refreshData()
    }

    private val exportVaultLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null && repo.vaultFile.exists()) {
            try {
                // "wt" truncates: leftovers of a longer old file would corrupt the backup.
                val stream = contentResolver.openOutputStream(uri, "wt") ?: throw IOException()
                stream.use { out ->
                    repo.vaultFile.inputStream().use { inp -> inp.copyTo(out) }
                }
                settingsFragment?.showStatus(getString(R.string.msg_backup_exported))
            } catch (_: Exception) {
                settingsFragment?.showStatus(getString(R.string.msg_backup_export_failed))
            }
        }
    }

    private val restoreBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            pendingRestoreUri = uri
            refreshLockScreenUi()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowSecurity.apply(this, repo.prefs.flagSecureEnabled)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configureEdgeToEdge()

        // Typed secrets must not end up in the saved instance state.
        binding.sheetBodyContainer.isSaveFromParentEnabled = false

        if (savedInstanceState == null) {
            pendingRouteTab = intent?.getStringExtra(NotificationPrivacy.EXTRA_TARGET_TAB)
        } else {
            activeTab = savedInstanceState.getString(STATE_ACTIVE_TAB, activeTab)
            pendingRestoreUri = savedInstanceState.getString(STATE_RESTORE_URI)?.let(Uri::parse)
        }

        setupLockScreen()
        setupBottomTabs()
        setupSheetHost()

        AkunMotion.attachPressScale(binding.btnBannerStopBridge)
        binding.btnBannerStopBridge.setOnClickListener {
            AkunHaptics.impact(it)
            BridgeController.stopBridge(this)
            updateBridgeNoNotifBanner()
            bridgeFragment?.refreshData()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (sheetController.isShowing) {
                    dismissSheet()
                } else if (repo.isUnlocked && activeTab != "vault") {
                    selectTab("vault")
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        repo.addLockListener(lockListener)
        if (repo.isUnlocked) onVaultUnlocked() else renderLockOrUnlockedState()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_ACTIVE_TAB, activeTab)
        outState.putString(STATE_RESTORE_URI, pendingRestoreUri?.toString())
    }

    override fun onDestroy() {
        repo.removeLockListener(lockListener)
        super.onDestroy()
    }

    private fun configureEdgeToEdge() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val transparent = ContextCompat.getColor(this, R.color.akun_transparent)
        @Suppress("DEPRECATION")
        window.statusBarColor = transparent
        @Suppress("DEPRECATION")
        window.navigationBarColor = transparent

        val isNight = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isNight
            isAppearanceLightNavigationBars = !isNight
        }

        // Edge-to-edge safe areas: bottomTabBar absorbs bars.bottom directly (no gray stripe below tabs)
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomWithIme = maxOf(bars.bottom, ime.bottom)

            binding.lockScreen.root.setPadding(bars.left, bars.top, bars.right, bottomWithIme)
            binding.unlockedShell.setPadding(bars.left, bars.top, bars.right, 0)
            binding.bottomTabBar.setPadding(0, 0, 0, bars.bottom)

            val minSheetTopMargin = bars.top + resources.getDimensionPixelSize(R.dimen.space_sm)
            val sheetLp = binding.sheetCard.layoutParams as FrameLayout.LayoutParams
            val resolvedTopMargin = maxOf(sheetLp.topMargin, minSheetTopMargin)
            if (sheetLp.topMargin != resolvedTopMargin ||
                sheetLp.leftMargin != bars.left ||
                sheetLp.rightMargin != bars.right
            ) {
                sheetLp.topMargin = resolvedTopMargin
                sheetLp.leftMargin = bars.left
                sheetLp.rightMargin = bars.right
                binding.sheetCard.layoutParams = sheetLp
            }
            binding.sheetCard.setPadding(0, 0, 0, bottomWithIme)
            insets
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val tab = intent.getStringExtra(NotificationPrivacy.EXTRA_TARGET_TAB)
        if (!tab.isNullOrBlank()) {
            if (repo.isUnlocked) {
                selectTab(tab)
            } else {
                pendingRouteTab = tab
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        ClipboardGuard.hasFocus = hasFocus
        if (hasFocus) {
            ClipboardGuard.checkExpiredOnFocus(this)
        }
    }

    override fun onStart() {
        // Before anything is drawn, in case the timer was paused by deep sleep.
        repo.autoLock.enforce()
        super.onStart()
    }

    override fun onStop() {
        super.onStop()
        ClipboardGuard.hasFocus = false
        hideAllSecrets()
    }

    override fun onResume() {
        super.onResume()
        WindowSecurity.apply(this, repo.prefs.flagSecureEnabled)
        if (!repo.isUnlocked) {
            renderLockOrUnlockedState()
        } else if (binding.unlockedShell.visibility != View.VISIBLE) {
            // Unlocking finished while the activity was stopped.
            onVaultUnlocked()
        } else {
            updateBridgeNoNotifBanner()
            refreshAllUnlockedTabs()
        }
    }

    private fun hideAllSecrets() {
        val hide = visibleSecrets.toList()
        visibleSecrets.clear()
        hide.forEach { it() }
    }

    private fun clearSensitiveUi() {
        dismissSheet(animated = false)
        binding.undoBar.hide()
        // The lists hold decrypted titles, emails, and numbers.
        val fm = supportFragmentManager
        if (!fm.isDestroyed && vaultFragment != null) {
            val tx = fm.beginTransaction()
            TAB_TAGS.mapNotNull(fm::findFragmentByTag).forEach(tx::remove)
            tx.commitAllowingStateLoss()
        }
    }

    fun requestNotificationPermissionContextually() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !NotificationPrivacy.hasNotificationPermission(this)
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun launchVaultExportSaf() {
        exportVaultLauncher.launch("vault.akun")
    }

    fun updateBridgeNoNotifBanner() {
        binding.bridgeNoNotifBanner.visibility =
            if (BridgeController.shouldShowInAppStopBanner(this)) View.VISIBLE else View.GONE
    }

    // =========================================================================
    // Screen 1: Lock / Create Vault
    // =========================================================================

    private fun setupLockScreen() {
        val lock = binding.lockScreen
        AkunMotion.applyLightCardElevation(lock.lockAuthCard)
        AkunMotion.attachPressScale(lock.btnLockPrimary)
        AkunMotion.attachPressScale(lock.btnUseBiometrics)

        ViewCompat.setAccessibilityDelegate(
            lock.btnUseBiometrics,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(
                    host: View,
                    info: AccessibilityNodeInfoCompat
                ) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Button::class.java.name
                }
            }
        )

        lock.editPassphrase.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (lock.txtLockError.text.isNotEmpty()) {
                    lock.txtLockError.text = ""
                    lock.lockPassWell.background =
                        ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_input_well)
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        lock.editPassphrase.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE && !isFirstRunCreate) {
                onLockPrimaryClicked()
                true
            } else {
                false
            }
        }

        lock.editConfirmPassphrase.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE && isFirstRunCreate) {
                onLockPrimaryClicked()
                true
            } else {
                false
            }
        }

        lock.btnTogglePassVisibility.setOnClickListener {
            AkunHaptics.selection(it)
            lockPassVisible = !lockPassVisible
            applyPasswordVisibility(lock.editPassphrase, lock.btnTogglePassVisibility, lockPassVisible, monospace = false)
        }

        lock.btnLockPrimary.setOnClickListener {
            onLockPrimaryClicked()
        }

        AkunMotion.attachPressScale(lock.btnRestoreBackup)
        lock.btnRestoreBackup.setOnClickListener {
            AkunHaptics.selection(it)
            if (pendingRestoreUri != null) {
                pendingRestoreUri = null
                refreshLockScreenUi()
            } else {
                restoreBackupLauncher.launch(arrayOf("*/*"))
            }
        }

        lock.btnUseBiometrics.setOnClickListener {
            AkunHaptics.selection(it)
            triggerBiometricUnlock()
        }
    }

    private fun applyPasswordVisibility(
        editText: android.widget.EditText,
        toggleBtn: android.widget.ImageButton,
        visible: Boolean,
        monospace: Boolean
    ) {
        val sel = editText.selectionEnd.coerceAtLeast(0)
        editText.inputType = if (visible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        editText.typeface = if (monospace) Typeface.MONOSPACE else Typeface.SANS_SERIF
        editText.setSelection(sel.coerceAtMost(editText.text?.length ?: 0))
        toggleBtn.setImageResource(if (visible) R.drawable.ic_eye_off else R.drawable.ic_eye)
    }

    private fun refreshLockScreenUi() {
        val lock = binding.lockScreen
        val env = repo.initEnv()
        val vaultExists = env.ok && env.data?.optBoolean("vault_exists", false) == true
        if (vaultExists) pendingRestoreUri = null
        val restoring = pendingRestoreUri != null
        isFirstRunCreate = !vaultExists && !restoring

        lock.btnRestoreBackup.visibility = if (vaultExists) View.GONE else View.VISIBLE
        lock.btnRestoreBackup.setText(
            if (restoring) R.string.action_create_instead else R.string.action_restore_backup
        )
        lock.editPassphrase.setHint(
            if (isFirstRunCreate) R.string.hint_create_passphrase else R.string.hint_enter_passphrase
        )
        lockPassVisible = false
        applyPasswordVisibility(lock.editPassphrase, lock.btnTogglePassVisibility, visible = false, monospace = false)
        lock.txtLockError.text = ""
        lock.lockPassWell.background = ContextCompat.getDrawable(this, R.drawable.bg_input_well)
        lock.editPassphrase.text?.clear()
        lock.editConfirmPassphrase.text?.clear()

        if (isFirstRunCreate) {
            lock.confirmPassContainer.visibility = View.VISIBLE
            lock.btnLockPrimary.text = getString(R.string.action_create_vault)
            lock.btnUseBiometrics.visibility = View.GONE
            lock.lockContextBanner.visibility = View.GONE
        } else if (restoring) {
            lock.confirmPassContainer.visibility = View.GONE
            lock.btnLockPrimary.text = getString(R.string.action_restore_vault)
            lock.btnUseBiometrics.visibility = View.GONE
            lock.badgeLockNotice.configure(SquircleIconBadgeView.Tone.ACCENT, R.drawable.ic_export)
            lock.lockContextBanner.background =
                ContextCompat.getDrawable(this, R.drawable.bg_group_container)
            lock.txtLockContextBanner.text = getString(R.string.restore_backup_notice)
            lock.lockContextBanner.visibility = View.VISIBLE
        } else {
            lock.confirmPassContainer.visibility = View.GONE
            lock.btnLockPrimary.text = getString(R.string.action_unlock)
            lock.btnUseBiometrics.visibility =
                if (repo.bioManager.hasEnrolledWrap()) View.VISIBLE else View.GONE

            val pendingSealed = env.data?.optInt("pending_sealed_count", 0) ?: 0
            val bioInvalidated = repo.prefs.biometricInvalidatedNotice
            when {
                bioInvalidated -> {
                    lock.badgeLockNotice.configure(SquircleIconBadgeView.Tone.WARN, R.drawable.ic_alert)
                    lock.lockContextBanner.background =
                        ContextCompat.getDrawable(this, R.drawable.bg_group_container)
                    lock.txtLockContextBanner.text = getString(R.string.bio_invalidated_notice)
                    lock.lockContextBanner.visibility = View.VISIBLE
                }
                pendingSealed > 0 -> {
                    lock.badgeLockNotice.configure(SquircleIconBadgeView.Tone.SOLID_ACCENT, R.drawable.ic_alert)
                    lock.lockContextBanner.background =
                        ContextCompat.getDrawable(this, R.drawable.bg_button_tinted)
                    lock.txtLockContextBanner.text =
                        resources.getQuantityString(R.plurals.lock_pending_updates, pendingSealed, pendingSealed)
                    lock.lockContextBanner.visibility = View.VISIBLE
                }
                else -> {
                    lock.lockContextBanner.visibility = View.GONE
                }
            }
        }
    }

    private fun onLockPrimaryClicked() {
        if (lockBusy) return
        val lock = binding.lockScreen
        val passBytes = SecretBuffer.extractAndClearEditable(lock.editPassphrase.text)
        if (passBytes.isEmpty()) {
            showLockError(getString(R.string.err_passphrase_empty))
            return
        }

        val restoreUri = pendingRestoreUri
        if (isFirstRunCreate) {
            val confirmBytes = SecretBuffer.extractAndClearEditable(lock.editConfirmPassphrase.text)
            val problem = when {
                SecretBuffer.charCount(passBytes) < MIN_PASSPHRASE_CHARS -> R.string.err_passphrase_short
                !passBytes.contentEquals(confirmBytes) -> R.string.err_passphrase_mismatch
                else -> null
            }
            Arrays.fill(confirmBytes, 0.toByte())
            if (problem != null) {
                Arrays.fill(passBytes, 0.toByte())
                showLockError(getString(problem))
                return
            }
            openVault(R.string.err_vault_create) { repo.createVault(passBytes) }
        } else if (restoreUri != null) {
            openVault(R.string.err_restore_read) {
                val backup = readBackup(restoreUri)
                if (backup != null) {
                    repo.importVault(backup, passBytes)
                } else {
                    Arrays.fill(passBytes, 0.toByte())
                    AkunEnvelope(false, null, null, null)
                }
            }
        } else {
            openVault(R.string.err_passphrase_wrong) {
                repo.unlockWithPassphrase(passBytes).also {
                    if (it.ok) repo.prefs.biometricInvalidatedNotice = false
                }
            }
        }
    }

    /**
     * Runs [open] off the main thread, because deriving the key takes about a second on slow
     * phones. Success reaches the UI through [lockListener], also if this activity is recreated.
     */
    private fun openVault(@StringRes fallbackError: Int, open: () -> AkunEnvelope) {
        setLockBusy(true)
        lifecycleScope.launch {
            val env = withContext(Dispatchers.IO) { open() }
            setLockBusy(false)
            if (env.ok) {
                AkunHaptics.confirm(binding.lockScreen.btnLockPrimary)
            } else {
                showLockError(env.userMessage(this@MainActivity, fallbackError))
            }
        }
    }

    private fun setLockBusy(busy: Boolean) {
        lockBusy = busy
        val lock = binding.lockScreen
        listOf(
            lock.btnLockPrimary,
            lock.btnUseBiometrics,
            lock.btnRestoreBackup,
            lock.editPassphrase,
            lock.editConfirmPassphrase
        ).forEach { it.isEnabled = !busy }
        lock.btnLockPrimary.alpha = if (busy) 0.6f else 1f
    }

    /** Returns null when the file cannot be read or is too large to be a vault. */
    private fun readBackup(uri: Uri): ByteArray? = try {
        contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var tooLarge = false
            while (!tooLarge) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                tooLarge = out.size() > MAX_BACKUP_BYTES
            }
            if (tooLarge) null else out.toByteArray()
        }
    } catch (_: Exception) {
        null
    }

    private fun triggerBiometricUnlock() {
        repo.bioManager.authenticateForUnlock(
            activity = this,
            title = getString(R.string.bio_prompt_title),
            subtitle = getString(R.string.bio_prompt_subtitle),
            negativeText = getString(R.string.bio_prompt_negative),
            onDekUnwrapped = { dek ->
                openVault(R.string.err_bio_unlock) { repo.unlockWithDek(dek) }
            },
            onInvalidated = {
                repo.prefs.biometricInvalidatedNotice = true
                refreshLockScreenUi()
            },
            onFallbackPassphrase = { msg ->
                if (!msg.isNullOrBlank()) {
                    showLockError(msg)
                }
            }
        )
    }

    private fun showLockError(message: String) {
        val lock = binding.lockScreen
        AkunHaptics.reject(lock.btnLockPrimary)
        AkunMotion.shakeReject(lock.lockPassWell)
        lock.txtLockError.text = message
        lock.lockPassWell.background =
            ContextCompat.getDrawable(this, R.drawable.bg_input_well_error)
    }

    private fun onVaultUnlocked() {
        ExpiryScheduler.ensurePeriodicSweep(this)
        renderLockOrUnlockedState()
        val route = pendingRouteTab
        pendingRouteTab = null
        if (!route.isNullOrBlank()) {
            selectTab(route)
        } else {
            selectTab(activeTab)
        }
    }

    fun lockVaultNow() {
        BridgeController.disableSecretRead()
        repo.lock()
    }

    fun wipeVaultAndRelock() {
        BridgeController.stopBridge(this)
        repo.wipeAllLocalData()
        ExpiryScheduler.setNextAlarm(this, null)
        renderLockOrUnlockedState()
    }

    private fun renderLockOrUnlockedState() {
        if (repo.isUnlocked) {
            binding.lockScreen.root.visibility = View.GONE
            binding.unlockedShell.visibility = View.VISIBLE
            updateBridgeNoNotifBanner()
            ensureFragmentsAttached()
        } else {
            binding.unlockedShell.visibility = View.GONE
            binding.lockScreen.root.visibility = View.VISIBLE
            refreshLockScreenUi()
        }
    }

    private fun ensureFragmentsAttached() {
        val fm = supportFragmentManager
        fm.executePendingTransactions() // finishes a removal queued by a recent lock
        if (vaultFragment == null) {
            val expiring = ExpiringFragment()
            val bridge = BridgeFragment()
            val settings = SettingsFragment()
            fm.beginTransaction()
                .add(R.id.fragmentContainer, VaultHomeFragment(), "vault")
                .add(R.id.fragmentContainer, expiring, "expiring")
                .hide(expiring)
                .add(R.id.fragmentContainer, bridge, "bridge")
                .hide(bridge)
                .add(R.id.fragmentContainer, settings, "settings")
                .hide(settings)
                .commitNow()
        }
    }

    // =========================================================================
    // Bottom Tab Navigation (instant swap + subtle 0.94 press scale)
    // =========================================================================

    private fun setupBottomTabs() {
        AkunMotion.attachPressScale(binding.tabVault, 0.94f)
        AkunMotion.attachPressScale(binding.tabExpiring, 0.94f)
        AkunMotion.attachPressScale(binding.tabBridge, 0.94f)
        AkunMotion.attachPressScale(binding.tabSettings, 0.94f)

        binding.tabVault.setOnClickListener { AkunHaptics.selection(it); selectTab("vault") }
        binding.tabExpiring.setOnClickListener { AkunHaptics.selection(it); selectTab("expiring") }
        binding.tabBridge.setOnClickListener { AkunHaptics.selection(it); selectTab("bridge") }
        binding.tabSettings.setOnClickListener { AkunHaptics.selection(it); selectTab("settings") }
    }

    fun selectTab(tab: String) {
        if (!repo.isUnlocked) return
        ensureFragmentsAttached()
        activeTab = tab

        val target = if (tab in TAB_TAGS) tab else "vault"
        val tx = supportFragmentManager.beginTransaction()
        TAB_TAGS.forEach { tag ->
            val frag = supportFragmentManager.findFragmentByTag(tag) ?: return@forEach
            if (tag == target) tx.show(frag) else tx.hide(frag)
        }
        tx.commitNow()

        val activeColor = ContextCompat.getColor(this, R.color.akun_accent)
        val inactiveColor = ContextCompat.getColor(this, R.color.akun_ink_2)

        binding.iconTabVault.setImageResource(
            if (tab == "vault") R.drawable.ic_tab_vault_filled else R.drawable.ic_tab_vault
        )
        binding.labelTabVault.setTextColor(if (tab == "vault") activeColor else inactiveColor)

        binding.iconTabExpiring.setImageResource(
            if (tab == "expiring") R.drawable.ic_tab_expiring_filled else R.drawable.ic_tab_expiring
        )
        binding.labelTabExpiring.setTextColor(if (tab == "expiring") activeColor else inactiveColor)

        binding.iconTabBridge.setImageResource(
            if (tab == "bridge") R.drawable.ic_tab_bridge_filled else R.drawable.ic_tab_bridge
        )
        binding.labelTabBridge.setTextColor(if (tab == "bridge") activeColor else inactiveColor)

        binding.iconTabSettings.setImageResource(
            if (tab == "settings") R.drawable.ic_tab_settings_filled else R.drawable.ic_tab_settings
        )
        binding.labelTabSettings.setTextColor(if (tab == "settings") activeColor else inactiveColor)

        refreshAllUnlockedTabs()
    }

    fun updateTabBadges(urgentExpiryCount: Int?, pendingConflictCount: Int?) {
        if (urgentExpiryCount != null) {
            binding.badgeTabExpiring.visibility = if (urgentExpiryCount > 0) View.VISIBLE else View.GONE
            binding.badgeTabExpiring.text = urgentExpiryCount.toString()
        }
        if (pendingConflictCount != null) {
            binding.badgeTabBridge.visibility = if (pendingConflictCount > 0) View.VISIBLE else View.GONE
            binding.badgeTabBridge.text = pendingConflictCount.toString()
        }
    }

    fun refreshAllUnlockedTabs() {
        if (!repo.isUnlocked) return
        vaultFragment?.refreshData()
        expiringFragment?.refreshData()
        bridgeFragment?.refreshData()
        settingsFragment?.refreshData()
    }

    // =========================================================================
    // Single-at-a-Time Vaul-Style Modal Sheet Host (LARGE & MEDIUM detents)
    // =========================================================================

    private fun setupSheetHost() {
        AkunMotion.attachPressScale(binding.btnSheetCancel)
        AkunMotion.attachPressScale(binding.btnSheetPrimary)

        binding.btnSheetCancel.setOnClickListener {
            AkunHaptics.selection(it)
            dismissSheet()
        }
        binding.sheetScrim.setOnClickListener {
            dismissSheet()
        }
        binding.sheetGrabberArea.setOnClickListener {
            dismissSheet()
        }
        binding.sheetCard.setOnClickListener { /* consume tap inside sheet */ }

        sheetController = VaulSheetController(
            sheetOverlay = binding.sheetOverlay,
            scrimView = binding.sheetScrim,
            sheetCard = binding.sheetCard,
            dragHandleViews = listOf(binding.sheetGrabberArea, binding.sheetHeaderBar),
            backgroundScaleTarget = binding.unlockedShell,
            onDismissed = {
                hideAllSecrets()
                binding.sheetBodyContainer.removeAllViews()
            }
        )
    }

    fun presentSheet(
        title: String,
        primaryLabel: String?,
        contentView: View,
        detent: VaulSheetController.Detent = VaulSheetController.Detent.LARGE,
        onPrimaryClick: (() -> Unit)? = null
    ) {
        hideAllSecrets()
        binding.txtSheetTitle.text = title
        if (primaryLabel != null && onPrimaryClick != null) {
            binding.btnSheetPrimary.visibility = View.VISIBLE
            binding.btnSheetPrimary.text = primaryLabel
            binding.btnSheetPrimary.setOnClickListener { onPrimaryClick() }
        } else {
            binding.btnSheetPrimary.visibility = View.INVISIBLE
            binding.btnSheetPrimary.setOnClickListener(null)
        }
        binding.sheetBodyContainer.removeAllViews()
        binding.sheetBodyContainer.addView(contentView)
        binding.sheetBodyScroll.scrollTo(0, 0)
        sheetController.show(detent)
    }

    fun dismissSheet(animated: Boolean = true) {
        hideAllSecrets()
        if (::sheetController.isInitialized && sheetController.isShowing) {
            sheetController.dismiss(animated)
        } else {
            binding.sheetOverlay.visibility = View.GONE
            binding.sheetBodyContainer.removeAllViews()
        }
    }

    // =========================================================================
    // Screen 3: Record Detail Sheet (LARGE detent)
    // =========================================================================

    fun openRecordDetailSheet(recordId: String) {
        val env = repo.getRecordDetail(recordId)
        val detail = env.data ?: return
        val sheetBinding = SheetRecordDetailBinding.inflate(LayoutInflater.from(this))

        val rtype = detail.text("record_type")
        val title = detail.text("title")
        val notes = detail.text("notes")

        sheetBinding.badgeDetailCategory.configureForRecordType(rtype)
        sheetBinding.txtDetailTitle.text = title
        sheetBinding.txtDetailSubtitle.setText(
            when (rtype) {
                "credential" -> R.string.type_credential
                "esim" -> R.string.filter_esim
                "vpn_proxy" -> R.string.type_vpn
                "subscription" -> R.string.type_subscription
                else -> R.string.type_note
            }
        )
        when (rtype) {
            "credential", "vpn_proxy" -> {
                sheetBinding.txtDetailSubtitle.background = ContextCompat.getDrawable(this, R.drawable.bg_pill_accent)
                sheetBinding.txtDetailSubtitle.setTextColor(ContextCompat.getColor(this, R.color.akun_accent))
            }
            "esim" -> {
                sheetBinding.txtDetailSubtitle.background = ContextCompat.getDrawable(this, R.drawable.bg_pill_ok)
                sheetBinding.txtDetailSubtitle.setTextColor(ContextCompat.getColor(this, R.color.akun_status_ok))
            }
            "subscription" -> {
                sheetBinding.txtDetailSubtitle.background = ContextCompat.getDrawable(this, R.drawable.bg_pill_warn)
                sheetBinding.txtDetailSubtitle.setTextColor(ContextCompat.getColor(this, R.color.akun_status_warn))
            }
            else -> {
                sheetBinding.txtDetailSubtitle.background = ContextCompat.getDrawable(this, R.drawable.bg_pill_neutral)
                sheetBinding.txtDetailSubtitle.setTextColor(ContextCompat.getColor(this, R.color.akun_ink_2))
            }
        }

        val fields = sheetBinding.detailFieldsContainer
        fields.removeAllViews()
        fields.clipToOutline = true
        AkunMotion.applyLightCardElevation(fields)

        val cred = detail.optJSONObject("credential")
        if (cred != null) {
            addDetailRow(fields, getString(R.string.label_service_name), cred.text("service_name"), monospace = false, copyable = false)
            if (cred.text("service_domain").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_service_domain), cred.text("service_domain"), monospace = false, copyable = true)
            }
            addDetailRow(fields, getString(R.string.label_email_username), cred.text("email_or_username"), monospace = false, copyable = true)
            if (cred.optBoolean("has_password", false)) {
                addSecretRow(fields, recordId, "password_secret", getString(R.string.label_password))
            }
            if (cred.optBoolean("has_totp", false)) {
                addTotpCodeRow(fields, recordId)
                addSecretRow(fields, recordId, "totp_secret", getString(R.string.label_totp))
            }
            if (cred.optBoolean("has_recovery_notes", false)) {
                addSecretRow(fields, recordId, "recovery_notes", getString(R.string.label_recovery_notes))
            }
        }

        val esim = detail.optJSONObject("esim")
        if (esim != null) {
            addDetailRow(fields, getString(R.string.label_carrier), esim.text("carrier_name"), monospace = false, copyable = false)
            addDetailRow(fields, getString(R.string.label_phone_e164), esim.text("phone_number_e164"), monospace = true, copyable = true)
            if (esim.text("iccid").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_iccid), esim.text("iccid"), monospace = true, copyable = true)
            }
            if (esim.text("eid").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_eid), esim.text("eid"), monospace = true, copyable = true)
            }
            if (esim.text("plan_name").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_plan_name), esim.text("plan_name"), monospace = false, copyable = false)
            }
            if (esim.text("expiry_local_date").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_expiry_date), esim.text("expiry_local_date"), monospace = false, copyable = false)
            }
        }

        val vpn = detail.optJSONObject("vpn_proxy")
        if (vpn != null) {
            addDetailRow(fields, getString(R.string.label_provider), vpn.text("provider_name"), monospace = false, copyable = false)
            if (vpn.text("protocol").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_protocol), vpn.text("protocol"), monospace = false, copyable = false)
            }
            if (vpn.text("endpoint_host").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_endpoint), vpn.text("endpoint_host"), monospace = true, copyable = true)
            }
            addDetailRow(fields, getString(R.string.label_expiry_date), vpn.text("expiry_local_date"), monospace = false, copyable = false)
            if (vpn.optBoolean("has_config_secret", false)) {
                addSecretRow(fields, recordId, "config_secret", getString(R.string.label_config_secret))
            }
        }

        val sub = detail.optJSONObject("subscription")
        if (sub != null) {
            addDetailRow(fields, getString(R.string.label_provider), sub.text("vendor_name"), monospace = false, copyable = false)
            addDetailRow(fields, getString(R.string.label_expiry_date), sub.text("expiry_local_date"), monospace = false, copyable = false)
        }

        if (notes.isNotBlank()) {
            addDetailRow(fields, getString(R.string.section_notes), notes, monospace = false, copyable = true)
        }

        // Linked Account or Reverse Linked Services (clipped cleanly inside bg_sheet_group_container)
        val linkedAcc = detail.optJSONObject("linked_account")
        val linkedServices = detail.optJSONArray("linked_services")
        sheetBinding.detailLinkedContainer.removeAllViews()
        sheetBinding.detailLinkedContainer.clipToOutline = true
        AkunMotion.applyLightCardElevation(sheetBinding.detailLinkedContainer)

        if (linkedAcc != null) {
            sheetBinding.txtDetailLinkedHeader.text = getString(R.string.section_linked_account)
            sheetBinding.txtDetailLinkedHeader.visibility = View.VISIBLE
            sheetBinding.detailLinkedContainer.visibility = View.VISIBLE
            addNavigableLinkRow(
                container = sheetBinding.detailLinkedContainer,
                recordType = linkedAcc.text("record_type").ifBlank { "credential" },
                title = linkedAcc.text("service_name"),
                subtitle = linkedAcc.text("email_or_username")
            ) {
                openRecordDetailSheet(linkedAcc.text("id"))
            }
        } else if (linkedServices != null && linkedServices.length() > 0) {
            sheetBinding.txtDetailLinkedHeader.text = getString(R.string.section_linked_services)
            sheetBinding.txtDetailLinkedHeader.visibility = View.VISIBLE
            sheetBinding.detailLinkedContainer.visibility = View.VISIBLE
            for (i in 0 until linkedServices.length()) {
                val svc = linkedServices.optJSONObject(i) ?: continue
                addNavigableLinkRow(
                    container = sheetBinding.detailLinkedContainer,
                    recordType = svc.text("record_type").ifBlank { "subscription" },
                    title = svc.text("provider").ifBlank { svc.text("title") },
                    subtitle = svc.text("identifier")
                ) {
                    openRecordDetailSheet(svc.text("id"))
                }
            }
        }

        // Archive with 8s Sonner-style UndoBarView (Undo over Confirm)
        AkunMotion.attachPressScale(sheetBinding.btnDetailArchive)
        sheetBinding.btnDetailArchive.setOnClickListener {
            AkunHaptics.impact(it)
            val del = repo.deleteRecord(recordId, hardDelete = false)
            if (del.ok) {
                ExpiryScheduler.enqueueImmediateSweep(this)
                dismissSheet()
                refreshAllUnlockedTabs()
                binding.undoBar.show(getString(R.string.msg_record_archived)) {
                    repo.restoreArchivedRecord(recordId)
                    ExpiryScheduler.enqueueImmediateSweep(this)
                    refreshAllUnlockedTabs()
                }
            }
        }

        presentSheet(
            title = getString(R.string.section_details),
            primaryLabel = getString(R.string.action_edit),
            contentView = sheetBinding.root,
            detent = VaulSheetController.Detent.LARGE
        ) {
            openRecordEditorSheet(detail)
        }
    }

    private fun createCompactActionPill(label: String): Button {
        val fixedWidth = resources.getDimensionPixelSize(R.dimen.button_min_width_copy)
        val touchH = resources.getDimensionPixelSize(R.dimen.touch_target_min)
        val padH = resources.getDimensionPixelSize(R.dimen.space_sm)
        return Button(this, null, 0, R.style.Akun_Button_PillCompact).apply {
            text = label
            isAllCaps = false
            maxLines = 1
            gravity = Gravity.CENTER
            minWidth = fixedWidth
            minimumWidth = fixedWidth
            minHeight = touchH
            minimumHeight = touchH
            setPadding(padH, 0, padH, 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                touchH
            )
            AkunMotion.attachPressScale(this)
        }
    }

    private fun addDetailRow(
        container: LinearLayout,
        label: String,
        value: String,
        monospace: Boolean,
        copyable: Boolean
    ) {
        if (container.childCount > 0) addHairline(container, resources.getDimensionPixelSize(R.dimen.space_md))
        val pad = resources.getDimensionPixelSize(R.dimen.space_md)
        val padV = resources.getDimensionPixelSize(R.dimen.space_sm)
        val padEnd = resources.getDimensionPixelSize(R.dimen.space_sm)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, padV, padEnd, padV)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = resources.getDimensionPixelSize(R.dimen.space_xs)
            }
        }
        val tvLabel = TextView(this, null, 0, R.style.Akun_Text_Meta).apply { text = label }
        val tvVal = TextView(
            this,
            null,
            0,
            if (monospace) R.style.Akun_Text_Monospace else R.style.Akun_Text_Body
        ).apply {
            text = value
            fontFeatureSettings = "tnum"
        }
        col.addView(tvLabel)
        col.addView(tvVal)
        row.addView(col)

        if (copyable) {
            val btnCopy = createCompactActionPill(getString(R.string.action_copy)).apply {
                setOnClickListener {
                    AkunHaptics.impact(it)
                    ClipboardGuard.copySensitive(this@MainActivity, label, value, repo.prefs.clipboardClearSec)
                    text = getString(R.string.state_copied)
                    mainHandler.postDelayed({ text = getString(R.string.action_copy) }, 2000L)
                }
            }
            row.addView(btnCopy)
        }
        container.addView(row)
    }

    private class MaskedRow(val label: TextView, val value: TextView, val reveal: Button, val copy: Button)

    /** Adds a row with a masked value and Reveal and Copy buttons that do nothing yet. */
    private fun addMaskedRow(container: LinearLayout, label: String): MaskedRow {
        if (container.childCount > 0) addHairline(container, resources.getDimensionPixelSize(R.dimen.space_md))
        val pad = resources.getDimensionPixelSize(R.dimen.space_md)
        val padV = resources.getDimensionPixelSize(R.dimen.space_sm)
        val padEnd = resources.getDimensionPixelSize(R.dimen.space_sm)
        val gap = resources.getDimensionPixelSize(R.dimen.space_2xs)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, padV, padEnd, padV)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = resources.getDimensionPixelSize(R.dimen.space_xs)
            }
        }
        val tvLabel = TextView(this, null, 0, R.style.Akun_Text_Meta).apply { text = label }
        val tvVal = TextView(this, null, 0, R.style.Akun_Text_Monospace).apply {
            text = SECRET_MASK
        }
        col.addView(tvLabel)
        col.addView(tvVal)
        row.addView(col)

        val btnReveal = createCompactActionPill(getString(R.string.action_reveal)).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = gap
        }
        val btnCopy = createCompactActionPill(getString(R.string.action_copy))
        row.addView(btnReveal)
        row.addView(btnCopy)
        container.addView(row)
        return MaskedRow(tvLabel, tvVal, btnReveal, btnCopy)
    }

    private fun addSecretRow(
        container: LinearLayout,
        recordId: String,
        fieldName: String,
        label: String
    ) {
        val row = addMaskedRow(container, label)
        var hide: (() -> Unit)? = null
        row.reveal.setOnClickListener {
            AkunHaptics.impact(it)
            val hideNow = hide
            if (hideNow != null) {
                visibleSecrets.remove(hideNow)
                hideNow()
            } else {
                repo.revealSecret(recordId, fieldName).onSuccess { buf ->
                    row.value.text = buf.asCharSequence()
                    row.reveal.setText(R.string.action_hide)
                    val mask = {
                        buf.close()
                        row.value.text = SECRET_MASK
                        row.reveal.setText(R.string.action_reveal)
                        hide = null
                    }
                    hide = mask
                    visibleSecrets.add(mask)
                }
            }
        }
        row.copy.setOnClickListener {
            AkunHaptics.impact(it)
            repo.revealSecret(recordId, fieldName).onSuccess { buf ->
                buf.use {
                    ClipboardGuard.copySensitive(this, label, it.asCharSequence(), repo.prefs.clipboardClearSec)
                }
                row.copy.setText(R.string.state_copied)
                mainHandler.postDelayed({ row.copy.setText(R.string.action_copy) }, 2000L)
            }
        }
    }

    /** Shows the current one-time code instead of the key it is worked out from. */
    private fun addTotpCodeRow(container: LinearLayout, recordId: String) {
        val label = getString(R.string.label_totp_code)
        val row = addMaskedRow(container, label)

        fun loadTotp(): Totp? {
            val totp = repo.revealSecret(recordId, "totp_secret").getOrNull()
                ?.use { Totp.parse(it.asCharSequence()) }
            if (totp == null) row.value.setText(R.string.err_totp_key)
            return totp
        }

        var hide: (() -> Unit)? = null
        row.reveal.setOnClickListener {
            AkunHaptics.impact(it)
            val hideNow = hide
            if (hideNow != null) {
                visibleSecrets.remove(hideNow)
                hideNow()
                return@setOnClickListener
            }
            val totp = loadTotp() ?: return@setOnClickListener
            val tick = object : Runnable {
                override fun run() {
                    val now = System.currentTimeMillis()
                    row.value.text = totp.codeAt(now)
                    row.label.text = getString(R.string.label_totp_code_left, totp.secondsLeft(now))
                    mainHandler.postDelayed(this, 1000L - now % 1000L)
                }
            }
            val mask = {
                mainHandler.removeCallbacks(tick)
                totp.close()
                row.value.text = SECRET_MASK
                row.label.text = label
                row.reveal.setText(R.string.action_reveal)
                hide = null
            }
            hide = mask
            visibleSecrets.add(mask)
            row.reveal.setText(R.string.action_hide)
            tick.run()
        }
        row.copy.setOnClickListener {
            AkunHaptics.impact(it)
            loadTotp()?.use { totp ->
                val code = totp.codeAt(System.currentTimeMillis())
                ClipboardGuard.copySensitive(this, label, code, repo.prefs.clipboardClearSec)
                row.copy.setText(R.string.state_copied)
                mainHandler.postDelayed({ row.copy.setText(R.string.action_copy) }, 2000L)
            }
        }
    }

    private fun addNavigableLinkRow(
        container: LinearLayout,
        recordType: String,
        title: String,
        subtitle: String,
        onTap: () -> Unit
    ) {
        val inset = resources.getDimensionPixelSize(R.dimen.space_md) +
            resources.getDimensionPixelSize(R.dimen.badge_size_md) +
            resources.getDimensionPixelSize(R.dimen.space_sm)
        if (container.childCount > 0) addHairline(container, inset)

        val v = LayoutInflater.from(this).inflate(R.layout.item_ledger_row, container, false)
        v.findViewById<SquircleIconBadgeView>(R.id.badgeRowCategory).configureForRecordType(recordType)
        v.findViewById<TextView>(R.id.txtRowTitle).text = title
        val sub = v.findViewById<TextView>(R.id.txtRowSubtitle)
        sub.text = subtitle
        sub.visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE
        v.findViewById<TextView>(R.id.txtRowTrailing).visibility = View.GONE
        v.findViewById<View>(R.id.rowDivider).visibility = View.GONE

        val root = v.findViewById<View>(R.id.rowRoot)
        root.background = ContextCompat.getDrawable(this, R.drawable.bg_row_selectable)
        root.setOnClickListener {
            AkunHaptics.selection(it)
            onTap()
        }
        container.addView(v)
    }

    private fun addHairline(container: LinearLayout, startMarginPx: Int) {
        val divider = View(this).apply {
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.akun_rule_subtle))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                resources.getDimensionPixelSize(R.dimen.hairline)
            ).apply {
                marginStart = startMarginPx
            }
        }
        container.addView(divider)
    }

    // =========================================================================
    // Screen 4: Record Editor Sheet (LARGE detent)
    // =========================================================================

    fun openRecordEditorSheet(existing: JSONObject?, presetType: String = "credential") {
        val ed = SheetRecordEditorBinding.inflate(LayoutInflater.from(this))
        var selectedType = existing?.text("record_type") ?: presetType
        var selectedMonths: Int? = null
        var editorSecretVisible = false

        val types = listOf(
            "credential" to R.string.filter_credentials,
            "esim" to R.string.filter_esim,
            "vpn_proxy" to R.string.filter_vpn,
            "subscription" to R.string.filter_subscriptions,
            "note" to R.string.filter_notes
        )

        fun applyTypeVisibility() {
            ed.txtEditorError.text = ""
            when (selectedType) {
                "credential" -> {
                    ed.lblEditorPrimary.setText(R.string.label_service_name)
                    ed.editEditorPrimary.setHint(R.string.hint_service_name)
                    ed.groupEditorSecondary.visibility = View.VISIBLE
                    ed.lblEditorSecondary.setText(R.string.label_email_username)
                    ed.editEditorSecondary.setHint(R.string.hint_email_username)
                    ed.editEditorSecondary.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                    ed.groupEditorDomain.visibility = View.VISIBLE
                    ed.lblEditorDomain.setText(R.string.label_service_domain)
                    ed.editEditorDomain.setHint(R.string.hint_service_domain)
                    ed.editEditorDomain.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    ed.groupEditorLinkAndExpiry.visibility = View.GONE
                    ed.groupEditorSecret.visibility = View.VISIBLE
                    ed.lblEditorSecret.setText(R.string.label_password)
                    ed.editEditorSecret.setHint(
                        if (existing != null) R.string.hint_secret_keep_current else R.string.hint_secret_new_password
                    )
                }
                "esim" -> {
                    ed.lblEditorPrimary.setText(R.string.label_carrier)
                    ed.editEditorPrimary.setHint(R.string.hint_carrier)
                    ed.groupEditorSecondary.visibility = View.VISIBLE
                    ed.lblEditorSecondary.setText(R.string.label_phone_e164)
                    ed.editEditorSecondary.setHint(R.string.hint_phone_e164)
                    ed.editEditorSecondary.inputType = InputType.TYPE_CLASS_PHONE
                    ed.groupEditorDomain.visibility = View.VISIBLE
                    ed.lblEditorDomain.setText(R.string.label_iccid)
                    ed.editEditorDomain.setHint(R.string.hint_iccid)
                    ed.editEditorDomain.inputType = InputType.TYPE_CLASS_TEXT
                    ed.groupEditorLinkAndExpiry.visibility = View.VISIBLE
                    ed.groupEditorLinkedEmail.visibility = View.VISIBLE
                    ed.groupEditorExpiry.visibility = View.VISIBLE
                    ed.groupEditorSecret.visibility = View.GONE
                }
                "vpn_proxy" -> {
                    ed.lblEditorPrimary.setText(R.string.label_provider)
                    ed.editEditorPrimary.setHint(R.string.hint_provider)
                    ed.groupEditorSecondary.visibility = View.VISIBLE
                    ed.lblEditorSecondary.setText(R.string.label_protocol)
                    ed.editEditorSecondary.setHint(R.string.hint_protocol)
                    ed.editEditorSecondary.inputType = InputType.TYPE_CLASS_TEXT
                    ed.groupEditorDomain.visibility = View.VISIBLE
                    ed.lblEditorDomain.setText(R.string.label_endpoint)
                    ed.editEditorDomain.setHint(R.string.hint_endpoint)
                    ed.editEditorDomain.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                    ed.groupEditorLinkAndExpiry.visibility = View.VISIBLE
                    ed.groupEditorLinkedEmail.visibility = View.VISIBLE
                    ed.groupEditorExpiry.visibility = View.VISIBLE
                    ed.groupEditorSecret.visibility = View.VISIBLE
                    ed.lblEditorSecret.setText(R.string.label_config_secret)
                    ed.editEditorSecret.setHint(
                        if (existing != null) R.string.hint_secret_keep_current else R.string.hint_secret_config
                    )
                }
                "subscription" -> {
                    ed.lblEditorPrimary.setText(R.string.label_provider)
                    ed.editEditorPrimary.setHint(R.string.hint_plan_vendor)
                    ed.groupEditorSecondary.visibility = View.GONE
                    ed.groupEditorDomain.visibility = View.GONE
                    ed.groupEditorLinkAndExpiry.visibility = View.VISIBLE
                    ed.groupEditorLinkedEmail.visibility = View.VISIBLE
                    ed.groupEditorExpiry.visibility = View.VISIBLE
                    ed.groupEditorSecret.visibility = View.GONE
                }
                else -> {
                    ed.lblEditorPrimary.setText(R.string.label_title)
                    ed.editEditorPrimary.setHint(R.string.hint_note_title)
                    ed.groupEditorSecondary.visibility = View.GONE
                    ed.groupEditorDomain.visibility = View.GONE
                    ed.groupEditorLinkAndExpiry.visibility = View.GONE
                    ed.groupEditorSecret.visibility = View.GONE
                }
            }
            val forLogin = if (selectedType == "credential") View.VISIBLE else View.GONE
            ed.groupEditorGenerator.visibility = forLogin
            ed.groupEditorTotp.visibility = forLogin
        }

        ed.editorTypeSegment.setSegments(
            segments = types.map { (key, res) -> IosSegmentedControl.Segment(key, getString(res)) },
            initialKey = selectedType
        )
        ed.editorTypeSegment.setSegmentsEnabled(existing == null)
        ed.editorTypeSegment.onSegmentSelected = { key ->
            selectedType = key
            applyTypeVisibility()
        }

        val existingDurationMonths = when (selectedType) {
            "vpn_proxy" -> existing?.optJSONObject("vpn_proxy")?.optInt("plan_duration_months", 0)
            "subscription" -> existing?.optJSONObject("subscription")?.optInt("plan_duration_months", 0)
            else -> null
        }?.takeIf { it > 0 }
        val durations = listOf(
            "1" to R.string.dur_1m,
            "3" to R.string.dur_3m,
            "6" to R.string.dur_6m,
            "12" to R.string.dur_1y
        )
        ed.editorDurationSegment.setSegments(
            segments = durations.map { (key, res) -> IosSegmentedControl.Segment(key, getString(res)) },
            initialKey = existingDurationMonths?.toString()
        )
        ed.editorDurationSegment.onSegmentSelected = { key ->
            val months = key.toIntOrNull()
            if (months != null) {
                selectedMonths = months
                val computed = LocalDate.now().plusMonths(months.toLong()).toString()
                ed.editEditorExpiryDate.setText(computed)
            }
        }

        ed.btnToggleEditorSecret.setOnClickListener {
            AkunHaptics.selection(it)
            editorSecretVisible = !editorSecretVisible
            applyPasswordVisibility(ed.editEditorSecret, ed.btnToggleEditorSecret, editorSecretVisible, monospace = true)
        }

        var generatedLength = PasswordGenerator.DEFAULT_LENGTH
        fun fillGeneratedPassword() {
            val chars = PasswordGenerator.generate(generatedLength, ed.switchGeneratorSymbols.isChecked)
            ed.editEditorSecret.setText(chars, 0, chars.size)
            PasswordGenerator.zero(chars)
            editorSecretVisible = true
            applyPasswordVisibility(ed.editEditorSecret, ed.btnToggleEditorSecret, visible = true, monospace = true)
            ed.groupGeneratorOptions.visibility = View.VISIBLE
        }
        ed.switchGeneratorSymbols.setChecked(true, animate = false)
        ed.switchGeneratorSymbols.setOnCheckedChangeListener { btn, _ ->
            AkunHaptics.selection(btn)
            fillGeneratedPassword()
        }
        ed.generatorLengthSegment.setSegments(
            segments = PasswordGenerator.LENGTHS.map { IosSegmentedControl.Segment(it.toString(), it.toString()) },
            initialKey = generatedLength.toString()
        )
        ed.generatorLengthSegment.onSegmentSelected = { key ->
            generatedLength = key.toInt()
            fillGeneratedPassword()
        }
        AkunMotion.attachPressScale(ed.btnGeneratePassword)
        ed.btnGeneratePassword.setOnClickListener {
            AkunHaptics.impact(it)
            fillGeneratedPassword()
        }
        if (existing?.optJSONObject("credential")?.optBoolean("has_totp", false) == true) {
            ed.editEditorTotp.setHint(R.string.hint_secret_keep_current)
        }

        // Prepopulate non-secret fields when editing (NEVER prepopulate password per Apple HIG entering-data.md)
        if (existing != null) {
            ed.editEditorNotes.setText(existing.text("notes"))
            existing.optJSONObject("linked_account")?.text("email_or_username")?.let {
                ed.editEditorLinkedEmail.setText(it)
            }
            when (selectedType) {
                "credential" -> {
                    val c = existing.optJSONObject("credential")
                    ed.editEditorPrimary.setText(c?.text("service_name") ?: existing.text("title"))
                    ed.editEditorSecondary.setText(c?.text("email_or_username") ?: "")
                    ed.editEditorDomain.setText(c?.text("service_domain") ?: "")
                }
                "esim" -> {
                    val e = existing.optJSONObject("esim")
                    ed.editEditorPrimary.setText(e?.text("carrier_name") ?: existing.text("title"))
                    ed.editEditorSecondary.setText(e?.text("phone_number_e164") ?: "")
                    ed.editEditorDomain.setText(e?.text("iccid") ?: "")
                    ed.editEditorExpiryDate.setText(e?.text("expiry_local_date") ?: "")
                }
                "vpn_proxy" -> {
                    val v = existing.optJSONObject("vpn_proxy")
                    ed.editEditorPrimary.setText(v?.text("provider_name") ?: existing.text("title"))
                    ed.editEditorSecondary.setText(v?.text("protocol") ?: "")
                    ed.editEditorDomain.setText(v?.text("endpoint_host") ?: "")
                    ed.editEditorExpiryDate.setText(v?.text("expiry_local_date") ?: "")
                }
                "subscription" -> {
                    val s = existing.optJSONObject("subscription")
                    ed.editEditorPrimary.setText(s?.text("vendor_name") ?: existing.text("title"))
                    ed.editEditorExpiryDate.setText(s?.text("expiry_local_date") ?: "")
                }
                else -> {
                    ed.editEditorPrimary.setText(existing.text("title"))
                }
            }
        }
        applyTypeVisibility()

        val originalPrimary = ed.editEditorPrimary.text?.toString()?.trim().orEmpty()
        val originalLinkedEmail = ed.editEditorLinkedEmail.text?.toString()?.trim().orEmpty()

        val sheetTitle = if (existing == null) getString(R.string.sheet_new_record) else getString(R.string.sheet_edit_record)
        presentSheet(
            title = sheetTitle,
            primaryLabel = getString(R.string.action_save),
            contentView = ed.root,
            detent = VaulSheetController.Detent.LARGE
        ) {
            val primary = ed.editEditorPrimary.text?.toString()?.trim() ?: ""
            if (primary.isEmpty()) {
                AkunHaptics.reject(ed.editEditorPrimary)
                AkunMotion.shakeReject(ed.cardEditorIdentity)
                ed.txtEditorError.text = getString(R.string.err_editor_title_required)
                return@presentSheet
            }

            val totpKey = ed.editEditorTotp.text?.toString()?.trim().orEmpty()
            if (selectedType == "credential" && totpKey.isNotEmpty()) {
                val parsed = Totp.parse(totpKey)
                if (parsed == null) {
                    AkunHaptics.reject(ed.editEditorTotp)
                    AkunMotion.shakeReject(ed.groupEditorTotp)
                    ed.txtEditorError.setText(R.string.err_totp_key)
                    return@presentSheet
                }
                parsed.close()
            }

            // An omitted field stays as it is in the vault and an empty one is cleared.
            fun JSONObject.putLinkedEmailIfChanged() {
                val linked = ed.editEditorLinkedEmail.text?.toString()?.trim().orEmpty()
                if (linked != originalLinkedEmail) put("linked_email", linked)
            }
            val payload = JSONObject().apply {
                existing?.text("id")?.takeIf { it.isNotBlank() }?.let { put("record_id", it) }
                put("record_type", selectedType)
                // Keep a title that was set separately, for example by the PC client.
                val customTitle = existing != null && existing.text("title") != originalPrimary
                if (!customTitle || selectedType == "note") put("title", primary)
                put("notes", ed.editEditorNotes.text?.toString() ?: "")

                when (selectedType) {
                    "credential" -> {
                        put("service_name", primary)
                        put("email_or_username", ed.editEditorSecondary.text?.toString()?.trim() ?: "")
                        put("service_domain", ed.editEditorDomain.text?.toString()?.trim() ?: "")
                        val secret = ed.editEditorSecret.text?.toString()
                        if (!secret.isNullOrEmpty()) put("password_secret", secret)
                        if (totpKey.isNotEmpty()) put("totp_secret", totpKey)
                    }
                    "esim" -> {
                        put("carrier_name", primary)
                        put("phone_number_e164", ed.editEditorSecondary.text?.toString()?.trim() ?: "")
                        put("iccid", ed.editEditorDomain.text?.toString()?.trim() ?: "")
                        putLinkedEmailIfChanged()
                        put("expiry_local_date", ed.editEditorExpiryDate.text?.toString()?.trim() ?: "")
                    }
                    "vpn_proxy" -> {
                        put("provider_name", primary)
                        put("protocol", ed.editEditorSecondary.text?.toString()?.trim() ?: "")
                        put("endpoint_host", ed.editEditorDomain.text?.toString()?.trim() ?: "")
                        putLinkedEmailIfChanged()
                        val exp = ed.editEditorExpiryDate.text?.toString()?.trim() ?: ""
                        if (exp.isNotEmpty()) put("expiry_local_date", exp)
                        selectedMonths?.let { put("plan_duration_months", it) }
                        if (exp.isEmpty() && selectedMonths == null && existing == null) put("plan_duration_months", 1)
                        val cfg = ed.editEditorSecret.text?.toString()
                        if (!cfg.isNullOrEmpty()) put("config_secret", cfg)
                    }
                    "subscription" -> {
                        put("provider_name", primary)
                        putLinkedEmailIfChanged()
                        val exp = ed.editEditorExpiryDate.text?.toString()?.trim() ?: ""
                        if (exp.isNotEmpty()) put("expiry_local_date", exp)
                        selectedMonths?.let { put("plan_duration_months", it) }
                        if (exp.isEmpty() && selectedMonths == null && existing == null) put("plan_duration_months", 1)
                    }
                }
            }

            val res = repo.upsertRecord(payload)
            if (res.ok) {
                AkunHaptics.confirm(binding.btnSheetPrimary)
                if (selectedType in listOf("esim", "vpn_proxy", "subscription")) {
                    requestNotificationPermissionContextually()
                    ExpiryScheduler.ensurePeriodicSweep(this)
                    ExpiryScheduler.enqueueImmediateSweep(this)
                }
                dismissSheet()
                refreshAllUnlockedTabs()
            } else {
                AkunHaptics.reject(binding.btnSheetPrimary)
                ed.txtEditorError.text = res.userMessage(this, R.string.err_editor_save_failed)
            }
        }
    }

    companion object {
        /** Same rule as MIN_PASSPHRASE_CHARS in akun-ffi. Existing shorter passphrases still open. */
        const val MIN_PASSPHRASE_CHARS = 10
        private const val MAX_BACKUP_BYTES = 64 * 1024 * 1024
        private const val STATE_ACTIVE_TAB = "active_tab"
        private const val STATE_RESTORE_URI = "restore_uri"
        private const val SECRET_MASK = "••••••••••••"
        private val TAB_TAGS = listOf("vault", "expiring", "bridge", "settings")
    }
}
