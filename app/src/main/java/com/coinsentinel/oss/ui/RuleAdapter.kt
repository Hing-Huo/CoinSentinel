package com.coinsentinel.oss.ui

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.coinsentinel.oss.R
import com.coinsentinel.oss.data.AlertRule
import com.coinsentinel.oss.engine.RuleStatus
import com.coinsentinel.oss.service.TickerBus

class RuleAdapter(
    private val onToggle: (AlertRule, Boolean) -> Unit,
    private val onTap: (AlertRule) -> Unit,
    private val onHold: (AlertRule) -> Unit
) : RecyclerView.Adapter<RuleAdapter.VH>() {

    private val items = ArrayList<AlertRule>()

    /**
     * 与 [items] 平行的渲染指纹，记录「这一行当前画出来是什么样」。
     *
     * 必须有它，不能靠比较对象：规则编辑走的是原地修改（`existing.apply { ... }`），
     * 新旧列表装的是同一个实例，`old == list` 永远成立 —— v1.86 的 bug 就是
     * 「改完规则列表不更新」。用指纹比较，同一个对象被改过字段就能被发现。
     */
    private val rendered = ArrayList<String>()

    /**
     * 提交新列表。
     *
     * 用 [DiffUtil] 而不是 `notifyDataSetChanged()`：
     * 告警路径每 400ms 就会调一次刷新，全量重建意味着所有 ViewHolder
     * 重新 bind + 重新格式化（describe() 里有字符串拼接）。
     * DiffUtil 只重绑真正变化的行。
     */
    fun submit(list: List<AlertRule>) {
        val keys = list.map { it.renderKey() }
        if (rendered == keys) return          // 指纹一致：确实没必要重绘

        val old = ArrayList(items)
        val oldKeys = ArrayList(rendered)
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = list.size

            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                old[oldPos].id == list[newPos].id

            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                oldKeys.getOrNull(oldPos) == keys.getOrNull(newPos)
        })
        items.clear()
        items.addAll(list)
        rendered.clear()
        rendered.addAll(keys)
        diff.dispatchUpdatesTo(this)
    }

    fun ruleAt(pos: Int): AlertRule? = items.getOrNull(pos)

    /**
     * 行情更新时只重绑受影响币种的规则行，用于刷新「冷却 / 距触发」。
     *
     * 不能走 [submit]：渲染指纹里不含这两个随时间变化的读数，
     * submit 会判定「没变化」直接返回；也不能 `notifyDataSetChanged()`，
     * 那会把每一行重新格式化一遍，和 320ms 的行情刷新叠在一起就是卡顿。
     */
    fun refreshSymbols(symbols: Collection<String>) {
        if (items.isEmpty() || symbols.isEmpty()) return
        val set = HashSet<String>(symbols.size * 2)
        for (s in symbols) set.add(s.uppercase())
        for (i in items.indices) {
            if (items[i].symbol.uppercase() in set) notifyItemChanged(i)
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_rule, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val vDot: View = itemView.findViewById(R.id.vDot)
        private val tvRuleSymbol: TextView = itemView.findViewById(R.id.tvRuleSymbol)
        private val tvRuleType: TextView = itemView.findViewById(R.id.tvRuleType)
        private val tvRuleDesc: TextView = itemView.findViewById(R.id.tvRuleDesc)
        private val tvRuleLast: TextView = itemView.findViewById(R.id.tvRuleLast)
        private val swRule: SwitchCompat = itemView.findViewById(R.id.swRule)

        init {
            itemView.setOnClickListener {
                val r = ruleAt(bindingAdapterPosition)
                if (r != null) onTap(r)
            }
            itemView.setOnLongClickListener {
                val r = ruleAt(bindingAdapterPosition)
                if (r != null) {
                    onHold(r)
                    true
                } else {
                    false
                }
            }
        }

        fun bind(r: AlertRule) {
            tvRuleSymbol.text = r.symbol
            tvRuleType.text = r.type.short
            tvRuleDesc.text = r.describe()

            // 状态文案：相对时间 + 显式标出「不在生效时段」。
            // 一条设成 20–8 点的规则白天不可能触发，不说明的话
            // 用户会以为规则坏了（旧版就是只显示「尚未触发」）
            val now = System.currentTimeMillis()
            val st = RuleStatus.of(r, now)
            // 六道闸里，冷却和「距触发」以前在界面上完全看不到。
            // 顺序按可操作性排：先状态、再冷却、最后还差多少。
            val blockedEarly = st.state == RuleStatus.State.DISABLED ||
                st.state == RuleStatus.State.OUT_OF_WINDOW
            val cooling = if (blockedEarly) "" else RuleStatus.coolingText(r, now)
            val progress = if (blockedEarly) null else TickerBus.ruleProgress[r.id]
            tvRuleLast.text = buildString {
                // 冷却期只留「冷却 + 距触发」。
                // 写成「上次触发 3 分钟前 · 待回落 · 冷却 2:00 · 差 0.8%」会占满两行，
                // 还把最关键的两个数挤到被截断的位置；冷却本身已经说明刚响过。
                if (cooling.isNotEmpty()) append(cooling) else append(st.text)
                if (progress != null) append(" · ").append(progress.text)
            }
            // 颜色预先算好：bind 每次都会跑，Color.parseColor 要做字符串解析，
            // 告警密集时全量重绑会把这笔开销放大好几倍
            tvRuleLast.setTextColor(
                when (st.state) {
                    RuleStatus.State.OUT_OF_WINDOW -> C_OUT_OF_WINDOW
                    RuleStatus.State.DISABLED -> C_DISABLED
                    RuleStatus.State.NEVER -> C_NEVER
                    RuleStatus.State.FIRED -> C_FIRED
                    // 触发过、等价格回退：和 FIRED 一样是「触发过」的暖色，
                    // 但文案里带「待回落」三个字，足够区分
                    RuleStatus.State.WAITING_REARM -> C_FIRED
                }
            )

            swRule.setOnCheckedChangeListener(null)
            swRule.isChecked = r.enabled
            swRule.setOnCheckedChangeListener { _, checked ->
                onToggle(r, checked)
            }

            val alpha = if (r.enabled) 1f else 0.4f
            itemView.alpha = alpha
            vDot.setBackgroundResource(if (r.enabled) R.drawable.dot_on else R.drawable.dot_off)
            tvRuleType.setTextColor(if (r.enabled) C_TYPE_ON else C_TYPE_OFF)
        }
    }

    companion object {
        // 预编译颜色：不要在 bind 里调 Color.parseColor
        private val C_OUT_OF_WINDOW = Color.parseColor("#C08A2E")
        private val C_DISABLED = Color.parseColor("#5B6673")
        private val C_NEVER = Color.parseColor("#8A939E")
        private val C_FIRED = Color.parseColor("#8A939E")
        private val C_TYPE_ON = Color.parseColor("#F0B90B")
        private val C_TYPE_OFF = Color.parseColor("#5B6673")
    }
}
