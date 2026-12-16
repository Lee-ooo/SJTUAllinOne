package dev.sjtu.allinone.domain

import dev.sjtu.allinone.data.local.SemesterEntity

fun widgetCacheStatus(profile: SemesterEntity?, compact: Boolean): String = when {
    profile == null -> if (compact) "" else "请先设置学期"
    profile.importedAt == null -> if (compact) "未导入课表" else "仅本地课表 · 未导入"
    else -> ""
}
