package com.github.bumblebee202111.intellijcontextbridge.parser

sealed interface PatchApplyResult {
    data class Complete(val content: String, val wasReconstructed: Boolean) : PatchApplyResult
    data class Fallback(val rawContent: String) : PatchApplyResult
}

object AnchoredPatchApplier {

    private const val MIN_ANCHOR_LINES = 2
    private const val NO_MATCH = -1
    private const val AMBIGUOUS_MATCH = -2

    private val DIVIDER_LINE_REGEX = Regex(
        """^\s*(?:⋮+|//+\s*\.\.\..*|/\*\s*\.\.\..*\*/|<!--\s*\.\.\..*-->|#+\s*\.\.\..*|\.\.\.)\s*$"""
    )

    private data class HunkSpan(val origStart: Int, val origEnd: Int)
    private data class AnchorMatch(val start: Int, val end: Int, val length: Int)

    fun isDividerLine(line: String): Boolean = DIVIDER_LINE_REGEX.matches(line)

    fun apply(originalText: String, patchText: String): PatchApplyResult {
        val normalizedOrig = originalText.replace("\r\n", "\n").replace("\r", "\n")
        val normalizedPatch = patchText.replace("\r\n", "\n").replace("\r", "\n")

        val hadTrailingNewline = normalizedOrig.endsWith("\n")
        val patchBody = normalizedPatch.removeSuffix("\n")
        val patchLines = if (patchBody.isEmpty()) emptyList() else patchBody.split('\n')

        if (patchLines.none(::isDividerLine)) {
            val completeContent = if (hadTrailingNewline && normalizedPatch.isNotEmpty() && !normalizedPatch.endsWith("\n")) {
                "$normalizedPatch\n"
            } else {
                normalizedPatch
            }
            return PatchApplyResult.Complete(completeContent, wasReconstructed = false)
        }

        if (normalizedOrig.isEmpty()) {
            return PatchApplyResult.Fallback(normalizedPatch)
        }

        val origLines = normalizedOrig.removeSuffix("\n").split('\n')
        val hasLeadingDivider = isDividerLine(patchLines.first())
        val hasTrailingDivider = isDividerLine(patchLines.last())
        val hunks = splitIntoHunks(patchLines)
        if (hunks.isEmpty()) {
            return PatchApplyResult.Fallback(normalizedPatch)
        }

        val reconstructed = ArrayList<String>(origLines.size + patchLines.size)
        var searchCursor = 0

        for ((index, hunk) in hunks.withIndex()) {
            val isBof = index == 0 && !hasLeadingDivider
            val isEof = index == hunks.lastIndex && !hasTrailingDivider

            val span = resolveHunk(origLines, searchCursor, hunk, isBof, isEof) { a, b -> a == b }
                ?: resolveHunk(origLines, searchCursor, hunk, isBof, isEof) { a, b -> a.trim() == b.trim() }
                ?: return PatchApplyResult.Fallback(normalizedPatch)

            for (lineIdx in searchCursor until span.origStart) {
                reconstructed.add(origLines[lineIdx])
            }
            reconstructed.addAll(hunk)
            searchCursor = span.origEnd
        }

        for (lineIdx in searchCursor until origLines.size) {
            reconstructed.add(origLines[lineIdx])
        }

        val resultBody = reconstructed.joinToString("\n")
        val finalContent = if (hadTrailingNewline) "$resultBody\n" else resultBody
        return PatchApplyResult.Complete(finalContent, wasReconstructed = true)
    }

    private fun splitIntoHunks(patchLines: List<String>): List<List<String>> {
        val hunks = mutableListOf<List<String>>()
        var current = mutableListOf<String>()
        for (line in patchLines) {
            if (isDividerLine(line)) {
                if (current.isNotEmpty()) {
                    hunks.add(current)
                    current = mutableListOf()
                }
            } else {
                current.add(line)
            }
        }
        if (current.isNotEmpty()) {
            hunks.add(current)
        }
        return hunks
    }

    private fun resolveHunk(
        origLines: List<String>,
        searchCursor: Int,
        hunk: List<String>,
        isBof: Boolean,
        isEof: Boolean,
        lineEquals: (String, String) -> Boolean
    ): HunkSpan? {
        val prefixMatch = if (isBof) {
            AnchorMatch(start = searchCursor, end = searchCursor, length = 0)
        } else {
            findUniquePrefix(origLines, searchCursor, hunk, lineEquals) ?: return null
        }

        if (isEof) {
            return HunkSpan(origStart = prefixMatch.start, origEnd = origLines.size)
        }

        if (!isBof && prefixMatch.length == hunk.size) {
            return HunkSpan(origStart = prefixMatch.start, origEnd = prefixMatch.end)
        }

        val suffixMatch = findUniqueSuffix(
            origLines = origLines,
            minOrigStart = prefixMatch.start,
            minOrigEnd = prefixMatch.end,
            hunk = hunk,
            lineEquals = lineEquals
        ) ?: return null

        return HunkSpan(origStart = prefixMatch.start, origEnd = suffixMatch.end)
    }

    private fun findUniquePrefix(
        origLines: List<String>,
        searchCursor: Int,
        hunk: List<String>,
        lineEquals: (String, String) -> Boolean
    ): AnchorMatch? {
        val maxLen = minOf(hunk.size, origLines.size - searchCursor)
        for (len in maxLen downTo MIN_ANCHOR_LINES) {
            if (!hasDistinctiveLine(hunk, 0, len)) break
            val matchIndex = findSingleMatch(
                origLines = origLines,
                minStart = searchCursor,
                minEnd = searchCursor + len,
                pattern = hunk,
                patternStart = 0,
                len = len,
                lineEquals = lineEquals
            )
            if (matchIndex == AMBIGUOUS_MATCH) return null
            if (matchIndex >= 0) {
                return AnchorMatch(start = matchIndex, end = matchIndex + len, length = len)
            }
        }
        return null
    }

    private fun findUniqueSuffix(
        origLines: List<String>,
        minOrigStart: Int,
        minOrigEnd: Int,
        hunk: List<String>,
        lineEquals: (String, String) -> Boolean
    ): AnchorMatch? {
        val maxLen = minOf(hunk.size, origLines.size - minOrigStart)
        for (len in maxLen downTo MIN_ANCHOR_LINES) {
            val patternStart = hunk.size - len
            if (!hasDistinctiveLine(hunk, patternStart, hunk.size)) break
            val matchIndex = findSingleMatch(
                origLines = origLines,
                minStart = minOrigStart,
                minEnd = minOrigEnd,
                pattern = hunk,
                patternStart = patternStart,
                len = len,
                lineEquals = lineEquals
            )
            if (matchIndex == AMBIGUOUS_MATCH) return null
            if (matchIndex >= 0) {
                return AnchorMatch(start = matchIndex, end = matchIndex + len, length = len)
            }
        }
        return null
    }

    private fun findSingleMatch(
        origLines: List<String>,
        minStart: Int,
        minEnd: Int,
        pattern: List<String>,
        patternStart: Int,
        len: Int,
        lineEquals: (String, String) -> Boolean
    ): Int {
        val firstStart = maxOf(minStart, minEnd - len)
        val lastStart = origLines.size - len
        if (firstStart > lastStart) return NO_MATCH

        var found = NO_MATCH
        for (start in firstStart..lastStart) {
            var matched = true
            for (offset in 0 until len) {
                if (!lineEquals(origLines[start + offset], pattern[patternStart + offset])) {
                    matched = false
                    break
                }
            }
            if (matched) {
                if (found != NO_MATCH) return AMBIGUOUS_MATCH
                found = start
            }
        }
        return found
    }

    private fun hasDistinctiveLine(lines: List<String>, start: Int, end: Int): Boolean {
        for (i in start until end) {
            if (lines[i].any { it.isLetterOrDigit() }) return true
        }
        return false
    }
}