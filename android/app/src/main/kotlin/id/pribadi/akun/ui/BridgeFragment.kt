package id.pribadi.akun.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import id.pribadi.akun.R
import id.pribadi.akun.core.text
import id.pribadi.akun.reminder.ExpiryScheduler
import id.pribadi.akun.bridge.BridgeController
import id.pribadi.akun.databinding.FragmentBridgeBinding
import id.pribadi.akun.security.ClipboardGuard
import id.pribadi.akun.ui.components.AkunMotion
import id.pribadi.akun.ui.components.SquircleIconBadgeView
import org.json.JSONArray
import org.json.JSONObject

class BridgeFragment : Fragment() {

    private var _binding: FragmentBridgeBinding? = null
    private val binding get() = _binding!!

    private val handler = Handler(Looper.getMainLooper())
    private var suppressToggleCallback = false
    private val bridgeListener: () -> Unit = {
        if (_binding != null) refreshData()
    }
    private val ttlTicker = object : Runnable {
        override fun run() {
            if (_binding != null) {
                updateSecretReadCountdown()
                if (BridgeController.isSecretReadActive()) {
                    handler.postDelayed(this, 1000L)
                }
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBridgeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        AkunMotion.applyLightCardElevation(binding.cardBridgeControl)
        AkunMotion.applyLightCardElevation(binding.pairingCodeBox)
        AkunMotion.applyLightCardElevation(binding.peersContainer)
        binding.peersContainer.clipToOutline = true

        AkunMotion.attachPressScale(binding.btnCopyAdbCommand)
        AkunMotion.attachPressScale(binding.btnPairPc)
        AkunMotion.attachPressScale(binding.btnCopyPairingUri)

        binding.switchBridgeMode.setOnCheckedChangeListener { btn, isChecked ->
            if (suppressToggleCallback) return@setOnCheckedChangeListener
            AkunHaptics.selection(btn)
            val act = activity as? MainActivity ?: return@setOnCheckedChangeListener
            if (isChecked) {
                act.requestNotificationPermissionContextually()
                BridgeController.startBridge(requireContext())
            } else {
                BridgeController.stopBridge(requireContext())
            }
            act.updateBridgeNoNotifBanner()
            refreshData()
        }

        binding.switchSecretRead.setOnCheckedChangeListener { btn, isChecked ->
            if (suppressToggleCallback) return@setOnCheckedChangeListener
            AkunHaptics.selection(btn)
            if (isChecked) {
                BridgeController.enableSecretRead()
                handler.removeCallbacks(ttlTicker)
                handler.post(ttlTicker)
            } else {
                BridgeController.disableSecretRead()
            }
            updateSecretReadCountdown()
        }

        binding.btnCopyAdbCommand.setOnClickListener { btn ->
            val act = activity as? MainActivity ?: return@setOnClickListener
            AkunHaptics.impact(btn)
            ClipboardGuard.copySensitive(
                requireContext(),
                getString(R.string.label_adb_command),
                getString(R.string.bridge_adb_hint),
                act.repo.prefs.clipboardClearSec
            )
            binding.btnCopyAdbCommand.text = getString(R.string.state_copied)
            handler.postDelayed({
                if (_binding != null) binding.btnCopyAdbCommand.text = getString(R.string.action_copy)
            }, 2000L)
        }

        binding.btnPairPc.setOnClickListener {
            AkunHaptics.confirm(it)
            val act = activity as? MainActivity ?: return@setOnClickListener
            val nowSec = System.currentTimeMillis() / 1000L
            val env = act.repo.manageBridgePeers(
                JSONObject()
                    .put("action", "Pair")
                    .put("label", "PC Workstation")
                    .put("now_utc_sec", nowSec)
                    .put("port", 18492)
            )
            val res = env.data?.optJSONObject("result")
            if (env.ok && res != null) {
                val fp = res.text("fingerprint")
                val uri = res.text("pairing_uri")
                binding.txtPairingFingerprint.text = "Verification code: $fp"
                binding.txtPairingUri.text = uri
                binding.pairingCodeBox.visibility = View.VISIBLE
                binding.btnCopyPairingUri.text = getString(R.string.action_copy)
                binding.btnCopyPairingUri.setOnClickListener { btn ->
                    AkunHaptics.impact(btn)
                    ClipboardGuard.copySensitive(
                        requireContext(),
                        "AKUN pairing URI",
                        uri,
                        act.repo.prefs.clipboardClearSec
                    )
                    (btn as Button).text = getString(R.string.state_copied)
                    handler.postDelayed({
                        if (_binding != null) binding.btnCopyPairingUri.text = getString(R.string.action_copy)
                    }, 2000L)
                }
            }
            // On failure this shows why the list of paired PCs is unavailable.
            refreshData()
        }

        BridgeController.addListener(bridgeListener)
        refreshData()
    }

    override fun onDestroyView() {
        BridgeController.removeListener(bridgeListener)
        handler.removeCallbacks(ttlTicker)
        super.onDestroyView()
        _binding = null
    }

    private fun updateSecretReadCountdown() {
        val active = BridgeController.isSecretReadActive()
        suppressToggleCallback = true
        binding.switchSecretRead.setChecked(active, animate = false)
        suppressToggleCallback = false
        if (active) {
            val rem = BridgeController.secretReadRemainingSec()
            val min = rem / 60L
            val sec = rem % 60L
            binding.txtSecretReadTtl.text = String.format("Active for %02d:%02d", min, sec)
            binding.txtSecretReadTtl.setTextColor(
                ContextCompat.getColor(requireContext(), R.color.akun_status_warn)
            )
        } else {
            binding.txtSecretReadTtl.text = getString(R.string.bridge_secret_read_off)
            binding.txtSecretReadTtl.setTextColor(
                ContextCompat.getColor(requireContext(), R.color.akun_ink_2)
            )
        }
    }

    fun refreshData() {
        if (_binding == null) return
        val act = activity as? MainActivity ?: return
        if (!act.repo.isUnlocked) return
        val ctx = requireContext()

        suppressToggleCallback = true
        binding.switchBridgeMode.setChecked(BridgeController.isRunning, animate = false)
        suppressToggleCallback = false

        if (BridgeController.isRunning) {
            binding.badgeBridgeMode.configure(SquircleIconBadgeView.Tone.OK, R.drawable.ic_usb_bridge)
            binding.txtBridgeState.text = getString(R.string.bridge_status_listening)
            binding.txtBridgeState.setTextColor(ContextCompat.getColor(ctx, R.color.akun_status_ok))
        } else {
            binding.badgeBridgeMode.configure(SquircleIconBadgeView.Tone.ACCENT, R.drawable.ic_usb_bridge)
            binding.txtBridgeState.text = getString(R.string.bridge_status_off)
            binding.txtBridgeState.setTextColor(ContextCompat.getColor(ctx, R.color.akun_ink_2))
        }
        updateSecretReadCountdown()
        if (BridgeController.isSecretReadActive()) {
            handler.removeCallbacks(ttlTicker)
            handler.post(ttlTicker)
        }

        // Render paired PC peers with squircle icons and inset hairlines
        val peersEnv = act.repo.manageBridgePeers(JSONObject().put("action", "List"))
        val peersArr = peersEnv.data?.optJSONObject("result")?.optJSONArray("peers") ?: JSONArray()
        binding.peersContainer.removeAllViews()

        val padMd = resources.getDimensionPixelSize(R.dimen.space_md)
        val padSm = resources.getDimensionPixelSize(R.dimen.space_sm)
        val padXs = resources.getDimensionPixelSize(R.dimen.space_xs)
        val badgeSm = resources.getDimensionPixelSize(R.dimen.badge_size_sm)
        val touchH = resources.getDimensionPixelSize(R.dimen.touch_target_min)
        val peerInset = padMd + badgeSm + padSm

        var activePeers = 0
        for (i in 0 until peersArr.length()) {
            val p = peersArr.optJSONObject(i) ?: continue
            if (p.optBoolean("revoked", false)) continue
            if (activePeers > 0) {
                binding.peersContainer.addView(createInsetHairline(peerInset))
            }
            activePeers++
            val cid = p.text("client_id")
            val label = p.text("label").ifBlank { "Paired PC" }

            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = touchH
                setPadding(padMd, padSm, padXs, padSm)
            }
            val badge = SquircleIconBadgeView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(badgeSm, badgeSm)
                configure(SquircleIconBadgeView.Tone.NEUTRAL, R.drawable.ic_laptop)
            }
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = padSm
                    marginEnd = padXs
                }
            }
            val tvLabel = TextView(ctx, null, 0, R.style.Akun_Text_Body).apply {
                text = label
                maxLines = 1
            }
            val tvId = TextView(ctx, null, 0, R.style.Akun_Text_Monospace).apply {
                text = cid.take(14)
                textSize = 13f
                setTextColor(ContextCompat.getColor(ctx, R.color.akun_ink_2))
                maxLines = 1
            }
            col.addView(tvLabel)
            col.addView(tvId)

            val btnRevoke = Button(ctx, null, 0, R.style.Akun_Button_TextAction).apply {
                text = getString(R.string.action_revoke)
                isAllCaps = false
                setTextColor(ContextCompat.getColor(ctx, R.color.akun_status_urgent))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, touchH)
                AkunMotion.attachPressScale(this)
                setOnClickListener {
                    AkunHaptics.impact(it)
                    act.repo.manageBridgePeers(
                        JSONObject().put("action", "Revoke").put("client_id", cid)
                    )
                    refreshData()
                }
            }
            row.addView(badge)
            row.addView(col)
            row.addView(btnRevoke)
            binding.peersContainer.addView(row)
        }
        if (activePeers == 0) {
            val emptyTxt = TextView(ctx, null, 0, R.style.Akun_Text_Subhead).apply {
                text = if (peersEnv.ok) {
                    getString(R.string.empty_peers_body)
                } else {
                    peersEnv.errorMessage ?: getString(R.string.error_generic_load)
                }
                setPadding(padMd, padMd, padMd, padMd)
            }
            binding.peersContainer.addView(emptyTxt)
        }

        // Render pending sync conflicts with humanized field names & 12dp button spacing
        val confEnv = act.repo.drainConflicts()
        val confArr = confEnv.data?.optJSONArray("conflicts") ?: JSONArray()
        val rejectedArr = confEnv.data?.optJSONArray("rejected") ?: JSONArray()
        val reviewCount = confArr.length() + rejectedArr.length()
        act.updateTabBadges(urgentExpiryCount = null, pendingConflictCount = reviewCount)

        binding.conflictsContainer.removeAllViews()
        val hasConflicts = reviewCount > 0
        binding.txtConflictsHeader.visibility = if (hasConflicts) View.VISIBLE else View.GONE
        binding.conflictsContainer.visibility = if (hasConflicts) View.VISIBLE else View.GONE

        for (i in 0 until confArr.length()) {
            val c = confArr.optJSONObject(i) ?: continue
            val conflictId = c.text("conflict_id")
            val title = c.text("record_title")
            val fields = c.optJSONArray("conflicting_fields")
            val fieldNames = (0 until (fields?.length() ?: 0))
                .mapNotNull { fields?.optString(it)?.takeIf { s -> s.isNotBlank() } }
                .joinToString(", ") { humanizeConflictField(it) }

            addReviewCard(
                title = title,
                detail = "Changed fields: $fieldNames",
                firstAction = R.string.action_keep_local to { resolve(conflictId, "keep_local") },
                secondAction = R.string.action_accept_incoming to { resolve(conflictId, "accept_incoming") }
            )
        }

        // Updates queued by the PC while locked that turned out to be invalid
        for (i in 0 until rejectedArr.length()) {
            val r = rejectedArr.optJSONObject(i) ?: continue
            val rejectId = r.text("reject_id")
            addReviewCard(
                title = r.text("label"),
                detail = getString(R.string.rejected_update_detail, r.text("error_message")),
                firstAction = R.string.action_save_as_note to { resolve(rejectId, "save_rejected_as_note") },
                secondAction = R.string.action_discard to { resolve(rejectId, "discard_rejected") }
            )
        }
    }

    private fun resolve(id: String, resolution: String) {
        val act = activity as? MainActivity ?: return
        act.repo.resolveConflict(id, resolution)
        ExpiryScheduler.enqueueImmediateSweep(act)
        act.refreshAllUnlockedTabs()
    }

    private fun addReviewCard(
        title: String,
        detail: String,
        firstAction: Pair<Int, () -> Unit>,
        secondAction: Pair<Int, () -> Unit>
    ) {
        val ctx = requireContext()
        val padMd = resources.getDimensionPixelSize(R.dimen.space_md)
        val padSm = resources.getDimensionPixelSize(R.dimen.space_sm)
        val padXs = resources.getDimensionPixelSize(R.dimen.space_xs)
        val badgeSm = resources.getDimensionPixelSize(R.dimen.badge_size_sm)
        val touchH = resources.getDimensionPixelSize(R.dimen.touch_target_min)

        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(ctx, R.drawable.bg_group_container)
            setPadding(padMd, padMd, padMd, padMd)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = padSm }
            AkunMotion.applyLightCardElevation(this)
        }

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val badge = SquircleIconBadgeView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(badgeSm, badgeSm)
            configure(SquircleIconBadgeView.Tone.WARN, R.drawable.ic_alert_conflict)
        }
        val textCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = padSm
            }
        }
        val tvTitle = TextView(ctx, null, 0, R.style.Akun_Text_BodyEmphasized).apply {
            text = title
        }
        val tvFields = TextView(ctx, null, 0, R.style.Akun_Text_Meta).apply {
            text = detail
            setTextColor(ContextCompat.getColor(ctx, R.color.akun_status_warn))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = resources.getDimensionPixelSize(R.dimen.space_3xs)
            }
        }
        textCol.addView(tvTitle)
        textCol.addView(tvFields)
        header.addView(badge)
        header.addView(textCol)

        // 12dp top gap eliminates descender collision; balanced equal-height action pair
        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = padSm
            }
        }
        val btnLocal = Button(ctx, null, 0, R.style.Akun_Button_Tinted).apply {
            text = getString(firstAction.first)
            isAllCaps = false
            maxLines = 1
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, touchH, 1f).apply {
                marginEnd = padXs
            }
            AkunMotion.attachPressScale(this)
            setOnClickListener {
                AkunHaptics.confirm(it)
                firstAction.second()
            }
        }
        val btnIncoming = Button(ctx, null, 0, R.style.Akun_Button_Secondary).apply {
            text = getString(secondAction.first)
            isAllCaps = false
            maxLines = 1
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, touchH, 1f)
            AkunMotion.attachPressScale(this)
            setOnClickListener {
                AkunHaptics.confirm(it)
                secondAction.second()
            }
        }
        actions.addView(btnLocal)
        actions.addView(btnIncoming)

        box.addView(header)
        box.addView(actions)
        binding.conflictsContainer.addView(box)
    }

    private fun createInsetHairline(startMarginPx: Int): View {
        return View(requireContext()).apply {
            setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.akun_rule_subtle))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                resources.getDimensionPixelSize(R.dimen.hairline)
            ).apply {
                marginStart = startMarginPx
            }
        }
    }

    private fun humanizeConflictField(raw: String): String = when (raw.trim().lowercase()) {
        "title" -> "Title"
        "notes" -> "Notes"
        "body" -> "Note body"
        "recovery_notes" -> "Recovery notes"
        "eid" -> "EID"
        "activated_at_utc" -> "Activation date"
        "started_at_utc" -> "Start date"
        "grace_days" -> "Grace period"
        "auto_renew" -> "Auto-renew"
        "service_name" -> "Service"
        "service_domain" -> "Website or domain"
        "email_or_username" -> "Email or username"
        "password_secret" -> "Password"
        "totp_secret" -> "TOTP secret"
        "carrier_name" -> "Carrier"
        "phone_number_e164" -> "Phone number"
        "iccid" -> "ICCID"
        "plan_name" -> "Plan name"
        "provider_name" -> "Provider"
        "protocol" -> "Protocol"
        "endpoint_host" -> "Endpoint"
        "config_secret" -> "Config or key"
        "vendor_name" -> "Provider"
        "expiry_local_date" -> "Expiry date"
        "plan_duration_months" -> "Duration"
        "linked_email", "linked_account_id" -> "Linked account"
        else -> raw.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }
}
