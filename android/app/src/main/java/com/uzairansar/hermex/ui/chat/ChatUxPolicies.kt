package com.uzairansar.hermex.ui.chat

import com.uzairansar.hermex.core.model.ToolCall
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure policies powering iOS v1.6–v2.6 Chat UX parity:
 * - Large paste staging (> 3,000 chars -> `pasted-text.txt`)
 * - Quote reply formatting (`> ...`)
 * - Long user message folding (> 8 lines -> 6 lines)
 * - Natural-language tool group summaries & `+N -M` file-edit diff extraction
 * - Inline tool-call image path extraction
 * - Settled turn elapsed duration (`Worked for …`)
 * - Prompt cache warm/cold timer formatting
 * - Inline HTML / SVG / Mermaid / `::preview{file="..."}` block detection
 */
object ChatUxPolicies {
    const val LARGE_PASTE_THRESHOLD_CHARS = 3_000
    const val LONG_USER_MESSAGE_LINE_THRESHOLD = 8
    const val LONG_USER_MESSAGE_COLLAPSED_LINES = 6
    const val MAX_INLINE_PREVIEW_BYTES = 5 * 1024 * 1024

    // --- Large Paste ---

    fun shouldStageAsPastedFile(pastedText: String): Boolean =
        pastedText.length > LARGE_PASTE_THRESHOLD_CHARS

    fun pastedAttachmentFilename(index: Int = 1): String =
        if (index <= 1) "pasted-text.txt" else "pasted-text-$index.txt"

    // --- Quote Selection ---

    fun formatQuotedPrompt(quotedExcerpt: String, replyText: String): String {
        val cleanQuote = quotedExcerpt.trim()
        if (cleanQuote.isEmpty()) return replyText
        val blockquote = cleanQuote.lines().joinToString("\n") { line ->
            if (line.isBlank()) ">" else "> $line"
        }
        return if (replyText.isBlank()) blockquote else "$blockquote\n\n${replyText.trim()}"
    }

    // --- Long User Message Folding ---

    fun shouldFoldUserMessage(text: String): Boolean {
        val lineCount = text.count { it == '\n' } + 1
        return lineCount > LONG_USER_MESSAGE_LINE_THRESHOLD || text.length > 520
    }

    // --- Elapsed Turn Duration ---

    fun formatWorkedDuration(elapsedSeconds: Double): String {
        val total = max(1, elapsedSeconds.roundToInt())
        val mins = total / 60
        val secs = total % 60
        return when {
            mins <= 0 -> "Worked for ${secs}s"
            secs == 0 -> "Worked for ${mins}m"
            else -> "Worked for ${mins}m ${secs}s"
        }
    }

    // --- Prompt Cache Timer ---

    data class PromptCacheStatus(
        val isWarm: Boolean,
        val remainingSeconds: Int,
        val label: String,
    )

    fun evaluatePromptCache(
        warmUntilEpochSeconds: Double?,
        nowEpochSeconds: Double = System.currentTimeMillis() / 1000.0,
    ): PromptCacheStatus? {
        val until = warmUntilEpochSeconds ?: return null
        val remaining = (until - nowEpochSeconds).roundToInt()
        return if (remaining > 0) {
            val mins = remaining / 60
            val secs = remaining % 60
            val clock = if (mins > 0) "${mins}m ${secs}s" else "${secs}s"
            PromptCacheStatus(isWarm = true, remainingSeconds = remaining, label = "Warm · $clock")
        } else {
            PromptCacheStatus(isWarm = false, remainingSeconds = 0, label = "Cache cold")
        }
    }

    // --- Natural-Language Tool Group Summary & File Diff Counts ---

    data class FileEditDiffCounts(val additions: Int, val deletions: Int)

    fun summarizeToolCalls(tools: List<ToolCall>): String {
        if (tools.isEmpty()) return ""
        var reads = 0
        var edits = 0
        var commands = 0
        var searches = 0
        var web = 0
        var other = 0
        tools.forEach { call ->
            val n = call.name.orEmpty().lowercase()
            when {
                n.contains("read") || n.contains("view") || n.contains("cat") -> reads++
                n.contains("edit") || n.contains("write") || n.contains("patch") || n.contains("replace") -> edits++
                n.contains("terminal") || n.contains("bash") || n.contains("shell") || n.contains("exec") || n.contains("command") -> commands++
                n.contains("search") || n.contains("grep") || n.contains("find") || n.contains("glob") -> searches++
                n.contains("web") || n.contains("browser") || n.contains("fetch") -> web++
                else -> other++
            }
        }
        val parts = buildList {
            if (reads > 0) add("Read $reads file${if (reads == 1) "" else "s"}")
            if (edits > 0) add("Edited $edits file${if (edits == 1) "" else "s"}")
            if (commands > 0) add("Ran $commands command${if (commands == 1) "" else "s"}")
            if (searches > 0) add("$searches search${if (searches == 1) "" else "es"}")
            if (web > 0) add("$web web step${if (web == 1) "" else "s"}")
            if (other > 0) add("$other tool${if (other == 1) "" else "s"}")
        }
        return parts.joinToString(" · ")
    }

    fun extractEditDiffCounts(argsText: String?, resultText: String?): FileEditDiffCounts? {
        val combined = listOfNotNull(argsText, resultText).joinToString("\n")
        if (combined.isBlank()) return null
        val diffLines = combined.lines()
        var adds = 0
        var dels = 0
        for (line in diffLines) {
            if (line.startsWith("+++") || line.startsWith("---")) continue
            if (line.startsWith("+")) adds++
            else if (line.startsWith("-")) dels++
        }
        if (adds > 0 || dels > 0) return FileEditDiffCounts(adds, dels)
        return null
    }

    private val IMAGE_PATH_REGEX = Regex(
        """(?:"(?:image_path|screenshot_path|output_path|path)"\s*:\s*"([^"]+\.(?:png|jpe?g|webp|gif))")""",
        RegexOption.IGNORE_CASE,
    )

    fun extractToolImagePaths(tools: List<ToolCall>): List<String> {
        val found = linkedSetOf<String>()
        tools.forEach { call ->
            val elem = call.result
            val blob = (elem as? kotlinx.serialization.json.JsonPrimitive)?.content ?: elem?.toString().orEmpty()
            IMAGE_PATH_REGEX.findAll(blob).forEach { m ->
                m.groupValues[1].trim().takeIf { it.isNotEmpty() }?.let(found::add)
            }
        }
        return found.toList()
    }

    // --- Inline Rich Preview Detection (HTML / SVG / Mermaid / ::preview{file="..."}) ---

    enum class PreviewKind {
        HTML,
        SVG,
        MERMAID,
        FILE_DIRECTIVE,
    }

    data class InlinePreviewBlock(
        val kind: PreviewKind,
        val content: String,
        val filePath: String? = null,
    )

    private val FENCE_REGEX = Regex("""```(html|svg|mermaid)\s*\n([\s\S]*?)```""", RegexOption.IGNORE_CASE)
    private val DIRECTIVE_REGEX = Regex("""::preview\{[^}]*file="([^"]+)"[^}]*\}""")

    fun detectInlinePreviews(markdown: String): List<InlinePreviewBlock> {
        val blocks = mutableListOf<InlinePreviewBlock>()
        FENCE_REGEX.findAll(markdown).forEach { match ->
            val lang = match.groupValues[1].lowercase()
            val body = match.groupValues[2].trim()
            if (body.isNotEmpty() && body.toByteArray(Charsets.UTF_8).size <= MAX_INLINE_PREVIEW_BYTES) {
                val kind = when (lang) {
                    "html" -> PreviewKind.HTML
                    "svg" -> PreviewKind.SVG
                    else -> PreviewKind.MERMAID
                }
                blocks += InlinePreviewBlock(kind = kind, content = body)
            }
        }
        DIRECTIVE_REGEX.findAll(markdown).forEach { match ->
            val path = match.groupValues[1].trim()
            if (path.isNotEmpty()) {
                blocks += InlinePreviewBlock(
                    kind = PreviewKind.FILE_DIRECTIVE,
                    content = "",
                    filePath = path,
                )
            }
        }
        return blocks
    }
}
