package com.yangshipin.player

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private val channels = Channels.ALL

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(64), dp(48), dp(64), dp(48))
        }

        channels.forEach { channel ->
            list.addView(createChannelView(channel))
        }

        setContentView(ScrollView(this).apply { addView(list) })
        list.getChildAt(0)?.requestFocus()
    }

    private fun createChannelView(channel: Channel): TextView {
        return TextView(this).apply {
            text = channel.name
            textSize = 34f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            setPadding(dp(32), dp(22), dp(32), dp(22))
            background = resources.getDrawable(R.drawable.channel_bg, theme)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(16) }
            setOnClickListener {
                startActivity(
                    Intent(this@MainActivity, PlayerActivity::class.java)
                        .putExtra(PlayerActivity.EXTRA_PID, channel.pid)
                        .putExtra(PlayerActivity.EXTRA_NAME, channel.name),
                )
            }
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
