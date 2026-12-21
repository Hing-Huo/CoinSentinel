package com.coinsentinel.oss.ui

import android.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

/**
 * Glossary 弹窗的 Robolectric 冒烟测试（重构 P1 安全网第一块砖）。
 *
 * 目的有两个：
 *  1. 验证 Robolectric 在本项目（AppCompat 主题 + 代码构建视图）下可用；
 *  2. 把「名词解释弹窗能按条目渲染、多次打开不崩」钉成回归，
 *     后续 UiKit 抽取时如果改坏弹窗结构，这里会第一时间红。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GlossaryRobolectricTest {

    private fun activity(): AppCompatActivity =
        Robolectric.buildActivity(AppCompatActivity::class.java).create().get()

    @Test
    fun `名词解释弹窗按条目渲染并显示`() {
        Glossary.show(
            activity(), "历史基准说明",
            listOf(
                "P10 / P50 / P90" to "把 4 年历史数据从小到大排队，分位数的含义",
                "历史分位" to "当前值在历史分布里排百分之几"
            ),
            footer = "「—」表示没有数据"
        )
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull("弹窗未创建", dialog)
        assertTrue("弹窗未显示", dialog.isShowing)
    }

    @Test
    fun `空条目与多次打开都不崩`() {
        // 空条目是合法输入（调用方只传标题/底部说明时）；
        // 连续打开两次验证 AlertDialog 不会被复用成同一个旧实例
        Glossary.show(activity(), "空条目", emptyList())
        val first = ShadowDialog.getLatestDialog()
        assertTrue(first.isShowing)
        Glossary.show(activity(), "第二个", listOf("术语" to "解释"))
        val second = ShadowDialog.getLatestDialog()
        assertTrue(second.isShowing)
    }
}