package com.uzairansar.hermex.ui.chat

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.uzairansar.hermex.core.network.hermes.HermesContextBreakdown
import com.uzairansar.hermex.ui.localization.localizedString

/**
 * Sandboxed inline HTML / SVG / Mermaid preview card with Hermex theme CSS injection,
 * 5 MB cap, and full-screen Expand viewer. Mirrors iOS inline web preview cards.
 */
@Composable
fun InlineHtmlPreviewCard(
    block: ChatUxPolicies.InlinePreviewBlock,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    val bgHex = colorToCssHex(MaterialTheme.colorScheme.surface)
    val fgHex = colorToCssHex(MaterialTheme.colorScheme.onSurface)
    val accentHex = colorToCssHex(MaterialTheme.colorScheme.primary)

    val htmlDocument = remember(block, bgHex, fgHex, accentHex) {
        buildThemedHtml(block, bgHex, fgHex, accentHex)
    }

    val title = when (block.kind) {
        ChatUxPolicies.PreviewKind.HTML -> "HTML Preview"
        ChatUxPolicies.PreviewKind.SVG -> "SVG Preview"
        ChatUxPolicies.PreviewKind.MERMAID -> "Mermaid Diagram"
        ChatUxPolicies.PreviewKind.FILE_DIRECTIVE -> block.filePath ?: "File Preview"
    }

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = { expanded = true }) {
                    Text(localizedString("Expand"))
                }
            }
            HorizontalDivider()
            SandboxedPreviewWebView(
                html = htmlDocument,
                modifier = Modifier.fillMaxWidth().height(220.dp),
            )
        }
    }

    if (expanded) {
        Dialog(
            onDismissRequest = { expanded = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = MaterialTheme.colorScheme.surface,
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(title, style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = { expanded = false }) {
                            Text(localizedString("Done"))
                        }
                    }
                    HorizontalDivider()
                    SandboxedPreviewWebView(
                        html = htmlDocument,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

@Composable
private fun SandboxedPreviewWebView(
    html: String,
    modifier: Modifier = Modifier,
) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                settings.javaScriptEnabled = false
                settings.blockNetworkLoads = true
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.domStorageEnabled = false
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): android.webkit.WebResourceResponse = android.webkit.WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        403,
                        "Blocked",
                        emptyMap(),
                        java.io.ByteArrayInputStream(ByteArray(0)),
                    )
                }
                loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
            }
        },
        update = { webView ->
            webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
        },
    )
}

private fun buildThemedHtml(
    block: ChatUxPolicies.InlinePreviewBlock,
    bgHex: String,
    fgHex: String,
    accentHex: String,
): String {
    val body = when (block.kind) {
        ChatUxPolicies.PreviewKind.HTML -> block.content
        ChatUxPolicies.PreviewKind.SVG -> """<div class="svg-wrap">${block.content}</div>"""
        ChatUxPolicies.PreviewKind.MERMAID -> {
            val escaped = block.content
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
            """<pre class="mermaid-src">$escaped</pre>"""
        }
        ChatUxPolicies.PreviewKind.FILE_DIRECTIVE ->
            """<p class="file-ref">Preview target: <code>${block.filePath.orEmpty()}</code></p>"""
    }
    return """
        <!doctype html>
        <html>
        <head>
        <meta name="viewport" content="width=device-width, initial-scale=1.0">
        <style>
          :root { color-scheme: dark light; }
          body {
            margin: 0; padding: 12px;
            background: $bgHex; color: $fgHex;
            font-family: -apple-system, BlinkMacSystemFont, Roboto, sans-serif;
            font-size: 14px; line-height: 1.45;
          }
          a { color: $accentHex; }
          svg { max-width: 100%; height: auto; display: block; margin: 0 auto; }
          pre.mermaid-src {
            white-space: pre-wrap; padding: 10px; border-radius: 8px;
            border: 1px solid rgba(128,128,128,0.3); font-family: monospace;
          }
        </style>
        </head>
        <body>$body</body>
        </html>
    """.trimIndent()
}

private fun colorToCssHex(color: Color): String {
    val rgb = color.toArgb() and 0xFFFFFF
    return String.format("#%06X", rgb)
}

/**
 * Full-screen swipe/step lightbox for viewing inline tool-call images & chat attachments.
 */
@Composable
fun ImageLightboxDialog(
    images: List<Pair<String, Bitmap>>,
    initialIndex: Int = 0,
    onDismiss: () -> Unit,
) {
    if (images.isEmpty()) return
    var index by remember(images, initialIndex) { mutableIntStateOf(initialIndex.coerceIn(0, images.lastIndex)) }
    val (caption, bitmap) = images[index]

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.94f))
                .clickable(onClick = onDismiss),
        ) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = caption,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize().padding(24.dp),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${index + 1} / ${images.size} · $caption",
                    color = Color.White,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss) {
                    Text(localizedString("Done"), color = Color.White)
                }
            }
            if (images.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextButton(enabled = index > 0, onClick = { index-- }) {
                        Text(localizedString("Previous"), color = Color.White)
                    }
                    TextButton(enabled = index < images.lastIndex, onClick = { index++ }) {
                        Text(localizedString("Next"), color = Color.White)
                    }
                }
            }
        }
    }
}

/**
 * Interactive Context Window Breakdown popover (`session.context_breakdown`) + Prompt Cache status.
 */
@Composable
fun ContextBreakdownDialog(
    breakdown: HermesContextBreakdown,
    promptCacheStatus: ChatUxPolicies.PromptCacheStatus? = null,
    onDismiss: () -> Unit,
) {
    val used = breakdown.contextUsed ?: breakdown.estimatedTotal ?: breakdown.categories.sumOf { it.tokens }
    val maxTokens = (breakdown.contextMax ?: 0).coerceAtLeast(1)
    val fraction = (used.toFloat() / maxTokens.toFloat()).coerceIn(0f, 1f)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(localizedString("Context Window")) },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                item(key = "summary") {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "${formatTokenCount(used)} / ${formatTokenCount(maxTokens)} tokens (${(fraction * 100).toInt()}%)",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        LinearProgressIndicator(
                            progress = { fraction },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        promptCacheStatus?.let { cache ->
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (cache.isWarm) {
                                    Color(0xFF3E2723)
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                            ) {
                                Text(
                                    text = if (cache.isWarm) "Prompt Cache: ${cache.label}" else "Prompt Cache: Cold",
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = if (cache.isWarm) Color(0xFFFFAB91) else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                if (breakdown.categories.isNotEmpty()) {
                    item(key = "cats-hdr") {
                        HorizontalDivider()
                        Text(
                            localizedString("Breakdown by Category"),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    items(breakdown.categories, key = { it.id.ifBlank { it.label } }) { cat ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(cat.label.ifBlank { cat.id }, style = MaterialTheme.typography.bodySmall)
                            Text(
                                formatTokenCount(cat.tokens),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (breakdown.contextFiles.isNotEmpty()) {
                    item(key = "files-hdr") {
                        HorizontalDivider()
                        Text(
                            localizedString("Context Files"),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                    }
                    items(breakdown.contextFiles, key = { it.label }) { file ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                file.label,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (file.loaded) formatTokenCount(file.estimatedTokens) else "Not loaded",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (file.loaded) {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                } else {
                                    MaterialTheme.colorScheme.outline
                                },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(localizedString("Done")) }
        },
    )
}

private fun formatTokenCount(tokens: Int): String = when {
    tokens >= 1_000_000 -> String.format("%.1fM", tokens / 1_000_000.0)
    tokens >= 1_000 -> String.format("%.1fk", tokens / 1_000.0)
    else -> tokens.toString()
}
