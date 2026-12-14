package io.github.litscoped

import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.psi.util.CachedValue
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker

/**
 * An attribute of an element in a Lit template: `name="…"`, `.prop=${…}`, `?flag=${…}` or `@event=${…}`.
 *
 * Ranges are relative to the template. [nameRange] covers the name without its [prefix] (`.`, `?`, `@` or "");
 * [value] is the text of a literal value (`"…"`, `'…'` or unquoted), without quotes, and null for none or `${…}`.
 * [valueRange] is the range of that text. [interpolated] is true for a `${…}` value.
 */
data class TemplateAttribute(
    val prefix: String,
    val name: String,
    val nameRange: TextRange,
    val tagName: String,
    val tagStart: Int,
    val value: String?,
    val valueRange: TextRange?,
    val interpolated: Boolean = false,
) {
    /** The name with its prefix, as written. */
    val fullRange: TextRange get() = TextRange(nameRange.startOffset - prefix.length, nameRange.endOffset)

    val isPropertyBinding: Boolean get() = prefix == "."
    val isBooleanBinding: Boolean get() = prefix == "?"
    val isEvent: Boolean get() = prefix == "@"
}

/** Reads the attributes of the elements of Lit templates (their literal parts only). */
object TemplateAttributes {
    private val KEY = Key.create<CachedValue<List<TemplateAttribute>>>("lit.scoped.templateAttributes")

    // Attributes may contain quoted values with "<" or ">" in them.
    private val TAG_WITH_ATTRIBUTES = Regex("""<([a-zA-Z][\w.\-]*)((?:[^<>"']|"[^"]*"|'[^']*')*)""")

    /** All attributes of [template], cached until the next PSI change. */
    fun of(template: JSStringTemplateExpression): List<TemplateAttribute> = CachedValuesManager.getCachedValue(template, KEY) {
        CachedValueProvider.Result.create(compute(template), PsiModificationTracker.MODIFICATION_COUNT)
    }

    /** Uncached [of], for the indexer (which must not use PSI caches). */
    fun compute(template: JSStringTemplateExpression): List<TemplateAttribute> {
        val literal = ScopedElements.literalText(template)
        val original = template.text
        val result = mutableListOf<TemplateAttribute>()
        for (tag in TAG_WITH_ATTRIBUTES.findAll(literal)) {
            val attributes = tag.groups[2]!!
            parse(literal, original, attributes.range.first, attributes.range.last + 1, tag.groupValues[1], tag.range.first, result)
        }
        return result
    }

    /** The attributes of custom element tags only: those can be bound to the element class's properties. */
    fun ofCustomElements(template: JSStringTemplateExpression): List<TemplateAttribute> =
        of(template).filter { ScopedElements.isCustomElementName(it.tagName) }

    /** The expression of [attribute]'s `${…}` value, if it has one. */
    fun valueExpression(template: JSStringTemplateExpression, attribute: TemplateAttribute): com.intellij.lang.javascript.psi.JSExpression? {
        if (!attribute.interpolated) return null
        val text = template.text
        val nameEnd = attribute.nameRange.endOffset
        return template.arguments.firstOrNull { argument ->
            val start = argument.textRange.startOffset - template.textRange.startOffset
            start >= nameEnd && VALUE_START.matches(text.substring(nameEnd, start))
        }
    }

    private val VALUE_START = Regex("""\s*=\s*["']?\$\{\s*""")

    /** The attribute whose name (prefix included) contains [offset], relative to [template]. */
    fun at(template: JSStringTemplateExpression, offset: Int): TemplateAttribute? =
        of(template).firstOrNull { offset >= it.fullRange.startOffset && offset <= it.fullRange.endOffset }

    /**
     * Reads the attributes in [literal] between [start] and [end]. [literal] has interpolations blanked (see
     * [ScopedElements.literalText]); [original] is the template text, used to tell `=${…}` from `=` + spaces.
     */
    private fun parse(literal: String, original: String, start: Int, end: Int, tagName: String, tagStart: Int, out: MutableList<TemplateAttribute>) {
        var i = start
        while (i < end) {
            val c = literal[i]
            if (c.isWhitespace() || c == '/') { i++; continue }
            if (c == '"' || c == '\'' || c == '=') { i = skipValue(literal, i, end); continue } // stray value: not a name
            val nameStart = i
            while (i < end && !literal[i].isWhitespace() && literal[i] !in "=/>\"'") i++
            val written = literal.substring(nameStart, i)
            val prefix = written.take(1).takeIf { it == "." || it == "?" || it == "@" }.orEmpty()
            val name = written.substring(prefix.length)

            var j = i
            while (j < end && literal[j].isWhitespace()) j++
            var value: String? = null
            var valueRange: TextRange? = null
            var interpolated = false
            if (j < end && literal[j] == '=') {
                j++
                while (j < end && original[j].isWhitespace()) j++
                when {
                    original.startsWith("\${", j) -> { interpolated = true; j += 2 } // blanked in literal: skipped as spaces
                    j < end && (literal[j] == '"' || literal[j] == '\'') -> {
                        val quote = literal[j]
                        val close = literal.indexOf(quote, j + 1).let { if (it < 0 || it > end) end else it }
                        value = literal.substring(j + 1, close)
                        valueRange = TextRange(j + 1, close)
                        j = (close + 1).coerceAtMost(end)
                    }
                    j < end -> {
                        val valueStart = j
                        while (j < end && !literal[j].isWhitespace() && literal[j] != '>') j++
                        value = literal.substring(valueStart, j)
                        valueRange = TextRange(valueStart, j)
                    }
                }
                i = j
            }
            if (name.isNotEmpty()) {
                val nameRange = TextRange(nameStart + prefix.length, nameStart + written.length)
                out += TemplateAttribute(prefix, name, nameRange, tagName, tagStart, value, valueRange, interpolated)
            }
        }
    }

    private fun skipValue(text: String, start: Int, end: Int): Int {
        var i = start
        if (text[i] == '=') i++
        if (i < end && (text[i] == '"' || text[i] == '\'')) {
            val close = text.indexOf(text[i], i + 1)
            return if (close < 0 || close >= end) end else close + 1
        }
        return i + 1
    }
}
