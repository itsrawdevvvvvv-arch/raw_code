package com.devverma.agymobile

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.TextView

class ChatAdapter(private val ctx: Context, private val items: List<Msg>) : BaseAdapter() {

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): Any? = items.getOrNull(position)
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val v = convertView ?: LayoutInflater.from(ctx).inflate(R.layout.item_msg, parent, false)
        val bubble = v.findViewById<LinearLayout>(R.id.bubble)
        val meta = v.findViewById<TextView>(R.id.meta)
        val body = v.findViewById<TextView>(R.id.body)
        val m = items[position]
        val lp = bubble.layoutParams as LinearLayout.LayoutParams

        when (m.role) {
            "you" -> {
                bubble.setBackgroundResource(R.drawable.bg_user)
                body.setTextColor(ctx.c(R.color.on_accent_dark))
                meta.visibility = View.GONE
                body.typeface = Typeface.DEFAULT
                body.textSize = 13f
                lp.width = LinearLayout.LayoutParams.WRAP_CONTENT
                lp.gravity = Gravity.END
            }
            "tool" -> {
                bubble.setBackgroundResource(R.drawable.bg_tool)
                body.setTextColor(ctx.c(R.color.green_fg))
                meta.visibility = View.VISIBLE
                meta.setTextColor(ctx.c(R.color.green_fg))
                body.typeface = Typeface.MONOSPACE
                body.textSize = 10.5f
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.START
            }
            "error" -> {
                bubble.setBackgroundResource(R.drawable.bg_err)
                body.setTextColor(ctx.c(R.color.err_fg))
                meta.visibility = View.VISIBLE
                meta.setTextColor(ctx.c(R.color.err_fg))
                body.typeface = Typeface.MONOSPACE
                body.textSize = 10.5f
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.START
            }
            "system" -> {
                bubble.setBackgroundResource(R.drawable.bg_agent)
                body.setTextColor(ctx.c(R.color.fg_dim))
                meta.visibility = View.VISIBLE
                meta.setTextColor(ctx.c(R.color.fg_dim))
                body.typeface = Typeface.MONOSPACE
                body.textSize = 10.5f
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.START
            }
            else -> {
                bubble.setBackgroundResource(R.drawable.bg_agent)
                body.setTextColor(ctx.c(R.color.fg))
                meta.visibility = View.VISIBLE
                meta.setTextColor(ctx.c(R.color.fg_dim))
                body.typeface = Typeface.DEFAULT
                body.textSize = 13f
                lp.width = LinearLayout.LayoutParams.MATCH_PARENT
                lp.gravity = Gravity.START
            }
        }
        bubble.layoutParams = lp
        meta.text = m.role.uppercase()
        body.text = m.text
        return v
    }
}
