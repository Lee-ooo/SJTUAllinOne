package dev.sjtu.allinone.data

import androidx.room.Room
import dev.sjtu.allinone.data.local.*
import dev.sjtu.allinone.data.remote.*
import dev.sjtu.allinone.domain.DeadlineEdit
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class RepositorySyncTest {
    private lateinit var db: AppDatabase
    private lateinit var repository: AppRepository
    private var respond: (Request) -> Response = { error("Unexpected request") }
    private val account = "sync-regression"
    private fun reply(request: Request, body: String, code: Int = 200, next: String? = null) = Response.Builder()
        .request(request).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
        .header("Content-Type", "application/json")
        .apply { if (next != null) header("Link", "<$next>; rel=\"next\"") }
        .body(body.toResponseBody("application/json".toMediaType())).build()

    @Before fun setup() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        val client = OkHttpClient.Builder().addInterceptor { respond(it.request()) }.build()
        val school = SchoolApi(JsonTransport(client, "j.sjtu.edu.cn"))
        val canvas = CanvasApi(JsonTransport(client, "oc.sjtu.edu.cn"))
        repository = AppRepository(db, Settings(context), school, canvas,
            IdsApi(client, JsonTransport(client, "ids.sjtu.edu.cn")),
            SessionCookieJar(context, "j.sjtu.edu.cn", "school") { account },
            SessionCookieJar(context, "oc.sjtu.edu.cn", "canvas") { account }, { account }, {})
    }
    @After fun teardown() { db.close() }

    @Test fun `Canvas assignments use the earliest due or lock date`(): Unit = runBlocking {
        val early = "2026-11-04T00:00:00Z"
        val late = "2026-11-05T00:00:00Z"
        respond = { request ->
            when (request.url.encodedPath) {
                "/api/v1/courses" -> reply(request, """[{"id":1,"name":"课程"}]""")
                "/api/v1/courses/1/assignments" -> reply(request, """[
                    {"id":10,"name":"先关闭","due_at":"$late","lock_at":"$early"},
                    {"id":11,"name":"先截止","due_at":"$early","lock_at":"$late"},
                    {"id":12,"name":"只有截止","due_at":"$early","lock_at":null},
                    {"id":13,"name":"只有关闭","due_at":null,"lock_at":"$early"},
                    {"id":14,"name":"只有开始","unlock_at":"$early"}
                ]""")
                else -> error("Unexpected path")
            }
        }
        repository.syncAssignments()
        val expected = Instant.parse(early).toEpochMilli()
        val deadlines = db.assignments().allNow(account).associate { it.remoteId to it.dueAt }
        assertEquals(mapOf("10" to expected, "11" to expected, "12" to expected, "13" to expected, "14" to null), deadlines)
    }

    @Test fun `cached missing assignments stay hidden until Canvas clears the flag`(): Unit = runBlocking {
        val dao = db.assignments()
        val id = stableId(account, "canvas", "1", "10")
        val cached = AssignmentEntity(id, account, "canvas", "1", "课程", remoteId = "10",
            name = "作业", dueAt = 0L, missing = true, localCompleted = true, notes = "备注", updatedAt = 0)
        dao.insert(listOf(cached, cached.copy(id = "local", source = "local", missing = false)))
        assertEquals(listOf("local"), dao.observeVisible(account).first().map { it.id })

        var missing = true
        respond = { request ->
            if (request.url.encodedPath == "/api/v1/courses") reply(request, """[{"id":1,"name":"课程"}]""")
            else reply(request, """[
                {"id":10,"name":"作业","due_at":"2099-01-01T00:00:00Z","submission":{"missing":$missing}},
                {"id":11,"name":"没有日期","submission":{"missing":true,"workflow_state":"graded"}},
                {"id":12,"name":"正常逾期","due_at":"2020-01-01T00:00:00Z","submission":{"missing":false}}
            ]""")
        }
        repository.syncAssignments()
        assertEquals(setOf("local", stableId(account, "canvas", "1", "12")),
            dao.observeVisible(account).first().map { it.id }.toSet())
        missing = false
        repository.syncAssignments()
        val restored = dao.observeVisible(account).first().single { it.id == id }
        assertTrue(restored.localCompleted)
        assertEquals("备注", restored.notes)
    }

    @Test fun `partial Canvas pagination failure preserves failed courses and local settings`(): Unit = runBlocking {
        val stable = stableId(account, "canvas", "1", "10")
        val oldDue = java.time.Instant.parse("2026-11-04T00:00:00Z").toEpochMilli()
        val old = AssignmentEntity(stable, account, "canvas", "1", "课程一", name = "旧任务",
            dueAt = oldDue, reminderAt = oldDue - 3_600_000, notes = "保留备注", updatedAt = 0)
        db.assignments().insert(listOf(old,
            old.copy(id = "failed", courseId = "2", name = "失败课程缓存"),
            old.copy(id = "absent", courseId = "3", name = "暂不可删除")))
        respond = { request ->
            when (request.url.encodedPath) {
                "/api/v1/courses" -> reply(request, """[{"id":1,"name":"课程一"},{"id":2,"name":"课程二"}]""")
                "/api/v1/courses/1/assignments" -> reply(request,
                    """[{"id":10,"name":"更新任务","due_at":"2026-11-05T00:00:00Z"}]""")
                "/api/v1/courses/2/assignments" -> if (request.url.queryParameter("page") == "2")
                    reply(request, "{}", 503) else reply(request, "[]", next = "https://oc.sjtu.edu.cn/api/v1/courses/2/assignments?page=2")
                else -> error("Unexpected path")
            }
        }
        assertTrue(runCatching { repository.syncAssignments() }.isFailure)
        val saved = db.assignments().allNow(account).associateBy { it.id }
        assertEquals(3, saved.size)
        assertEquals("失败课程缓存", saved["failed"]!!.name)
        assertNotNull(saved["absent"])
        assertEquals("保留备注", saved[stable]!!.notes)
        assertEquals(old.reminderAt!! + 86_400_000, saved[stable]!!.reminderAt)
        assertNotNull(db.sync().get(account, "canvas")!!.error)
    }

    @Test fun `expired login keeps assignments and last success time`(): Unit = runBlocking {
        db.assignments().save(AssignmentEntity("cached", account, "canvas", "1", "课程", name = "缓存", updatedAt = 0))
        db.sync().save(SyncStateEntity(account, "canvas", 123L, null, "VALID"))
        respond = { reply(it, "{}", 401) }
        assertTrue(runCatching { repository.syncAssignments() }.exceptionOrNull() is AuthRequiredException)
        assertEquals(1, db.assignments().allNow(account).size)
        assertEquals("REQUIRED", db.sync().get(account, "canvas")!!.authState)
        assertEquals(123L, db.sync().get(account, "canvas")!!.lastSuccessAt)
    }

    @Test fun `Canvas refresh and local edits preserve the effective deadline and reminder`(): Unit = runBlocking {
        val id = stableId(account, "canvas", "1", "10")
        val originalDue = Instant.parse("2026-11-04T00:00:00Z").toEpochMilli()
        val customDue = Instant.parse("2026-11-10T00:00:00Z").toEpochMilli()
        val latestDue = Instant.parse("2026-11-05T00:00:00Z").toEpochMilli()
        val hour = 3_600_000L
        val original = AssignmentEntity(id, account, "canvas", "1", "课程", name = "旧名称",
            dueAt = originalDue, updatedAt = 0)
        db.assignments().save(original)
        respond = { request ->
            when (request.url.encodedPath) {
                "/api/v1/courses" -> reply(request, """[{"id":1,"name":"课程"}]""")
                "/api/v1/courses/1/assignments" -> {
                    runBlocking {
                        repository.saveAssignmentLocal(
                            original.copy(dueAt = customDue, reminderAt = customDue - hour), DeadlineEdit.CUSTOM,
                        )
                    }
                    reply(request, """[{"id":10,"name":"新名称","due_at":"2026-11-05T00:00:00Z"}]""")
                }
                else -> error("Unexpected path")
            }
        }
        repository.syncAssignments()
        val overridden = db.assignments().byId(account, id)!!
        assertEquals(customDue, overridden.dueAt)
        assertEquals(customDue - hour, overridden.reminderAt)
        assertEquals(latestDue, overridden.canvasDueAt)
        assertEquals("新名称", overridden.name)

        val restored = repository.saveAssignmentLocal(overridden, DeadlineEdit.CANVAS)
        assertFalse(restored.hasDeadlineOverride)
        assertEquals(latestDue, restored.dueAt)
        assertEquals(latestDue - hour, restored.reminderAt)

        val cleared = repository.saveAssignmentLocal(restored.copy(dueAt = null), DeadlineEdit.CUSTOM)
        assertTrue(cleared.hasDeadlineOverride)
        assertNull(cleared.dueAt)
        assertNull(cleared.reminderAt)
    }

    @Test fun `session probe marks only authentication failures and preserves last sync`(): Unit = runBlocking {
        db.sync().save(SyncStateEntity(account, "canvas", 123L, null, "VALID"))
        respond = { reply(it, "{}", 503) }
        assertTrue(runCatching { repository.validateSession("canvas") }.exceptionOrNull() is RemoteException)
        assertEquals("VALID", db.sync().get(account, "canvas")!!.authState)

        respond = { reply(it, "{}", 401) }
        assertTrue(runCatching { repository.validateSession("canvas") }.exceptionOrNull() is AuthRequiredException)
        assertEquals("REQUIRED", db.sync().get(account, "canvas")!!.authState)

        respond = { reply(it, "[]") }
        repository.validateSession("canvas")
        assertEquals(SyncStateEntity(account, "canvas", 123L, null, "VALID"), db.sync().get(account, "canvas"))
    }

    @Test fun `authentication failure within one course requires login without deleting cached tasks`(): Unit = runBlocking {
        db.assignments().save(AssignmentEntity("cached", account, "canvas", "1", "课程", name = "缓存", updatedAt = 0))
        respond = { request ->
            if (request.url.encodedPath == "/api/v1/courses") reply(request, """[{"id":1,"name":"课程"}]""")
            else reply(request, "{}", 403)
        }
        assertTrue(runCatching { repository.syncAssignments() }.exceptionOrNull() is AuthRequiredException)
        assertEquals("REQUIRED", db.sync().get(account, "canvas")!!.authState)
        assertEquals(1, db.assignments().allNow(account).size)
    }

    @Test fun `grade details failure does not discard grade list or cached breakdown`(): Unit = runBlocking {
        val id = stableId(account, "class", "2026-2027", 1, "测试成绩", 0)
        db.academics().saveGrade(GradeEntity(id, account, "2026-2027", 1, "测试成绩", "2", "P",
            jxbId = "class", detailsJson = "[{\"name\":\"旧明细\"}]"))
        respond = { request ->
            if (request.url.encodedPath.endsWith("/list")) reply(request,
                """{"errno":0,"data":[{"name":"测试成绩","year":"2026-2027","semester":1,"jxbId":"class","score":"P","credit":"2"}]}""")
            else reply(request, "{}", 404)
        }
        repository.syncGrades()
        val grade = db.academics().gradesNow(account).single()
        assertEquals("P", grade.score)
        assertNull(grade.gpa)
        assertTrue(grade.detailsJson.contains("旧明细"))
        assertNotNull(db.sync().get(account, "grades")!!.lastSuccessAt)
        assertNotNull(db.sync().get(account, "grades")!!.error)
    }

    @Test fun `incomplete timetable preview never replaces existing courses`(): Unit = runBlocking {
        val monday = java.time.LocalDate.parse("2026-09-14").toEpochDay()
        repository.saveSemester("2026-2027", 1, monday)
        val old = CourseEntity("cached-course", account, "school", "2026-2027", 1, 1, monday,
            "旧课程", startSection = 1, endSection = 2)
        repository.saveTimetable("2026-2027", 1, TimetableSnapshot(listOf(old), 1))
        respond = { request ->
            when {
                request.url.encodedPath.endsWith("/calendar") -> reply(request,
                    """{"errno":0,"data":[{"year":"2026-2027","semester":1,"week":1},{"year":"2026-2027","semester":1,"week":2}]}""")
                request.url.encodedPath.endsWith("/listBySemester") -> reply(request, """{"errno":0,"data":[]}""")
                request.url.queryParameter("week") == "2" -> reply(request, "{}", 503)
                else -> reply(request, """{"errno":0,"data":[{"name":"新课程","day":1,"duration":[1,2]}]}""")
            }
        }
        assertTrue(runCatching { repository.previewTimetable("2026-2027", 1) }.isFailure)
        assertEquals(listOf(old), db.courses().forSemester(account, "2026-2027", 1))
    }
}
