package com.github.bumblebee202111.intellijcontextbridge.utils

import com.github.bumblebee202111.intellijcontextbridge.state.ContextLevel
import com.intellij.openapi.vfs.VirtualFile

object ContextCapabilityUtil {
    private val MARKDOWN_LANG_BY_EXTENSION = mapOf(
        "kt" to "kotlin",
        "kts" to "kotlin",
        "java" to "java",
        "xml" to "xml",
        "svg" to "xml",
        "json" to "json",
        "jsonc" to "json",
        "md" to "markdown",
        "markdown" to "markdown",
        "gradle" to "groovy",
        "groovy" to "groovy",
        "yaml" to "yaml",
        "yml" to "yaml",
        "toml" to "toml",
        "ini" to "properties",
        "cfg" to "properties",
        "conf" to "properties",
        "properties" to "properties",
        "sh" to "bash",
        "bash" to "bash",
        "zsh" to "bash",
        "bat" to "bat",
        "cmd" to "bat",
        "ps1" to "powershell",
        "py" to "python",
        "js" to "javascript",
        "mjs" to "javascript",
        "cjs" to "javascript",
        "jsx" to "jsx",
        "ts" to "typescript",
        "mts" to "typescript",
        "cts" to "typescript",
        "tsx" to "tsx",
        "vue" to "vue",
        "html" to "html",
        "htm" to "html",
        "css" to "css",
        "scss" to "scss",
        "sass" to "sass",
        "less" to "less",
        "sql" to "sql",
        "rs" to "rust",
        "go" to "go",
        "swift" to "swift",
        "dart" to "dart",
        "c" to "c",
        "h" to "c",
        "cpp" to "cpp",
        "cc" to "cpp",
        "cxx" to "cpp",
        "hpp" to "cpp",
        "hh" to "cpp",
        "cs" to "csharp",
        "rb" to "ruby",
        "php" to "php",
        "graphql" to "graphql",
        "gql" to "graphql",
        "proto" to "protobuf",
        "dockerfile" to "dockerfile"
    )

    private val PLAIN_TEXT_EXTENSIONS = setOf("txt", "csv", "pro")

    fun getMarkdownLang(extension: String): String {
        return MARKDOWN_LANG_BY_EXTENSION[extension.lowercase()] ?: ""
    }

    fun isTextFile(file: VirtualFile): Boolean {
        val extension = file.extension?.lowercase() ?: ""
        return extension in MARKDOWN_LANG_BY_EXTENSION ||
            extension in PLAIN_TEXT_EXTENSIONS ||
            !file.fileType.isBinary
    }

    fun getMediaMimeType(extension: String): String? {
        return when (extension.lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            "pdf" -> "application/pdf"
            "mp4" -> "video/mp4"
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            else -> null
        }
    }

    fun isSupportedMedia(extension: String): Boolean {
        return getMediaMimeType(extension) != null
    }

    /**
     * Determines the maximum allowed context level for a specific file.
     */
    fun getMaxLevel(file: VirtualFile): ContextLevel {
        if (file.isDirectory) return ContextLevel.SKELETON

        val extension = file.extension?.lowercase() ?: ""
        if (isTextFile(file)) return ContextLevel.COMPLETE
        if (isSupportedMedia(extension)) return ContextLevel.COMPLETE

        return ContextLevel.SKELETON // Opaque binaries
    }

    /**
     * Cycles to the next logical state based on the file's maximum capability.
     * Left-click/Spacebar toggles active states ONLY. It never cycles to NONE.
     */
    fun getNextLevel(current: ContextLevel, maxLevel: ContextLevel): ContextLevel {
        return if (maxLevel == ContextLevel.SKELETON) {
            when (current) {
                ContextLevel.NONE, ContextLevel.MIXED -> ContextLevel.SKELETON
                ContextLevel.SKELETON -> ContextLevel.SKELETON // Never cycle to NONE
                ContextLevel.COMPLETE -> ContextLevel.SKELETON // Fallback
            }
        } else {
            when (current) {
                ContextLevel.NONE, ContextLevel.MIXED -> ContextLevel.COMPLETE
                ContextLevel.COMPLETE -> ContextLevel.SKELETON
                ContextLevel.SKELETON -> ContextLevel.COMPLETE // Cycle back to COMPLETE, never NONE
            }
        }
    }
}