package dev.sjtu.allinone.data.remote

import java.io.IOException
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request

internal const val CAMPUS_SITE = "https://activity.sjtu.edu.cn/"
internal val campusZone = ZoneId.of("Asia/Shanghai")

internal data class CampusActivity(
    val id: String,
    val title: String,
    val start: LocalDateTime?,
    val end: LocalDateTime?,
    val schedule: String,
    val address: String,
    val labor: String?,
    val detailFailed: Boolean = false,
    val enrolled: Int? = null,
    val capacity: Int? = null,
    val firstCome: Boolean = false,
) {
    val full get() = firstCome && capacity != null && enrolled != null && enrolled >= capacity
    val quota: String get() = when {
        capacity == null && enrolled == null -> "报名名额详见平台"
        capacity == null -> "已报名 $enrolled 人 · 总名额未公布"
        enrolled == null -> "名额 $capacity 人 · 已报名人数未知"
        full -> "已报名 $enrolled / $capacity 人 · 已报满"
        firstCome -> "已报名 $enrolled / $capacity 人 · 剩余 ${capacity - enrolled} 人"
        enrolled >= capacity -> "已报名 $enrolled / $capacity 人 · 已达名额"
        else -> "已报名 $enrolled / $capacity 人"
    }
    val link: String get() {
        // The platform encodes a JSON string padded with spaces to a multiple of three.
        val raw = "\"$id\""
        return CAMPUS_SITE + "activity/detail/" +
            Base64.getEncoder().encodeToString(raw.padEnd((raw.length + 2) / 3 * 3).toByteArray())
    }

    fun status(now: LocalDateTime) = when {
        end != null && now >= end -> "报名已结束"
        start != null && now < start -> "未开始"
        start != null && end != null -> "报名时段内"
        else -> "详见平台"
    }
}

internal data class ActivityFilter(val laborOnly: Boolean = true, val availableOnly: Boolean = false) {
    fun matches(item: CampusActivity, now: LocalDateTime): Boolean {
        if (laborOnly && item.labor == null) return false
        if (!availableOnly) return true
        return item.enrolled != null && item.capacity != null && item.enrolled < item.capacity &&
            (item.end == null || now < item.end)
    }
}

internal fun List<CampusActivity>.ordered(now: LocalDateTime) = sortedWith(
    compareBy<CampusActivity> {
        when (it.status(now)) {
            "报名时段内" -> 0
            "未开始" -> 1
            "报名已结束" -> 3
            else -> 2
        }
    }.thenBy { if (it.start != null && it.start > now) it.start else it.end }
)

private fun String.asTime(): LocalDateTime? {
    val value = trim().replace(' ', 'T')
    return runCatching { LocalDateTime.parse(value) }.getOrNull()
        ?: runCatching { OffsetDateTime.parse(value).atZoneSameInstant(campusZone).toLocalDateTime() }.getOrNull()
}

private val laborHours = Regex("""劳动(?:教育|实践|技能|公益)?(?:必修)?(?:学时|时长|小时)?(?:数)?[：:为共约可获计入认定奖励发放提供]*([0-9]+(?:\.[0-9]+)?)(?:个)?(?:学时|小时)""")
private val explicitHours = Regex("""劳动(?:教育|实践)?(?:必修)?学时数?[：:为]*([0-9]+(?:\.[0-9]+)?)""")
private val tags = Regex("<[^>]*>|&nbsp;|\\s+")
private val hoursFirst = Regex("""(\d+(?:\.\d+)?)(?:个)?(?:学时|小时)?劳动(?:教育|实践)?学时""")
private val excluded = Regex("""(?:不|无|没有)(?:提供|计入|发放|含|可获|认定|可认定)?劳动""")

internal fun laborLabel(info: JsonObject): String? {
    val props = info["custom_properties"]
    val fields = props as? JsonObject ?: runCatching {
        Json.parseToJsonElement((props as JsonPrimitive).content) as? JsonObject
    }.getOrNull()
    for ((key, value) in fields.orEmpty()) {
        if ("劳动" !in key) continue
        val text = (value as? JsonPrimitive)?.content?.trim() ?: continue
        if (text in listOf("", "无", "否", "null", "false")) continue
        if ("学时" in key || "时长" in key) {
            val hours = Regex("""^(\d+(?:\.\d+)?)\s*(?:学时|小时)?$""").matchEntire(text)
                ?.groupValues?.get(1)
            if (hours != null) return hours.takeIf { it.toDouble() > 0 }?.let { "$it 学时" }
            if (text == "是") return "有劳动学时"
        }
    }
    for (key in listOf("labor_hours", "labor_edu_hours", "labor_hour", "labor_education_hours")) {
        val hours = info.string(key) ?: continue
        if ((hours.toDoubleOrNull() ?: 0.0) > 0) return "$hours 学时"
    }
    for (field in listOf("name", "introduction", "content_design")) {
        val text = info.string(field)?.replace(tags, "") ?: continue
        if (excluded.containsMatchIn(text)) continue
        val match = laborHours.find(text) ?: explicitHours.find(text) ?: hoursFirst.find(text) ?: continue
        val hours = match.groupValues[1]
        if (hours.toDouble() > 0) return "$hours 学时"
    }
    return null
}

internal fun parseActivity(row: JsonObject, detail: JsonObject? = null): CampusActivity {
    val base = detail?.get("base_info") as? JsonObject ?: row
    val signup = detail?.get("sign_up_info") as? JsonObject ?: row
    fun time(key: String, index: Int): LocalDateTime? {
        val array = (if (key == "registration_time") signup else base)[key] as? JsonArray
            ?: row[key] as? JsonArray
        return (array?.getOrNull(index) as? JsonPrimitive)?.content?.asTime()
    }
    val method = signup.int("method") ?: row.int("method")
    val showWindow = method !in listOf(2, 4, 6, 7)
    val external = !(signup.string("sign_up_url") ?: row.string("sign_up_url")).isNullOrBlank()
    return CampusActivity(
        row.string("id", "activity_id")?.takeIf { it.matches(Regex("[0-9]+")) } ?: throw SourceChangedException(),
        base.string("name") ?: row.string("name") ?: throw SourceChangedException(),
        if (showWindow) time("registration_time", 0) else null,
        if (showWindow) time("registration_time", 1) else null,
        (0..1).mapNotNull { time("activity_time", it)?.toString()?.replace('T', ' ') }.joinToString(" 至 "),
        base.string("address") ?: row.string("address").orEmpty(),
        laborLabel(base) ?: laborLabel(row),
        enrolled = (detail?.int("signed_up_num") ?: signup.int("signed_up_num") ?: row.int("signed_up_num"))
            ?.takeIf { showWindow && !external && it >= 0 },
        capacity = (signup.int("person_num") ?: row.int("person_num"))?.takeIf { showWindow && it > 0 },
        firstCome = method == 3 && !external,
    )
}

internal data class ActivityPage(val items: List<CampusActivity>, val more: Boolean)

internal fun shouldPrefetch(count: Int, lastVisible: Int, sparsePages: Int) =
    sparsePages < 3 && count - lastVisible - 1 <= 8

internal class CampusApi(private val client: okhttp3.OkHttpClient = okHttpClient(CookieJar.NO_COOKIES)) {
    private val host = CAMPUS_SITE.toHttpUrl().host
    private val transport = JsonTransport(client.newBuilder()
        .followRedirects(false).build(), host)

    private suspend fun get(url: HttpUrl, token: String): JsonObject {
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        val result = transport.execute(request).first.requireObject()
        when (result.int("code")) {
            401, 403 -> throw AuthRequiredException()
            429 -> throw RateLimitException()
            200 -> return result
            else -> throw RemoteException("校园活动平台查询失败")
        }
    }

    suspend fun page(
        token: String, page: Int, query: String,
        onBatch: (List<CampusActivity>) -> Unit = {},
    ): ActivityPage = coroutineScope {
        val size = 12
        val url = (CAMPUS_SITE + "api/v1/activity/list/home").toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString()).addQueryParameter("per_page", size.toString())
            .addQueryParameter("query", query).addQueryParameter("time_sort", "desc").build()
        val response = get(url, token)
        val rows = response.requiredData().requireArray().map { it.requireObject() }
        val now = LocalDateTime.now(campusZone)
        val byActivity = rows.associateBy { parseActivity(it) }
        val items = byActivity.keys.toList().ordered(now).chunked(4).flatMap { group ->
            group.map { item -> async {
                val row = byActivity.getValue(item)
                if (item.labor != null) return@async item
                try {
                    val detail = get((CAMPUS_SITE + "api/v1/activity/" + item.id + "?detail=1").toHttpUrl(), token)
                        .requiredData().requireObject()
                    if (detail["base_info"] !is JsonObject) throw SourceChangedException()
                    parseActivity(row, detail)
                } catch (error: IOException) {
                    if (error is AuthRequiredException || error is RateLimitException) throw error
                    item.copy(detailFailed = true)
                }
            } }.awaitAll().also(onBatch)
        }
        val perPage = response.int("per_page")?.takeIf { it > 0 } ?: size
        ActivityPage(items, rows.isNotEmpty() && (response.int("total")?.let { page * perPage < it }
            ?: (rows.size == perPage)))
    }
}
