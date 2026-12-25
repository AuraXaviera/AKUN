package id.pribadi.akun.autofill

import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.service.autofill.Dataset
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.autofill.AutofillId
import android.view.autofill.AutofillManager
import android.view.autofill.AutofillValue
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import id.pribadi.akun.AkunApp
import id.pribadi.akun.R
import id.pribadi.akun.core.AkunEnvelope
import id.pribadi.akun.core.SecretBuffer
import id.pribadi.akun.core.VaultRepository
import id.pribadi.akun.core.text
import id.pribadi.akun.core.userMessage
import id.pribadi.akun.databinding.ActivityAutofillPickerBinding
import id.pribadi.akun.security.WindowSecurity
import id.pribadi.akun.ui.AkunHaptics
import id.pribadi.akun.ui.components.AkunMotion
import id.pribadi.akun.ui.components.GroupedListHelper
import id.pribadi.akun.ui.components.SquircleIconBadgeView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Opened from the "Fill from AKUN" entry. Unlocks the vault if needed, then hands the one login
 * the user picks to the page or app underneath.
 */
class AutofillPickerActivity : FragmentActivity() {

    lateinit var binding: ActivityAutofillPickerBinding
        private set

    private val repo: VaultRepository
        get() = (application as AkunApp).repository

    private val usernameId by lazy { fieldId(EXTRA_USERNAME_ID) }
    private val passwordId by lazy { fieldId(EXTRA_PASSWORD_ID) }

    /** Website the browser vouches for, or null when only the user can judge the target. */
    private val site by lazy {
        SiteMatcher.trustedDomain(
            intent.getStringExtra(EXTRA_APP).orEmpty(),
            intent.getStringExtra(EXTRA_DOMAIN),
            intent.getBooleanExtra(EXTRA_HTTPS, false)
        )
    }
    private val target by lazy { site ?: appLabel() }

    private var busy = false
    private var confirmDialog: AlertDialog? = null
    private val adapter = LoginAdapter(::onLoginPicked)
    private val lockListener: (Boolean) -> Unit = { render() }

    private fun fieldId(name: String): AutofillId? =
        IntentCompat.getParcelableExtra(intent, name, AutofillId::class.java)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowSecurity.apply(this, repo.prefs.flagSecureEnabled)
        binding = ActivityAutofillPickerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()

        binding.txtPickerTarget.text = site ?: getString(R.string.autofill_target_app, target)
        binding.recyclerPicker.layoutManager = LinearLayoutManager(this)
        binding.recyclerPicker.adapter = adapter

        listOf(binding.btnPickerCancel, binding.btnPickerUnlock, binding.btnPickerBiometrics)
            .forEach { AkunMotion.attachPressScale(it) }
        binding.btnPickerCancel.setOnClickListener { finish() }
        binding.btnPickerUnlock.setOnClickListener { unlock() }
        binding.btnPickerBiometrics.setOnClickListener { unlockWithBiometrics() }
        binding.editPickerPassphrase.setOnEditorActionListener { _, action, _ ->
            (action == EditorInfo.IME_ACTION_DONE).also { if (it) unlock() }
        }
        binding.editPickerSearch.doOnTextChanged { _, _, _, _ -> showLogins() }

        repo.addLockListener(lockListener)
    }

    override fun onStart() {
        // Before anything is drawn, in case the timer was paused by deep sleep.
        repo.autoLock.enforce()
        super.onStart()
        render()
    }

    override fun onDestroy() {
        repo.removeLockListener(lockListener)
        confirmDialog?.dismiss()
        super.onDestroy()
    }

    private fun applyInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun appLabel(): String {
        val name = intent.getStringExtra(EXTRA_APP).orEmpty()
        return try {
            val label = packageManager.getApplicationLabel(packageManager.getApplicationInfo(name, 0))
            "$label ($name)"
        } catch (_: Exception) {
            name
        }
    }

    private fun render() {
        if (isFinishing || isDestroyed) return
        val unlocked = repo.isUnlocked
        val hasVault = unlocked || repo.vaultExists()
        binding.pickerLockGroup.visibility = if (!unlocked && hasVault) View.VISIBLE else View.GONE
        binding.pickerListGroup.visibility = if (unlocked) View.VISIBLE else View.GONE
        binding.btnPickerBiometrics.visibility =
            if (repo.bioManager.hasEnrolledWrap()) View.VISIBLE else View.GONE
        if (unlocked) {
            showLogins()
        } else {
            confirmDialog?.dismiss()
            adapter.submit(emptyList())
            binding.editPickerSearch.text?.clear()
            showNote(if (hasVault) null else R.string.autofill_note_no_vault)
        }
    }

    private fun showNote(@StringRes text: Int?) {
        binding.txtPickerNote.visibility = if (text == null) View.GONE else View.VISIBLE
        text?.let(binding.txtPickerNote::setText)
    }

    private fun showLogins() {
        if (!repo.isUnlocked) return
        val records = repo.queryRecords("credential", binding.editPickerSearch.text?.toString())
            .data?.optJSONArray("records")
        val logins = (0 until (records?.length() ?: 0))
            .mapNotNull { records?.optJSONObject(it) }
            .filter { passwordId == null || it.optBoolean("has_password") }
            .map { Login(it, isMatch(it)) }
            .sortedByDescending { it.match }
        adapter.submit(logins)
        binding.txtPickerEmpty.visibility = if (logins.isEmpty()) View.VISIBLE else View.GONE
        showNote(
            when {
                logins.any { it.match } -> R.string.autofill_note_match
                site != null -> R.string.autofill_note_no_match
                intent.getStringExtra(EXTRA_DOMAIN).isNullOrBlank() -> R.string.autofill_note_app
                else -> R.string.autofill_note_insecure
            }
        )
    }

    private fun isMatch(record: JSONObject): Boolean =
        site?.let { SiteMatcher.matches(record.text("service_domain"), it) } == true

    private fun onLoginPicked(login: Login) {
        if (login.match) {
            fill(login.record)
            return
        }
        confirmDialog?.dismiss()
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.autofill_confirm_title)
            .setMessage(getString(R.string.autofill_confirm_body, login.record.text("title"), target))
            .setPositiveButton(R.string.autofill_action_fill) { _, _ -> fill(login.record) }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        if (repo.prefs.flagSecureEnabled) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        confirmDialog = dialog
        dialog.show()
    }

    private fun fill(record: JSONObject) {
        val dataset = Dataset.Builder(AkunAutofillService.entry(this, record.text("title")))
        var filled = false
        usernameId?.let {
            val name = record.text("email_or_username")
            if (name.isNotEmpty()) {
                dataset.setValue(it, AutofillValue.forText(name))
                filled = true
            }
        }
        passwordId?.let { id ->
            val secret = repo.revealSecret(record.text("id"), "password_secret").getOrNull() ?: return
            // Android sends the value to the other app as text, so a copy is unavoidable here.
            secret.use { dataset.setValue(id, AutofillValue.forText(it.asCharSequence().toString())) }
            filled = true
        }
        if (!filled) return
        val result = Intent().putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT, dataset.build())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // Android must not keep the login around to offer it again without asking AKUN.
            result.putExtra(AutofillManager.EXTRA_AUTHENTICATION_RESULT_EPHEMERAL_DATASET, true)
        }
        setResult(RESULT_OK, result)
        finish()
    }

    private fun unlock() {
        if (busy) return
        val pass = SecretBuffer.extractAndClearEditable(binding.editPickerPassphrase.text)
        if (pass.isEmpty()) {
            showError(getString(R.string.err_passphrase_empty))
            return
        }
        open(R.string.err_passphrase_wrong) {
            repo.unlockWithPassphrase(pass).also {
                if (it.ok) repo.prefs.biometricInvalidatedNotice = false
            }
        }
    }

    private fun unlockWithBiometrics() {
        repo.bioManager.authenticateForUnlock(
            activity = this,
            title = getString(R.string.bio_prompt_title),
            subtitle = getString(R.string.bio_prompt_subtitle),
            negativeText = getString(R.string.bio_prompt_negative),
            onDekUnwrapped = { dek -> open(R.string.err_bio_unlock) { repo.unlockWithDek(dek) } },
            onInvalidated = {
                repo.prefs.biometricInvalidatedNotice = true
                render()
                showError(getString(R.string.bio_invalidated_notice))
            },
            onFallbackPassphrase = { msg -> if (!msg.isNullOrBlank()) showError(msg) }
        )
    }

    /** Success reaches the screen through [lockListener]. */
    private fun open(@StringRes fallback: Int, action: () -> AkunEnvelope) {
        setBusy(true)
        binding.txtPickerError.text = ""
        lifecycleScope.launch {
            val env = withContext(Dispatchers.IO) { action() }
            setBusy(false)
            if (!env.ok) showError(env.userMessage(this@AutofillPickerActivity, fallback))
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        listOf(binding.btnPickerUnlock, binding.btnPickerBiometrics, binding.editPickerPassphrase)
            .forEach { it.isEnabled = !value }
        binding.btnPickerUnlock.alpha = if (value) 0.6f else 1f
    }

    private fun showError(message: String) {
        AkunHaptics.reject(binding.btnPickerUnlock)
        binding.txtPickerError.text = message
    }

    class Login(val record: JSONObject, val match: Boolean)

    private class LoginAdapter(private val onPick: (Login) -> Unit) : RecyclerView.Adapter<LoginAdapter.Holder>() {
        private var items: List<Login> = emptyList()

        fun submit(newItems: List<Login>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_ledger_row, parent, false))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val login = items[position]
            val context = holder.itemView.context
            GroupedListHelper.applyRowChrome(
                holder.root,
                holder.divider,
                GroupedListHelper.positionOf(position, items.size)
            )
            holder.badge.configureForRecordType("credential")
            holder.title.text = login.record.text("title")
            holder.subtitle.text = listOf(
                login.record.text("email_or_username"),
                login.record.text("service_domain")
            ).filter { it.isNotBlank() }.joinToString(", ")
            holder.trailing.visibility = if (login.match) View.VISIBLE else View.GONE
            holder.trailing.setText(R.string.autofill_badge_match)
            holder.trailing.setTextColor(ContextCompat.getColor(context, R.color.akun_status_ok))
            holder.root.setOnClickListener {
                AkunHaptics.selection(it)
                onPick(login)
            }
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val root: View = view.findViewById(R.id.rowRoot)
            val badge: SquircleIconBadgeView = view.findViewById(R.id.badgeRowCategory)
            val title: TextView = view.findViewById(R.id.txtRowTitle)
            val subtitle: TextView = view.findViewById(R.id.txtRowSubtitle)
            val trailing: TextView = view.findViewById(R.id.txtRowTrailing)
            val divider: View = view.findViewById(R.id.rowDivider)
        }
    }

    companion object {
        const val EXTRA_USERNAME_ID = "id.pribadi.akun.autofill.USERNAME_ID"
        const val EXTRA_PASSWORD_ID = "id.pribadi.akun.autofill.PASSWORD_ID"
        const val EXTRA_DOMAIN = "id.pribadi.akun.autofill.DOMAIN"
        const val EXTRA_HTTPS = "id.pribadi.akun.autofill.HTTPS"
        const val EXTRA_APP = "id.pribadi.akun.autofill.APP"
    }
}
