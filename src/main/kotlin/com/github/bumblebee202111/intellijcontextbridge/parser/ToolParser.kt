package com.github.bumblebee202111.intellijcontextbridge.parser

object ToolParser {

    private val OPEN_TAG_REGEX = Regex(
        "(?m)^[ \\t]*<ide:(read_file|propose_edit|delete_file|rename_file|fill_commit_message)>"
    )
    private val OPEN_FENCE_LINE_REGEX = Regex("^[ \\t]*(`{3,}|~{3,})([^`\\r\\n]*)$")
    private val PATH_REGEX = Regex("<path>(.*?)</path>", RegexOption.DOT_MATCHES_ALL)
    private val EXCESS_NEWLINES_REGEX = Regex("(?:\\r?\\n){3,}")

    private data class ScannedToolBlock(
        val toolName: String,
        val content: String,
        val start: Int,
        val end: Int
    )

    fun stripToolBlocks(markdown: String): String {
        val blocks = scanToolBlocks(markdown)
        if (blocks.isEmpty()) return markdown.trim()

        val groups = mutableListOf<Pair<Int, Int>>()
        var groupStart = blocks[0].start
        var groupEnd = blocks[0].end

        for (i in 1 until blocks.size) {
            val next = blocks[i]
            if (markdown.substring(groupEnd, next.start).all { it.isWhitespace() }) {
                groupEnd = next.end
            } else {
                groups.add(groupStart to groupEnd)
                groupStart = next.start
                groupEnd = next.end
            }
        }
        groups.add(groupStart to groupEnd)

        val stripRanges = groups.map { (start, end) ->
            expandToEnclosingFence(markdown, start, end)
        }

        val result = StringBuilder(markdown.length)
        var cursor = 0
        for (range in stripRanges) {
            val safeStart = range.first.coerceAtLeast(cursor)
            if (safeStart > cursor) {
                result.append(markdown, cursor, safeStart)
            }
            cursor = (range.last + 1).coerceAtLeast(cursor)
        }
        if (cursor < markdown.length) {
            result.append(markdown, cursor, markdown.length)
        }

        return result.toString()
            .replace(EXCESS_NEWLINES_REGEX, "\n\n")
            .trim()
    }

    /**
     * Parses an AI's response to extract unified tool calls.
     */
    fun parse(markdown: String): List<AgentTool> {
        val tools = mutableListOf<AgentTool>()

        for (block in scanToolBlocks(markdown)) {
            val content = block.content

            when (block.toolName) {
                "read_file" -> {
                    val reason = extractTag(content, "reason") ?: ""
                    val pathsBlock = extractTag(content, "paths")
                    val paths = mutableListOf<String>()

                    if (pathsBlock != null) {
                        for (pathMatch in PATH_REGEX.findAll(pathsBlock)) {
                            paths.add(pathMatch.groupValues[1].trim())
                        }
                        if (paths.isEmpty()) {
                            paths.addAll(
                                pathsBlock.split("\n", ",")
                                    .map { it.trim() }
                                    .filter { it.isNotBlank() }
                            )
                        }
                    }

                    tools.add(ReadFileTool(paths, reason))
                }
                "propose_edit" -> {
                    val metadata = stripCodeTag(content)
                    val path = extractTag(metadata, "path")
                    val explanation = extractTag(metadata, "explanation") ?: ""
                    val code = extractCode(content)

                    if (path != null && code != null) {
                        val lang = path.substringAfterLast('.', "")
                        tools.add(EditFileTool(path, lang, code, explanation))
                    }
                }
                "delete_file" -> {
                    val path = extractTag(content, "path")
                    val explanation = extractTag(content, "explanation") ?: ""
                    if (path != null) {
                        tools.add(DeleteFileTool(path, explanation))
                    }
                }
                "rename_file" -> {
                    val sourcePath = extractTag(content, "source_path")
                    val targetPath = extractTag(content, "target_path")
                    val explanation = extractTag(content, "explanation") ?: ""
                    if (sourcePath != null && targetPath != null) {
                        tools.add(RenameFileTool(sourcePath, targetPath, explanation))
                    }
                }
                "fill_commit_message" -> {
                    val message = extractTag(content, "message").orEmpty()
                    if (message.isNotBlank()) {
                        tools.add(FillCommitMessageTool(message))
                    }
                }
            }
        }

        return tools
    }

    private fun scanToolBlocks(markdown: String): List<ScannedToolBlock> {
        val blocks = mutableListOf<ScannedToolBlock>()
        var pos = 0

        while (pos < markdown.length) {
            val openMatch = OPEN_TAG_REGEX.find(markdown, pos) ?: break
            val toolName = openMatch.groupValues[1]
            val contentStart = openMatch.range.last + 1
            val closeTag = "</ide:$toolName>"
            val closeStart = findClosingTag(markdown, contentStart, closeTag)
            if (closeStart == -1) {
                pos = contentStart
                continue
            }

            val blockEnd = closeStart + closeTag.length
            blocks.add(
                ScannedToolBlock(
                    toolName = toolName,
                    content = markdown.substring(contentStart, closeStart),
                    start = openMatch.range.first,
                    end = blockEnd
                )
            )
            pos = blockEnd
        }

        return blocks
    }

    private fun findClosingTag(text: String, startIndex: Int, closeTag: String): Int {
        var pos = startIndex
        while (pos < text.length) {
            val nextClose = text.indexOf(closeTag, pos)
            if (nextClose == -1) return -1

            val nextCdata = text.indexOf("<![CDATA[", pos)
            if (nextCdata != -1 && nextCdata < nextClose) {
                val cdataEnd = text.indexOf("]]>", nextCdata + 9)
                if (cdataEnd == -1) return nextClose
                pos = cdataEnd + 3
            } else {
                return nextClose
            }
        }
        return -1
    }

    private fun expandToEnclosingFence(markdown: String, groupStart: Int, groupEnd: Int): IntRange {
        var prevIdx = groupStart - 1
        while (prevIdx >= 0 && markdown[prevIdx].isWhitespace()) {
            prevIdx--
        }
        if (prevIdx < 0) return groupStart until groupEnd

        val prevLineStart = markdown.lastIndexOf('\n', prevIdx).let { if (it == -1) 0 else it + 1 }
        val prevLineEnd = markdown.indexOf('\n', prevIdx).let { if (it == -1) markdown.length else it }
        if (prevLineEnd > groupStart) return groupStart until groupEnd

        val prevLine = markdown.substring(prevLineStart, prevLineEnd).trimEnd('\r')
        val openFenceMatch = OPEN_FENCE_LINE_REGEX.matchEntire(prevLine) ?: return groupStart until groupEnd
        val fenceToken = openFenceMatch.groupValues[1]
        val infoString = openFenceMatch.groupValues[2].trim()

        if (infoString.isEmpty() && markdown.substring(prevLineEnd, groupStart).count { it == '\n' } > 1) {
            return groupStart until groupEnd
        }

        var nextIdx = groupEnd
        while (nextIdx < markdown.length && markdown[nextIdx].isWhitespace()) {
            nextIdx++
        }
        if (nextIdx >= markdown.length) return groupStart until groupEnd

        val nextLineStart = markdown.lastIndexOf('\n', nextIdx).let { if (it == -1) 0 else it + 1 }
        if (nextLineStart < groupEnd) return groupStart until groupEnd
        val nextLineEnd = markdown.indexOf('\n', nextIdx).let { if (it == -1) markdown.length else it }
        val nextLine = markdown.substring(nextLineStart, nextLineEnd).trimEnd('\r')

        if (!isMatchingCloseFence(nextLine, fenceToken[0], fenceToken.length)) {
            return groupStart until groupEnd
        }

        return prevLineStart until nextLineEnd
    }

    private fun isMatchingCloseFence(line: String, fenceChar: Char, minLen: Int): Boolean {
        val trimmed = line.trim()
        return trimmed.length >= minLen && trimmed.all { it == fenceChar }
    }

    private fun stripCodeTag(content: String): String {
        val startIndex = content.indexOf("<code>")
        if (startIndex == -1) return content
        val endIndex = content.lastIndexOf("</code>")
        if (endIndex < startIndex) return content
        return content.substring(0, startIndex) + content.substring(endIndex + "</code>".length)
    }

    private fun extractCode(content: String): String? {
        val openTag = "<code>"
        val closeTag = "</code>"
        val startIndex = content.indexOf(openTag)
        if (startIndex == -1) return null
        val contentStart = startIndex + openTag.length
        val endIndex = content.lastIndexOf(closeTag)
        if (endIndex < contentStart) return null

        val raw = content.substring(contentStart, endIndex)
        val trimmedOuter = raw.trim()

        val inner = if (trimmedOuter.startsWith("<![CDATA[") && trimmedOuter.endsWith("]]>")) {
            trimmedOuter
                .removePrefix("<![CDATA[")
                .removeSuffix("]]>")
                .replace("]]]]><![CDATA[>", "]]>")
        } else if (trimmedOuter.startsWith("<![CDATA[")) {
            trimmedOuter
                .removePrefix("<![CDATA[")
                .substringBeforeLast("]]>")
                .replace("]]]]><![CDATA[>", "]]>")
        } else {
            raw
        }

        return stripSingleWrapperNewlines(inner)
    }

    private fun stripSingleWrapperNewlines(text: String): String {
        var result = text
        result = when {
            result.startsWith("\r\n") -> result.substring(2)
            result.startsWith("\n") -> result.substring(1)
            else -> result
        }
        result = when {
            result.endsWith("\r\n") -> result.substring(0, result.length - 2)
            result.endsWith("\n") -> result.substring(0, result.length - 1)
            else -> result
        }
        return result
    }

    private fun extractTag(content: String, tag: String): String? {
        val openTag = "<$tag>"
        val closeTag = "</$tag>"
        val startIndex = content.indexOf(openTag)
        if (startIndex == -1) return null
        val contentStart = startIndex + openTag.length
        val endIndex = content.indexOf(closeTag, contentStart)
        if (endIndex < contentStart) return null
        return content.substring(contentStart, endIndex).trim()
    }
}