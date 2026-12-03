package com.yangshipin.player

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private data class Channel(val name: String, val pid: String, val streamId: String)

    private val channels = listOf(
        Channel("CCTV1", "600001859", "2024078201"),
        Channel("CCTV2", "600001800", "2024075401"),
        Channel("CCTV13", "600001811", "2029797201"),
        Channel("湖南卫视", "600002475", "2024054803"),
        Channel("东方卫视", "600002483", "2024054503"),
        Channel("北京卫视", "600002309", "2024052703"),
        Channel("浙江卫视", "600002520", "2024054703"),
        Channel("江苏卫视", "600002521", "2024171103"),
    )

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
                Toast.makeText(
                    this@MainActivity,
                    "${channel.name}  pid=${channel.pid}  streamId=${channel.streamId}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
