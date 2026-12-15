package com.mistermikhail.fgallery.data

import java.util.Locale

/** Recognize a single file extension without changing ordinary name searches. */
internal class MediaSearch private constructor(val text: String, private val extension: String?) {
    val isFileType: Boolean get() = extension != null

    fun matches(name: String, mime: String?): Boolean {
        val type = extension ?: return name.contains(text, ignoreCase = true)
        val modelFormat = ModelFormat.from(name, mime)
        if (modelFormat != null) return modelFormat.extension == type
        return fileExtension(name).equals(type, ignoreCase = true)
    }

    companion object {
        private val extensionPattern = Regex("[a-z0-9]{1,16}")

        fun from(query: String, hasExtension: (String) -> Boolean = { false }): MediaSearch {
            val text = query.trim()
            val lower = text.lowercase(Locale.ROOT)
            val candidate = lower.removePrefix("*.").removePrefix(".")
            val explicit = lower.startsWith(".") || lower.startsWith("*.")
            val format = candidate.takeIf {
                extensionPattern.matches(it) && (explicit || ModelFormat.entries.any { model -> model.extension == it } ||
                    hasExtension(it))
            }
            return MediaSearch(text, format)
        }

        fun fileExtension(name: String): String = name.trim().substringAfterLast('.', "")
    }
}
