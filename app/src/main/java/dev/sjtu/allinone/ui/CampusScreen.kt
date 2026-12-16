package dev.sjtu.allinone.ui

import android.webkit.CookieManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.sjtu.allinone.auth.destroyLoginView
import dev.sjtu.allinone.auth.loginWebView
import dev.sjtu.allinone.data.remote.*
import java.io.IOException
import java.time.LocalDateTime
import kotlinx.coroutines.delay

private fun campusToken() = CookieManager.getInstance().getCookie(CAMPUS_SITE)
    ?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("IMPSA-Token=") }
    ?.substringAfter('=')?.takeIf { it.isNotBlank() }

@Composable
internal fun CampusScreen(
    api: CampusApi = remember { CampusApi() },
    session: () -> String? = ::campusToken,
) {
    var web by remember { mutableStateOf<String?>(null) }
    var blocked by remember { mutableStateOf(false) }
    var input by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ActivityFilter()) }
    var rows by remember { mutableStateOf(emptyList<CampusActivity>()) }
    var page by remember { mutableIntStateOf(1) }
    var attempt by remember { mutableIntStateOf(0) }
    var more by remember { mutableStateOf(false) }
    var sparsePages by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableStateOf(LocalDateTime.now(campusZone)) }
    val list = rememberLazyListState()
    fun selectFilter(value: ActivityFilter) {
        if (filter == value) return
        filter = value
        sparsePages = 0
    }
    fun refresh() {
        loading = true
        more = false
        sparsePages = 0
        page = 1
        query = input.trim()
        attempt++
    }
    LaunchedEffect(Unit) {
        while (true) {
            now = LocalDateTime.now(campusZone)
            delay(30_000)
        }
    }

    LaunchedEffect(page, attempt) {
        loading = true
        error = null
        try {
            val token = session() ?: throw AuthRequiredException()
            if (page == 1) {
                rows = emptyList()
            }
            val before = rows.size
            val result = api.page(token, page, query) { batch ->
                if (session() != token) throw AuthRequiredException()
                // Append in page order so earlier cards never jump as details arrive.
                rows = (rows + batch).distinctBy { it.id }
            }
            if (session() != token) throw AuthRequiredException()
            more = result.more && rows.size > before
            sparsePages = if (rows.drop(before).any { filter.matches(it, now) }) 0 else sparsePages + 1
        } catch (_: AuthRequiredException) {
            rows = emptyList()
            error = "请先在校园活动平台完成 jAccount 登录，再返回查询。"
        } catch (e: IOException) {
            error = if (e is RateLimitException) e.message else "活动查询失败，请重试或打开校园活动平台。"
        } finally {
            loading = false
        }
    }
    LaunchedEffect(filter, attempt) {
        if (list.firstVisibleItemIndex != 0 || list.firstVisibleItemScrollOffset != 0) {
            list.scrollToItem(0)
        }
    }
    val url = web
    if (url != null) {
        fun close() {
            web = null
            blocked = false
            if (url == CAMPUS_SITE) refresh()
        }
        BackHandler { close() }
        Column {
            TextButton(onClick = { close() }) {
                Text(if (url == CAMPUS_SITE) "完成登录，返回查询" else "返回活动列表")
            }
            if (blocked) Text("已阻止跳转到校外页面")
            AndroidView(factory = { context ->
                loginWebView(context, "campus", onBlocked = { blocked = true }) {}.apply { loadUrl(url) }
            }, onRelease = { it.destroyLoginView() }, modifier = Modifier.fillMaxSize())
        }
        return
    }

    val visible = remember(rows, filter, now) { rows.filter { filter.matches(it, now) } }
    val nearEnd by remember(visible.size, sparsePages) {
        derivedStateOf {
            shouldPrefetch(visible.size, list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1, sparsePages)
        }
    }
    fun nextPage() {
        loading = true
        page++
    }
    LaunchedEffect(nearEnd, more, loading, error) {
        if (nearEnd && more && !loading && error == null) nextPage()
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(input, { input = it }, Modifier.weight(1f), singleLine = true,
                placeholder = { Text("活动关键词") })
            Button(onClick = { refresh() }, enabled = !loading || input.trim() != query) {
                Text(if (input.trim() == query) "刷新" else "查询")
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            FilterChip(!filter.laborOnly && !filter.availableOnly,
                { selectFilter(ActivityFilter(laborOnly = false)) }, { Text("全部") })
            FilterChip(filter.laborOnly, { selectFilter(filter.copy(laborOnly = !filter.laborOnly)) },
                { Text("有劳动学时") })
            FilterChip(filter.availableOnly, { selectFilter(filter.copy(availableOnly = !filter.availableOnly)) },
                { Text("有名额") })
            TextButton(onClick = { web = CAMPUS_SITE }) { Text("活动平台") }
        }
        if (loading && rows.isEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error)
            Button(onClick = { web = CAMPUS_SITE }) { Text("打开平台登录") }
        }
        if (rows.isNotEmpty() || (!loading && error == null)) {
            val missing = rows.count { it.detailFailed }
            Text("已查 ${rows.size} 项 · 显示 ${visible.size} 项" +
                if (missing > 0) " · $missing 项详情未能读取" else " · 学时和名额以平台为准",
                style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(Modifier.weight(1f), state = list, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (visible.isEmpty() && !loading && error == null) item {
                Text(when {
                    filter.availableOnly -> "已查活动中没有符合条件且确认有余位的活动，可取消“有名额”查看。"
                    filter.laborOnly -> "已查活动中未识别到劳动学时，可查看全部活动。"
                    else -> "未找到活动"
                })
            }
            items(visible, key = { it.id }) { item ->
                Card(onClick = { web = item.link }, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Text(listOfNotNull(item.labor?.let { "劳动 $it" }, item.status(now)).joinToString("  ·  "),
                            color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                        Text(item.title, style = MaterialTheme.typography.titleMedium)
                        Text(item.quota, style = MaterialTheme.typography.titleSmall,
                            color = if (item.full) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                        Text("报名开始  " + (item.start?.toString()?.replace('T', ' ') ?: "详见平台"))
                        Text("报名截止  " + (item.end?.toString()?.replace('T', ' ') ?: "详见平台"))
                        if (item.schedule.isNotBlank()) Text("活动  " + item.schedule, style = MaterialTheme.typography.bodySmall)
                        if (item.address.isNotBlank()) Text(item.address, style = MaterialTheme.typography.bodySmall)
                        Text("查看详情与报名 ›", color = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            if (loading && rows.isNotEmpty()) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if (more && !loading && error == null && sparsePages >= 3) item {
                OutlinedButton(onClick = { sparsePages = 0; nextPage() }, modifier = Modifier.fillMaxWidth()) {
                    Text("连续三页未找到符合条件的活动，继续查询")
                }
            }
        }
    }
}
