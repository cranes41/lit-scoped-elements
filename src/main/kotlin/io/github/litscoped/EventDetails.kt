package io.github.litscoped

import com.intellij.codeInsight.completion.CompletionContributor
import com.intellij.codeInsight.completion.CompletionParameters
import com.intellij.codeInsight.completion.CompletionResultSet
import com.intellij.codeInsight.completion.PrioritizedLookupElement
import com.intellij.codeInsight.lookup.LookupElementBuilder
import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.icons.AllIcons
import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSNewExpression
import com.intellij.lang.javascript.psi.JSObjectLiteralExpression
import com.intellij.lang.javascript.psi.JSParameter
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSThisExpression
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.psi.ecma6.TypeScriptTypeArgumentList
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.lang.javascript.psi.impl.JSChangeUtil
import com.intellij.lang.javascript.psi.impl.JSPsiElementFactory
import com.intellij.lang.javascript.psi.resolve.JSResolveUtil
import com.intellij.model.Pointer
import com.intellij.modcommand.ModPsiUpdater
import com.intellij.modcommand.PsiUpdateModCommandQuickFix
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.util.PsiTreeUtil

/** What the events fired in the project carry: their type and the keys of their `detail`. */
object EventDetails {
    private const val MAX_TYPE_LENGTH = 120

    /** The type of the event [dispatch] creates, as written or inferred: `CustomEvent<{ id: number }>`, `SelectEvent`. */
    fun eventType(dispatch: LitEvents.EventDispatch): String? {
        val call = dispatch.call
        if (dispatch.isSubclass) return dispatch.firedBy?.name
        if (dispatch.isHelperCall) return null
        val constructor = (call.methodExpression as? JSReferenceExpression)?.referenceName ?: return null
        PsiTreeUtil.getChildOfType(call, TypeScriptTypeArgumentList::class.java)?.let { return constructor + it.text }
        val detail = LitEvents.detailOf(dispatch) ?: return constructor
        return "$constructor<${typeOf(detail) ?: "…"}>"
    }

    /** The type of [dispatch]'s detail, inferred by the IDE. */
    fun detailType(dispatch: LitEvents.EventDispatch): String? = LitEvents.detailOf(dispatch)?.let(::typeOf)

    private fun typeOf(expression: JSExpression): String? {
        val text = JSResolveUtil.getExpressionJSType(expression)?.typeText ?: return null
        val oneLine = text.replace(Regex("""\s+"""), " ")
        return if (oneLine.length > MAX_TYPE_LENGTH) oneLine.take(MAX_TYPE_LENGTH - 1) + "…" else oneLine
    }

    /** The keys of the object literals the dispatches of [eventName] pass as `detail`, with their value's type. */
    fun detailKeys(project: Project, eventName: String): Map<String, String?> {
        val keys = LinkedHashMap<String, String?>()
        for (dispatch in LitEvents.dispatchSummary(project, eventName).dispatches) {
            val detail = LitEvents.detailOf(dispatch) as? JSObjectLiteralExpression ?: continue
            for (property in detail.properties) {
                val name = property.name ?: continue
                keys.putIfAbsent(name, property.value?.let(::typeOf))
            }
        }
        return keys
    }

    /**
     * The events whose handler [function] is: an arrow function or function written in an `@event=${…}` binding,
     * or a method of a class referenced as `this.method` in such a binding in the class's templates.
     */
    fun eventsHandledBy(function: JSFunction): Set<String> {
        val template = PsiTreeUtil.getParentOfType(function, JSStringTemplateExpression::class.java)
        if (template != null && ScopedElements.isLitHtmlTemplate(template)) {
            val argument = template.arguments.firstOrNull { PsiTreeUtil.isAncestor(it, function, false) } ?: return emptySet()
            return listOfNotNull(bindingOf(template, argument)).toSet()
        }
        val cls = function.parent as? JSClass ?: return emptySet()
        val name = function.name ?: return emptySet()
        val result = LinkedHashSet<String>()
        for (classTemplate in PsiTreeUtil.findChildrenOfType(cls, JSStringTemplateExpression::class.java)) {
            if (!ScopedElements.isLitHtmlTemplate(classTemplate)) continue
            for (argument in classTemplate.arguments) {
                val reference = argument as? JSReferenceExpression ?: continue
                if (reference.referenceName != name || reference.qualifier !is JSThisExpression) continue
                bindingOf(classTemplate, argument)?.let(result::add)
            }
        }
        return result
    }

    /** The event of the `@event=${argument}` binding whose value is [argument], if it is one. */
    fun bindingOf(template: JSStringTemplateExpression, argument: JSExpression): String? {
        val start = argument.textRange.startOffset - template.textRange.startOffset
        val text = template.text
        return LitEvents.findEventBindings(template).firstOrNull { binding ->
            val between = text.substring(binding.range.endOffset.coerceAtMost(start), start)
            BINDING_VALUE_START.matches(between)
        }?.eventName
    }

    private val BINDING_VALUE_START = Regex("""\s*=\s*["']?\$\{\s*""")
}

/**
 * Reports an `@my-event` binding on an element that doesn't fire `my-event` itself, when every visible dispatch of
 * the event is created without `bubbles: true`: the event then never reaches the listener, which only hears events
 * bubbling up from the elements inside it.
 */
class NonBubblingEventInspection : LocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element !is JSStringTemplateExpression || !ScopedElements.isLitHtmlTemplate(element)) return
            for (binding in LitEvents.findEventBindings(element)) {
                val name = binding.eventName
                if (NativeEvents.isNative(name)) continue
                if (ScopedElements.isCustomElementName(binding.tagName)) {
                    val classes = ScopedElements.resolveTagClasses(element, binding.tagName)
                    // Unknown elements may fire it themselves; known ones that do need no bubbling.
                    if (classes.isEmpty() || classes.any { name in LitEvents.eventsFiredBy(it) }) continue
                }
                val summary = LitEvents.dispatchSummary(element.project, name)
                if (summary.declaredWithoutDispatch || summary.dispatches.isEmpty()) continue
                if (summary.dispatches.any { LitEvents.bubbles(it) != false }) continue

                val fixes = summary.dispatches.singleOrNull()
                    ?.let { arrayOf<LocalQuickFix>(AddEventOptionFix(SmartPointerManager.createPointer(it.call), "bubbles")) }
                    ?: emptyArray()
                holder.registerProblem(
                    element,
                    LitBundle.message("inspection.non.bubbling.message", name, binding.tagName),
                    ProblemHighlightType.WEAK_WARNING,
                    binding.range,
                    *fixes,
                )
            }
        }
    }
}

/**
 * Reports an `@my-event` binding on a custom element that doesn't fire `my-event` itself and has no content in the
 * template, when every visible dispatch bubbles but none is `composed: true`. The event can then only come from
 * inside the element's shadow root, and a non-composed event stops there: it never reaches the element itself.
 */
class NonComposedEventInspection : LocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element !is JSStringTemplateExpression || !ScopedElements.isLitHtmlTemplate(element)) return
            for (binding in LitEvents.findEventBindings(element)) {
                val name = binding.eventName
                if (NativeEvents.isNative(name) || !ScopedElements.isCustomElementName(binding.tagName)) continue
                val classes = ScopedElements.resolveTagClasses(element, binding.tagName)
                if (classes.isEmpty() || classes.any { name in LitEvents.eventsFiredBy(it) }) continue
                // Children in the template (or rendered into it) may fire it: their events reach it without composed.
                if (hasContent(element, binding)) continue
                val summary = LitEvents.dispatchSummary(element.project, name)
                if (summary.declaredWithoutDispatch || summary.dispatches.isEmpty()) continue
                // Not bubbling at all is NonBubblingEventInspection's case.
                if (summary.dispatches.any { LitEvents.bubbles(it) != true || LitEvents.composed(it) != false }) continue

                val fixes = summary.dispatches.singleOrNull()
                    ?.let { arrayOf<LocalQuickFix>(AddEventOptionFix(SmartPointerManager.createPointer(it.call), "composed")) }
                    ?: emptyArray()
                holder.registerProblem(
                    element,
                    LitBundle.message("inspection.non.composed.message", name, binding.tagName),
                    ProblemHighlightType.WEAK_WARNING,
                    binding.range,
                    *fixes,
                )
            }
        }
    }

    /** True when the element of [binding] has child elements or `${…}` content in the template (or isn't closed). */
    private fun hasContent(template: JSStringTemplateExpression, binding: EventBinding): Boolean {
        val literal = ScopedElements.literalText(template)
        val openingEnd = openingTagEnd(literal, binding.tagStart) ?: return true
        val tag = Regex("""<(/?)${Regex.escape(binding.tagName)}(?=[\s/>])""")
        var depth = 1
        var closing: Int? = null
        for (match in tag.findAll(literal, openingEnd)) {
            depth += if (match.groupValues[1].isEmpty()) 1 else -1
            if (depth == 0) { closing = match.range.first; break }
        }
        val end = closing ?: return true
        if (literal.substring(openingEnd, end).contains('<')) return true
        val start = template.textRange.startOffset
        return template.arguments.any { (it.textRange.startOffset - start) in openingEnd until end }
    }

    /** The offset after the `>` ending the opening tag at [tagStart], quoted values skipped. */
    private fun openingTagEnd(literal: String, tagStart: Int): Int? {
        var quote: Char? = null
        for (i in tagStart until literal.length) {
            val c = literal[i]
            when {
                quote != null -> if (c == quote) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '>' -> return i + 1
            }
        }
        return null
    }
}

/**
 * Adds `[option]: true` (`bubbles`, `composed`) to the options of an event creation (`new CustomEvent(…)` or an
 * `Event` subclass's `super(…)`).
 */
class AddEventOptionFix(
    private val callPointer: SmartPsiElementPointer<JSCallExpression>,
    private val option: String,
) : PsiUpdateModCommandQuickFix() {

    override fun getFamilyName(): String = LitBundle.message("fix.event.option.name", option)

    override fun applyFix(project: Project, element: PsiElement, updater: ModPsiUpdater) {
        val call = callPointer.element?.let(updater::getWritable) ?: return
        val options = call.arguments.getOrNull(1)
        if (options is JSObjectLiteralExpression) {
            options.findProperty(option)?.let { it.value?.replace(JSPsiElementFactory.createJSExpression("true", it)); return }
            val property = JSChangeUtil.createObjectLiteralPropertyFromText("$option: true", options)
            val last = options.propertiesIncludingSpreads.lastOrNull()
            if (last != null) options.addAfter(property, last) else options.addAfter(property, options.firstChild)
            return
        }
        if (options != null) return
        val first = call.arguments.firstOrNull() ?: return
        val callee = call.methodExpression?.text ?: return
        val typeArguments = PsiTreeUtil.getChildOfType(call, TypeScriptTypeArgumentList::class.java)?.text.orEmpty()
        val prefix = if (call is JSNewExpression) "new " else ""
        call.replace(JSPsiElementFactory.createJSExpression("$prefix$callee$typeArguments(${first.text}, { $option: true })", call))
    }
}

/** Hover / quick documentation for `@my-event` in a Lit template: who fires it, its type, detail and options. */
class EventDocumentationTargetProvider : DocumentationTargetProvider {

    override fun documentationTargets(file: PsiFile, offset: Int): List<DocumentationTarget> {
        val (hostFile, hostOffset) = TemplatePositions.toHost(file, offset)
        val template = TemplatePositions.litTemplateAt(hostFile, hostOffset) ?: return emptyList()
        val relative = hostOffset - template.textRange.startOffset
        val binding = LitEvents.findEventBindings(template)
            .firstOrNull { relative >= it.range.startOffset && relative <= it.range.endOffset } ?: return emptyList()
        if (LitEvents.dispatchSummary(template.project, binding.eventName).dispatches.isEmpty()) return emptyList()
        return listOf(EventDocumentationTarget(template, binding.eventName))
    }
}

class EventDocumentationTarget(private val template: JSStringTemplateExpression, private val eventName: String) : DocumentationTarget {

    override fun createPointer(): Pointer<out DocumentationTarget> {
        val templatePointer = SmartPointerManager.createPointer(template)
        val name = eventName
        return Pointer { templatePointer.element?.let { EventDocumentationTarget(it, name) } }
    }

    override fun computePresentation(): TargetPresentation =
        TargetPresentation.builder("@$eventName").icon(AllIcons.Nodes.Lambda).presentation()

    override fun computeDocumentationHint(): String {
        val dispatch = LitEvents.dispatchSummary(template.project, eventName).dispatches.firstOrNull()
        val type = dispatch?.let(EventDetails::eventType)
        return "@" + esc(eventName) + (type?.let { ": " + esc(it) } ?: "")
    }

    override fun computeDocumentation(): DocumentationResult {
        val dispatches = LitEvents.dispatchSummary(template.project, eventName).dispatches
        val html = buildString {
            append(DocumentationMarkup.DEFINITION_START).append("@").append(esc(eventName)).append(DocumentationMarkup.DEFINITION_END)
            append(DocumentationMarkup.SECTIONS_START)
            for (dispatch in dispatches.distinctBy { it.call }.take(MAX_DISPATCHES)) {
                val where = (dispatch.firedBy?.name ?: dispatch.call.containingFile.name) + " — " + dispatch.call.containingFile.name
                section(LitBundle.message("doc.section.fired.by"), "<b>${esc(where)}</b>")
                EventDetails.eventType(dispatch)?.let { section(LitBundle.message("doc.section.event.type"), "<code>${esc(it)}</code>") }
                EventDetails.detailType(dispatch)?.let { section(LitBundle.message("doc.section.detail"), "<code>${esc(it)}</code>") }
                val bubbles = LitEvents.bubbles(dispatch)
                if (bubbles != null) {
                    val options = dispatch.secondArgument as? JSObjectLiteralExpression
                    val composed = options?.findProperty("composed")?.value?.text == "true"
                    val text = listOfNotNull(if (bubbles) "bubbles" else LitBundle.message("doc.event.not.bubbling"), "composed".takeIf { composed })
                    section(LitBundle.message("doc.section.options"), esc(text.joinToString(", ")))
                }
            }
            append(DocumentationMarkup.SECTIONS_END)
        }
        return DocumentationResult.documentation(html)
    }

    private fun StringBuilder.section(header: String, value: String) {
        append(DocumentationMarkup.SECTION_HEADER_START).append(header).append(DocumentationMarkup.SECTION_SEPARATOR)
        append(value).append(DocumentationMarkup.SECTION_END)
    }

    private fun esc(text: String) = StringUtil.escapeXmlEntities(text)

    private companion object {
        const val MAX_DISPATCHES = 5
    }
}

/**
 * Completes `event.detail.` in an event handler of a Lit template with the keys of the detail objects the event is
 * fired with: in `@my-event=${(e) => e.detail.…}`, or in a method bound as `@my-event=${this.onSelect}`.
 */
class EventDetailCompletionContributor : CompletionContributor() {

    override fun fillCompletionVariants(parameters: CompletionParameters, result: CompletionResultSet) {
        val reference = parameters.position.parent as? JSReferenceExpression ?: return
        val detail = reference.qualifier as? JSReferenceExpression ?: return
        if (detail.referenceName != "detail") return
        val event = detail.qualifier as? JSReferenceExpression ?: return
        if (event.qualifier != null) return
        val parameter = event.resolve() as? JSParameter ?: return
        val function = PsiTreeUtil.getParentOfType(parameter, JSFunction::class.java) ?: return
        if (function.parameters.firstOrNull() != parameter) return

        val original = parameters.originalFile
        val project = original.project
        val originalFunction = PsiTreeUtil.getParentOfType(original.findElementAt(function.textRange.startOffset), JSFunction::class.java, false)
            ?.takeIf { it.textRange.startOffset == function.textRange.startOffset } ?: function
        for (eventName in EventDetails.eventsHandledBy(originalFunction)) {
            for ((key, type) in EventDetails.detailKeys(project, eventName)) {
                val lookup = LookupElementBuilder.create(key)
                    .withIcon(AllIcons.Nodes.Property)
                    .withTypeText(type, true)
                    .withTailText("  detail of '$eventName'", true)
                result.addElement(PrioritizedLookupElement.withPriority(lookup, 100.0))
            }
        }
    }
}
