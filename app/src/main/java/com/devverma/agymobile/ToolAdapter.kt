package com.devverma.agymobile

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView

class ToolAdapter(private val ctx: Context, private val onInstall: (CatalogItem) -> Unit) : BaseAdapter() {

    val items = ArrayList<CatalogItem>()

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): Any? = items.getOrNull(position)
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val v = convertView ?: LayoutInflater.from(ctx).inflate(R.layout.item_tool, parent, false)
        val c = items[position]
        v.findViewById<TextView>(R.id.toolName).text = c.name
        v.findViewById<TextView>(R.id.toolKind).text = c.kind.uppercase()
        v.findViewById<TextView>(R.id.toolDesc).text = c.desc
        v.findViewById<TextView>(R.id.toolInstall).setOnClickListener { onInstall(c) }
        v.setOnClickListener { onInstall(c) }
        return v
    }
}
