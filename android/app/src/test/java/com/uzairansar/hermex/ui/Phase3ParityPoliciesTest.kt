package com.uzairansar.hermex.ui

import com.uzairansar.hermex.core.model.CronJob
import com.uzairansar.hermex.core.model.ToolCall
import com.uzairansar.hermex.core.model.WorkspaceEntry
import com.uzairansar.hermex.data.preferences.AppearancePreferences
import com.uzairansar.hermex.data.preferences.HermexAccentSwatch
import com.uzairansar.hermex.data.preferences.HermexColorTheme
import com.uzairansar.hermex.data.preferences.HermexFontChoice
import com.uzairansar.hermex.data.preferences.ThinkingSliderLook
import com.uzairansar.hermex.ui.chat.ChatUxPolicies
import com.uzairansar.hermex.ui.git.GitDiffReviewPolicy
import com.uzairansar.hermex.ui.git.GitLineReviewComment
import com.uzairansar.hermex.ui.panels.TasksAgendaFilter
import com.uzairansar.hermex.ui.panels.TasksAgendaPolicy
import com.uzairansar.hermex.ui.security.AppLockPolicy
import com.uzairansar.hermex.ui.workspace.WorkspaceSearchPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3ParityPoliciesTest {

    @Test
    fun chatUxLargePasteQuoteFoldAndDurationWorkCorrectly() {
        assertFalse(ChatUxPolicies.shouldStageAsPastedFile("short text"))
        assertTrue(ChatUxPolicies.shouldStageAsPastedFile("a".repeat(3_001)))
        assertEquals("pasted-text.txt", ChatUxPolicies.pastedAttachmentFilename(1))
        assertEquals("pasted-text-2.txt", ChatUxPolicies.pastedAttachmentFilename(2))

        val quoted = ChatUxPolicies.formatQuotedPrompt("line 1\nline 2", "Please fix this")
        assertEquals("> line 1\n> line 2\n\nPlease fix this", quoted)

        assertFalse(ChatUxPolicies.shouldFoldUserMessage("one\ntwo\nthree"))
        assertTrue(ChatUxPolicies.shouldFoldUserMessage((1..10).joinToString("\n") { "line $it" }))

        assertEquals("Worked for 12s", ChatUxPolicies.formatWorkedDuration(12.2))
        assertEquals("Worked for 1m 24s", ChatUxPolicies.formatWorkedDuration(84.0))
        assertEquals("Worked for 2m", ChatUxPolicies.formatWorkedDuration(120.0))
    }

    @Test
    fun chatUxPromptCacheToolSummariesDiffsImagesAndInlinePreviews() {
        val warm = ChatUxPolicies.evaluatePromptCache(warmUntilEpochSeconds = 1125.0, nowEpochSeconds = 1000.0)
        assertNotNull(warm)
        assertTrue(warm!!.isWarm)
        assertEquals("Warm · 2m 5s", warm.label)

        val cold = ChatUxPolicies.evaluatePromptCache(warmUntilEpochSeconds = 950.0, nowEpochSeconds = 1000.0)
        assertFalse(cold!!.isWarm)
        assertEquals("Cache cold", cold.label)

        val summary = ChatUxPolicies.summarizeToolCalls(
            listOf(
                ToolCall(name = "read_file"),
                ToolCall(name = "read_file"),
                ToolCall(name = "patch_file"),
                ToolCall(name = "terminal"),
            ),
        )
        assertEquals("Read 2 files · Edited 1 file · Ran 1 command", summary)

        val diff = ChatUxPolicies.extractEditDiffCounts(
            argsText = null,
            resultText = "--- a/Foo.kt\n+++ b/Foo.kt\n+val x = 1\n+val y = 2\n-val old = 0",
        )
        assertEquals(ChatUxPolicies.FileEditDiffCounts(additions = 2, deletions = 1), diff)

        val images = ChatUxPolicies.extractToolImagePaths(
            listOf(ToolCall(name = "screenshot", result = kotlinx.serialization.json.JsonPrimitive("""{"screenshot_path":"/tmp/out.png"}"""))),
        )
        assertEquals(listOf("/tmp/out.png"), images)

        val md = """
            Here is a chart:
            ```svg
            <svg viewBox="0 0 10 10"><circle cx="5" cy="5" r="4"/></svg>
            ```
            And a file:
            ::preview{file="docs/report.html"}
        """.trimIndent()
        val previews = ChatUxPolicies.detectInlinePreviews(md)
        assertEquals(2, previews.size)
        assertEquals(ChatUxPolicies.PreviewKind.SVG, previews[0].kind)
        assertEquals(ChatUxPolicies.PreviewKind.FILE_DIRECTIVE, previews[1].kind)
        assertEquals("docs/report.html", previews[1].filePath)
    }

    @Test
    fun workspaceSearchFuzzyAndExpansionPersistence() {
        val ws = "test-ws-1"
        assertTrue(WorkspaceSearchPolicy.expandedFolders(ws).isEmpty())
        val afterAdd = WorkspaceSearchPolicy.toggleFolder(ws, "android/app")
        assertTrue("android/app" in afterAdd)
        val afterRemove = WorkspaceSearchPolicy.toggleFolder(ws, "android/app")
        assertFalse("android/app" in afterRemove)

        val entries = listOf(
            WorkspaceEntry(name = "MainActivity.kt", path = "src/MainActivity.kt", type = "file"),
            WorkspaceEntry(name = "HermexApp.kt", path = "src/ui/HermexApp.kt", type = "file"),
            WorkspaceEntry(name = "README.md", path = "README.md", type = "file"),
        )
        val matches = WorkspaceSearchPolicy.localFuzzyFilter(entries, "hmapp")
        assertEquals(listOf("HermexApp.kt"), matches.map { it.name })
    }

    @Test
    fun gitDiffReviewAutoCollapseAndCommentBatching() {
        assertTrue(GitDiffReviewPolicy.shouldAutoCollapse("frontend/package-lock.json", 10))
        assertTrue(GitDiffReviewPolicy.shouldAutoCollapse("src/BigFile.kt", 450))
        assertFalse(GitDiffReviewPolicy.shouldAutoCollapse("src/SmallFile.kt", 40))

        val prompt = GitDiffReviewPolicy.formatBatchReviewPrompt(
            listOf(
                GitLineReviewComment("1", "src/Foo.kt", 42, "val x = null!!", "Avoid non-null assertion"),
            ),
        )
        assertTrue(prompt.contains("src/Foo.kt:42"))
        assertTrue(prompt.contains("Avoid non-null assertion"))
    }

    @Test
    fun tasksAgendaStripAnsiFilterAndBucketize() {
        assertEquals("Build OK", TasksAgendaPolicy.stripAnsi("\u001B[32mBuild OK\u001B[0m"))
        val jobs = listOf(
            CronJob(id = "1", name = "Daily", enabled = true, lastStatus = "ok"),
            CronJob(id = "2", name = "Broken", enabled = true, lastStatus = "error", lastError = "Timeout"),
            CronJob(id = "3", name = "Muted", enabled = false, lastStatus = "ok"),
        )
        assertEquals(1, TasksAgendaPolicy.filterJobs(jobs, TasksAgendaFilter.LIVE).size)
        assertEquals(1, TasksAgendaPolicy.filterJobs(jobs, TasksAgendaFilter.PAUSED).size)
        assertEquals(1, TasksAgendaPolicy.filterJobs(jobs, TasksAgendaFilter.ERRORS).size)
        val buckets = TasksAgendaPolicy.bucketize(jobs)
        assertEquals(listOf("Needs Attention", "Upcoming", "Paused"), buckets.map { it.title })
    }

    @Test
    fun appearanceAndAppLockPoliciesMatchSpecs() {
        assertEquals(7, HermexColorTheme.entries.size)
        assertEquals(8, HermexAccentSwatch.entries.size)
        assertEquals(4, HermexFontChoice.entries.size)
        assertEquals(15, ThinkingSliderLook.entries.size)

        val prefs = AppearancePreferences(textScale = 5.0f, codeFontSizeSp = 99)
        assertEquals(1.35f, prefs.clampedTextScale(), 0.001f)
        assertEquals(20, prefs.clampedCodeFontSizeSp())

        assertFalse(AppLockPolicy.shouldRelock(enabled = false, backgroundedAtMillis = 0L, nowMillis = 120_000L))
        assertFalse(AppLockPolicy.shouldRelock(enabled = true, backgroundedAtMillis = 10_000L, nowMillis = 69_999L, timeoutSeconds = 60))
        assertTrue(AppLockPolicy.shouldRelock(enabled = true, backgroundedAtMillis = 10_000L, nowMillis = 70_000L, timeoutSeconds = 60))
        assertNull(ChatUxPolicies.evaluatePromptCache(null))
    }
}
