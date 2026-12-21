package id.pribadi.akun.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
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
import id.pribadi.akun.AkunApp
import id.pribadi.akun.R
import id.pribadi.akun.bridge.BridgeController
import id.pribadi.akun.core.SecretBuffer
import id.pribadi.akun.core.VaultRepository
import id.pribadi.akun.databinding.ActivityMainBinding
import id.pribadi.akun.databinding.SheetRecordDetailBinding
import id.pribadi.akun.databinding.SheetRecordEditorBinding
import id.pribadi.akun.reminder.ExpiryScheduler
import id.pribadi.akun.reminder.NotificationPrivacy
import id.pribadi.akun.security.ClipboardGuard
import id.pribadi.akun.security.WindowSecurity
import id.pribadi.akun.ui.components.AkunMotion
import id.pribadi.akun.ui.components.IosSegmentedControl
import id.pribadi.akun.ui.components.SquircleIconBadgeView
import id.pribadi.akun.ui.components.VaulSheetController
import org.json.JSONObject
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

    private val activeSecretBuffers = mutableListOf<SecretBuffer>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val vaultFragment = VaultHomeFragment()
    private val expiringFragment = ExpiringFragment()
    private val bridgeFragment = BridgeFragment()
    private val settingsFragment = SettingsFragment()

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ ->
        updateBridgeNoNotifBanner()
        if (expiringFragment.isAdded) expiringFragment.refreshData()
    }

    private val exportVaultLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri ->
        if (uri != null && repo.vaultFile.exists()) {
            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    repo.vaultFile.inputStream().use { inp -> inp.copyTo(out) }
                }
                settingsFragment.showStatus(getString(R.string.msg_backup_exported))
            } catch (_: Exception) {
                settingsFragment.showStatus(getString(R.string.msg_backup_export_failed))
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowSecurity.apply(this, repo.prefs.flagSecureEnabled)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        configureEdgeToEdge()

        pendingRouteTab = intent?.getStringExtra(NotificationPrivacy.EXTRA_TARGET_TAB)

        setupLockScreen()
        setupBottomTabs()
        setupSheetHost()

        AkunMotion.attachPressScale(binding.btnBannerStopBridge)
        binding.btnBannerStopBridge.setOnClickListener {
            AkunHaptics.impact(it)
            BridgeController.stopBridge(this)
            updateBridgeNoNotifBanner()
            if (bridgeFragment.isAdded) bridgeFragment.refreshData()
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

        renderLockOrUnlockedState()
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
        if (hasFocus) {
            ClipboardGuard.checkExpiredOnFocus(this)
        }
    }

    override fun onStop() {
        super.onStop()
        closeAllSecretBuffers()
    }

    override fun onResume() {
        super.onResume()
        WindowSecurity.apply(this, repo.prefs.flagSecureEnabled)
        if (repo.isUnlocked && repo.autoLockIfExpired()) {
            BridgeController.disableSecretRead()
            renderLockOrUnlockedState()
        } else if (repo.isUnlocked) {
            updateBridgeNoNotifBanner()
            refreshAllUnlockedTabs()
        } else {
            refreshLockScreenUi()
        }
    }

    private fun closeAllSecretBuffers() {
        activeSecretBuffers.forEach { buf ->
            try {
                buf.close()
            } catch (_: Exception) {
            }
        }
        activeSecretBuffers.clear()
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
        isFirstRunCreate = !vaultExists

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
                        "$pendingSealed PC update${if (pendingSealed == 1) "" else "s"} queued for unlock"
                    lock.lockContextBanner.visibility = View.VISIBLE
                }
                else -> {
                    lock.lockContextBanner.visibility = View.GONE
                }
            }
        }
    }

    private fun onLockPrimaryClicked() {
        val lock = binding.lockScreen
        val passBytes = SecretBuffer.extractAndClearEditable(lock.editPassphrase.text)
        if (passBytes.isEmpty()) {
            showLockError(getString(R.string.err_passphrase_empty))
            return
        }

        if (isFirstRunCreate) {
            val confirmBytes = SecretBuffer.extractAndClearEditable(lock.editConfirmPassphrase.text)
            try {
                if (passBytes.size < 6) {
                    showLockError(getString(R.string.err_passphrase_short))
                    return
                }
                if (!passBytes.contentEquals(confirmBytes)) {
                    showLockError(getString(R.string.err_passphrase_mismatch))
                    return
                }
            } finally {
                Arrays.fill(confirmBytes, 0.toByte())
            }
            val env = repo.createVault(passBytes)
            if (env.ok) {
                AkunHaptics.confirm(lock.btnLockPrimary)
                onVaultUnlocked(pendingConflicts = 0)
            } else {
                showLockError(env.errorMessage ?: getString(R.string.err_vault_create))
            }
        } else {
            val env = repo.unlockWithPassphrase(passBytes)
            if (env.ok) {
                AkunHaptics.confirm(lock.btnLockPrimary)
                repo.prefs.biometricInvalidatedNotice = false
                val conflicts = env.data?.optInt("pending_conflicts", 0) ?: 0
                onVaultUnlocked(pendingConflicts = conflicts)
            } else {
                showLockError(env.errorMessage ?: getString(R.string.err_passphrase_wrong))
            }
        }
    }

    private fun triggerBiometricUnlock() {
        repo.bioManager.authenticateForUnlock(
            activity = this,
            title = getString(R.string.bio_prompt_title),
            subtitle = getString(R.string.bio_prompt_subtitle),
            negativeText = getString(R.string.bio_prompt_negative),
            onDekUnwrapped = { dek ->
                val env = repo.unlockWithDek(dek)
                if (env.ok) {
                    AkunHaptics.confirm(binding.lockScreen.btnUseBiometrics)
                    val conflicts = env.data?.optInt("pending_conflicts", 0) ?: 0
                    onVaultUnlocked(pendingConflicts = conflicts)
                } else {
                    showLockError(env.errorMessage ?: getString(R.string.err_bio_unlock))
                }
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

    private fun onVaultUnlocked(pendingConflicts: Int) {
        ExpiryScheduler.ensurePeriodicSweep(this)
        renderLockOrUnlockedState()
        updateTabBadges(urgentExpiryCount = null, pendingConflictCount = pendingConflicts)
        val route = pendingRouteTab
        pendingRouteTab = null
        if (!route.isNullOrBlank()) {
            selectTab(route)
        } else {
            selectTab(activeTab)
        }
    }

    fun lockVaultNow() {
        closeAllSecretBuffers()
        dismissSheet(animated = false)
        binding.undoBar.hide()
        BridgeController.disableSecretRead()
        repo.lock()
        renderLockOrUnlockedState()
    }

    fun wipeVaultAndRelock() {
        closeAllSecretBuffers()
        dismissSheet(animated = false)
        BridgeController.stopBridge(this)
        repo.wipeAllLocalData()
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
        if (fm.findFragmentByTag("vault") == null) {
            fm.beginTransaction()
                .add(R.id.fragmentContainer, vaultFragment, "vault")
                .add(R.id.fragmentContainer, expiringFragment, "expiring")
                .hide(expiringFragment)
                .add(R.id.fragmentContainer, bridgeFragment, "bridge")
                .hide(bridgeFragment)
                .add(R.id.fragmentContainer, settingsFragment, "settings")
                .hide(settingsFragment)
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

        val target: Fragment = when (tab) {
            "expiring" -> expiringFragment
            "bridge" -> bridgeFragment
            "settings" -> settingsFragment
            else -> vaultFragment
        }
        val tx = supportFragmentManager.beginTransaction()
        listOf(vaultFragment, expiringFragment, bridgeFragment, settingsFragment).forEach { frag ->
            if (frag === target) tx.show(frag) else tx.hide(frag)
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
        if (vaultFragment.isAdded) vaultFragment.refreshData()
        if (expiringFragment.isAdded) expiringFragment.refreshData()
        if (bridgeFragment.isAdded) bridgeFragment.refreshData()
        if (settingsFragment.isAdded) settingsFragment.refreshData()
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
                closeAllSecretBuffers()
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
        closeAllSecretBuffers()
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
        closeAllSecretBuffers()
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

        val rtype = detail.optString("record_type")
        val title = detail.optString("title")
        val notes = detail.optString("notes", "")

        sheetBinding.badgeDetailCategory.configureForRecordType(rtype)
        sheetBinding.txtDetailTitle.text = title
        sheetBinding.txtDetailSubtitle.text = when (rtype) {
            "credential" -> "Credential"
            "esim" -> "eSIM"
            "vpn_proxy" -> "VPN or proxy"
            "subscription" -> "Subscription"
            else -> "Encrypted note"
        }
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
            addDetailRow(fields, getString(R.string.label_service_name), cred.optString("service_name"), monospace = false, copyable = false)
            if (cred.optString("service_domain").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_service_domain), cred.optString("service_domain"), monospace = false, copyable = true)
            }
            addDetailRow(fields, getString(R.string.label_email_username), cred.optString("email_or_username"), monospace = false, copyable = true)
            if (cred.optBoolean("has_password", false)) {
                addSecretRow(fields, recordId, "password_secret", getString(R.string.label_password))
            }
            if (cred.optBoolean("has_totp", false)) {
                addSecretRow(fields, recordId, "totp_secret", getString(R.string.label_totp))
            }
        }

        val esim = detail.optJSONObject("esim")
        if (esim != null) {
            addDetailRow(fields, getString(R.string.label_carrier), esim.optString("carrier_name"), monospace = false, copyable = false)
            addDetailRow(fields, getString(R.string.label_phone_e164), esim.optString("phone_number_e164"), monospace = true, copyable = true)
            if (esim.optString("iccid").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_iccid), esim.optString("iccid"), monospace = true, copyable = true)
            }
            if (esim.optString("plan_name").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_plan_name), esim.optString("plan_name"), monospace = false, copyable = false)
            }
            if (esim.optString("expiry_local_date").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_expiry_date), esim.optString("expiry_local_date"), monospace = false, copyable = false)
            }
        }

        val vpn = detail.optJSONObject("vpn_proxy")
        if (vpn != null) {
            addDetailRow(fields, getString(R.string.label_provider), vpn.optString("provider_name"), monospace = false, copyable = false)
            if (vpn.optString("protocol").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_protocol), vpn.optString("protocol"), monospace = false, copyable = false)
            }
            if (vpn.optString("endpoint_host").isNotBlank()) {
                addDetailRow(fields, getString(R.string.label_endpoint), vpn.optString("endpoint_host"), monospace = true, copyable = true)
            }
            addDetailRow(fields, getString(R.string.label_expiry_date), vpn.optString("expiry_local_date"), monospace = false, copyable = false)
            if (vpn.optBoolean("has_config_secret", false)) {
                addSecretRow(fields, recordId, "config_secret", getString(R.string.label_config_secret))
            }
        }

        val sub = detail.optJSONObject("subscription")
        if (sub != null) {
            addDetailRow(fields, getString(R.string.label_provider), sub.optString("vendor_name"), monospace = false, copyable = false)
            addDetailRow(fields, getString(R.string.label_expiry_date), sub.optString("expiry_local_date"), monospace = false, copyable = false)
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
                recordType = linkedAcc.optString("record_type", "credential"),
                title = linkedAcc.optString("service_name"),
                subtitle = linkedAcc.optString("email_or_username")
            ) {
                openRecordDetailSheet(linkedAcc.optString("id"))
            }
        } else if (linkedServices != null && linkedServices.length() > 0) {
            sheetBinding.txtDetailLinkedHeader.text = getString(R.string.section_linked_services)
            sheetBinding.txtDetailLinkedHeader.visibility = View.VISIBLE
            sheetBinding.detailLinkedContainer.visibility = View.VISIBLE
            for (i in 0 until linkedServices.length()) {
                val svc = linkedServices.optJSONObject(i) ?: continue
                addNavigableLinkRow(
                    container = sheetBinding.detailLinkedContainer,
                    recordType = svc.optString("record_type", "subscription"),
                    title = svc.optString("provider", svc.optString("title")),
                    subtitle = svc.optString("identifier")
                ) {
                    openRecordDetailSheet(svc.optString("id"))
                }
            }
        }

        // Archive with 8s Sonner-style UndoBarView (Undo over Confirm)
        AkunMotion.attachPressScale(sheetBinding.btnDetailArchive)
        sheetBinding.btnDetailArchive.setOnClickListener {
            AkunHaptics.impact(it)
            val del = repo.deleteRecord(recordId, hardDelete = false)
            if (del.ok) {
                dismissSheet()
                refreshAllUnlockedTabs()
                binding.undoBar.show(getString(R.string.msg_record_archived)) {
                    repo.restoreArchivedRecord(recordId)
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

    private fun addSecretRow(
        container: LinearLayout,
        recordId: String,
        fieldName: String,
        label: String
    ) {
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
            text = "••••••••••••"
        }
        col.addView(tvLabel)
        col.addView(tvVal)
        row.addView(col)

        var revealedBuf: SecretBuffer? = null
        val btnReveal = createCompactActionPill(getString(R.string.action_reveal)).apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = gap
            setOnClickListener {
                AkunHaptics.impact(it)
                if (revealedBuf == null) {
                    repo.revealSecret(recordId, fieldName).onSuccess { buf ->
                        revealedBuf = buf
                        activeSecretBuffers.add(buf)
                        tvVal.text = buf.asCharSequence()
                        text = getString(R.string.action_hide)
                    }
                } else {
                    revealedBuf?.close()
                    revealedBuf = null
                    tvVal.text = "••••••••••••"
                    text = getString(R.string.action_reveal)
                }
            }
        }
        val btnCopy = createCompactActionPill(getString(R.string.action_copy)).apply {
            setOnClickListener {
                AkunHaptics.impact(it)
                repo.revealSecret(recordId, fieldName).onSuccess { buf ->
                    buf.use {
                        ClipboardGuard.copySensitive(
                            this@MainActivity,
                            label,
                            it.asCharSequence(),
                            repo.prefs.clipboardClearSec
                        )
                    }
                    text = getString(R.string.state_copied)
                    mainHandler.postDelayed({ text = getString(R.string.action_copy) }, 2000L)
                }
            }
        }
        row.addView(btnReveal)
        row.addView(btnCopy)
        container.addView(row)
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
        var selectedType = existing?.optString("record_type") ?: presetType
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

        // Prepopulate non-secret fields when editing (NEVER prepopulate password per Apple HIG entering-data.md)
        if (existing != null) {
            ed.editEditorNotes.setText(existing.optString("notes", ""))
            existing.optJSONObject("linked_account")?.optString("email_or_username")?.let {
                ed.editEditorLinkedEmail.setText(it)
            }
            when (selectedType) {
                "credential" -> {
                    val c = existing.optJSONObject("credential")
                    ed.editEditorPrimary.setText(c?.optString("service_name") ?: existing.optString("title"))
                    ed.editEditorSecondary.setText(c?.optString("email_or_username") ?: "")
                    ed.editEditorDomain.setText(c?.optString("service_domain") ?: "")
                }
                "esim" -> {
                    val e = existing.optJSONObject("esim")
                    ed.editEditorPrimary.setText(e?.optString("carrier_name") ?: existing.optString("title"))
                    ed.editEditorSecondary.setText(e?.optString("phone_number_e164") ?: "")
                    ed.editEditorDomain.setText(e?.optString("iccid") ?: "")
                    ed.editEditorExpiryDate.setText(e?.optString("expiry_local_date") ?: "")
                }
                "vpn_proxy" -> {
                    val v = existing.optJSONObject("vpn_proxy")
                    ed.editEditorPrimary.setText(v?.optString("provider_name") ?: existing.optString("title"))
                    ed.editEditorSecondary.setText(v?.optString("protocol") ?: "")
                    ed.editEditorDomain.setText(v?.optString("endpoint_host") ?: "")
                    ed.editEditorExpiryDate.setText(v?.optString("expiry_local_date") ?: "")
                }
                "subscription" -> {
                    val s = existing.optJSONObject("subscription")
                    ed.editEditorPrimary.setText(s?.optString("vendor_name") ?: existing.optString("title"))
                    ed.editEditorExpiryDate.setText(s?.optString("expiry_local_date") ?: "")
                }
                else -> {
                    ed.editEditorPrimary.setText(existing.optString("title"))
                }
            }
        }
        applyTypeVisibility()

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

            val payload = JSONObject().apply {
                existing?.optString("id")?.takeIf { it.isNotBlank() }?.let { put("record_id", it) }
                put("record_type", selectedType)
                put("title", primary)
                put("notes", ed.editEditorNotes.text?.toString() ?: "")

                when (selectedType) {
                    "credential" -> {
                        put("service_name", primary)
                        put("email_or_username", ed.editEditorSecondary.text?.toString()?.trim() ?: "")
                        put("service_domain", ed.editEditorDomain.text?.toString()?.trim() ?: "")
                        val secret = ed.editEditorSecret.text?.toString()
                        if (!secret.isNullOrEmpty()) put("password_secret", secret)
                    }
                    "esim" -> {
                        put("carrier_name", primary)
                        put("phone_number_e164", ed.editEditorSecondary.text?.toString()?.trim() ?: "")
                        ed.editEditorDomain.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { put("iccid", it) }
                        ed.editEditorLinkedEmail.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { put("linked_email", it) }
                        ed.editEditorExpiryDate.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { put("expiry_local_date", it) }
                    }
                    "vpn_proxy" -> {
                        put("provider_name", primary)
                        ed.editEditorSecondary.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { put("protocol", it) }
                        ed.editEditorDomain.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { put("endpoint_host", it) }
                        ed.editEditorLinkedEmail.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { put("linked_email", it) }
                        val exp = ed.editEditorExpiryDate.text?.toString()?.trim() ?: ""
                        if (exp.isNotEmpty()) put("expiry_local_date", exp)
                        selectedMonths?.let { put("plan_duration_months", it) }
                        if (exp.isEmpty() && selectedMonths == null) put("plan_duration_months", 1)
                        val cfg = ed.editEditorSecret.text?.toString()
                        if (!cfg.isNullOrEmpty()) put("config_secret", cfg)
                    }
                    "subscription" -> {
                        put("provider_name", primary)
                        ed.editEditorLinkedEmail.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { put("linked_email", it) }
                        val exp = ed.editEditorExpiryDate.text?.toString()?.trim() ?: ""
                        if (exp.isNotEmpty()) put("expiry_local_date", exp)
                        selectedMonths?.let { put("plan_duration_months", it) }
                        if (exp.isEmpty() && selectedMonths == null) put("plan_duration_months", 1)
                    }
                }
            }

            val res = repo.upsertRecord(payload)
            if (res.ok) {
                AkunHaptics.confirm(binding.btnSheetPrimary)
                if (selectedType in listOf("esim", "vpn_proxy", "subscription")) {
                    requestNotificationPermissionContextually()
                    ExpiryScheduler.ensurePeriodicSweep(this)
                }
                dismissSheet()
                refreshAllUnlockedTabs()
            } else {
                AkunHaptics.reject(binding.btnSheetPrimary)
                ed.txtEditorError.text = res.errorMessage ?: getString(R.string.err_editor_save_failed)
            }
        }
    }
}
