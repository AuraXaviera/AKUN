package id.pribadi.akun.ui

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import id.pribadi.akun.R
import id.pribadi.akun.core.text
import id.pribadi.akun.databinding.FragmentExpiringBinding
import id.pribadi.akun.reminder.ExpiryScheduler
import id.pribadi.akun.reminder.NotificationPrivacy
import id.pribadi.akun.ui.components.AkunMotion
import id.pribadi.akun.ui.components.GroupedListHelper
import id.pribadi.akun.ui.components.SquircleIconBadgeView
import org.json.JSONArray
import org.json.JSONObject

class ExpiringFragment : Fragment() {

    private var _binding: FragmentExpiringBinding? = null
    private val binding get() = _binding!!

    private lateinit var adapter: ExpiryAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentExpiringBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        AkunMotion.attachPressScale(binding.btnExpiringEmptyAdd)
        AkunMotion.attachPressScale(binding.btnOpenNotifSettings)
        AkunMotion.applyLightCardElevation(binding.expiringEmptyView)
        AkunMotion.applyLightCardElevation(binding.notifDeniedBanner)

        adapter = ExpiryAdapter(
            onRenew = { id -> handleAck(id, JSONObject().put("action", "renew")) },
            onSnooze = { id -> handleAck(id, JSONObject().put("action", "snooze").put("duration_hours", 24)) },
            onDismiss = { id -> handleAck(id, JSONObject().put("action", "dismiss")) }
        )
        binding.recyclerExpiring.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerExpiring.adapter = adapter

        binding.btnExpiringEmptyAdd.setOnClickListener {
            AkunHaptics.selection(it)
            (activity as? MainActivity)?.openRecordEditorSheet(null, presetType = "vpn_proxy")
        }
        binding.btnOpenNotifSettings.setOnClickListener {
            AkunHaptics.selection(it)
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, requireContext().packageName)
            }
            startActivity(intent)
        }
        refreshData()
    }

    override fun onResume() {
        super.onResume()
        refreshData()
    }

    private fun handleAck(recordId: String, actionJson: JSONObject) {
        val act = activity as? MainActivity ?: return
        val env = act.repo.ackExpiryReminder(recordId, actionJson)
        if (env.ok) {
            ExpiryScheduler.enqueueImmediateSweep(requireContext())
            act.refreshAllUnlockedTabs()
        }
    }

    fun refreshData() {
        if (_binding == null) return
        val act = activity as? MainActivity ?: return
        if (!act.repo.isUnlocked) return

        binding.notifDeniedBanner.visibility =
            if (NotificationPrivacy.hasNotificationPermission(requireContext())) View.GONE else View.VISIBLE

        val env = act.repo.evaluateExpiryQueue()
        val arr = env.data?.optJSONArray("items") ?: JSONArray()
        val expired = ArrayList<JSONObject>()
        val today = ArrayList<JSONObject>()
        val within7 = ArrayList<JSONObject>()
        val within30 = ArrayList<JSONObject>()
        val later = ArrayList<JSONObject>()
        var urgentCount = 0

        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val days = obj.optLong("days_remaining", 999L)
            if (days <= 3L) urgentCount++
            when {
                days < 0L -> expired.add(obj)
                days == 0L -> today.add(obj)
                days <= 7L -> within7.add(obj)
                days <= 30L -> within30.add(obj)
                else -> later.add(obj)
            }
        }
        act.updateTabBadges(urgentExpiryCount = urgentCount, pendingConflictCount = null)

        val rows = ArrayList<QueueRow>()
        appendBucket(rows, R.string.section_expired, expired)
        appendBucket(rows, R.string.section_today, today)
        appendBucket(rows, R.string.section_within_7d, within7)
        appendBucket(rows, R.string.section_within_30d, within30)
        appendBucket(rows, R.string.section_later, later)

        adapter.submit(rows)
        val isEmpty = rows.isEmpty()
        binding.expiringEmptyView.visibility = if (isEmpty) View.VISIBLE else View.GONE
        binding.recyclerExpiring.visibility = if (isEmpty) View.GONE else View.VISIBLE
    }

    private fun appendBucket(
        out: MutableList<QueueRow>,
        @StringRes headerRes: Int,
        bucket: List<JSONObject>
    ) {
        if (bucket.isEmpty()) return
        out.add(QueueRow.Header(headerRes, isFirst = out.isEmpty()))
        bucket.forEachIndexed { idx, obj ->
            out.add(QueueRow.Item(obj, GroupedListHelper.positionOf(idx, bucket.size)))
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    private sealed class QueueRow {
        data class Header(@param:StringRes val titleRes: Int, val isFirst: Boolean) : QueueRow()
        data class Item(val obj: JSONObject, val groupPosition: GroupedListHelper.Position) : QueueRow()
    }

    private class ExpiryAdapter(
        private val onRenew: (String) -> Unit,
        private val onSnooze: (String) -> Unit,
        private val onDismiss: (String) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val rows = ArrayList<QueueRow>()

        fun submit(newRows: List<QueueRow>) {
            rows.clear()
            rows.addAll(newRows)
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is QueueRow.Header -> TYPE_HEADER
            is QueueRow.Item -> TYPE_ITEM
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_HEADER) {
                HeaderHolder(inflater.inflate(R.layout.item_expiry_header, parent, false))
            } else {
                ItemHolder(inflater.inflate(R.layout.item_expiry_row, parent, false))
            }
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is QueueRow.Header -> {
                    val h = holder as HeaderHolder
                    h.txtHeader.setText(row.titleRes)
                    val topPad = h.itemView.resources.getDimensionPixelSize(
                        if (row.isFirst) R.dimen.space_xs else R.dimen.space_md
                    )
                    val bottomPad = h.itemView.resources.getDimensionPixelSize(R.dimen.space_xs)
                    val startPad = h.itemView.resources.getDimensionPixelSize(R.dimen.space_md)
                    h.txtHeader.setPadding(startPad, topPad, 0, bottomPad)
                }
                is QueueRow.Item -> bindItem(holder as ItemHolder, row)
            }
        }

        private fun bindItem(holder: ItemHolder, row: QueueRow.Item) {
            val obj = row.obj
            val ctx = holder.itemView.context
            val id = obj.text("record_id")
            val rtype = obj.text("record_type").ifBlank { "subscription" }
            val name = obj.text("provider_name").ifBlank { obj.text("title") }
            val linked = obj.text("linked_email")
            val expDate = obj.text("expiry_local_date")
            val days = obj.optLong("days_remaining", 0L)

            GroupedListHelper.applyRowChrome(holder.rowRoot, holder.divider, row.groupPosition)
            holder.badgeCategory.configureForRecordType(rtype)

            holder.txtTitle.text = name
            holder.txtCountdown.text = when {
                days < 0L -> ctx.getString(R.string.days_ago, -days)
                days == 0L -> ctx.getString(R.string.section_today)
                else -> ctx.getString(R.string.days_left, days)
            }
            holder.txtCountdown.fontFeatureSettings = "tnum"

            when {
                days <= 1L -> {
                    holder.txtCountdown.setTextColor(ContextCompat.getColor(ctx, R.color.akun_status_urgent))
                    holder.txtCountdown.background = ContextCompat.getDrawable(ctx, R.drawable.bg_pill_urgent)
                }
                days <= 7L -> {
                    holder.txtCountdown.setTextColor(ContextCompat.getColor(ctx, R.color.akun_status_warn))
                    holder.txtCountdown.background = ContextCompat.getDrawable(ctx, R.drawable.bg_pill_warn)
                }
                else -> {
                    holder.txtCountdown.setTextColor(ContextCompat.getColor(ctx, R.color.akun_status_ok))
                    holder.txtCountdown.background = ContextCompat.getDrawable(ctx, R.drawable.bg_pill_ok)
                }
            }

            val meta = if (linked.isNotBlank()) {
                ctx.getString(R.string.linked_expires_on, linked, expDate)
            } else {
                ctx.getString(R.string.expires_on, expDate)
            }
            holder.txtMeta.text = meta

            // Large-font & narrow-width adaptation (320dp + fontScale = 1.3f zero overflow)
            val fontScale = ctx.resources.configuration.fontScale
            val stacked = fontScale >= 1.3f
            holder.topPair.orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            val titleLp = holder.txtTitle.layoutParams as LinearLayout.LayoutParams
            titleLp.width = if (stacked) LinearLayout.LayoutParams.MATCH_PARENT else 0
            titleLp.weight = if (stacked) 0f else 1f
            holder.txtTitle.layoutParams = titleLp

            val countLp = holder.txtCountdown.layoutParams as LinearLayout.LayoutParams
            countLp.marginStart = if (stacked) 0 else ctx.resources.getDimensionPixelSize(R.dimen.space_xs)
            countLp.topMargin = if (stacked) ctx.resources.getDimensionPixelSize(R.dimen.space_3xs) else 0
            holder.txtCountdown.layoutParams = countLp

            val density = ctx.resources.displayMetrics.density
            val compactActions = fontScale >= 1.2f || ctx.resources.configuration.screenWidthDp <= 340
            val actionIndent = if (compactActions) {
                0
            } else {
                ctx.resources.getDimensionPixelSize(R.dimen.badge_size_md) +
                    ctx.resources.getDimensionPixelSize(R.dimen.space_sm)
            }
            holder.actionsRow.setPaddingRelative(actionIndent, 0, 0, 0)

            val renewPadH = ((if (compactActions) 10f else 14f) * density).toInt()
            val textActionPadH = ((if (compactActions) 6f else 12f) * density).toInt()
            val minTouch = ctx.resources.getDimensionPixelSize(R.dimen.touch_target_min)
            holder.btnRenew.setPaddingRelative(renewPadH, 0, renewPadH, 0)
            holder.btnRenew.minWidth = minTouch
            holder.btnRenew.minimumWidth = minTouch
            holder.btnSnooze.setPaddingRelative(textActionPadH, 0, textActionPadH, 0)
            holder.btnSnooze.minWidth = minTouch
            holder.btnSnooze.minimumWidth = minTouch
            holder.btnDismiss.setPaddingRelative(textActionPadH, 0, textActionPadH, 0)
            holder.btnDismiss.minWidth = minTouch
            holder.btnDismiss.minimumWidth = minTouch

            val snoozeLp = holder.btnSnooze.layoutParams as LinearLayout.LayoutParams
            snoozeLp.marginStart = ((if (compactActions) 4f else 8f) * density).toInt()
            holder.btnSnooze.layoutParams = snoozeLp
            val dismissLp = holder.btnDismiss.layoutParams as LinearLayout.LayoutParams
            dismissLp.marginStart = ((if (compactActions) 2f else 4f) * density).toInt()
            holder.btnDismiss.layoutParams = dismissLp

            holder.btnRenew.setOnClickListener {
                AkunHaptics.confirm(it)
                onRenew(id)
            }
            holder.btnSnooze.setOnClickListener {
                AkunHaptics.selection(it)
                onSnooze(id)
            }
            holder.btnDismiss.setOnClickListener {
                AkunHaptics.impact(it)
                onDismiss(id)
            }
        }

        class HeaderHolder(v: View) : RecyclerView.ViewHolder(v) {
            val txtHeader: TextView = v.findViewById(R.id.txtExpirySectionHeader)
        }

        class ItemHolder(v: View) : RecyclerView.ViewHolder(v) {
            val rowRoot: View = v.findViewById(R.id.expRowRoot)
            val badgeCategory: SquircleIconBadgeView = v.findViewById(R.id.badgeExpCategory)
            val topPair: LinearLayout = v.findViewById(R.id.expRowTop)
            val txtTitle: TextView = v.findViewById(R.id.txtExpTitle)
            val txtCountdown: TextView = v.findViewById(R.id.txtExpCountdown)
            val txtMeta: TextView = v.findViewById(R.id.txtExpMeta)
            val actionsRow: LinearLayout = v.findViewById(R.id.expActionsRow)
            val btnRenew: Button = v.findViewById(R.id.btnExpRenew)
            val btnSnooze: Button = v.findViewById(R.id.btnExpSnooze)
            val btnDismiss: Button = v.findViewById(R.id.btnExpDismiss)
            val divider: View = v.findViewById(R.id.expRowDivider)

            init {
                AkunMotion.attachPressScale(btnRenew)
                AkunMotion.attachPressScale(btnSnooze)
                AkunMotion.attachPressScale(btnDismiss)
            }
        }

        companion object {
            private const val TYPE_HEADER = 0
            private const val TYPE_ITEM = 1
        }
    }
}
