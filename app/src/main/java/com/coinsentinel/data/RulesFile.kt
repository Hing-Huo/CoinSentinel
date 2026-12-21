package com.coinsentinel.data

import org.json.JSONArray

/**
 * 规则导出 / 导入。
 *
 * 应用允许关闭云备份（凭证是加密存的，不该跟着备份跑），代价是换机或重装
 * 等于全部规则清零。这里给一个纯手工的 JSON 备份通道，格式就是规则数组，
 * 用户随手丢进网盘也行。
 */
object RulesFile {

    const val VERSION = 1

    /** 导出成带版本号的 JSON，方便以后改结构 */
    fun export(rules: List<AlertRule>): String {
        val arr = JSONArray()
        rules.forEach { arr.put(it.toJson()) }
        val root = org.json.JSONObject()
            .put("app", "CoinSentinel")
            .put("version", VERSION)
            .put("count", rules.size)
            .put("rules", arr)
        return root.toString(2)
    }

    /**
     * 解析导入文件。返回 null 表示不是本应用的规则文件；
     * 空数组表示文件合法但里面没有规则。
     */
    fun parse(text: String): List<AlertRule>? {
        val t = text.trim()
        if (t.isEmpty()) return null
        return try {
            val arr: JSONArray = if (t.startsWith("[")) {
                JSONArray(t)
            } else {
                val root = org.json.JSONObject(t)
                root.optJSONArray("rules") ?: return null
            }
            val out = ArrayList<AlertRule>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val r = AlertRule.fromJson(o)
                val spec = RuleSpecs.of(r.type)
                // 阈值下限按类型取：唐奇安允许 0（触线即报），
                // 写死 <= 0 会把这类规则在导入时整条丢掉，而且没有任何提示
                if (r.symbol.isBlank() || r.threshold < spec.minThreshold) continue
                // 与编辑框同口径：超出本地价格队列/柱缓冲的窗口会被静默降级。
                // 导入/手写 JSON 绕过了编辑框，这里补上同一套夹取
                r.windowSec = RuleWindow.clamp(r.type, r.windowSec).windowSec
                out.add(r)
            }
            out
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 把 Reader 读到 EOF，超过 [limit] 个字符返回 null。
     *
     * 为什么不能直接 `read(char[])` 一次了事：`Reader.read` 不保证读满，
     * `content://` 输入流（网盘、下载目录、第三方文件管理器）经常只给一部分。
     * 一次读的结果是「文件越大越容易被截断」，而截断后 JSON 解析失败，
     * 界面会报「这不是币哨的规则备份」——错误信息完全指错方向。
     */
    fun readAllLimited(r: java.io.Reader, limit: Int = 2 * 1024 * 1024): String? {
        val sb = StringBuilder()
        val buf = CharArray(64 * 1024)
        while (true) {
            val k = r.read(buf)
            if (k < 0) break
            sb.append(buf, 0, k)
            if (sb.length > limit) return null
        }
        return sb.toString()
    }

    /**
     * 合并：同 id 的以现有为准（避免导回旧文件覆盖用户刚改过的规则），
     * id 为空的一律丢掉——那种记录无法再去重。
     */
    fun merge(current: List<AlertRule>, incoming: List<AlertRule>): List<AlertRule> =
        mergeWithStats(current, incoming, updateExisting = false).rules

    /**
     * 带「同 id 处理方式」的合并。
     *
     * [updateExisting] = false（手工导入备份）：同 id 以现有为准。用户手里那份文件
     * 可能是几周前导出的旧值，导回旧值会把刚改过的阈值悄悄改回去。
     *
     * [updateExisting] = true（载入内置预设）：同 id 以**预设**为准。预设的阈值是
     * 用 `tools/rule_calibrate_auto.py` 闭环搜出来、随版本一起校准的；如果同 id
     * 永远以现有为准，老用户永远拿不到校准更新——「载入预设」就退化成了
     * 「第一次有用，之后永远提示都已存在」。
     *
     * 代价要说明：用户对预设规则做过的自定义（改阈值/关开关）会在重新载入时
     * 被预设值覆盖。这是刻意的——按钮的语义就是「把官方预设灌进来」，而
     * 「哪些字段被用户改过」没有记录，无法做字段级合并；真正想保留自己
     * 参数的用户应当先导出一份备份。
     */
    fun mergeWithStats(
        current: List<AlertRule>,
        incoming: List<AlertRule>,
        updateExisting: Boolean
    ): Merged {
        val indexById = HashMap<String, Int>()
        val out = ArrayList<AlertRule>(current.size + incoming.size)
        out.addAll(current)
        current.forEachIndexed { i, r -> if (r.id.isNotBlank()) indexById[r.id] = i }

        var added = 0
        var updated = 0
        for (r in incoming) {
            if (r.id.isBlank()) continue
            val at = indexById[r.id]
            if (at == null) {
                out.add(r)
                indexById[r.id] = out.size - 1
                added++
            } else if (updateExisting) {
                out[at] = r
                updated++
            }
        }
        return Merged(out, added, updated)
    }

    class Merged(
        val rules: List<AlertRule>,
        val added: Int,
        val updated: Int,
        /** 旧预设里被整组替换掉的条数（只用于载入预设） */
        val removed: Int = 0
    )

    /**
     * 载入内置预设：把**旧预设整组替换**，而不是只做增量合并。
     *
     * 预设的命名空间是 `cs-`（用户自建规则的 id 是 UUID，不会撞）。
     * 为什么必须能删：预设本身会改结构——v2.3.18 删掉了重复的 `cs-link-*`
     * 和「接近高点」那一类，如果只 add/update，老用户重新载入后旧规则仍然
     * 留在列表里，等于「换了个预设，噪音没少」。只清理 `cs-` 前缀、且不在
     * 新预设里的条目；用户自己建的规则一条都不动。
     */
    fun replacePresetSubset(
        current: List<AlertRule>,
        incoming: List<AlertRule>,
        prefix: String = "cs-"
    ): Merged {
        val incomingIds = incoming.mapNotNull { r -> r.id.takeIf { it.isNotBlank() } }.toHashSet()
        val kept = current.filterNot { it.id.startsWith(prefix) && it.id !in incomingIds }
        val merged = mergeWithStats(kept, incoming, updateExisting = true)
        return Merged(merged.rules, merged.added, merged.updated, current.size - kept.size)
    }
}
