package io.github.litscoped

import com.intellij.icons.AllIcons
import com.intellij.lang.documentation.DocumentationMarkup
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.model.Pointer
import com.intellij.openapi.util.text.StringUtil
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.psi.PsiFile
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.util.PsiTreeUtil

/** Hover / quick documentation for custom element tags in Lit templates. */
class ScopedTagDocumentationTargetProvider : DocumentationTargetProvider {

    override fun documentationTargets(file: PsiFile, offset: Int): List<DocumentationTarget> {
        val manager = InjectedLanguageManager.getInstance(file.project)
        val (hostFile, hostOffset) =
            if (manager.isInjectedFragment(file)) manager.getTopLevelFile(file) to manager.injectedToHost(file, offset)
            else file to offset
        val element = hostFile.findElementAt(hostOffset) ?: return emptyList()
        val template = PsiTreeUtil.getParentOfType(element, JSStringTemplateExpression::class.java, false) ?: return emptyList()
        if (!ScopedElements.isLitHtmlTemplate(template)) return emptyList()
        val relative = hostOffset - template.textRange.startOffset
        val tag = ScopedElements.findCustomElementTags(template)
            .firstOrNull { relative >= it.range.startOffset && relative <= it.range.endOffset } ?: return emptyList()
        val target = ScopedTagDocumentationTarget(template, tag.name)
        return if (target.hasInformation()) listOf(target) else emptyList()
    }
}

/** What a tag resolves to: the registering `scopedElements` entries, or the global definitions. */
class ScopedTagDocumentationTarget(
    private val template: JSStringTemplateExpression,
    private val tagName: String,
) : DocumentationTarget {

    private data class Registration(val elementClass: String, val file: String?, val source: String)

    private fun registrations(): List<Registration> {
        val scoped = TemplateOwners.findOwnerClasses(template).flatMap { owner ->
            ScopedElements.getScopedElements(owner)[tagName].orEmpty().map { entry ->
                val cls = ScopedElements.resolveElementClass(entry) as? JSClass
                Registration(cls?.name ?: entry.value?.text ?: "?", cls?.containingFile?.name, "${owner.name}.scopedElements")
            }
        }
        if (scoped.isNotEmpty()) return scoped.distinct()
        return GlobalElements.findDefinitions(template.project, tagName).map { definition ->
            val cls = definition.elementClass
            val how = when {
                definition.fromManifest -> "custom-elements.json"
                definition.site.text.startsWith("customElements") || definition.site.text.contains(".define(") -> "customElements.define"
                else -> "@customElement"
            }
            Registration(cls?.name ?: "?", cls?.containingFile?.name ?: definition.site.containingFile.name, LitBundle.message("doc.registration.global", how))
        }.distinct()
    }

    fun hasInformation(): Boolean = registrations().isNotEmpty()

    override fun createPointer(): Pointer<out DocumentationTarget> {
        val templatePointer = SmartPointerManager.createPointer(template)
        val tag = tagName
        return Pointer { templatePointer.element?.let { ScopedTagDocumentationTarget(it, tag) } }
    }

    override fun computePresentation(): TargetPresentation =
        TargetPresentation.builder("<$tagName>").icon(AllIcons.Nodes.Tag).presentation()

    override fun computeDocumentationHint(): String {
        val first = registrations().firstOrNull() ?: return "&lt;$tagName&gt;"
        return "&lt;$tagName&gt; → <b>${esc(first.elementClass)}</b> (${esc(first.source)})"
    }

    override fun computeDocumentation(): DocumentationResult {
        val html = buildString {
            append(DocumentationMarkup.DEFINITION_START).append("&lt;").append(esc(tagName)).append("&gt;")
            append(DocumentationMarkup.DEFINITION_END)
            append(DocumentationMarkup.SECTIONS_START)
            for (registration in registrations()) {
                append(DocumentationMarkup.SECTION_HEADER_START).append(LitBundle.message("doc.section.class"))
                append(DocumentationMarkup.SECTION_SEPARATOR)
                append("<b>").append(esc(registration.elementClass)).append("</b>")
                registration.file?.let { append(" — ").append(esc(it)) }
                append(DocumentationMarkup.SECTION_END)
                append(DocumentationMarkup.SECTION_HEADER_START).append(LitBundle.message("doc.section.registered"))
                append(DocumentationMarkup.SECTION_SEPARATOR).append(esc(registration.source))
                append(DocumentationMarkup.SECTION_END)
            }
            append(DocumentationMarkup.SECTIONS_END)
            for (cls in ScopedElements.resolveTagClasses(template, tagName).distinct().take(MAX_CLASSES)) appendApi(ComponentApi.of(cls))
        }
        return DocumentationResult.documentation(html)
    }

    /** The public API of an element class: what can be set, listened to, slotted and styled. */
    private fun StringBuilder.appendApi(api: ComponentApi) {
        api.description?.let { append(DocumentationMarkup.CONTENT_START).append(esc(it)).append(DocumentationMarkup.CONTENT_END) }
        val sections = listOf(
            LitBundle.message("doc.section.properties") to api.properties.map { property ->
                val attribute = property.attribute?.takeIf { it != property.name }?.let { " <i>(${esc(it)})</i>" }.orEmpty()
                "<code>${esc(property.name)}</code>" + (property.type?.let { ": " + esc(it) } ?: "") + attribute
            },
            LitBundle.message("doc.section.events") to api.events.map { "<code>@${esc(it)}</code>" },
            LitBundle.message("doc.section.slots") to api.slots.map { if (it.isEmpty()) LitBundle.message("doc.slot.default") else "<code>${esc(it)}</code>" },
            LitBundle.message("doc.section.parts") to api.parts.map { "<code>${esc(it)}</code>" },
            LitBundle.message("doc.section.css.properties") to api.cssProperties.map { "<code>${esc(it)}</code>" },
        ).filter { it.second.isNotEmpty() }
        if (sections.isEmpty()) return
        append(DocumentationMarkup.SECTIONS_START)
        for ((header, values) in sections) {
            val shown = values.take(MAX_ITEMS).joinToString(if (header == LitBundle.message("doc.section.properties")) "<br>" else ", ")
            val more = if (values.size > MAX_ITEMS) " " + LitBundle.message("doc.more", values.size - MAX_ITEMS) else ""
            append(DocumentationMarkup.SECTION_HEADER_START).append(header).append(DocumentationMarkup.SECTION_SEPARATOR)
            append(shown).append(more).append(DocumentationMarkup.SECTION_END)
        }
        append(DocumentationMarkup.SECTIONS_END)
    }

    private companion object {
        const val MAX_CLASSES = 2
        const val MAX_ITEMS = 15
    }

    private fun esc(text: String) = StringUtil.escapeXmlEntities(text)
}

/**
 * The public API of an element class, from its code (and its super classes') and the `custom-elements.json` manifest
 * of its package: description, reactive properties, events, slots (`""` for the default one), CSS parts and CSS
 * custom properties (manifest, or JSDoc `@cssprop` / `@cssproperty`).
 */
data class ComponentApi(
    val description: String?,
    val properties: List<LitProperty>,
    val events: List<String>,
    val slots: List<String>,
    val parts: List<String>,
    val cssProperties: List<String>,
) {
    companion object {
        private val DOC_CSS_PROPERTY = Regex("""@css(?:prop|property)\s+(?:\{[^}\n]*}\s*)?\[?(--[\w-]+)""")

        fun of(cls: JSClass): ComponentApi {
            val implementation = LibrarySources.implementationOf(cls)
            val manifest = CustomElementsManifests.elementFor(implementation) ?: CustomElementsManifests.elementFor(cls)
            val comments = LitEvents.classHierarchy(cls).flatMap(LitEvents::docComments)
            val description = manifest?.description
                ?: LitEvents.docComments(implementation).firstNotNullOfOrNull { LitProperties.docText(it.text).takeIf(String::isNotBlank) }
            val shape = ElementShapes.of(cls)
            val slots = (if (shape.hasDefaultSlot) listOf("") else emptyList()) + shape.slots
            val cssProperties = LinkedHashSet<String>()
            manifest?.cssProperties?.mapTo(cssProperties) { it.name }
            comments.flatMapTo(cssProperties) { comment -> DOC_CSS_PROPERTY.findAll(comment.text).map { it.groupValues[1] } }
            return ComponentApi(
                description = description,
                properties = LitProperties.propertiesOf(cls),
                events = LitEvents.eventsFiredBy(cls).toList(),
                slots = slots,
                parts = shape.parts.toList(),
                cssProperties = cssProperties.toList(),
            )
        }
    }
}
