package app.daiyu.android.model.generation

/** A heartbeat is a validated response, never a local timer tick. */
internal data class StProgress(val label: String, val since: Long, val checked: Long? = null) {
    fun detail(now: Long): String {
        fun elapsed(start: Long) = ((now - start) / 1000).coerceAtLeast(0)
        fun clock(s: Long) = if (s < 60) "${s} 秒" else "${s/60} 分 ${s%60} 秒"
        val last = checked?.let {
            val age = elapsed(it)
            if (age == 0L) "刚刚查到状态" else "${clock(age)}前查询成功"
        } ?: "等待首次查询"
        return "已等待 ${clock(elapsed(since))} · $last"
    }
}
