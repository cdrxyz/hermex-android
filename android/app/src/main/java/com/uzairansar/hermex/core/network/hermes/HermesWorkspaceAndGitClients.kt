package com.uzairansar.hermex.core.network.hermes

import com.uzairansar.hermex.core.model.DirectoryListResponse
import com.uzairansar.hermex.core.model.FileResponse
import com.uzairansar.hermex.core.model.GitBranchRef
import com.uzairansar.hermex.core.model.GitBranches
import com.uzairansar.hermex.core.model.GitBranchesResponse
import com.uzairansar.hermex.core.model.GitCheckoutResponse
import com.uzairansar.hermex.core.model.GitCommitMessageResponse
import com.uzairansar.hermex.core.model.GitCommitResponse
import com.uzairansar.hermex.core.model.GitDiffResponse
import com.uzairansar.hermex.core.model.GitFileChange
import com.uzairansar.hermex.core.model.GitInfoResponse
import com.uzairansar.hermex.core.model.GitMutationResponse
import com.uzairansar.hermex.core.model.GitRemoteActionResponse
import com.uzairansar.hermex.core.model.GitStatusResponse
import com.uzairansar.hermex.core.model.WorkspaceEntry
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap

/**
 * Direct Hermes workspace file browsing, preview, download, and whole-workspace fuzzy search.
 * Mirrors iOS `HermesWorkspaceFileClient.swift`.
 */
class HermesWorkspaceClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection

    suspend fun listDirectory(baseCwd: String, relativePath: String? = null): DirectoryListResponse {
        val targetPath = resolveChildPath(baseCwd, relativePath)
        val obj = conn.getJson("/api/fs/list", mapOf("path" to targetPath)).jsonObject
        val error = obj["error"]?.jsonPrimitive?.contentOrNull
        if (!error.isNullOrBlank()) {
            return DirectoryListResponse(path = relativePath ?: "", entries = emptyList(), error = error)
        }
        val entries = obj["entries"]?.jsonArray?.mapNotNull { elem ->
            val e = elem as? JsonObject ?: return@mapNotNull null
            val name = e["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val isDir = e["isDirectory"]?.jsonPrimitive?.booleanOrNull
                ?: e["is_dir"]?.jsonPrimitive?.booleanOrNull
                ?: (e["type"]?.jsonPrimitive?.contentOrNull == "directory")
            val rel = if (relativePath.isNullOrBlank()) name else "${relativePath.trimEnd('/')}/$name"
            WorkspaceEntry(
                name = name,
                path = rel,
                type = if (isDir) "directory" else "file",
                size = e["size"]?.jsonPrimitive?.longOrNull,
            )
        }.orEmpty()
        return DirectoryListResponse(path = relativePath ?: "", entries = entries)
    }

    suspend fun readTextFile(baseCwd: String, relativePath: String): FileResponse {
        val targetPath = resolveChildPath(baseCwd, relativePath)
        val obj = conn.getJson("/api/fs/read-text", mapOf("path" to targetPath)).jsonObject
        val binary = obj["binary"]?.jsonPrimitive?.booleanOrNull == true
        val text = obj["text"]?.jsonPrimitive?.contentOrNull
        return FileResponse(
            path = relativePath,
            content = if (binary) null else text,
            encoding = if (binary) "binary" else "utf-8",
            error = obj["error"]?.jsonPrimitive?.contentOrNull,
        )
    }

    suspend fun downloadFile(
        path: String,
        profile: String? = null,
        sessionId: String? = null,
        maxBytes: Long? = 25L * 1024L * 1024L,
    ): HermesConnection.DownloadedBinary {
        val query = linkedMapOf<String, String?>("path" to path)
        if (!profile.isNullOrBlank()) query["profile"] = profile
        if (!sessionId.isNullOrBlank()) query["session_id"] = sessionId
        return conn.downloadBytes("/api/fs/download", query, maxBytes = maxBytes)
    }

    suspend fun searchWorkspaceFiles(
        cwd: String,
        query: String,
        profile: String? = null,
    ): List<String> {
        val clean = query.trim()
        if (clean.isEmpty()) return emptyList()
        val rpc = HermesRpc(pool.shared(), conn)
        val word = if (clean.length >= 2 && !clean.contains('/')) "@file:$clean" else clean
        val resp = rpc.completePath(word = word, cwd = cwd, profile = profile)
        return resp["items"]?.jsonArray?.mapNotNull { elem ->
            val raw = (elem as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            raw.removePrefix("@file:").removePrefix("@folder:")
                .takeIf { it.isNotBlank() && !it.startsWith("/") && !it.contains("..") }
        }.orEmpty().take(30)
    }

    companion object {
        internal fun resolveChildPath(baseCwd: String, relativePath: String?): String {
            val cleanBase = baseCwd.trimEnd('/')
            val cleanRel = relativePath?.trim()?.trimStart('/')?.takeIf { it.isNotEmpty() } ?: return cleanBase
            if (cleanRel.startsWith(cleanBase)) return cleanRel
            return "$cleanBase/$cleanRel"
        }
    }
}

data class HermesGitShipInfo(
    val ghReady: Boolean = false,
    val prNumber: Int? = null,
    val prUrl: String? = null,
    val prState: String? = null,
)

/**
 * Direct Hermes Git review, staging, commit, push, branch switching, PR creation,
 * and `hermex-push` fetch/pull/new-branch client.
 *
 * Mirrors iOS `HermesGitClient.swift`.
 */
class HermesGitClient(
    private val pool: HermesGatewayPool,
) {
    private val conn: HermesConnection get() = pool.connection
    private val repoLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(repoRoot: String): Mutex = repoLocks.computeIfAbsent(repoRoot) { Mutex() }

    suspend fun gitRoot(cwd: String): String? {
        val obj = runCatching {
            conn.getJson("/api/fs/git-root", mapOf("path" to cwd)).jsonObject
        }.getOrNull() ?: return null
        return obj["root"]?.jsonPrimitive?.contentOrNull
            ?: obj["path"]?.jsonPrimitive?.contentOrNull
            ?: obj["git_root"]?.jsonPrimitive?.contentOrNull
    }

    suspend fun info(cwd: String): GitInfoResponse {
        val root = gitRoot(cwd) ?: return GitInfoResponse(ok = false, error = "Not a Git repository.")
        val status = statusForRoot(root)
        return GitInfoResponse(ok = true, repo = root, branch = status.branch)
    }

    suspend fun status(cwd: String): GitStatusResponse {
        val root = gitRoot(cwd) ?: return GitStatusResponse(ok = false, isGit = false, error = "Not a Git repository.")
        return statusForRoot(root)
    }

    suspend fun statusForRoot(root: String): GitStatusResponse {
        val obj = conn.getJson("/api/git/status", mapOf("path" to root)).jsonObject
        val files = (obj["files"] as? JsonArray)?.mapNotNull { elem ->
            val f = elem as? JsonObject ?: return@mapNotNull null
            val path = f["path"]?.jsonPrimitive?.contentOrNull ?: f["file"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val status = f["status"]?.jsonPrimitive?.contentOrNull ?: "M"
            GitFileChange(
                path = path,
                status = status,
                staged = f["staged"]?.jsonPrimitive?.booleanOrNull == true,
                additions = f["additions"]?.jsonPrimitive?.intOrNull,
                deletions = f["deletions"]?.jsonPrimitive?.intOrNull,
                untracked = status == "?" || status == "??" || f["untracked"]?.jsonPrimitive?.booleanOrNull == true,
            )
        }.orEmpty()
        return GitStatusResponse(
            ok = true,
            isGit = true,
            branch = obj["branch"]?.jsonPrimitive?.contentOrNull,
            files = files,
            changedCount = obj["changed"]?.jsonPrimitive?.intOrNull ?: files.size,
            totalAdditions = files.sumOf { it.additions ?: 0 },
            totalDeletions = files.sumOf { it.deletions ?: 0 },
        )
    }

    suspend fun reviewList(root: String, scope: String = "uncommitted", baseSha: String? = null): List<GitFileChange> {
        val query = linkedMapOf<String, String?>("path" to root, "scope" to scope)
        if (!baseSha.isNullOrBlank()) query["base"] = baseSha
        val obj = conn.getJson("/api/git/review/list", query).jsonObject
        return (obj["files"] as? JsonArray)?.mapNotNull { elem ->
            val f = elem as? JsonObject ?: return@mapNotNull null
            val path = f["path"]?.jsonPrimitive?.contentOrNull ?: f["file"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            GitFileChange(
                path = path,
                status = f["status"]?.jsonPrimitive?.contentOrNull ?: "M",
                staged = f["staged"]?.jsonPrimitive?.booleanOrNull == true,
                additions = f["additions"]?.jsonPrimitive?.intOrNull,
                deletions = f["deletions"]?.jsonPrimitive?.intOrNull,
                untracked = f["untracked"]?.jsonPrimitive?.booleanOrNull == true,
            )
        }.orEmpty()
    }

    suspend fun reviewDiff(
        root: String,
        file: String,
        scope: String = "uncommitted",
        staged: Boolean? = null,
        baseSha: String? = null,
    ): GitDiffResponse {
        val query = linkedMapOf<String, String?>(
            "path" to root,
            "file" to file,
            "scope" to scope,
        )
        if (staged != null && scope == "uncommitted") query["staged"] = staged.toString()
        if (!baseSha.isNullOrBlank() && scope == "lastTurn") query["base"] = baseSha
        val obj = conn.getJson("/api/git/review/diff", query).jsonObject
        return GitDiffResponse(
            ok = true,
            path = file,
            diff = obj["diff"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            binary = obj["binary"]?.jsonPrimitive?.booleanOrNull == true,
            tooLarge = obj["too_large"]?.jsonPrimitive?.booleanOrNull == true,
            additions = obj["additions"]?.jsonPrimitive?.intOrNull,
            deletions = obj["deletions"]?.jsonPrimitive?.intOrNull,
        )
    }

    suspend fun fileDiff(root: String, file: String): GitDiffResponse {
        val obj = conn.getJson("/api/git/file-diff", mapOf("path" to root, "file" to file)).jsonObject
        return GitDiffResponse(
            ok = true,
            path = file,
            diff = obj["diff"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            binary = obj["binary"]?.jsonPrimitive?.booleanOrNull == true,
        )
    }

    suspend fun revParse(root: String): String? {
        val obj = runCatching {
            conn.getJson("/api/git/review/rev-parse", mapOf("path" to root)).jsonObject
        }.getOrNull() ?: return null
        return obj["sha"]?.jsonPrimitive?.contentOrNull
    }

    suspend fun branches(cwd: String): GitBranchesResponse {
        val root = gitRoot(cwd) ?: return GitBranchesResponse(ok = false, error = "Not a Git repository.")
        val statusObj = conn.getJson("/api/git/status", mapOf("path" to root)).jsonObject
        val obj = conn.getJson("/api/git/branches", mapOf("path" to root)).jsonObject
        val local = mutableListOf<GitBranchRef>()
        val remote = mutableListOf<GitBranchRef>()
        (obj["branches"] as? JsonArray)?.forEach { elem ->
            val b = elem as? JsonObject ?: return@forEach
            val name = b["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
            val isRemote = b["isRemote"]?.jsonPrimitive?.booleanOrNull == true
            val ref = GitBranchRef(name = name)
            if (isRemote) remote += ref else local += ref
        }
        val current = statusObj["branch"]?.jsonPrimitive?.contentOrNull
        return GitBranchesResponse(
            ok = true,
            current = current,
            branches = GitBranches(
                isGit = true,
                current = current,
                detached = statusObj["detached"]?.jsonPrimitive?.booleanOrNull == true,
                ahead = statusObj["ahead"]?.jsonPrimitive?.intOrNull,
                behind = statusObj["behind"]?.jsonPrimitive?.intOrNull,
                local = local,
                remote = remote,
            ),
        )
    }

    suspend fun stage(cwd: String, files: List<String>): GitMutationResponse {
        val root = gitRoot(cwd) ?: return GitMutationResponse(ok = false, error = "Not a Git repository.")
        return lockFor(root).withLock {
            for (file in files) {
                conn.postJson(
                    "/api/git/review/stage",
                    buildJsonObject {
                        put("path", root)
                        put("file", ":(literal)$file")
                    },
                    deadline = HermesConnection.Deadline.PROVISIONING,
                )
            }
            GitMutationResponse(ok = true, status = statusForRoot(root))
        }
    }

    suspend fun unstage(cwd: String, files: List<String>): GitMutationResponse {
        val root = gitRoot(cwd) ?: return GitMutationResponse(ok = false, error = "Not a Git repository.")
        return lockFor(root).withLock {
            if (files.isEmpty()) {
                conn.postJson(
                    "/api/git/review/unstage",
                    buildJsonObject { put("path", root) },
                    deadline = HermesConnection.Deadline.PROVISIONING,
                )
            } else {
                for (file in files) {
                    conn.postJson(
                        "/api/git/review/unstage",
                        buildJsonObject {
                            put("path", root)
                            put("file", ":(literal)$file")
                        },
                        deadline = HermesConnection.Deadline.PROVISIONING,
                    )
                }
            }
            GitMutationResponse(ok = true, status = statusForRoot(root))
        }
    }

    suspend fun revert(cwd: String, files: List<String>): GitMutationResponse {
        val root = gitRoot(cwd) ?: return GitMutationResponse(ok = false, error = "Not a Git repository.")
        return lockFor(root).withLock {
            for (file in files) {
                conn.postJson(
                    "/api/git/review/revert",
                    buildJsonObject {
                        put("path", root)
                        put("file", ":(literal)$file")
                    },
                    deadline = HermesConnection.Deadline.PROVISIONING,
                )
            }
            GitMutationResponse(ok = true, status = statusForRoot(root))
        }
    }

    suspend fun commit(cwd: String, message: String, push: Boolean = false): GitCommitResponse {
        val root = gitRoot(cwd) ?: return GitCommitResponse(ok = false, error = "Not a Git repository.")
        return lockFor(root).withLock {
            val resp = conn.postJson(
                "/api/git/review/commit",
                buildJsonObject {
                    put("path", root)
                    put("message", message)
                    put("push", push)
                },
                deadline = HermesConnection.Deadline.PROVISIONING,
            ).jsonObject
            GitCommitResponse(
                ok = true,
                sha = resp["sha"]?.jsonPrimitive?.contentOrNull,
                shortSha = resp["sha"]?.jsonPrimitive?.contentOrNull?.take(7),
                message = message,
                status = statusForRoot(root),
            )
        }
    }

    suspend fun push(cwd: String): GitRemoteActionResponse {
        val root = gitRoot(cwd) ?: return GitRemoteActionResponse(ok = false, error = "Not a Git repository.")
        return lockFor(root).withLock {
            conn.postJson(
                "/api/git/review/push",
                buildJsonObject { put("path", root) },
                deadline = HermesConnection.Deadline.PROVISIONING,
            )
            GitRemoteActionResponse(ok = true, status = statusForRoot(root))
        }
    }

    suspend fun switchBranch(cwd: String, branch: String): GitCheckoutResponse {
        val root = gitRoot(cwd) ?: return GitCheckoutResponse(ok = false, error = "Not a Git repository.")
        return lockFor(root).withLock {
            val clean = branch.removePrefix("origin/").trim()
            conn.postJson(
                "/api/git/branch/switch",
                buildJsonObject {
                    put("path", root)
                    put("branch", clean)
                },
                deadline = HermesConnection.Deadline.PROVISIONING,
            )
            val nextStatus = statusForRoot(root)
            GitCheckoutResponse(ok = true, currentBranch = nextStatus.branch, status = nextStatus)
        }
    }

    suspend fun generateCommitMessage(cwd: String, profile: String? = null, sessionId: String? = null): GitCommitMessageResponse {
        val root = gitRoot(cwd) ?: return GitCommitMessageResponse(ok = false, error = "Not a Git repository.")
        val ctx = conn.getJson("/api/git/review/commit-context", mapOf("path" to root)).jsonObject
        val diff = ctx["diff"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val recent = ctx["recent"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val rpc = HermesRpc(pool.shared(), conn)
        val generated = rpc.llmOneshot(
            template = "commit_message",
            variables = buildJsonObject {
                put("diff", diff)
                put("recent_commits", recent)
            },
            temperature = 0.8,
            profile = profile,
            sessionId = sessionId,
            timeoutMillis = 120_000L,
        )
        return GitCommitMessageResponse(ok = !generated.isNullOrBlank(), message = generated)
    }

    suspend fun shipInfo(cwd: String): HermesGitShipInfo {
        val root = gitRoot(cwd) ?: return HermesGitShipInfo()
        val obj = runCatching {
            conn.getJson("/api/git/review/ship-info", mapOf("path" to root)).jsonObject
        }.getOrNull() ?: return HermesGitShipInfo()
        val pr = obj["pr"] as? JsonObject
        return HermesGitShipInfo(
            ghReady = obj["ghReady"]?.jsonPrimitive?.booleanOrNull == true,
            prNumber = pr?.get("number")?.jsonPrimitive?.intOrNull,
            prUrl = pr?.get("url")?.jsonPrimitive?.contentOrNull,
            prState = pr?.get("state")?.jsonPrimitive?.contentOrNull,
        )
    }

    suspend fun createPullRequest(
        cwd: String,
        title: String? = null,
        body: String? = null,
        base: String? = null,
        draft: Boolean = false,
    ): String {
        val root = gitRoot(cwd) ?: throw HermesFailure.Http(400, "Not a Git repository.")
        return lockFor(root).withLock {
            try {
                val obj = conn.postJson(
                    "/api/git/review/create-pr",
                    buildJsonObject {
                        put("path", root)
                        title?.takeIf { it.isNotBlank() }?.let { put("title", it) }
                        body?.takeIf { it.isNotBlank() }?.let { put("body", it) }
                        base?.takeIf { it.isNotBlank() }?.let { put("base", it) }
                        if (draft) put("draft", true)
                    },
                    deadline = HermesConnection.Deadline.PROVISIONING,
                ).jsonObject
                obj["url"]?.jsonPrimitive?.contentOrNull
                    ?: shipInfo(cwd).prUrl
                    ?: throw HermesFailure.Transport("Host did not return a pull request URL.")
            } catch (error: HermesFailure.Http) {
                if (error.statusCode == 400 && error.message.contains("already exists", ignoreCase = true)) {
                    shipInfo(cwd).prUrl ?: throw error
                } else {
                    throw error
                }
            }
        }
    }

    // --- hermex-push 0.6.0+ optional Git sync actions ---

    suspend fun fetchViaPushPlugin(cwd: String): GitRemoteActionResponse {
        val root = gitRoot(cwd) ?: return GitRemoteActionResponse(ok = false, error = "Not a Git repository.")
        return lockFor(root).withLock {
            conn.postJson(
                "/api/plugins/hermex-push/git/fetch",
                buildJsonObject { put("path", root) },
                deadline = HermesConnection.Deadline.PROVISIONING,
            )
            GitRemoteActionResponse(ok = true, status = statusForRoot(root))
        }
    }

    suspend fun pullViaPushPlugin(cwd: String): GitRemoteActionResponse {
        val root = gitRoot(cwd) ?: return GitRemoteActionResponse(ok = false, error = "Not a Git repository.")
        return lockFor(root).withLock {
            conn.postJson(
                "/api/plugins/hermex-push/git/pull",
                buildJsonObject { put("path", root) },
                deadline = HermesConnection.Deadline.PROVISIONING,
            )
            GitRemoteActionResponse(ok = true, status = statusForRoot(root))
        }
    }

    suspend fun createBranchViaPushPlugin(cwd: String, branchName: String): GitCheckoutResponse {
        val root = gitRoot(cwd) ?: return GitCheckoutResponse(ok = false, error = "Not a Git repository.")
        return lockFor(root).withLock {
            conn.postJson(
                "/api/plugins/hermex-push/git/branch",
                buildJsonObject {
                    put("path", root)
                    put("name", branchName)
                },
                deadline = HermesConnection.Deadline.PROVISIONING,
            )
            val nextStatus = statusForRoot(root)
            GitCheckoutResponse(ok = true, currentBranch = nextStatus.branch, status = nextStatus)
        }
    }
}
