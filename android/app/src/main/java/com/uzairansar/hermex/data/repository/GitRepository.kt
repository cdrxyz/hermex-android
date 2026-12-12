package com.uzairansar.hermex.data.repository

import com.uzairansar.hermex.core.model.*
import com.uzairansar.hermex.core.network.HermesApiClient
import com.uzairansar.hermex.core.network.hermes.HermesGitShipInfo
import com.uzairansar.hermex.core.network.hermes.HermesServerSession

class GitRepository(
    private val client: HermesApiClient,
    private val hermesSession: HermesServerSession? = null,
    private val sessionCwdResolver: suspend (sessionId: String) -> String? = { null },
) {
    suspend fun info(sessionId: String): GitInfoResponse {
        val hermes = hermesSession ?: return client.gitInfo(sessionId)
        val cwd = sessionCwdResolver(sessionId) ?: return GitInfoResponse(ok = false, error = "Workspace unavailable.")
        return hermes.git.info(cwd)
    }

    suspend fun status(sessionId: String): GitStatusResponse {
        val hermes = hermesSession ?: return client.gitStatus(sessionId)
        val cwd = sessionCwdResolver(sessionId) ?: return GitStatusResponse(ok = false, isGit = false, error = "Workspace unavailable.")
        return hermes.git.status(cwd)
    }

    suspend fun branches(sessionId: String): GitBranchesResponse {
        val hermes = hermesSession ?: return client.gitBranches(sessionId)
        val cwd = sessionCwdResolver(sessionId) ?: return GitBranchesResponse(ok = false, error = "Workspace unavailable.")
        return hermes.git.branches(cwd)
    }

    suspend fun diff(sessionId: String, path: String, kind: String): GitDiffResponse {
        val hermes = hermesSession ?: return client.gitDiff(sessionId, path, kind)
        val cwd = sessionCwdResolver(sessionId) ?: return GitDiffResponse(ok = false, error = "Workspace unavailable.")
        val root = hermes.git.gitRoot(cwd) ?: return GitDiffResponse(ok = false, error = "Not a Git repository.")
        return when (kind) {
            "staged" -> hermes.git.reviewDiff(root, path, scope = "uncommitted", staged = true)
            "branch" -> hermes.git.reviewDiff(root, path, scope = "branch")
            else -> hermes.git.reviewDiff(root, path, scope = "uncommitted", staged = false)
        }
    }

    suspend fun fetch(sessionId: String): GitRemoteActionResponse {
        val hermes = hermesSession ?: return client.gitFetch(sessionId)
        val cwd = sessionCwdResolver(sessionId) ?: return GitRemoteActionResponse(ok = false, error = "Workspace unavailable.")
        return hermes.git.fetchViaPushPlugin(cwd)
    }

    suspend fun pull(sessionId: String): GitRemoteActionResponse {
        val hermes = hermesSession ?: return client.gitPull(sessionId)
        val cwd = sessionCwdResolver(sessionId) ?: return GitRemoteActionResponse(ok = false, error = "Workspace unavailable.")
        return hermes.git.pullViaPushPlugin(cwd)
    }

    suspend fun push(sessionId: String): GitRemoteActionResponse {
        val hermes = hermesSession ?: return client.gitPush(sessionId)
        val cwd = sessionCwdResolver(sessionId) ?: return GitRemoteActionResponse(ok = false, error = "Workspace unavailable.")
        return hermes.git.push(cwd)
    }

    suspend fun checkout(
        sessionId: String,
        ref: String,
        mode: String,
        newBranch: String? = null,
        track: Boolean? = null,
    ): GitCheckoutResponse {
        val hermes = hermesSession ?: return client.gitCheckout(sessionId, ref, mode, newBranch, track)
        val cwd = sessionCwdResolver(sessionId) ?: return GitCheckoutResponse(ok = false, error = "Workspace unavailable.")
        return if (!newBranch.isNullOrBlank()) {
            hermes.git.createBranchViaPushPlugin(cwd, newBranch)
        } else {
            hermes.git.switchBranch(cwd, ref)
        }
    }

    suspend fun stashCheckout(
        sessionId: String,
        ref: String,
        mode: String,
        newBranch: String? = null,
        track: Boolean? = null,
    ): GitCheckoutResponse =
        if (hermesSession != null) checkout(sessionId, ref, mode, newBranch, track)
        else client.gitStashCheckout(sessionId, ref, mode, newBranch, track)

    suspend fun stage(sessionId: String, paths: List<String>): GitMutationResponse {
        val hermes = hermesSession ?: return client.gitStage(sessionId, paths)
        val cwd = sessionCwdResolver(sessionId) ?: return GitMutationResponse(ok = false, error = "Workspace unavailable.")
        return hermes.git.stage(cwd, paths)
    }

    suspend fun unstage(sessionId: String, paths: List<String>): GitMutationResponse {
        val hermes = hermesSession ?: return client.gitUnstage(sessionId, paths)
        val cwd = sessionCwdResolver(sessionId) ?: return GitMutationResponse(ok = false, error = "Workspace unavailable.")
        return hermes.git.unstage(cwd, paths)
    }

    suspend fun discard(sessionId: String, paths: List<String>, deleteUntracked: Boolean): GitMutationResponse {
        val hermes = hermesSession ?: return client.gitDiscard(sessionId, paths, deleteUntracked)
        val cwd = sessionCwdResolver(sessionId) ?: return GitMutationResponse(ok = false, error = "Workspace unavailable.")
        return hermes.git.revert(cwd, paths)
    }

    suspend fun commit(sessionId: String, message: String): GitCommitResponse {
        val hermes = hermesSession ?: return client.gitCommit(sessionId, message)
        val cwd = sessionCwdResolver(sessionId) ?: return GitCommitResponse(ok = false, error = "Workspace unavailable.")
        return hermes.git.commit(cwd, message, push = false)
    }

    suspend fun commitSelected(sessionId: String, message: String, paths: List<String>): GitCommitResponse {
        val hermes = hermesSession ?: return client.gitCommitSelected(sessionId, message, paths)
        val cwd = sessionCwdResolver(sessionId) ?: return GitCommitResponse(ok = false, error = "Workspace unavailable.")
        hermes.git.unstage(cwd, emptyList())
        hermes.git.stage(cwd, paths)
        return hermes.git.commit(cwd, message, push = false)
    }

    suspend fun commitMessage(sessionId: String): GitCommitMessageResponse {
        val hermes = hermesSession ?: return client.gitCommitMessage(sessionId)
        val cwd = sessionCwdResolver(sessionId) ?: return GitCommitMessageResponse(ok = false, error = "Workspace unavailable.")
        return hermes.git.generateCommitMessage(cwd, sessionId = sessionId)
    }

    suspend fun commitMessageSelected(sessionId: String, paths: List<String>): GitCommitMessageResponse =
        if (hermesSession != null) commitMessage(sessionId) else client.gitCommitMessageSelected(sessionId, paths)

    suspend fun shipInfo(sessionId: String): HermesGitShipInfo {
        val hermes = hermesSession ?: return HermesGitShipInfo()
        val cwd = sessionCwdResolver(sessionId) ?: return HermesGitShipInfo()
        return hermes.git.shipInfo(cwd)
    }

    suspend fun createPullRequest(sessionId: String): String {
        val hermes = hermesSession ?: throw UnsupportedOperationException("PR creation requires a Direct Hermes host.")
        val cwd = sessionCwdResolver(sessionId) ?: throw IllegalStateException("Workspace unavailable.")
        return hermes.git.createPullRequest(cwd)
    }
}
