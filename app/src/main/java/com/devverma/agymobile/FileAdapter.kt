package com.devverma.agymobile

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView

class FileAdapter(private val ctx: Context, private val onClick: (FileEntry) -> Unit) : BaseAdapter() {

    val items = ArrayList<FileEntry>()

    override fun getCount(): Int = items.size
    override fun getItem(position: Int): Any? = items.getOrNull(position)
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val v = convertView ?: LayoutInflater.from(ctx).inflate(R.layout.item_file, parent, false)
        val f = items[position]
        val icon = v.findViewById<TextView>(R.id.fileIcon)
        val name = v.findViewById<TextView>(R.id.fileName)
        val size = v.findViewById<TextView>(R.id.fileSize)
        icon.text = if (f.dir) "▸" else "·"
        icon.setTextColor(ctx.c(if (f.dir) R.color.accent else R.color.fg_dim))
        name.text = f.name
        size.text = if (f.dir) "" else humanSize(f.size)
        v.setOnClickListener { onClick(f) }
        return v
    }
}
