package id.pribadi.akun.ui

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import id.pribadi.akun.R
import id.pribadi.akun.core.text
import id.pribadi.akun.core.userMessage
import id.pribadi.akun.databinding.FragmentVaultHomeBinding
import id.pribadi.akun.ui.components.AkunMotion
import id.pribadi.akun.ui.components.GroupedListHelper
import id.pribadi.akun.ui.components.IosSegmentedControl
import id.pribadi.akun.ui.components.SquircleIconBadgeView
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.temporal.ChronoUnit

class VaultHomeFragment : Fragment() {

    private var _binding: FragmentVaultHomeBinding? = null
    private val binding get() = _binding!!

    private var activeType: String = "all"
    private var currentQuery: String = ""
    private val adapter = LedgerAdapter { recordId ->
        (activity as? MainActivity)?.openRecordDetailSheet(recordId)
    }

    private val filterTabs = listOf(
        "all" to R.string.filter_all,
        "credential" to R.string.filter_credentials,
        "esim" to R.string.filter_esim,
        "vpn_proxy" to R.string.filter_vpn,
        "subscription" to R.string.filter_subscriptions,
        "note" to R.string.filter_notes
    )

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentVaultHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Transparent RecyclerView: per-row GroupedListHelper chrome wraps tightly around content
        binding.recyclerVault.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerVault.adapter = adapter

        AkunMotion.attachPressScale(binding.btnVaultLock)
        AkunMotion.attachPressScale(binding.btnVaultAdd)
        AkunMotion.attachPressScale(binding.btnStripReview)
        AkunMotion.attachPressScale(binding.btnVaultEmptyAction)
        AkunMotion.attachPressScale(binding.btnVaultRetry)

        AkunMotion.applyLightCardElevation(binding.expiringStrip)
        AkunMotion.applyLightCardElevation(binding.vaultLoadingView)
        AkunMotion.applyLightCardElevation(binding.vaultEmptyView)
        AkunMotion.applyLightCardElevation(binding.vaultErrorView)

        binding.vaultFilterControl.setSegments(
            segments = filterTabs.map { (key, labelRes) ->
                IosSegmentedControl.Segment(key, getString(labelRes))
            },
            initialKey = activeType
        )
        binding.vaultFilterControl.onSegmentSelected = { key ->
            activeType = key
            refreshData()
        }

        binding.btnVaultLock.setOnClickListener {
            AkunHaptics.impact(it)
            (activity as? MainActivity)?.lockVaultNow()
        }
        binding.btnVaultAdd.setOnClickListener {
            AkunHaptics.selection(it)
            (activity as? MainActivity)?.openRecordEditorSheet(
                existing = null,
                presetType = if (activeType == "all") "credential" else activeType
            )
        }
        binding.btnVaultEmptyAction.setOnClickListener {
            AkunHaptics.selection(it)
            (activity as? MainActivity)?.openRecordEditorSheet(null)
        }
        binding.btnVaultRetry.setOnClickListener {
            AkunHaptics.selection(it)
            refreshData()
        }
        binding.btnStripReview.setOnClickListener {
            AkunHaptics.selection(it)
            (activity as? MainActivity)?.selectTab("expiring")
        }

        binding.editVaultSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                currentQuery = s?.toString()?.trim() ?: ""
                binding.btnClearSearch.visibility = if (currentQuery.isNotEmpty()) View.VISIBLE else View.GONE
                refreshData()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        binding.btnClearSearch.setOnClickListener {
            AkunHaptics.selection(it)
            binding.editVaultSearch.text?.clear()
        }

        refreshData()
    }

    fun refreshData() {
        if (_binding == null) return
        val act = activity as? MainActivity ?: return
        val repo = act.repo
        if (!repo.isUnlocked) return

        // Show skeleton briefly only when list is cold
        if (adapter.itemCount == 0) {
            showState(loading = true, empty = false, error = false, full = false)
        }

        val env = repo.queryRecords(
            recordType = if (activeType == "all") null else activeType,
            query = currentQuery.ifBlank { null }
        )
        if (!env.ok || env.data == null) {
            binding.txtVaultErrorBody.text = env.userMessage(act, R.string.error_generic_load)
            showState(loading = false, empty = false, error = true, full = false)
            return
        }

        val arr = env.data.optJSONArray("records") ?: JSONArray()
        val list = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { list.add(it) }
        }
        adapter.submit(list)

        if (list.isEmpty()) {
            binding.txtVaultEmptyBody.text = if (currentQuery.isNotBlank()) {
                getString(R.string.empty_search_body)
            } else {
                getString(R.string.empty_vault_body)
            }
            showState(loading = false, empty = true, error = false, full = false)
        } else {
            showState(loading = false, empty = false, error = false, full = true)
        }

        // Refresh conditional Expiring Soon Strip (Gate 46a: hidden when 0)
        val expEnv = repo.evaluateExpiryQueue()
        if (expEnv.ok && expEnv.data != null) {
            val items = expEnv.data.optJSONArray("items") ?: JSONArray()
            var urgentCount = 0
            var soonest: JSONObject? = null
            for (i in 0 until items.length()) {
                val it = items.optJSONObject(i) ?: continue
                val d = it.optLong("days_remaining", 999L)
                if (d <= 7L) {
                    if (soonest == null) soonest = it
                    if (d <= 3L) urgentCount++
                }
            }
            act.updateTabBadges(urgentExpiryCount = urgentCount, pendingConflictCount = null)
            if (soonest != null) {
                val name = soonest.text("provider_name").ifBlank { soonest.text("title") }
                val d = soonest.optLong("days_remaining", 0L)
                binding.badgeExpiringStrip.configure(
                    tone = if (d <= 1L) SquircleIconBadgeView.Tone.URGENT else SquircleIconBadgeView.Tone.WARN,
                    iconRes = R.drawable.ic_alert
                )
                binding.txtExpiringStrip.text = when {
                    d < 0L -> getString(R.string.strip_expired, name, -d)
                    d == 0L -> getString(R.string.strip_expires_today, name)
                    else -> getString(R.string.strip_expires_in, name, d)
                }
                binding.expiringStrip.visibility = View.VISIBLE
            } else {
                binding.expiringStrip.visibility = View.GONE
            }
        }
    }

    private fun showState(loading: Boolean, empty: Boolean, error: Boolean, full: Boolean) {
        binding.vaultLoadingView.visibility = if (loading) View.VISIBLE else View.GONE
        binding.vaultEmptyView.visibility = if (empty) View.VISIBLE else View.GONE
        binding.vaultErrorView.visibility = if (error) View.VISIBLE else View.GONE
        binding.recyclerVault.visibility = if (full) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private class LedgerAdapter(
        private val onClick: (String) -> Unit
    ) : RecyclerView.Adapter<LedgerAdapter.Holder>() {

        private val items = ArrayList<JSONObject>()

        fun submit(newItems: List<JSONObject>) {
            items.clear()
            items.addAll(newItems)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_ledger_row, parent, false)
            return Holder(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val ctx = holder.itemView.context
            val obj = items[position]
            val id = obj.text("id")
            val rtype = obj.text("record_type")
            val title = obj.text("title")
            // The core words this line in English, so rows with a linked account are worded here.
            val linkedEmail = obj.text("linked_account_email")
            val subtitle = when {
                rtype in LINKABLE_TYPES && linkedEmail.isNotBlank() ->
                    ctx.getString(R.string.subtitle_linked, linkedEmail)
                rtype == "vpn_proxy" || rtype == "subscription" -> ctx.getString(R.string.subtitle_unlinked)
                else -> obj.text("subtitle")
            }
            val phone = obj.text("phone_number_e164")
            val expiryLocal = obj.text("expiry_local_date")

            // Inset grouped row chrome & category squircle landmark
            GroupedListHelper.applyRowChrome(
                rowContainer = holder.rowRoot,
                divider = holder.divider,
                position = GroupedListHelper.positionOf(position, items.size)
            )
            holder.badgeCategory.configureForRecordType(rtype)

            holder.txtTitle.text = title
            holder.txtSubtitle.text = subtitle
            holder.txtSubtitle.visibility = if (subtitle.isBlank()) View.GONE else View.VISIBLE

            // Trailing tabular value: semantic pill for expiry countdown or crisp tnum phone for eSIM
            var trailingText = ""
            var trailingColor = ContextCompat.getColor(ctx, R.color.akun_ink_2)
            var trailingPillBg: Int? = null

            if (expiryLocal.isNotBlank()) {
                val days = try {
                    ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.parse(expiryLocal))
                } catch (_: Exception) {
                    null
                }
                if (days != null) {
                    trailingText = when {
                        days < 0L -> ctx.getString(R.string.days_ago, -days)
                        days == 0L -> ctx.getString(R.string.section_today)
                        else -> ctx.getString(R.string.days_left, days)
                    }
                    when {
                        days <= 1L -> {
                            trailingColor = ContextCompat.getColor(ctx, R.color.akun_status_urgent)
                            trailingPillBg = R.drawable.bg_pill_urgent
                        }
                        days <= 7L -> {
                            trailingColor = ContextCompat.getColor(ctx, R.color.akun_status_warn)
                            trailingPillBg = R.drawable.bg_pill_warn
                        }
                        else -> {
                            trailingColor = ContextCompat.getColor(ctx, R.color.akun_ink_2)
                            trailingPillBg = R.drawable.bg_pill_neutral
                        }
                    }
                }
            } else if (rtype == "esim" && phone.isNotBlank()) {
                trailingText = phone
            }

            holder.txtTrailing.text = trailingText
            holder.txtTrailing.fontFeatureSettings = "tnum"
            holder.txtTrailing.setTextColor(trailingColor)
            if (trailingPillBg != null) {
                val padH = (ctx.resources.displayMetrics.density * 8f).toInt()
                val padV = (ctx.resources.displayMetrics.density * 3f).toInt()
                holder.txtTrailing.background = ContextCompat.getDrawable(ctx, trailingPillBg)
                holder.txtTrailing.setPadding(padH, padV, padH, padV)
            } else {
                holder.txtTrailing.background = null
                holder.txtTrailing.setPadding(0, 0, 0, 0)
            }
            holder.txtTrailing.visibility = if (trailingText.isBlank()) View.GONE else View.VISIBLE

            // Apple HIG Dynamic Type large-font adaptation: stack title above trailing at fontScale >= 1.3f
            val fontScale = ctx.resources.configuration.fontScale
            val stacked = fontScale >= 1.3f
            holder.rowTopPair.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            val titleLp = holder.txtTitle.layoutParams as LinearLayout.LayoutParams
            titleLp.width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
            titleLp.weight = if (stacked) 0f else 1f
            holder.txtTitle.layoutParams = titleLp

            val trailLp = holder.txtTrailing.layoutParams as LinearLayout.LayoutParams
            trailLp.marginStart = if (stacked) 0 else ctx.resources.getDimensionPixelSize(R.dimen.space_xs)
            trailLp.topMargin = if (stacked) ctx.resources.getDimensionPixelSize(R.dimen.space_3xs) else 0
            holder.txtTrailing.layoutParams = trailLp

            holder.rowRoot.setOnClickListener {
                AkunHaptics.selection(it)
                onClick(id)
            }
        }

        private companion object {
            val LINKABLE_TYPES = setOf("esim", "vpn_proxy", "subscription")
        }

        class Holder(v: View) : RecyclerView.ViewHolder(v) {
            val rowRoot: View = v.findViewById(R.id.rowRoot)
            val badgeCategory: SquircleIconBadgeView = v.findViewById(R.id.badgeRowCategory)
            val rowTopPair: LinearLayout = v.findViewById(R.id.rowTopPair)
            val txtTitle: TextView = v.findViewById(R.id.txtRowTitle)
            val txtTrailing: TextView = v.findViewById(R.id.txtRowTrailing)
            val txtSubtitle: TextView = v.findViewById(R.id.txtRowSubtitle)
            val divider: View = v.findViewById(R.id.rowDivider)
        }
    }
}
