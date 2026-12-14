package io.github.litscoped

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.icons.AllIcons
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.lang.javascript.psi.ecma6.ES6TaggedTemplateExpression
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.psi.xml.XmlAttribute
import com.intellij.psi.xml.XmlAttributeValue
import com.intellij.psi.xml.XmlTag

/**
 * The slots and parts an element class exposes, read from the Lit templates written in it and its super classes
 * (`<slot name="icon">`, `part="label"`, `exportparts="…"`), and from the JSDoc tags of the custom elements
 * manifest convention on the classes (`@slot icon - …`, `@csspart label - …`).
 *
 * [complete] is false when a name can't be read (`name=${…}`) or when no template was found in the classes:
 * names may then be missing, so nothing should be reported as unknown. A class described by the
 * `custom-elements.json` manifest of its package counts as complete: the manifest is its published contract.
 */
data class ElementShape(val slots: Set<String>, val hasDefaultSlot: Boolean, val parts: Set<String>, val complete: Boolean)

object ElementShapes {
    private val SLOT = Regex("""<slot\b((?:[^<>"']|"[^"]*"|'[^']*')*)>""")
    private val NAME = Regex("""\bname\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))""")
    private val PART = Regex("""\b(?:part|exportparts)\s*=\s*(?:"([^"]*)"|'([^']*)')""")
    private val DOC_SLOT = Regex("""@slot(?:\s+([A-Za-z][\w-]*))?""")
    private val DOC_PART = Regex("""@csspart\s+([A-Za-z][\w-]*)""")

    fun of(cls: JSClass): ElementShape = CachedValuesManager.getCachedValue(cls) {
        CachedValueProvider.Result.create(compute(cls), PsiModificationTracker.MODIFICATION_COUNT)
    }

    private fun compute(cls: JSClass): ElementShape {
        val slots = LinkedHashSet<String>()
        val parts = LinkedHashSet<String>()
        var hasDefault = false
        var complete = true
        var templates = 0
        var described = false
        val hierarchy = LinkedHashSet<JSClass>()
        val queue = ArrayDeque(listOf(cls))
        while (queue.isNotEmpty() && hierarchy.size < 16) {
            val current = LibrarySources.implementationOf(queue.removeFirst())
            if (hierarchy.add(current)) queue.addAll(ScopedElements.superClassesOf(current))
        }
        for (current in hierarchy) {
            CustomElementsManifests.elementFor(current)?.let { element ->
                described = true
                for (slot in element.slots) if (slot.name.isEmpty()) hasDefault = true else slots += slot.name
                element.parts.mapTo(parts) { it.name }
            }
            for (template in PsiTreeUtil.findChildrenOfType(current, JSStringTemplateExpression::class.java)) {
                if (!ScopedElements.isLitHtmlTemplate(template)) continue
                templates++
                val text = template.text
                val literal = ScopedElements.literalText(template)
                for (slot in SLOT.findAll(literal)) {
                    val attributes = slot.groupValues[1]
                    val name = NAME.find(attributes)
                    if (name == null) {
                        // `name=${…}` reads as `name=` followed by blanks: a dynamic name.
                        if (Regex("""\bname\s*=""").containsMatchIn(attributes)) complete = false else hasDefault = true
                        continue
                    }
                    val value = name.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
                    val start = slot.groups[1]!!.range.first + name.range.first
                    if (value.isBlank() || text.substring(start, slot.range.last).contains("\${")) complete = false
                    else slots += value
                }
                for (part in PART.findAll(literal)) {
                    val value = part.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
                    // exportparts="inner, inner:outer": the exported name is after the colon.
                    value.split(Regex("""[\s,]+""")).map { it.substringAfter(':').trim() }.filterTo(parts) { it.isNotEmpty() }
                }
            }
            for (comment in docComments(current)) {
                for (match in DOC_SLOT.findAll(comment.text)) {
                    val name = match.groups[1]?.value
                    if (name == null) hasDefault = true else slots += name
                }
                DOC_PART.findAll(comment.text).mapTo(parts) { it.groupValues[1] }
            }
        }
        return ElementShape(slots, hasDefault, parts, complete && (templates > 0 || described))
    }

    private fun docComments(cls: JSClass): List<PsiComment> {
        val result = PsiTreeUtil.getChildrenOfTypeAsList(cls, PsiComment::class.java).toMutableList()
        var previous = cls.prevSibling
        while (previous is PsiWhiteSpace) previous = previous.prevSibling
        if (previous is PsiComment) result += previous
        return result.filter { it.text.startsWith("/**") }
    }

    /** The classes of the custom element [tag] (a tag of the HTML injected in a Lit template). */
    fun classesOf(tag: XmlTag): List<JSClass> {
        if (!ScopedElements.isCustomElementName(tag.name)) return emptyList()
        val template = InjectedLanguageManager.getInstance(tag.project).getInjectionHost(tag) as? JSStringTemplateExpression ?: return emptyList()
        if (!ScopedElements.isLitHtmlTemplate(template)) return emptyList()
        return ScopedElements.resolveTagClasses(template, tag.name)
    }
}

/** Completes `slot="…"` on a child of a custom element with the slot names of the element's class. */
class SlotCompletionContributor : CompletionContributor() {

    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        val value = PsiTreeUtil.getParentOfType(parameters.position, XmlAttributeValue::class.java, false) ?: return
        val attribute = value.parent as? XmlAttribute ?: return
        if (attribute.name != "slot") return
        val parent = attribute.parent?.parentTag ?: return
        val classes = ElementShapes.classesOf(parent)
        for (cls in classes) {
            for (slot in ElementShapes.of(cls).slots) {
                val lookup = LookupElementBuilder.create(slot).withIcon(AllIcons.Nodes.Tag).withTypeText("<${parent.name}>", true)
                result.addElement(PrioritizedLookupElement.withPriority(lookup, 100.0))
            }
        }
    }
}

/**
 * Reports `slot="name"` on a child of a custom element whose class has no slot of that name: the child is then
 * not displayed. Only reported when all the slots of the class could be read.
 */
class UnknownSlotInspection : LocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element !is JSStringTemplateExpression || !ScopedElements.isLitHtmlTemplate(element)) return
            val manager = InjectedLanguageManager.getInstance(element.project)
            manager.enumerate(element) { injected, _ ->
                for (attribute in PsiTreeUtil.findChildrenOfType(injected, XmlAttribute::class.java)) {
                    if (attribute.name != "slot") continue
                    val name = attribute.value ?: continue
                    val valueElement = attribute.valueElement ?: continue
                    if (name.isBlank() || valueElement.text.contains("\${")) continue
                    val parent = attribute.parent?.parentTag ?: continue
                    val classes = ElementShapes.classesOf(parent)
                    if (classes.isEmpty()) continue
                    val shapes = classes.map(ElementShapes::of)
                    if (shapes.any { !it.complete || name in it.slots }) continue

                    val range = valueElement.valueTextRange
                    val start = manager.injectedToHost(injected, range.startOffset) - element.textRange.startOffset
                    val end = manager.injectedToHost(injected, range.endOffset) - element.textRange.startOffset
                    val known = shapes.flatMap { it.slots }.distinct()
                    val message = if (known.isEmpty()) LitBundle.message("inspection.slot.none.message", parent.name, name)
                    else LitBundle.message("inspection.slot.unknown.message", parent.name, name, known.joinToString(", "))
                    holder.registerProblem(element, message, ProblemHighlightType.WEAK_WARNING, TextRange(start, end))
                }
            }
        }
    }
}

/**
 * Completes `::part(…)` in a Lit `css` template after a custom element tag (`ui-button::part(…)`) with the parts of
 * the class registered for that tag, through the `scopedElements` of the class holding the styles.
 */
class PartCompletionContributor : CompletionContributor() {

    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        val position = parameters.position
        val manager = InjectedLanguageManager.getInstance(position.project)
        val host = manager.getInjectionHost(position)
        val (template, hostOffset) = if (host != null) {
            (host as? JSStringTemplateExpression ?: return) to manager.injectedToHost(position, parameters.offset)
        } else {
            (PsiTreeUtil.getParentOfType(position, JSStringTemplateExpression::class.java, false) ?: return) to parameters.offset
        }
        if (!isCssTemplate(template)) return
        val before = template.text.substring(0, (hostOffset - template.textRange.startOffset).coerceIn(0, template.textLength))
        val match = PART_BEFORE_CARET.find(before) ?: return
        val tagName = match.groupValues[1]
        val classes = ScopedElements.resolveTagClasses(template, tagName)
        val matching = result.withPrefixMatcher(match.groupValues[2])
        for (cls in classes) {
            for (part in ElementShapes.of(cls).parts) {
                val lookup = LookupElementBuilder.create(part).withIcon(AllIcons.Nodes.Tag).withTypeText(cls.name, true)
                matching.addElement(PrioritizedLookupElement.withPriority(lookup, 100.0))
            }
        }
    }

    private fun isCssTemplate(template: JSStringTemplateExpression): Boolean {
        val tag = (template.parent as? ES6TaggedTemplateExpression)?.tag ?: return false
        return tag.text == "css" || tag.text.endsWith(".css")
    }

    private companion object {
        val PART_BEFORE_CARET = Regex("""([a-z][a-z0-9._]*-[a-z0-9._\-]*)::part\(\s*([\w-]*)$""")
    }
}
