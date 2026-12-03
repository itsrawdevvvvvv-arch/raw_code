package com.devverma.agymobile

import android.content.Context
import android.os.Build

const val BUILD_STAMP = "2.0 · build 2026-12-03"
const val BOOTSTRAP = "bash ~/agy-mobile/start-bridge.sh"

data class Msg(val role: String, val text: String, val run: String)

@Suppress("DEPRECATION")
fun Context.c(id: Int): Int =
    if (Build.VERSION.SDK_INT >= 23) getColor(id) else resources.getColor(id)

fun humanSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> String.format("%.1f MB", bytes / 1048576.0)
}
