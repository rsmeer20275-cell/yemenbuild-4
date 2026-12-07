package com.lynx.yemenbuild.network

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.OutputStreamWriter
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.dnsoverhttps.DnsOverHttps
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.TimeUnit
import java.net.URLEncoder
import java.util.zip.ZipInputStream

data class DeviceCodeResponse(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String,
    val intervalSec: Int
)

object GitHubClient {

    private const val API = "https://api.github.com"

    @Volatile
    var useDoh: Boolean = false

    private val systemClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    private val dohClient: OkHttpClient by lazy {
        val bootstrap = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
        val doh = DnsOverHttps.Builder()
            .client(bootstrap)
            .url("https://1.1.1.1/dns-query".toHttpUrl())
            .bootstrapDnsHosts(
                InetAddress.getByName("1.1.1.1"),
                InetAddress.getByName("8.8.8.8")
            )
            .build()
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .dns(doh)
            .build()
    }

    private fun client(): OkHttpClient = if (useDoh) dohClient else systemClient

    private fun execHttp(
        urlStr: String,
        method: String,
        token: String? = null,
        bodyStr: String? = null,
        contentType: String = "application/json",
        accept: String = "application/vnd.github+json",
        extraGitHubHeaders: Boolean = true
    ): Pair<Int, String> {
        val reqBody = when {
            method == "GET" || method == "DELETE" || method == "HEAD" -> null
            else -> (bodyStr ?: "").toRequestBody(contentType.toMediaType())
        }
        val rb = Request.Builder()
            .url(urlStr)
            .method(method, reqBody)
            .header("Accept", accept)
        if (!token.isNullOrBlank()) {
            rb.header("Authorization", "Bearer ${token.trim()}")
        }
        if (extraGitHubHeaders) {
            rb.header("X-GitHub-Api-Version", "2022-11-28")
        }
        client().newCall(rb.build()).execute().use { resp ->
            return resp.code to (resp.body?.string().orEmpty())
        }
    }

    private fun execHttpBytes(urlStr: String, token: String): Pair<Int, ByteArray> {
        val rb = Request.Builder()
            .url(urlStr)
            .get()
            .header("Authorization", "Bearer ${token.trim()}")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
        client().newCall(rb.build()).execute().use { resp ->
            return resp.code to (resp.body?.bytes() ?: ByteArray(0))
        }
    }

    suspend fun startDeviceFlow(clientId: String): Result<DeviceCodeResponse> = withContext(Dispatchers.IO) {
        try {
            val form = "client_id=${URLEncoder.encode(clientId, "UTF-8")}&scope=${URLEncoder.encode("repo workflow", "UTF-8")}"
            val (code, body) = execHttp("https://github.com/login/device/code", "POST", null, form, "application/x-www-form-urlencoded", "application/json", false)
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: $body"))
            val obj = JSONObject(body)
            val dc = obj.optString("device_code")
            if (dc.isBlank()) return@withContext Result.failure(Exception(obj.optString("error_description", body)))
            Result.success(
                DeviceCodeResponse(
                    deviceCode = dc,
                    userCode = obj.getString("user_code"),
                    verificationUri = obj.getString("verification_uri"),
                    intervalSec = obj.optInt("interval", 5)
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun pollDeviceToken(clientId: String, deviceCode: String): String? = withContext(Dispatchers.IO) {
        try {
            val form = "client_id=${URLEncoder.encode(clientId, "UTF-8")}&device_code=${URLEncoder.encode(deviceCode, "UTF-8")}&grant_type=urn:ietf:params:oauth:grant-type:device_code"
            val (_, body) = execHttp("https://github.com/login/oauth/access_token", "POST", null, form, "application/x-www-form-urlencoded", "application/json", false)
            val obj = JSONObject(body)
            obj.optString("access_token", "").ifBlank { null }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getUsername(token: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val (code, body) = execHttp("$API/user", "GET", token)
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: $body"))
            Result.success(JSONObject(body).getString("login"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun ensureRepo(
        token: String,
        repoName: String,
        waitUntilOnline: suspend () -> Unit = {}
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        var lastErr = ""
        repeat(10) { attempt ->
            waitUntilOnline()
            try {
                val payload = JSONObject().put("name", repoName).put("auto_init", false).put("private", false)
                val (code, errBody) = execHttp("$API/user/repos", "POST", token, payload.toString())
                if (code == 201 || code == 422) return@withContext Result.success(true)
                lastErr = "HTTP $code: $errBody"
                if (code in 400..499 && code != 409 && code != 429) {
                    return@withContext Result.failure(Exception(lastErr))
                }
            } catch (e: Exception) {
                lastErr = e.message ?: "انقطع الاتصال"
            }
            kotlinx.coroutines.delay(((attempt + 1) * 3000L).coerceAtMost(12000L))
        }
        Result.failure(Exception(lastErr.ifBlank { "تعذر الاتصال بـ GitHub" }))
    }

    suspend fun pushZipBatchViaTree(
        token: String,
        owner: String,
        repo: String,
        entries: List<Pair<String, ByteArray>>,
        waitUntilOnline: suspend () -> Unit = {},
        onProgress: suspend (String, Int) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            if (entries.isEmpty()) return@withContext Result.failure(Exception("ملف ZIP فارغ"))

            // Detect default branch & head commit SHA
            var branch = "main"
            var headCommitSha = getBranchHeadSha(token, owner, repo, "main")
            if (headCommitSha == null) {
                val masterSha = getBranchHeadSha(token, owner, repo, "master")
                if (masterSha != null) {
                    branch = "master"
                    headCommitSha = masterSha
                }
            }

            // If repository is completely empty, upload first entry via contents API to initialize branch
            var startIndex = 0
            if (headCommitSha == null) {
                val (firstPath, firstBytes) = entries[0]
                withContext(Dispatchers.Main) { onProgress("📤 تهيئة المستودع: $firstPath", 5) }
                val initRes = putSingleFileWithRetry(token, owner, repo, firstPath, firstBytes, waitUntilOnline)
                if (initRes.isFailure) return@withContext Result.failure(initRes.exceptionOrNull()!!)
                startIndex = 1
                headCommitSha = getBranchHeadSha(token, owner, repo, "main")
                    ?: return@withContext pushEntriesSequentially(token, owner, repo, entries.drop(1), waitUntilOnline, onProgress)
            }

            if (startIndex >= entries.size) return@withContext Result.success(entries.size)

            val baseTreeSha = getCommitTreeSha(token, owner, repo, headCommitSha)
            val treeItems = JSONArray()
            val remaining = entries.subList(startIndex, entries.size)
            for ((idx, pair) in remaining.withIndex()) {
                val (path, bytes) = pair
                val pct = 5 + ((idx + 1) * 40) / remaining.size.coerceAtLeast(1)
                withContext(Dispatchers.Main) { onProgress("⚡ تجهيز (${idx + 1}/${remaining.size}): $path", pct) }
                val blobSha = createBlobWithRetry(token, owner, repo, bytes, waitUntilOnline)
                    ?: return@withContext pushEntriesSequentially(token, owner, repo, entries, waitUntilOnline, onProgress)
                treeItems.put(JSONObject().apply {
                    put("path", path)
                    put("mode", "100644")
                    put("type", "blob")
                    put("sha", blobSha)
                })
            }

            withContext(Dispatchers.Main) { onProgress("🚀 إرسال جميع الملفات دفعة واحدة (Commit واحد)...", 48) }
            val treePayload = JSONObject().apply {
                if (baseTreeSha != null) put("base_tree", baseTreeSha)
                put("tree", treeItems)
            }
            val newTreeSha = postJsonForSha(token, "$API/repos/$owner/$repo/git/trees", treePayload, waitUntilOnline)
                ?: return@withContext pushEntriesSequentially(token, owner, repo, entries, waitUntilOnline, onProgress)

            val commitPayload = JSONObject().apply {
                put("message", "Upload ${entries.size} files via YemenBuild (Batch)")
                put("tree", newTreeSha)
                put("parents", JSONArray().put(headCommitSha))
            }
            val newCommitSha = postJsonForSha(token, "$API/repos/$owner/$repo/git/commits", commitPayload, waitUntilOnline)
                ?: return@withContext pushEntriesSequentially(token, owner, repo, entries, waitUntilOnline, onProgress)

            val refOk = patchRef(token, owner, repo, branch, newCommitSha, waitUntilOnline)
            if (!refOk) return@withContext pushEntriesSequentially(token, owner, repo, entries, waitUntilOnline, onProgress)

            Result.success(entries.size)
        } catch (e: Exception) {
            pushEntriesSequentially(token, owner, repo, entries, waitUntilOnline, onProgress)
        }
    }

    private suspend fun pushEntriesSequentially(
        token: String,
        owner: String,
        repo: String,
        entries: List<Pair<String, ByteArray>>,
        waitUntilOnline: suspend () -> Unit,
        onProgress: suspend (String, Int) -> Unit
    ): Result<Int> {
        var count = 0
        for ((path, bytes) in entries) {
            count++
            val pct = (count * 50) / entries.size.coerceAtLeast(1)
            withContext(Dispatchers.Main) { onProgress("📤 رفع ($count/${entries.size}): $path", pct) }
            val r = putSingleFileWithRetry(token, owner, repo, path, bytes, waitUntilOnline)
            if (r.isFailure) return Result.failure(r.exceptionOrNull()!!)
        }
        return Result.success(count)
    }

    private suspend fun putSingleFileWithRetry(
        token: String,
        owner: String,
        repo: String,
        path: String,
        bytes: ByteArray,
        waitUntilOnline: suspend () -> Unit
    ): Result<Boolean> {
        var lastErr = ""
        var attempt = 0
        while (attempt < 50) {
            waitUntilOnline()
            attempt++
            var conn: HttpURLConnection? = null
            try {
                val existingSha = getFileSha(token, owner, repo, path)
                val localBlobSha = gitBlobSha1(bytes)
                if (existingSha != null && existingSha == localBlobSha) return Result.success(true)
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                val payload = JSONObject().apply {
                    put("message", "Upload $path via YemenBuild")
                    put("content", b64)
                    if (existingSha != null) put("sha", existingSha)
                }
                conn = openApi("$API/repos/$owner/$repo/contents/$path", "PUT", token).apply {
                    connectTimeout = 20000
                    readTimeout = 45000
                    doOutput = true
                }
                OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                val code = conn.responseCode
                val err = if (code !in 200..299) conn.errorStream?.bufferedReader()?.readText().orEmpty() else ""
                if (code in 200..299) return Result.success(true)
                lastErr = "HTTP $code: $err"
                if (code in 400..499 && code != 409 && code != 429) break
                kotlinx.coroutines.delay((attempt * 3000L).coerceAtMost(15000L))
            } catch (e: Exception) {
                lastErr = e.message ?: "انقطع الاتصال"
                waitUntilOnline()
                kotlinx.coroutines.delay((attempt * 3000L).coerceAtMost(15000L))
            } finally {
                conn?.disconnect()
            }
        }
        return Result.failure(Exception("تعذر رفع $path: $lastErr"))
    }

    private fun getBranchHeadSha(token: String, owner: String, repo: String, branch: String): String? {
        return try {
            val (code, body) = execHttp("$API/repos/$owner/$repo/git/ref/heads/$branch", "GET", token)
            if (code !in 200..299) null else JSONObject(body).getJSONObject("object").getString("sha")
        } catch (_: Exception) { null }
    }

    private fun getCommitTreeSha(token: String, owner: String, repo: String, commitSha: String): String? {
        return try {
            val (code, body) = execHttp("$API/repos/$owner/$repo/git/commits/$commitSha", "GET", token)
            if (code !in 200..299) null else JSONObject(body).getJSONObject("tree").getString("sha")
        } catch (_: Exception) { null }
    }

    private suspend fun createBlobWithRetry(
        token: String,
        owner: String,
        repo: String,
        bytes: ByteArray,
        waitUntilOnline: suspend () -> Unit
    ): String? {
        val payload = JSONObject().apply {
            put("content", Base64.encodeToString(bytes, Base64.NO_WRAP))
            put("encoding", "base64")
        }
        return postJsonForSha(token, "$API/repos/$owner/$repo/git/blobs", payload, waitUntilOnline)
    }

    private suspend fun postJsonForSha(
        token: String,
        url: String,
        payload: JSONObject,
        waitUntilOnline: suspend () -> Unit
    ): String? {
        repeat(15) { attempt ->
            waitUntilOnline()
            try {
                val (code, body) = execHttp(url, "POST", token, payload.toString())
                if (code in 200..299) return JSONObject(body).optString("sha", "").ifBlank { null }
                if (code in 400..499 && code != 409 && code != 429) return null
            } catch (_: Exception) {
                waitUntilOnline()
            }
            kotlinx.coroutines.delay(((attempt + 1) * 2500L).coerceAtMost(12000L))
        }
        return null
    }

    private suspend fun patchRef(
        token: String,
        owner: String,
        repo: String,
        branch: String,
        commitSha: String,
        waitUntilOnline: suspend () -> Unit
    ): Boolean {
        val payload = JSONObject().apply {
            put("sha", commitSha)
            put("force", true)
        }
        repeat(10) { attempt ->
            waitUntilOnline()
            try {
                val (code, _) = execHttp("$API/repos/$owner/$repo/git/refs/heads/$branch", "PATCH", token, payload.toString())
                if (code in 200..299) return true
            } catch (_: Exception) {
                waitUntilOnline()
            }
            kotlinx.coroutines.delay(((attempt + 1) * 2000L).coerceAtMost(10000L))
        }
        return false
    }

    suspend fun pushZipToRepo(
        token: String,
        owner: String,
        repo: String,
        zipBytes: ByteArray,
        waitUntilOnline: suspend () -> Unit = {},
        onProgress: suspend (String, Int) -> Unit
    ): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val entries = mutableListOf<Pair<String, ByteArray>>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        entries.add(entry.name.trimStart('/') to zis.readBytes())
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            var count = 0
            for ((path, bytes) in entries) {
                count++
                val pct = (count * 50) / entries.size.coerceAtLeast(1)
                withContext(Dispatchers.Main) { onProgress("📤 رفع ($count/${entries.size}): $path", pct) }

                var uploaded = false
                var lastErr = ""
                var attempt = 0
                while (attempt < 50) {
                    waitUntilOnline()
                    attempt++
                    var conn: HttpURLConnection? = null
                    try {
                        val existingSha = getFileSha(token, owner, repo, path)
                        val localBlobSha = gitBlobSha1(bytes)
                        if (existingSha != null && existingSha == localBlobSha) {
                            uploaded = true
                            break
                        }
                        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                        val payload = JSONObject().apply {
                            put("message", "Upload $path via YemenBuild")
                            put("content", b64)
                            if (existingSha != null) put("sha", existingSha)
                        }
                        conn = openApi("$API/repos/$owner/$repo/contents/$path", "PUT", token).apply {
                            connectTimeout = 20000
                            readTimeout = 45000
                            doOutput = true
                        }
                        OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
                        val code = conn.responseCode
                        val err = if (code !in 200..299) conn.errorStream?.bufferedReader()?.readText().orEmpty() else ""
                        if (code in 200..299) {
                            uploaded = true
                            break
                        }
                        lastErr = "HTTP $code: $err"
                        if (code in 400..499 && code != 409 && code != 429) break
                        val waitMs = (attempt * 3000L).coerceAtMost(15000L)
                        withContext(Dispatchers.Main) { onProgress("⏳ إعادة محاولة $path ($attempt)...", pct) }
                        kotlinx.coroutines.delay(waitMs)
                    } catch (e: Exception) {
                        lastErr = e.message ?: "انقطع الاتصال"
                        withContext(Dispatchers.Main) { onProgress("📡 انقطع الاتصال أثناء $path — بانتظار الاستقرار ($attempt)...", pct) }
                        waitUntilOnline()
                        kotlinx.coroutines.delay((attempt * 3000L).coerceAtMost(15000L))
                    } finally {
                        conn?.disconnect()
                    }
                }
                if (!uploaded) {
                    return@withContext Result.failure(Exception("تعذر رفع $path: $lastErr"))
                }
            }
            Result.success(count)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun gitBlobSha1(bytes: ByteArray): String {
        val header = "blob ${bytes.size}\u0000".toByteArray(Charsets.US_ASCII)
        val md = java.security.MessageDigest.getInstance("SHA-1")
        md.update(header)
        md.update(bytes)
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun getFileSha(token: String, owner: String, repo: String, path: String): String? {
        val (code, body) = execHttp("$API/repos/$owner/$repo/contents/$path", "GET", token)
        if (code == 404) return null
        if (code !in 200..299) throw java.io.IOException("HTTP $code")
        return JSONObject(body).optString("sha", "").ifBlank { null }
    }

    data class RunProgressInfo(
        val runId: Long,
        val status: String,
        val conclusion: String,
        val currentStep: String,
        val progressPct: Int,
        val failureDetails: String
    )

    suspend fun getDetailedRunProgress(token: String, owner: String, repo: String): Result<RunProgressInfo> = withContext(Dispatchers.IO) {
        try {
            val (code, body) = execHttp("$API/repos/$owner/$repo/actions/runs?per_page=1", "GET", token)
            if (code !in 200..299) {
                val msg = if (code == 404) "المستودع أو تشغيلات البناء غير موجودة (HTTP 404) — تأكد من اسم المستودع وصلاحيات التوكن"
                          else "HTTP $code: $body"
                return@withContext Result.failure(Exception(msg))
            }
            val runs = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) {
                return@withContext Result.success(RunProgressInfo(0L, "waiting", "", "في انتظار بدء GitHub Actions...", 52, ""))
            }
            val r = runs.getJSONObject(0)
            val runId = r.optLong("id")
            val status = r.optString("status")
            val conclusion = r.optString("conclusion", "")

            var stepText = status
            var pct = if (status == "completed") 100 else 60
            var failedJobId = 0L
            var failedStepName = ""

            try {
                val (_, jBody) = execHttp("$API/repos/$owner/$repo/actions/runs/$runId/jobs", "GET", token)
                val jobs = JSONObject(jBody).optJSONArray("jobs") ?: JSONArray()
                if (jobs.length() > 0) {
                    var totalStepsAll = 0
                    var doneCountAll = 0
                    for (j in 0 until jobs.length()) {
                        val job = jobs.getJSONObject(j)
                        val jobId = job.optLong("id")
                        val jobConc = job.optString("conclusion", "")
                        val steps = job.optJSONArray("steps") ?: JSONArray()
                        totalStepsAll += steps.length()
                        for (i in 0 until steps.length()) {
                            val st = steps.getJSONObject(i)
                            val stStatus = st.optString("status")
                            val stConc = st.optString("conclusion", "")
                            val stName = st.optString("name", "")
                            if (stStatus == "completed") doneCountAll++
                            if (stStatus == "in_progress") stepText = "⚙️ $stName"
                            if (stConc == "failure" || (jobConc == "failure" && failedJobId == 0L)) {
                                failedJobId = jobId
                                if (stConc == "failure" || failedStepName.isBlank()) failedStepName = stName
                            }
                        }
                    }
                    if (status != "completed") {
                        pct = (55 + (doneCountAll * 40) / totalStepsAll.coerceAtLeast(1)).coerceIn(55, 95)
                    }
                }
            } catch (_: Exception) {}

            var failureLog = ""
            if (conclusion == "failure" && failedJobId > 0L) {
                failureLog = fetchJobErrorSnippet(token, owner, repo, failedJobId, failedStepName)
            }
            Result.success(RunProgressInfo(runId, status, conclusion, stepText, pct, failureLog))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun fetchJobErrorSnippet(token: String, owner: String, repo: String, jobId: Long, stepName: String): String {
        return try {
            val (code, raw) = execHttp("$API/repos/$owner/$repo/actions/jobs/$jobId/logs", "GET", token)
            if (code !in 200..299) return "الخطوة الفاشلة: $stepName (HTTP $code)"

            val tsRegex = Regex("""^\d{4}-\d{2}-\d{2}T[\d:.]+Z\s*""")
            val ansiRegex = Regex("\u001B\\[[0-9;]*[A-Za-z]")
            val cleanLines = raw.lines().map { line ->
                line.replace(tsRegex, "").replace(ansiRegex, "").trimEnd()
            }

            val extracted = LinkedHashSet<String>()
            var i = 0
            while (i < cleanLines.size) {
                val l = cleanLines[i]
                when {
                    l.contains("FAILURE: Build failed with an exception") || l.startsWith("* What went wrong:") -> {
                        val end = (i + 12).coerceAtMost(cleanLines.size)
                        for (k in i until end) {
                            if (cleanLines[k].startsWith("* Try:")) break
                            if (cleanLines[k].isNotBlank()) extracted.add(cleanLines[k])
                        }
                    }
                    l.contains("e: ") || l.contains("AAPT: error:") || l.contains("Execution failed for task") -> {
                        val end = (i + 4).coerceAtMost(cleanLines.size)
                        for (k in i until end) {
                            if (cleanLines[k].isNotBlank()) extracted.add(cleanLines[k])
                        }
                    }
                    l.contains("Manifest merger failed") || l.contains("Caused by:") ||
                    l.contains("Duplicate class") || l.contains("Could not resolve") ||
                    l.contains("Unresolved reference") || l.contains("##[error]") ||
                    l.contains("Syntax error") || l.contains("Android resource linking failed") -> {
                        extracted.add(l)
                    }
                }
                i++
            }

            val header = if (stepName.isNotBlank()) "📌 الخطوة الفاشلة: $stepName\n\n" else ""
            val body = if (extracted.isNotEmpty()) extracted.toList().takeLast(28).joinToString("\n")
            else cleanLines.filter { it.isNotBlank() }.takeLast(22).joinToString("\n")
            header + body
        } catch (e: Exception) {
            "الخطوة الفاشلة: $stepName (تعذر جلب التفاصيل: ${e.message})"
        }
    }

    fun autoFixProjectEntries(
        entries: MutableList<Pair<String, ByteArray>>,
        buildType: String
    ): Pair<MutableList<Pair<String, ByteArray>>, List<String>> {
        val fixes = mutableListOf<String>()
        val paths = entries.map { it.first }.toMutableSet()

        // 1. Clean raw null bytes in Kotlin/Java files
        for (idx in entries.indices) {
            val (p, b) = entries[idx]
            if ((p.endsWith(".kt") || p.endsWith(".java")) && b.contains(0.toByte())) {
                val fixed = String(b, Charsets.UTF_8).replace("\u0000", "\\u0000").toByteArray(Charsets.UTF_8)
                entries[idx] = p to fixed
                fixes.add("تنظيف Null byte في $p")
            }
        }

        // 2. Ensure .github/workflows/build.yml exists
        if (!paths.any { it.startsWith(".github/workflows/") && (it.endsWith(".yml") || it.endsWith(".yaml")) }) {
            val task = when (buildType) {
                "release" -> "assembleRelease"
                "aab" -> "bundleRelease"
                else -> "assembleDebug"
            }
            val outPath = when (buildType) {
                "release" -> "app/build/outputs/apk/release/*.apk"
                "aab" -> "app/build/outputs/bundle/release/*.aab"
                else -> "app/build/outputs/apk/debug/*.apk"
            }
            val yml = """
                name: Build YemenBuild APK
                on:
                  push:
                    branches: [ main, master ]
                  workflow_dispatch:
                jobs:
                  build:
                    runs-on: ubuntu-latest
                    steps:
                      - uses: actions/checkout@v4
                      - uses: actions/setup-java@v4
                        with:
                          java-version: '17'
                          distribution: 'temurin'
                      - uses: gradle/actions/setup-gradle@v4
                        with:
                          gradle-version: '8.6'
                      - run: gradle $task --no-daemon
                      - uses: actions/upload-artifact@v4
                        with:
                          name: YemenBuild-output
                          path: $outPath
            """.trimIndent()
            entries.add(".github/workflows/build.yml" to yml.toByteArray(Charsets.UTF_8))
            fixes.add("إضافة .github/workflows/build.yml تلقائياً")
        }

        // 3. Ensure gradle/wrapper/gradle-wrapper.properties exists
        if (!paths.contains("gradle/wrapper/gradle-wrapper.properties")) {
            val props = "distributionBase=GRADLE_USER_HOME\ndistributionPath=wrapper/dists\ndistributionUrl=https\\://services.gradle.org/distributions/gradle-8.6-bin.zip\nzipStoreBase=GRADLE_USER_HOME\nzipStorePath=wrapper/dists\n"
            entries.add("gradle/wrapper/gradle-wrapper.properties" to props.toByteArray(Charsets.UTF_8))
            fixes.add("إضافة gradle-wrapper.properties تلقائياً")
        }

        // 4. Ensure app/proguard-rules.pro exists
        if (!paths.contains("app/proguard-rules.pro")) {
            entries.add("app/proguard-rules.pro" to "-keepattributes *Annotation*\n".toByteArray(Charsets.UTF_8))
            fixes.add("إضافة app/proguard-rules.pro تلقائياً")
        }

        // 5. Ensure gradle.properties has android.useAndroidX=true
        val gpIdx = entries.indexOfFirst { it.first == "gradle.properties" }
        if (gpIdx == -1) {
            entries.add("gradle.properties" to "org.gradle.jvmargs=-Xmx2048m -Dfile.encoding=UTF-8\nandroid.useAndroidX=true\n".toByteArray(Charsets.UTF_8))
            fixes.add("إنشاء gradle.properties مع تفعيل AndroidX")
        } else {
            val gpText = String(entries[gpIdx].second, Charsets.UTF_8)
            if (!gpText.contains("android.useAndroidX=true")) {
                entries[gpIdx] = "gradle.properties" to (gpText.trimEnd() + "\nandroid.useAndroidX=true\n").toByteArray(Charsets.UTF_8)
                fixes.add("تفعيل android.useAndroidX=true في gradle.properties")
            }
        }

        // 6. Deep repair AndroidManifest.xml (INTERNET permission, AGP 8+ package attr, android:exported)
        val mfIdx = entries.indexOfFirst { it.first == "app/src/main/AndroidManifest.xml" }
        if (mfIdx != -1) {
            var mfText = String(entries[mfIdx].second, Charsets.UTF_8)
            val origMf = mfText
            if (!mfText.contains("android.permission.INTERNET") && mfText.contains("<application")) {
                mfText = mfText.replace("<application", "<uses-permission android:name=\"android.permission.INTERNET\" />\n    <application", false)
                fixes.add("إضافة صلاحية INTERNET في AndroidManifest.xml")
            }
            val hasNamespace = entries.any { it.first == "app/build.gradle.kts" && String(it.second, Charsets.UTF_8).contains("namespace") }
            if (hasNamespace && mfText.contains(Regex("""<manifest[^>]*\spackage\s*=""""))) {
                mfText = mfText.replace(Regex("""(<manifest[^>]*)\spackage\s*=\s*"[^"]+""""), "$1")
                fixes.add("إزالة package المكرر من AndroidManifest.xml (AGP 8+)")
            }
            if (mfText != origMf) {
                entries[mfIdx] = "app/src/main/AndroidManifest.xml" to mfText.toByteArray(Charsets.UTF_8)
            }
        }

        // 7. Deep repair app/build.gradle.kts (ensure JVM 17 target compatibility)
        val appGrIdx = entries.indexOfFirst { it.first == "app/build.gradle.kts" }
        if (appGrIdx != -1) {
            var grText = String(entries[appGrIdx].second, Charsets.UTF_8)
            if (grText.contains("android {") && !grText.contains("jvmTarget")) {
                val idx = grText.indexOf("buildTypes {")
                if (idx > 0) {
                    grText = grText.substring(0, idx) + "compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }\n    kotlinOptions { jvmTarget = \"17\" }\n    " + grText.substring(idx)
                    entries[appGrIdx] = "app/build.gradle.kts" to grText.toByteArray(Charsets.UTF_8)
                    fixes.add("توحيد JVM 17 في app/build.gradle.kts")
                }
            }
        }

        // 8. Escape raw '&' in XML resource files
        val ampRegex = Regex("""&(?!amp;|lt;|gt;|quot;|apos;|#\d+;|#x[0-9a-fA-F]+;)""")
        for (idx in entries.indices) {
            val (p, b) = entries[idx]
            if (p.endsWith(".xml")) {
                val txt = String(b, Charsets.UTF_8)
                val fixed = ampRegex.replace(txt, "&amp;")
                if (fixed != txt) {
                    entries[idx] = p to fixed.toByteArray(Charsets.UTF_8)
                    fixes.add("تصحيح رمز & في $p")
                }
            }
        }

        return entries to fixes
    }

    fun extractErrorFilePaths(log: String): List<String> {
        val regex = Regex("""(app/[A-Za-z0-9_./-]+\.(?:kt|java|xml|kts|gradle|properties)|\.github/workflows/[A-Za-z0-9_.-]+\.ya?ml|build\.gradle\.kts|settings\.gradle\.kts|gradle\.properties)""")
        val found = regex.findAll(log).map { it.value }.distinct().toMutableList()
        if (log.contains("Manifest merger failed") || log.contains("AndroidManifest")) {
            if (!found.contains("app/src/main/AndroidManifest.xml")) found.add("app/src/main/AndroidManifest.xml")
        }
        if (log.contains("Could not resolve") || log.contains("compileSdk") || log.contains("jvmTarget") || log.contains("Dependency")) {
            if (!found.contains("app/build.gradle.kts")) found.add("app/build.gradle.kts")
        }
        if (log.contains("AAPT: error:") || log.contains("resource")) {
            if (!found.contains("app/src/main/res/values/strings.xml")) found.add("app/src/main/res/values/strings.xml")
        }
        return found.take(3)
    }

    fun tryRuleBasedRepoFix(filePath: String, content: String, errorLog: String): String? {
        // 1. Android 12+ missing android:exported on activity/service/receiver
        if (filePath.endsWith("AndroidManifest.xml") && errorLog.contains("android:exported")) {
            var fixed = content
            fixed = fixed.replace(Regex("""(<(?:activity|service|receiver)[^>]*)(?<!exported="true"|exported="false")(\s*>)""")) { m ->
                if (m.groupValues[1].contains("android:exported")) m.value
                else "${m.groupValues[1]} android:exported=\"true\"${m.groupValues[2]}"
            }
            if (fixed != content) return fixed
        }
        // 2. Missing jvmTarget = "17" or compileSdk bump in app/build.gradle.kts
        if (filePath == "app/build.gradle.kts" && (errorLog.contains("jvmTarget") || errorLog.contains("Inconsistent JVM-target"))) {
            if (!content.contains("jvmTarget")) {
                val idx = content.lastIndexOf("}")
                if (idx > 0) {
                    return content.substring(0, idx) + "\n    kotlinOptions { jvmTarget = \"17\" }\n" + content.substring(idx)
                }
            }
        }
        // 3. Raw null byte in Kotlin/Java
        if ((filePath.endsWith(".kt") || filePath.endsWith(".java")) && content.contains("\u0000")) {
            return content.replace("\u0000", "\\u0000")
        }
        return null
    }

    suspend fun aiFixFileContent(filePath: String, fileContent: String, errorLog: String, token: String = ""): Result<String> = withContext(Dispatchers.IO) {
        val sysPrompt = "You are an expert Android/Gradle/Kotlin engineer. Fix the error in the given file. Return ONLY the complete corrected file content with NO markdown fences and NO explanation."
        val userPrompt = "File: $filePath\n\nError Log:\n${errorLog.take(1800)}\n\nCurrent File Content:\n${fileContent.take(12000)}"
        val res = callGitHubModelsChat(token, sysPrompt, userPrompt)
        res.mapCatching { raw ->
            var fixed = raw.trim()
            if (fixed.startsWith("```")) {
                fixed = fixed.lines().drop(1).dropLastWhile { it.trim().startsWith("```") }.joinToString("\n").trim()
            }
            if (fixed.isBlank()) throw Exception("لم يرجع الذكاء الاصطناعي كوداً صالحاً")
            fixed
        }
    }

    private fun callGitHubModelsChat(token: String, systemPrompt: String, userPrompt: String): Result<String> {
        val cleanToken = token.trim()
        if (cleanToken.isBlank()) {
            return Result.failure(Exception("اربط حساب GitHub أولاً لاستخدام GitHub Models AI"))
        }
        val endpoints = listOf(
            "https://models.github.ai/inference/chat/completions" to "openai/gpt-4o-mini",
            "https://models.inference.ai.azure.com/chat/completions" to "gpt-4o-mini"
        )
        var lastErr = ""
        for ((url, modelName) in endpoints) {
            try {
                val payload = JSONObject().apply {
                    put("model", modelName)
                    put("messages", JSONArray().apply {
                        put(JSONObject().put("role", "system").put("content", systemPrompt))
                        put(JSONObject().put("role", "user").put("content", userPrompt))
                    })
                    put("temperature", 0.2)
                }
                val (code, body) = execHttp(url, "POST", cleanToken, payload.toString(), "application/json", "application/vnd.github+json", false)
                if (code in 200..299) {
                    val content = JSONObject(body).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
                    return Result.success(content)
                }
                lastErr = "HTTP $code: $body"
            } catch (e: Exception) {
                lastErr = e.message ?: "خطأ اتصال"
            }
        }
        return Result.failure(Exception("تعذر الاتصال بـ GitHub Models AI ($lastErr)"))
    }

    fun validateProjectEntries(entries: List<Pair<String, ByteArray>>): List<String> {
        val issues = mutableListOf<String>()
        val paths = entries.map { it.first }.toSet()
        if (!paths.any { it.startsWith(".github/workflows/") && (it.endsWith(".yml") || it.endsWith(".yaml")) }) {
            issues.add("⚠️ مفقود: ملف GitHub Actions (.github/workflows/build.yml)")
        }
        if (!paths.contains("settings.gradle.kts") && !paths.contains("settings.gradle")) {
            issues.add("⚠️ مفقود: settings.gradle.kts أو settings.gradle")
        }
        if (!paths.contains("app/build.gradle.kts") && !paths.contains("app/build.gradle")) {
            issues.add("⚠️ مفقود: app/build.gradle.kts أو app/build.gradle")
        }
        if (!paths.contains("app/src/main/AndroidManifest.xml")) {
            issues.add("⚠️ مفقود: app/src/main/AndroidManifest.xml")
        }
        val factory = org.xmlpull.v1.XmlPullParserFactory.newInstance()
        for ((path, bytes) in entries) {
            if (path.endsWith(".xml")) {
                try {
                    val parser = factory.newPullParser()
                    parser.setInput(java.io.StringReader(String(bytes, Charsets.UTF_8)))
                    while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {}
                } catch (e: org.xmlpull.v1.XmlPullParserException) {
                    issues.add("❌ خطأ XML في $path (سطر ${e.lineNumber}): ${e.message?.lines()?.firstOrNull()}")
                } catch (_: Exception) {}
            } else if (path.endsWith(".kt") || path.endsWith(".java")) {
                if (bytes.contains(0.toByte())) {
                    issues.add("❌ خطأ ترميز: الملف $path يحتوي على Null byte (0x00)")
                }
            }
        }
        return issues
    }

    suspend fun getLatestRunStatus(token: String, owner: String, repo: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/runs?per_page=1", "GET", token)
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
            conn.disconnect()
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: تعذر الوصول لتشغيلات البناء"))
            val runs = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) return@withContext Result.success("لا يوجد تشغيل بناء بعد.")
            val r = runs.getJSONObject(0)
            val status = r.optString("status")
            val conclusion = r.optString("conclusion", "قيد التنفيذ")
            val id = r.optLong("id")
            Result.success("تشغيل #$id • الحالة: $status • النتيجة: $conclusion")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun downloadLatestApk(token: String, owner: String, repo: String, outDir: File): Result<File> = withContext(Dispatchers.IO) {
        try {
            val (code, body) = execHttp("$API/repos/$owner/$repo/actions/artifacts?per_page=5", "GET", token)
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: تعذر جلب ملفات APK"))
            val arts = JSONObject(body).optJSONArray("artifacts") ?: JSONArray()
            if (arts.length() == 0) return@withContext Result.failure(Exception("لا يوجد APK جاهز بعد. انتظر اكتمال البناء."))
            val dlUrl = arts.getJSONObject(0).getString("archive_download_url")
            val (dlCode, zipBytes) = execHttpBytes(dlUrl, token)
            if (dlCode !in 200..299) return@withContext Result.failure(Exception("HTTP $dlCode: تعذر تنزيل الـ Artifact"))

            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory && (entry.name.endsWith(".apk") || entry.name.endsWith(".aab"))) {
                        val apkFile = File(outDir, if (entry.name.endsWith(".aab")) "built_app_${System.currentTimeMillis()}.aab" else "built_app_${System.currentTimeMillis()}.apk")
                        apkFile.writeBytes(zis.readBytes())
                        return@withContext Result.success(apkFile)
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            Result.failure(Exception("لم يتم العثور على ملف APK داخل الـ Artifact."))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun listUserRepos(token: String): Result<List<String>> = withContext(Dispatchers.IO) {
        try {
            val (code, body) = execHttp("$API/user/repos?sort=updated&per_page=30", "GET", token)
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: تعذر جلب المستودعات"))
            val arr = JSONArray(body)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val n = arr.getJSONObject(i).optString("name")
                if (n.isNotBlank()) list.add(n)
            }
            Result.success(list)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun rerunLatestWorkflow(token: String, owner: String, repo: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val conn = openApi("$API/repos/$owner/$repo/actions/runs?per_page=1", "GET", token)
            val body = conn.inputStream.bufferedReader().readText()
            conn.disconnect()
            val runs = JSONObject(body).optJSONArray("workflow_runs") ?: JSONArray()
            if (runs.length() == 0) return@withContext Result.failure(Exception("لا يوجد تشغيل سابق لإعادته."))
            val runId = runs.getJSONObject(0).getLong("id")
            val (code, _) = execHttp("$API/repos/$owner/$repo/actions/runs/$runId/rerun", "POST", token, "")
            if (code in 200..299) Result.success("⚡ تم إعادة تشغيل البناء #$runId")
            else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun fetchRepoFile(token: String, owner: String, repo: String, path: String): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        try {
            val (code, body) = execHttp("$API/repos/$owner/$repo/contents/$path", "GET", token)
            if (code !in 200..299) return@withContext Result.failure(Exception("HTTP $code: الملف غير موجود"))
            val obj = JSONObject(body)
            val sha = obj.getString("sha")
            val contentB64 = obj.getString("content").replace("\n", "")
            val text = String(Base64.decode(contentB64, Base64.DEFAULT), Charsets.UTF_8)
            Result.success(sha to text)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateRepoFile(token: String, owner: String, repo: String, path: String, text: String, sha: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val b64 = Base64.encodeToString(text.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val payload = JSONObject().apply {
                put("message", "Edit $path via YemenBuild")
                put("content", b64)
                put("sha", sha)
            }
            val (code, _) = execHttp("$API/repos/$owner/$repo/contents/$path", "PUT", token, payload.toString())
            if (code in 200..299) Result.success(true) else Result.failure(Exception("HTTP $code"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteRepo(token: String, owner: String, repo: String): Result<Boolean> = withContext(Dispatchers.IO) {
        try {
            val (code, _) = execHttp("$API/repos/$owner/$repo", "DELETE", token)
            if (code in 200..299) Result.success(true) else Result.failure(Exception("HTTP $code (تأكد من صلاحية delete_repo)"))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun explainErrorWithAi(logText: String, token: String = ""): Result<String> = withContext(Dispatchers.IO) {
        callGitHubModelsChat(
            token = token,
            systemPrompt = "أنت خبير Android وGradle. اشرح سبب خطأ البناء التالي بالعربية باختصار واذكر الحل الدقيق.",
            userPrompt = logText.take(3000)
        )
    }

    private fun openApi(urlStr: String, method: String, token: String): HttpURLConnection {
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 30000
            readTimeout = 45000
            setRequestProperty("Authorization", "Bearer ${token.trim()}")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("Content-Type", "application/json")
        }
    }

    suspend fun generateMainActivityFromPrompt(appName: String, appPrompt: String, token: String): Result<String> = withContext(Dispatchers.IO) {
        val sysPrompt = "You are an expert Android Kotlin developer. Generate a complete, single-file, compilable MainActivity.kt in package com.lynx.aigenerated using standard Android Views (LinearLayout, TextView, EditText, Button, ScrollView, Toast) with NO external libraries beyond androidx.appcompat.app.AppCompatActivity and android.os.Bundle. Support Arabic RTL cleanly. Return ONLY raw Kotlin code with NO markdown fences."
        val userPrompt = "App Name: $appName\nDescription: $appPrompt"
        callGitHubModelsChat(token, sysPrompt, userPrompt).mapCatching { raw ->
            var code = raw.trim()
            if (code.startsWith("```")) {
                code = code.lines().drop(1).dropLastWhile { it.trim().startsWith("```") }.joinToString("\n").trim()
            }
            if (!code.contains("class MainActivity")) throw Exception("لم يولّد الذكاء الاصطناعي كود MainActivity صالح")
            code
        }
    }

    suspend fun publishApkRelease(
        token: String,
        owner: String,
        repo: String,
        tagName: String,
        apkFile: File
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val payload = JSONObject().apply {
                put("tag_name", tagName)
                put("name", "$repo $tagName")
                put("body", "Automated release built by YemenBuild AI")
                put("draft", false)
                put("prerelease", false)
            }
            val (code, body) = execHttp("$API/repos/$owner/$repo/releases", "POST", token, payload.toString())
            if (code !in 200..299) return@withContext Result.failure(Exception("فشل إنشاء Release: HTTP $code"))
            val relObj = JSONObject(body)
            val htmlUrl = relObj.getString("html_url")
            val uploadUrl = relObj.getString("upload_url").substringBefore("{") + "?name=${URLEncoder.encode(apkFile.name, "UTF-8")}"
            val req = Request.Builder()
                .url(uploadUrl)
                .post(apkFile.readBytes().toRequestBody("application/vnd.android.package-archive".toMediaType()))
                .header("Authorization", "Bearer ${token.trim()}")
                .header("Accept", "application/vnd.github+json")
                .header("Content-Type", "application/vnd.android.package-archive")
                .build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext Result.failure(Exception("فشل رفع APK للـ Release: HTTP ${resp.code}"))
            }
            Result.success(htmlUrl)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun sendTelegramNotification(botToken: String, chatId: String, message: String): Boolean = withContext(Dispatchers.IO) {
        if (botToken.isBlank() || chatId.isBlank()) return@withContext false
        try {
            val payload = JSONObject().apply {
                put("chat_id", chatId.trim())
                put("text", message)
            }
            val (code, _) = execHttp(
                "https://api.telegram.org/bot${botToken.trim()}/sendMessage",
                "POST",
                null,
                payload.toString(),
                "application/json",
                "application/json",
                false
            )
            code in 200..299
        } catch (_: Exception) {
            false
        }
    }

    fun injectMultiProjectWorkflowIfNeeded(entries: MutableList<Pair<String, ByteArray>>): List<String> {
        val notes = mutableListOf<String>()
        val paths = entries.map { it.first }.toSet()
        val hasWorkflow = paths.any { it.startsWith(".github/workflows/") && (it.endsWith(".yml") || it.endsWith(".yaml")) }
        if (hasWorkflow) return notes

        if (paths.contains("pubspec.yaml")) {
            val flutterYml = """
name: Build Flutter APK
on: [push, workflow_dispatch]
jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: subosito/flutter-action@v2
        with:
          channel: 'stable'
      - run: flutter pub get && flutter build apk --debug
      - uses: actions/upload-artifact@v4
        with:
          name: flutter-debug-apk
          path: build/app/outputs/flutter-apk/*.apk
""".trimStart()
            entries.add(".github/workflows/build.yml" to flutterYml.toByteArray(Charsets.UTF_8))
            notes.add("تم اكتشاف مشروع Flutter وتوليد Workflow تلقائياً")
        } else if (paths.contains("index.html") && !paths.contains("app/build.gradle.kts") && !paths.contains("app/build.gradle")) {
            val pagesYml = """
name: Deploy GitHub Pages
on: [push, workflow_dispatch]
permissions:
  contents: read
  pages: write
  id-token: write
jobs:
  deploy:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/checkout@v4
      - uses: actions/upload-pages-artifact@v3
        with:
          path: '.'
      - uses: actions/deploy-pages@v4
""".trimStart()
            entries.add(".github/workflows/build.yml" to pagesYml.toByteArray(Charsets.UTF_8))
            notes.add("تم اكتشاف موقع ويب وتوليد Workflow لنشر GitHub Pages")
        }
        return notes
    }

}
