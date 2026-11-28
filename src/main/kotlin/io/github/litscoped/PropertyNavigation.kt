package io.github.litscoped

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.icons.AllIcons
import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.model.Pointer
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.util.PsiTreeUtil

/** Finds what is under the caret in a Lit template, whether the editor shows the injected HTML or the JS file. */
object TemplatePositions {

    /** The host file and offset for [offset] in [file], which may be an injected fragment. */
    fun toHost(file: PsiFile, offset: Int): Pair<PsiFile, Int> {
        val manager = InjectedLanguageManager.getInstance(file.project)
        return if (manager.isInjectedFragment(file)) manager.getTopLevelFile(file) to manager.injectedToHost(file, offset)
        else file to offset
    }

    /** The host offset of [element]'s start (itself when it isn't injected). */
    fun hostOffset(element: PsiElement): Int =
        InjectedLanguageManager.getInstance(element.project).injectedToHost(element, element.textRange.startOffset)

    /** The Lit `html` template containing [hostOffset] in [hostFile]. */
    fun litTemplateAt(hostFile: PsiFile, hostOffset: Int): JSStringTemplateExpression? {
        val element = hostFile.findElementAt(hostOffset) ?: return null
        val template = PsiTreeUtil.getParentOfType(element, JSStringTemplateExpression::class.java, false) ?: return null
        return template.takeIf(ScopedElements::isLitHtmlTemplate)
    }

    /** The attribute of a Lit template under [element] (a token of the injected HTML, or of the JS file at [offset]). */
    fun attributeAt(element: PsiElement, offset: Int): Pair<JSStringTemplateExpression, TemplateAttribute>? {
        val injected = InjectedLanguageManager.getInstance(element.project).getInjectionHost(element) != null
        val hostOffset = if (injected) hostOffset(element) else offset
        val hostFile = InjectedLanguageManager.getInstance(element.project).getTopLevelFile(element) ?: return null
        val template = litTemplateAt(hostFile, hostOffset) ?: return null
        val attribute = TemplateAttributes.at(template, hostOffset - template.textRange.startOffset) ?: return null
        return template to attribute
    }

    /** The Lit properties [attribute] sets on its element (none for events and elements of unknown classes). */
    fun propertiesSetBy(template: JSStringTemplateExpression, attribute: TemplateAttribute): List<LitProperty> {
        if (attribute.isEvent || !ScopedElements.isCustomElementName(attribute.tagName)) return emptyList()
        return LitProperties.propertiesSetBy(ScopedElements.resolveTagClasses(template, attribute.tagName), attribute)
    }
}

/** Ctrl/Cmd+Click on `.prop`, `attribute` or `?attribute` of an element in a Lit template → the property's declaration. */
class PropertyGotoDeclarationHandler : GotoDeclarationHandler {

    override fun getGotoDeclarationTargets(sourceElement: PsiElement?, offset: Int, editor: Editor?): Array<PsiElement>? {
        if (sourceElement == null) return null
        val (template, attribute) = TemplatePositions.attributeAt(sourceElement, offset) ?: return null
        val targets = TemplatePositions.propertiesSetBy(template, attribute).map { it.declaration }
        return if (targets.isEmpty()) null else targets.toTypedArray()
    }
}

/** Hover / quick documentation for a property binding: type, attribute, default value, description, class. */
class PropertyDocumentationTargetProvider : DocumentationTargetProvider {

    override fun documentationTargets(file: PsiFile, offset: Int): List<DocumentationTarget> {
        val (hostFile, hostOffset) = TemplatePositions.toHost(file, offset)
        val template = TemplatePositions.litTemplateAt(hostFile, hostOffset) ?: return emptyList()
        val attribute = TemplateAttributes.at(template, hostOffset - template.textRange.startOffset) ?: return emptyList()
        if (TemplatePositions.propertiesSetBy(template, attribute).isEmpty()) return emptyList()
        return listOf(PropertyDocumentationTarget(template, attribute))
    }
}

class PropertyDocumentationTarget(
    private val template: JSStringTemplateExpression,
    private val attribute: TemplateAttribute,
) : DocumentationTarget {

    private fun properties() = TemplatePositions.propertiesSetBy(template, attribute)

    override fun createPointer(): Pointer<out DocumentationTarget> {
        val templatePointer = SmartPointerManager.createPointer(template)
        val attribute = attribute
        return Pointer { templatePointer.element?.let { PropertyDocumentationTarget(it, attribute) } }
    }

    override fun computePresentation(): TargetPresentation =
        TargetPresentation.builder(attribute.prefix + attribute.name).icon(AllIcons.Nodes.Property).presentation()

    override fun computeDocumentationHint(): String {
        val property = properties().firstOrNull() ?: return esc(attribute.name)
        return "<b>${esc(property.name)}</b>" + (property.type?.let { ": " + esc(it) } ?: "") + " — ${esc(property.owner.name ?: "?")}"
    }

    override fun computeDocumentation(): DocumentationResult {
        val html = buildString {
            for (property in properties()) {
                append(DocumentationMarkup.DEFINITION_START)
                append(esc(property.owner.name ?: "?")).append(".<b>").append(esc(property.name)).append("</b>")
                property.type?.let { append(": ").append(esc(it)) }
                append(DocumentationMarkup.DEFINITION_END)
                LitProperties.description(property)?.let {
                    append(DocumentationMarkup.CONTENT_START).append(esc(it)).append(DocumentationMarkup.CONTENT_END)
                }
                append(DocumentationMarkup.SECTIONS_START)
                section(LitBundle.message("doc.section.attribute"), property.attribute?.let { "<code>${esc(it)}</code>" }
                    ?: LitBundle.message("doc.attribute.none"))
                LitProperties.defaultValue(property)?.let { section(LitBundle.message("doc.section.default"), "<code>${esc(oneLine(it))}</code>") }
                section(LitBundle.message("doc.section.declared"), "<b>${esc(property.owner.name ?: "?")}</b> — ${esc(property.owner.containingFile.name)}")
                append(DocumentationMarkup.SECTIONS_END)
            }
        }
        return DocumentationResult.documentation(html)
    }

    private fun StringBuilder.section(header: String, value: String) {
        append(DocumentationMarkup.SECTION_HEADER_START).append(header).append(DocumentationMarkup.SECTION_SEPARATOR)
        append(value).append(DocumentationMarkup.SECTION_END)
    }

    private fun oneLine(text: String): String = text.replace(Regex("""\s+"""), " ").let { if (it.length > 80) it.take(77) + "…" else it }

    private fun esc(text: String) = StringUtil.escapeXmlEntities(text)
}
