package com.coinsentinel.oss.ui

import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.coinsentinel.oss.R
import com.coinsentinel.oss.data.AlertHistory
import com.coinsentinel.oss.data.Fmt
import com.coinsentinel.oss.data.HistorySelection
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 告警历史列表。
 *
 * 相比原来的纯文本弹窗，这里把每条记录结构化成「类型标签 + 币种 + 时间 + 触发条件 + 价格」，
 * 便于快速扫读；点条目看完整详情。
 *
 * 另外承担「勾选导出」的选中态：长按任一条进入选择模式，之后点行即勾选/取消。
 * 选中集合用 **IdentityHashMap** 存：`Rec` 是 data class，按值比较会把
 * 「同一秒同币种同标题」的两条记录当成同一条，勾一条两条一起亮。
 */
class HistoryAdapter(
    private val onClick: (AlertHistory.Rec) -> Unit,
    /** 选中数量变化（用于刷新顶部「已选 N 条」） */
    private val onSelectionChanged: () -> Unit = {},
    /** 长按 → 请求进入选择模式 */
    private val onRequestSelect: (AlertHistory.Rec) -> Unit = {}
) : RecyclerView.Adapter<HistoryAdapter.VH>() {

    companion object {
        /**
         * 局部刷新载荷：只有勾选态变了。
         *
         * 收到这个载荷时只重设勾选框与选中背景，不重跑时间格式化、文字排版。
         * 勾一条记录却让 300 行全量重绑，就是原来「勾选也卡」的原因。
         */
        const val PAYLOAD_CHECK = 1

        private const val C_RULE = 0xFFF0B90B.toInt()
        private const val C_WALL = 0xFF4C9AFF.toInt()
        /** 成交大单：暖橙，与挂单的蓝、规则的黄区分开 */
        private const val C_TRADE = 0xFFFF8A3D.toInt()
        private const val C_OI = 0xFFB47CFF.toInt()
        private const val C_SYSTEM = 0xFF848E9C.toInt()
    }

    /**
     * 列表行：记录 + 「当前已渲染」的勾选态。
     *
     * 勾选态不放进 [AlertHistory.Rec]（那是数据层的事），但 DiffUtil 判断
     * 「内容是否变化」时必须能看到它 —— 否则全选 / 取消勾选后 submit 一次，
     * DiffUtil 认为内容没变、不发出更新，界面上的勾会停在上一次的样子。
     */
    /**
     * 行模型：记录 + 勾选态。
     *
     * 可见性必须是 public：`VH.bind(row: Row)` 与 `VH.bindCheck(row: Row)` 是
     * public（RecyclerView 的 ViewHolder 契约），Kotlin 禁止 public 成员签名
     * 暴露 private/internal 类型，否则编译报 "exposes its ... parameter type"。
     * 该类只是 ui 包内的行包装，不承载敏感数据。
     */
    data class Row(val rec: AlertHistory.Rec, val checked: Boolean)

    private val rows = ArrayList<Row>()
    private val fmtFull = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
    private val fmtTime = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private var todayStart = 0L

    /** 是否处于「勾选导出」模式 */
    private var selecting = false

    /** 已勾选的记录。按对象身份比较的细节见 [HistorySelection] */
    private val selection = HistorySelection()

    fun isSelecting(): Boolean = selecting

    /**
     * 已勾选条数。
     *
     * 不能直接用 selection.size()：勾选后若来了几条新告警、把最旧的记录挤出
     * 300 条上限，被淘汰的记录仍留在勾选集合里，size 会虚高。
     * 顶部写「已选 5 条」实际只能导出 3 条，用户拿文件对不上号。
     * 所以按当前列表过滤后数。
     */
    fun chosenCount(): Int = rows.count { selection.contains(it.rec) }

    /** 按列表顺序（即界面顺序，最新在前）返回勾选项 */
    fun chosenList(): List<AlertHistory.Rec> = selection.ordered(rows.map { it.rec })

    /** 进入选择模式；[initial] 不为空时顺带勾上它（长按进入时用） */
    fun beginSelect(initial: AlertHistory.Rec? = null) {
        selecting = true
        selection.begin(initial)
        refreshCheckStates()
        onSelectionChanged()
    }

    fun endSelect() {
        selecting = false
        selection.clear()
        refreshCheckStates()
        onSelectionChanged()
    }

    /** 全选当前列表（筛选后只选看得见的那些） */
    fun selectAll() {
        selection.addAll(rows.map { it.rec })
        refreshCheckStates()
        onSelectionChanged()
    }

    /**
     * 勾选 / 取消第 [pos] 行。
     *
     * 只发 payload 局部刷新：整表 notifyDataSetChanged 会把 300 行的文字全部重排，
     * 勾一下卡一下。payload 路径只改勾选框和选中背景。
     */
    private fun toggleAt(pos: Int) {
        val row = rows[pos]
        val checked = selection.toggle(row.rec)
        rows[pos] = row.copy(checked = checked)
        notifyItemChanged(pos, PAYLOAD_CHECK)
        onSelectionChanged()
    }

    /**
     * 按当前选择集合重算每一行的勾选态，并对整段发 payload 刷新。
     *
     * 只在「整批勾选态一起变」时用（进入 / 退出选择模式、全选）；
     * 单条勾选走 [toggleAt]，不动其它行。
     */
    private fun refreshCheckStates() {
        for (i in rows.indices) {
            val r = rows[i].rec
            val checked = selecting && selection.contains(r)
            if (rows[i].checked != checked) rows[i] = rows[i].copy(checked = checked)
        }
        if (rows.isNotEmpty()) notifyItemRangeChanged(0, rows.size, PAYLOAD_CHECK)
    }

    fun submit(list: List<AlertHistory.Rec>) {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        todayStart = cal.timeInMillis

        // 新旧两份都先拍成快照再算 diff：dispatchUpdatesTo 期间会动 RecyclerView，
        // 不能让回调读到「已经替换过」的列表。
        val prev = ArrayList(rows)
        val next = ArrayList<Row>(list.size)
        for (r in list) next.add(Row(r, selecting && selection.contains(r)))

        // 300 行的 DiffUtil 计算在毫秒级，比 notifyDataSetChanged 的「全表重绑 +
        // 全量格式化」便宜；告警密集时 400ms 就来一次，原来每次都是整表重绑。
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = prev.size
            override fun getNewListSize(): Int = next.size
            override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
                sameIdentity(prev[oldPos].rec, next[newPos].rec)

            /**
             * 内容相同 = 记录本身相同（data class 全字段比较，含大单 state/churn）
             * 且**勾选态相同**。少了勾选态这一半，全选后 submit 不会刷新勾选框。
             */
            override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
                prev[oldPos] == next[newPos]
        })

        rows.clear()
        rows.addAll(next)
        diff.dispatchUpdatesTo(this)
    }

    /**
     * 「是不是同一条告警」的判定口径。
     *
     * 与 [AlertHistory.delete] 一致（时间 + 币种 + 类型），再补 title / wallKey：
     * 同一秒里两条不同的大单（wallKey 不同）不能被当成同一项，
     * 否则勾选态会在两条之间错位。
     * 内容变了（大单撤单/重挂、勾选态变化）仍判为「同一项，内容变化」，
     * DiffUtil 会发 notifyItemChanged 让它重绑，而不是删了再插。
     */
    private fun sameIdentity(a: AlertHistory.Rec, b: AlertHistory.Rec): Boolean =
        a.at == b.at && a.symbol == b.symbol && a.kind == b.kind &&
            a.title == b.title && a.wallKey == b.wallKey

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_history, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(rows[position])
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        // 只有勾选态变化 → 局部刷新；带其它载荷（目前没有）就退回全量绑定
        if (payloads.isNotEmpty() && payloads.all { it == PAYLOAD_CHECK }) {
            // 复用防御：通知与真正绑定之间列表可能已经变了，位置不可信就什么都不碰
            val row = rows.getOrNull(position) ?: return
            holder.bindCheck(row)
            return
        }
        onBindViewHolder(holder, position)
    }

    inner class VH(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvKind: TextView = itemView.findViewById(R.id.tvKind)
        private val tvSymbol: TextView = itemView.findViewById(R.id.tvHSymbol)
        private val tvTime: TextView = itemView.findViewById(R.id.tvHTime)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvHTitle)
        private val tvPrice: TextView = itemView.findViewById(R.id.tvHPrice)
        private val cbSelect: CheckBox = itemView.findViewById(R.id.cbSelect)

        /**
         * 选中行的高亮：金色 15% 的整行前景。
         *
         * 不给背景换 drawable —— 那会丢掉卡片的圆角；渲染在内容之上的一层浅色
         * 既能标出选中，又不盖住文字。
         */
        private val checkOverlay: ColorDrawable = ColorDrawable(
            (0x26 shl 24) or (ContextCompat.getColor(itemView.context, R.color.gold) and 0x00FFFFFF)
        )

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                if (selecting) toggleAt(pos) else onClick(rows[pos].rec)
            }
            itemView.setOnLongClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnLongClickListener false
                if (selecting) toggleAt(pos) else onRequestSelect(rows[pos].rec)
                true
            }
        }

        fun bind(row: Row) {
            bindCheck(row)
            val r = row.rec
            tvKind.text = r.kind.label
            tvKind.setTextColor(colorOf(r.kind))
            tvSymbol.text = r.symbol.ifEmpty { "--" }
            tvTime.text = when {
                r.at >= todayStart -> "今天 ${fmtTime.format(Date(r.at))}"
                else -> fmtFull.format(Date(r.at))
            }
            tvTitle.text = r.title
            // 大单记录的第二行显示「下单量 + 金额」，只有价格没有量的记录等于没法复盘
            tvPrice.text = when {
                r.detail.isNotEmpty() -> r.detail
                r.price > 0.0 -> Fmt.price(r.price)
                else -> ""
            }
        }

        /** 只更新勾选框与选中背景，正文排版一概不动（payload 局部刷新专用） */
        fun bindCheck(row: Row) {
            cbSelect.visibility = if (selecting) View.VISIBLE else View.GONE
            cbSelect.isChecked = selecting && row.checked
            itemView.foreground = if (selecting && row.checked) checkOverlay else null
        }

        private fun colorOf(k: AlertHistory.Kind): Int = when (k) {
            AlertHistory.Kind.RULE -> C_RULE
            AlertHistory.Kind.WALL -> C_WALL
            AlertHistory.Kind.TRADE -> C_TRADE
            AlertHistory.Kind.OI -> C_OI
            AlertHistory.Kind.SYSTEM -> C_SYSTEM
        }
    }
}