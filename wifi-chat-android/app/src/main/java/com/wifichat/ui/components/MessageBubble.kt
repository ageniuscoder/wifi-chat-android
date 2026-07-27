package com.wifichat.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.wifichat.models.DisplayMessage
import com.wifichat.ui.theme.*
import java.text.SimpleDateFormat
import java.util.*

@Composable
fun MessageBubble(
    message: DisplayMessage,
    isOwn: Boolean,
    serverBaseUrl: String = "",
    modifier: Modifier = Modifier
) {
    if (message.isSystem) {
        SystemMessageBubble(message.content)
        return
    }

    val visible = remember { mutableStateOf(false) }
    LaunchedEffect(message.id) { visible.value = true }

    AnimatedVisibility(
        visible = visible.value,
        enter = fadeIn() + slideInVertically(initialOffsetY = { 12 })
    ) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 2.dp),
            horizontalArrangement = if (isOwn) Arrangement.End else Arrangement.Start
        ) {
            if (!isOwn) {
                val avatarColor = getUserColor(message.from)
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .clip(CircleShape)
                        .background(avatarColor),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = message.from.firstOrNull()?.uppercase() ?: "?",
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
            }

            Column(
                horizontalAlignment = if (isOwn) Alignment.End else Alignment.Start,
                modifier = Modifier.widthIn(max = 300.dp)
            ) {
                if (!isOwn) {
                    Text(
                        text = message.from,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = getUserColor(message.from),
                        modifier = Modifier.padding(bottom = 2.dp, start = 2.dp)
                    )
                }

                val bubbleShape = RoundedCornerShape(
                    topStart = 16.dp, topEnd = 16.dp,
                    bottomStart = if (isOwn) 16.dp else 4.dp,
                    bottomEnd = if (isOwn) 4.dp else 16.dp
                )

                val hasImage = !message.imageUrl.isNullOrBlank()
                val hasText = message.content.isNotBlank()

                Box(
                    modifier = Modifier
                        .clip(bubbleShape)
                        .background(
                            if (isOwn) Brush.linearGradient(
                                listOf(OwnMsgStart, OwnMsgEnd)
                            )
                            else Brush.linearGradient(listOf(
                                MaterialTheme.colorScheme.surfaceVariant,
                                MaterialTheme.colorScheme.surfaceVariant
                            ))
                        )
                ) {
                    Column {
                        // Image display
                        if (hasImage) {
                            val imgUrl = if (message.imageUrl!!.startsWith("/")) {
                                "$serverBaseUrl${message.imageUrl}"
                            } else {
                                message.imageUrl
                            }
                            AsyncImage(
                                model = imgUrl,
                                contentDescription = "Image",
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 100.dp, max = 250.dp)
                                    .clip(if (hasText) RoundedCornerShape(
                                        topStart = 18.dp, topEnd = 18.dp
                                    ) else bubbleShape),
                                contentScale = ContentScale.Crop
                            )
                        }

                        if (hasText || message.encrypted) {
                            Column(modifier = Modifier.padding(
                                horizontal = 12.dp, vertical = 8.dp
                            )) {
                                if (hasText) {
                                    val parsed = parseMessageContent(message.content)
                                    parsed.forEach { segment ->
                                        when (segment) {
                                            is ContentSegment.Text -> {
                                                Text(
                                                    text = segment.text,
                                                    color = if (isOwn) Color.White
                                                        else MaterialTheme.colorScheme.onSurface,
                                                    fontSize = 15.sp,
                                                    lineHeight = 20.sp
                                                )
                                            }
                                            is ContentSegment.CodeBlock -> {
                                                CodeBlockView(
                                                    code = segment.code,
                                                    language = segment.language,
                                                    isOwn = isOwn
                                                )
                                            }
                                            is ContentSegment.InlineCode -> {
                                                Text(
                                                    text = buildAnnotatedString {
                                                        withStyle(SpanStyle(
                                                            fontFamily = FontFamily.Monospace,
                                                            fontSize = 13.sp,
                                                            background = if (isOwn) Color.White.copy(alpha = 0.15f)
                                                                else Color(0xFF2d2d44),
                                                            color = if (isOwn) Color(0xFFffd7be)
                                                                else Color(0xFFe06c75)
                                                        )) { append(segment.code) }
                                                    },
                                                    fontSize = 15.sp,
                                                    lineHeight = 20.sp
                                                )
                                            }
                                        }
                                    }
                                }
                                if (message.encrypted) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.padding(top = 2.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Lock,
                                            contentDescription = null,
                                            modifier = Modifier.size(10.dp),
                                            tint = if (isOwn) Color.White.copy(alpha = 0.7f)
                                                else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Spacer(Modifier.width(3.dp))
                                        Text(
                                            text = "Encrypted",
                                            fontSize = 10.sp,
                                            color = if (isOwn) Color.White.copy(alpha = 0.7f)
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                            fontStyle = FontStyle.Italic
                                        )
                                    }
                                }
                            }
                        } else if (!hasText && !hasImage) {
                            Spacer(Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
                        }
                    }
                }

                // Timestamp + delivery status
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 2.dp, start = 4.dp, end = 4.dp)
                ) {
                    Text(
                        text = formatTime(message.ts),
                        fontSize = 10.sp,
                        color = if (isOwn) Color.White.copy(alpha = 0.5f)
                            else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    )
                    if (isOwn && message.status.isNotBlank()) {
                        Spacer(Modifier.width(3.dp))
                        val (icon, tint) = when (message.status) {
                            "read" -> Icons.Default.DoneAll to Color(0xFF67E8F9)
                            "delivered" -> Icons.Default.DoneAll to Color.White.copy(alpha = 0.6f)
                            else -> Icons.Default.Done to Color.White.copy(alpha = 0.45f)
                        }
                        Icon(
                            icon, contentDescription = message.status,
                            modifier = Modifier.size(13.dp),
                            tint = tint
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SystemMessageBubble(content: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = content,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            fontStyle = FontStyle.Italic,
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                .padding(horizontal = 14.dp, vertical = 5.dp)
        )
    }
}

private fun formatTime(ts: Long): String {
    if (ts == 0L) return ""
    val sdf = SimpleDateFormat("HH:mm", Locale.getDefault())
    return sdf.format(Date(ts))
}

// ── Code Detection & Formatting ──

sealed class ContentSegment {
    data class Text(val text: String) : ContentSegment()
    data class CodeBlock(val code: String, val language: String) : ContentSegment()
    data class InlineCode(val code: String) : ContentSegment()
}

private val codeDetectPatterns = mapOf(
    "go" to listOf(Regex("\\bfunc\\s+\\w+\\s*\\("), Regex("\\bpackage\\s+\\w+"), Regex("\\b:=\\b")),
    "python" to listOf(Regex("\\bdef\\s+\\w+\\s*\\("), Regex("\\bimport\\s+\\w+"), Regex("\\bclass\\s+\\w+.*:")),
    "kotlin" to listOf(Regex("\\bfun\\s+\\w+\\s*\\("), Regex("\\bval\\s+\\w+"), Regex("\\bdata\\s+class")),
    "javascript" to listOf(Regex("\\bconst\\s+\\w+\\s*="), Regex("\\bfunction\\s+\\w+"), Regex("=>\\s*[{(]")),
    "java" to listOf(Regex("\\bpublic\\s+(class|static|void)"), Regex("\\bSystem\\.out\\.print")),
    "rust" to listOf(Regex("\\bfn\\s+\\w+\\s*\\("), Regex("\\blet\\s+mut\\s+"), Regex("\\bimpl\\s+\\w+")),
    "bash" to listOf(Regex("^\\s*#!/bin/(bash|sh)"), Regex("\\becho\\s+"), Regex("\\bsudo\\s+")),
)

private fun detectLanguage(code: String): String {
    var best = ""
    var bestScore = 0
    for ((lang, patterns) in codeDetectPatterns) {
        val score = patterns.count { it.containsMatchIn(code) }
        if (score > bestScore) { bestScore = score; best = lang }
    }
    return if (bestScore >= 1) best else ""
}

private fun looksLikeCode(text: String): Boolean {
    if (text.length < 20) return false
    val lines = text.split("\n")
    if (lines.size < 2) return false
    var signals = 0
    if (lines.count { it.startsWith("  ") || it.startsWith("\t") } > lines.size * 0.3) signals++
    if (Regex("[{};]").containsMatchIn(text)) signals++
    if (Regex("\\b(func|function|def|class|const|let|var|val|fn|import|package)\\b").containsMatchIn(text)) signals++
    if (Regex("(:=|=>|->|!=|==|&&|\\|\\|)").containsMatchIn(text)) signals++
    return signals >= 2
}

private fun parseMessageContent(content: String): List<ContentSegment> {
    val segments = mutableListOf<ContentSegment>()
    val fencedRegex = Regex("```(\\w*)\\n?([\\s\\S]*?)```")
    var remaining = content

    // Extract fenced code blocks
    val matches = fencedRegex.findAll(remaining).toList()
    if (matches.isNotEmpty()) {
        var lastEnd = 0
        for (m in matches) {
            if (m.range.first > lastEnd) {
                val textBefore = remaining.substring(lastEnd, m.range.first).trim()
                if (textBefore.isNotEmpty()) {
                    segments.addAll(parseInlineCode(textBefore))
                }
            }
            val lang = m.groupValues[1].ifEmpty { detectLanguage(m.groupValues[2]) }
            segments.add(ContentSegment.CodeBlock(m.groupValues[2].trimEnd(), lang))
            lastEnd = m.range.last + 1
        }
        if (lastEnd < remaining.length) {
            val textAfter = remaining.substring(lastEnd).trim()
            if (textAfter.isNotEmpty()) segments.addAll(parseInlineCode(textAfter))
        }
        return segments
    }

    // Auto-detect code
    if (looksLikeCode(content)) {
        val lang = detectLanguage(content)
        return listOf(ContentSegment.CodeBlock(content.trim(), lang))
    }

    // Parse inline code
    return parseInlineCode(content)
}

private fun parseInlineCode(text: String): List<ContentSegment> {
    val segments = mutableListOf<ContentSegment>()
    val inlineRegex = Regex("`([^`\\n]+)`")
    var lastEnd = 0
    for (m in inlineRegex.findAll(text)) {
        if (m.range.first > lastEnd) {
            segments.add(ContentSegment.Text(text.substring(lastEnd, m.range.first)))
        }
        segments.add(ContentSegment.InlineCode(m.groupValues[1]))
        lastEnd = m.range.last + 1
    }
    if (lastEnd < text.length) {
        segments.add(ContentSegment.Text(text.substring(lastEnd)))
    }
    if (segments.isEmpty()) segments.add(ContentSegment.Text(text))
    return segments
}

@Composable
fun CodeBlockView(code: String, language: String, isOwn: Boolean) {
    val bgColor = if (isOwn) Color(0xFF0F0F1A).copy(alpha = 0.7f) else Color(0xFF12121E)
    val textColor = if (isOwn) Color(0xFFE0E0F0) else Color(0xFFCDD1DA)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bgColor)
    ) {
        if (language.isNotEmpty()) {
            Text(
                text = language.uppercase(),
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF5c5c7a),
                letterSpacing = 0.5.sp,
                modifier = Modifier.padding(start = 10.dp, top = 6.dp)
            )
        }
        // Apply syntax highlighting
        val highlighted = highlightCode(code, language, textColor)
        Text(
            text = highlighted,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            modifier = Modifier
                .padding(horizontal = 10.dp, vertical = 8.dp)
                .horizontalScroll(rememberScrollState())
        )
    }
}

@Composable
private fun rememberScrollState() = androidx.compose.foundation.rememberScrollState()

private fun highlightCode(code: String, language: String, defaultColor: Color): AnnotatedString {
    val keywordColor = Color(0xFFc678dd)
    val stringColor = Color(0xFF98c379)
    val numberColor = Color(0xFFd19a66)
    val commentColor = Color(0xFF5c6370)
    val functionColor = Color(0xFF61afef)

    return buildAnnotatedString {
        val lines = code.split("\n")
        for ((lineIdx, line) in lines.withIndex()) {
            // Simple token-based highlighting
            var i = 0
            while (i < line.length) {
                when {
                    // Line comments
                    line.startsWith("//", i) || line.startsWith("#", i) && !line.startsWith("#include", i) && !line.startsWith("#!", i) -> {
                        withStyle(SpanStyle(color = commentColor, fontStyle = FontStyle.Italic)) {
                            append(line.substring(i))
                        }
                        i = line.length
                    }
                    // Strings
                    line[i] == '"' || line[i] == '\'' -> {
                        val quote = line[i]
                        val end = findStringEnd(line, i + 1, quote)
                        withStyle(SpanStyle(color = stringColor)) {
                            append(line.substring(i, end))
                        }
                        i = end
                    }
                    // Numbers
                    line[i].isDigit() && (i == 0 || !line[i - 1].isLetterOrDigit()) -> {
                        val end = findNumberEnd(line, i)
                        withStyle(SpanStyle(color = numberColor)) {
                            append(line.substring(i, end))
                        }
                        i = end
                    }
                    // Identifiers / keywords
                    line[i].isLetter() || line[i] == '_' -> {
                        val end = findWordEnd(line, i)
                        val word = line.substring(i, end)
                        val isFunction = end < line.length && line[end] == '('
                        when {
                            word in keywords -> withStyle(SpanStyle(color = keywordColor, fontWeight = FontWeight.Medium)) { append(word) }
                            isFunction -> withStyle(SpanStyle(color = functionColor)) { append(word) }
                            else -> withStyle(SpanStyle(color = defaultColor)) { append(word) }
                        }
                        i = end
                    }
                    else -> {
                        withStyle(SpanStyle(color = defaultColor)) { append(line[i].toString()) }
                        i++
                    }
                }
            }
            if (lineIdx < lines.size - 1) append("\n")
        }
    }
}

private fun findStringEnd(line: String, start: Int, quote: Char): Int {
    var i = start
    while (i < line.length) {
        if (line[i] == '\\') { i += 2; continue }
        if (line[i] == quote) return i + 1
        i++
    }
    return line.length
}

private fun findNumberEnd(line: String, start: Int): Int {
    var i = start
    while (i < line.length && (line[i].isDigit() || line[i] == '.' || line[i] == 'x' || line[i] == 'f')) i++
    return i
}

private fun findWordEnd(line: String, start: Int): Int {
    var i = start
    while (i < line.length && (line[i].isLetterOrDigit() || line[i] == '_')) i++
    return i
}

private val keywords = setOf(
    "func", "function", "def", "class", "struct", "enum", "interface", "type",
    "const", "let", "var", "val", "if", "else", "elif", "for", "while", "do",
    "switch", "case", "default", "return", "break", "continue", "import", "from",
    "package", "pub", "fn", "impl", "match", "async", "await", "try", "catch",
    "finally", "throw", "throws", "new", "delete", "this", "self", "super",
    "true", "false", "nil", "null", "None", "void", "int", "float", "double",
    "string", "bool", "boolean", "byte", "char", "long", "short", "static",
    "final", "private", "public", "protected", "internal", "override", "abstract",
    "virtual", "extends", "implements", "defer", "go", "chan", "select",
    "suspend", "companion", "data", "sealed", "object", "when", "guard",
    "where", "in", "out", "yield", "lambda", "raise", "except", "pass", "with",
    "as", "is", "not", "and", "or", "println", "print", "fmt", "log", "console",
    "fun", "lateinit", "override", "open", "inner", "inline", "reified",
    "typealias", "annotation", "crossinline", "noinline", "tailrec",
)
