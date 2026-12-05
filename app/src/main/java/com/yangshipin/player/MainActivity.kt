package com.yangshipin.player

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * 频道列表首页：按「央视 / 卫视 / 国际」分组展示全部频道。
 *
 * 首次启动自动进入播放页续播上次观看的频道（首次安装播 CCTV1），
 * 让老人打开 App 就像开电视一样直接出画面；按返回退回这里时再挑选频道。
 */
class MainActivity : Activity() {

    private lateinit var scrollView: ScrollView
    private val itemViewsByPid = LinkedHashMap<String, TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val channels = Channels.all(this)
        val compactScreen = resources.configuration.smallestScreenWidthDp < 600
        val horizontalPadding = dp(if (compactScreen) 20 else 56)
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(horizontalPadding, dp(32), horizontalPadding, dp(48))
        }

        var currentGroup: String? = null
        channels.forEach { channel ->
            if (channel.group != currentGroup) {
                currentGroup = channel.group
                list.addView(createGroupHeader(channel.group, isFirst = list.childCount == 0))
            }
            val itemView = createChannelView(channel)
            itemViewsByPid[channel.pid] = itemView
            list.addView(itemView)
        }

        scrollView = ScrollView(this).apply { addView(list) }
        setContentView(scrollView)

        if (savedInstanceState == null && !intent.getBooleanExtra(EXTRA_SHOW_LIST, false)) {
            PlayerActivity.start(this, Channels.findLastOrDefault(this))
        }
    }

    override fun onResume() {
        super.onResume()
        focusLastWatched()
    }

    private fun focusLastWatched() {
        val lastPid = Channels.lastPid(this)
        val target = itemViewsByPid[lastPid] ?: itemViewsByPid.values.firstOrNull() ?: return
        target.post {
            target.requestFocus()
            val scrollY = (target.top - scrollView.height / 3).coerceAtLeast(0)
            scrollView.scrollTo(0, scrollY)
        }
    }

    private fun createGroupHeader(title: String, isFirst: Boolean): TextView {
        return TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setTextColor(0xFFB0BEC5.toInt())
            isFocusable = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = if (isFirst) 0 else dp(28)
                bottomMargin = dp(12)
            }
        }
    }

    private fun createChannelView(channel: Channel): TextView {
        return TextView(this).apply {
            text = channel.name
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            setPadding(dp(28), dp(18), dp(28), dp(18))
            background = resources.getDrawable(R.drawable.channel_bg, theme)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(12) }
            setOnClickListener {
                PlayerActivity.start(this@MainActivity, channel)
            }
        }
    }

    companion object {
        const val EXTRA_SHOW_LIST = "show_list"
    }
}
