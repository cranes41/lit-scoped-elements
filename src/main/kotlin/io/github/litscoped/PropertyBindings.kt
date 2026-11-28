package io.github.litscoped

import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.openapi.application.QueryExecutorBase
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Pass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementResolveResult
import com.intellij.psi.PsiPolyVariantReferenceBase
import com.intellij.psi.PsiReference
import com.intellij.psi.ResolveResult
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.refactoring.rename.RenamePsiElementProcessor
import com.intellij.usageView.UsageInfo
import com.intellij.util.Processor
import com.intellij.util.containers.MultiMap

/** Where a Lit property is set in templates: `.name=${…}`, `attribute="…"` and `?attribute=${…}` on its elements. */
object PropertyBindings {

    /**
     * Calls [consumer] for every binding of [property] in Lit templates of [scope] (all indexed files when null):
     * attributes on elements whose class, or one of its super classes, declares [property]. Stops as soon as
     * [consumer] returns false, and then returns false, like a [Processor].
     */
    fun forEach(
        property: LitProperty,
        scope: SearchScope? = null,
        consumer: (JSStringTemplateExpression, TemplateAttribute) -> Boolean,
    ): Boolean {
        val keys = listOfNotNull(property.name, property.attribute).map(LitIndex::attribute).distinct()
        for (file in ProjectSearch.filesWithAnyKey(property.owner.project, keys)) {
            if (scope != null && !scope.contains(file.virtualFile ?: continue)) continue
            for (template in com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(file, JSStringTemplateExpression::class.java)) {
                ProgressManager.checkCanceled()
                if (!ScopedElements.isLitHtmlTemplate(template)) continue
                val candidates = TemplateAttributes.ofCustomElements(template).filter(property::isSetBy)
                if (candidates.isEmpty()) continue
                val setsIt = HashMap<String, Boolean>() // per tag name: its classes have this very property
                for (binding in candidates) {
                    val applies = setsIt.getOrPut(binding.tagName) {
                        ScopedElements.resolveTagClasses(template, binding.tagName)
                            .any { cls -> LitProperties.propertiesOf(cls).any { it.declaration == property.declaration } }
                    }
                    if (applies && !consumer(template, binding)) return false
                }
            }
        }
        return true
    }

    /**
     * The new text of [binding]'s name when [property] is renamed to [newName], or null when it doesn't change:
     * `.oldName` becomes `.newName`, a default attribute (the lowercased name) becomes the lowercased new name,
     * and an attribute given by an `attribute: '…'` option stays.
     */
    fun renamedText(property: LitProperty, binding: TemplateAttribute, newName: String): String? = when {
        binding.isPropertyBinding -> newName
        property.attributeExplicit -> null
        else -> newName.lowercase()
    }
}

/** A property binding in a template, referring to the property's declaration. Used by Find Usages. */
class PropertyBindingReference(
    template: JSStringTemplateExpression,
    private val binding: TemplateAttribute,
    private val property: LitProperty,
) : PsiPolyVariantReferenceBase<JSStringTemplateExpression>(template, binding.nameRange, true) {

    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> =
        arrayOf(PsiElementResolveResult(property.declaration))

    override fun handleElementRename(newElementName: String): PsiElement {
        PropertyBindings.renamedText(property, binding, newElementName)?.let {
            TagUsages.replaceInTemplate(element, listOf(rangeInElement to it))
        }
        return element
    }

    override fun getVariants(): Array<Any> = emptyArray()
}

/**
 * Used for rename: one reference per template, renaming all the bindings of the property in it at once, since
 * separate references would each shift the offsets of the next ones in the same template.
 */
class PropertyBindingsRenameReference(
    template: JSStringTemplateExpression,
    private val bindings: List<TemplateAttribute>,
    private val property: LitProperty,
) : PsiPolyVariantReferenceBase<JSStringTemplateExpression>(template, bindings.first().nameRange, true) {

    override fun multiResolve(incompleteCode: Boolean): Array<ResolveResult> =
        arrayOf(PsiElementResolveResult(property.declaration))

    override fun handleElementRename(newElementName: String): PsiElement {
        val replacements = bindings.mapNotNull { binding ->
            PropertyBindings.renamedText(property, binding, newElementName)?.let { binding.nameRange to it }
        }
        TagUsages.replaceInTemplate(element, replacements)
        return element
    }

    override fun getVariants(): Array<Any> = emptyArray()
}

/** Adds the template bindings of a Lit property to its references, so Find Usages (Alt+F7) lists them. */
class PropertyBindingReferenceSearcher : QueryExecutorBase<PsiReference, ReferencesSearch.SearchParameters>(true) {

    override fun processQuery(parameters: ReferencesSearch.SearchParameters, consumer: Processor<in PsiReference>) {
        val property = LitProperties.propertyDeclaredBy(parameters.elementToSearch) ?: return
        PropertyBindings.forEach(property, parameters.effectiveSearchScope) { template, binding ->
            consumer.process(PropertyBindingReference(template, binding, property))
        }
    }
}

/**
 * Renaming a Lit property also renames its bindings in templates (see [PropertyBindings.renamedText]).
 *
 * WebStorm's JS rename collects references with its own search, which doesn't consult
 * [PropertyBindingReferenceSearcher]. Every step is left to the processor that would rename the element without
 * this plugin (the class member processor keeps overriding members in step); only the bindings are added.
 */
class LitPropertyRenameProcessor : RenamePsiElementProcessor() {

    private fun delegateFor(element: PsiElement): com.intellij.refactoring.rename.RenamePsiElementProcessorBase =
        EP_NAME.extensionList.first { it !is LitPropertyRenameProcessor && it.canProcessElement(element) }

    override fun canProcessElement(element: PsiElement): Boolean =
        LitProperties.propertyDeclaredBy(element) != null &&
            EP_NAME.extensionList.any { it !is LitPropertyRenameProcessor && it.canProcessElement(element) }

    override fun findReferences(element: PsiElement, searchScope: SearchScope, searchInCommentsAndStrings: Boolean): Collection<PsiReference> {
        val references = LinkedHashSet<PsiReference>()
        delegateFor(element).findReferences(element, searchScope, searchInCommentsAndStrings)
            .filterTo(references) { it !is PropertyBindingReference }
        val property = LitProperties.propertyDeclaredBy(element) ?: return references
        val byTemplate = LinkedHashMap<JSStringTemplateExpression, MutableList<TemplateAttribute>>()
        PropertyBindings.forEach(property, searchScope) { template, binding -> byTemplate.getOrPut(template, ::mutableListOf) += binding; true }
        byTemplate.forEach { (template, bindings) -> references += PropertyBindingsRenameReference(template, bindings, property) }
        return references
    }

    override fun prepareRenaming(element: PsiElement, newName: String, allRenames: MutableMap<PsiElement, String>, scope: SearchScope) =
        delegateFor(element).prepareRenaming(element, newName, allRenames, scope)

    override fun prepareRenaming(element: PsiElement, newName: String, allRenames: MutableMap<PsiElement, String>) =
        delegateFor(element).prepareRenaming(element, newName, allRenames)

    override fun substituteElementToRename(element: PsiElement, editor: Editor?): PsiElement? =
        delegateFor(element).substituteElementToRename(element, editor)

    override fun substituteElementToRename(element: PsiElement, editor: Editor, renameCallback: Pass<in PsiElement>) =
        delegateFor(element).substituteElementToRename(element, editor, renameCallback)

    override fun findExistingNameConflicts(element: PsiElement, newName: String, conflicts: MultiMap<PsiElement, String>, allRenames: MutableMap<PsiElement, String>) =
        delegateFor(element).findExistingNameConflicts(element, newName, conflicts, allRenames)

    override fun findCollisions(element: PsiElement, newName: String, allRenames: MutableMap<out PsiElement, String>, result: MutableList<UsageInfo>) =
        delegateFor(element).findCollisions(element, newName, allRenames, result)

    override fun renameElement(element: PsiElement, newName: String, usages: Array<UsageInfo>, listener: com.intellij.refactoring.listeners.RefactoringElementListener?) =
        delegateFor(element).renameElement(element, newName, usages, listener)

    override fun getPostRenameCallback(element: PsiElement, newName: String, elementListener: com.intellij.refactoring.listeners.RefactoringElementListener): Runnable? =
        delegateFor(element).getPostRenameCallback(element, newName, elementListener)

    override fun createUsageInfo(element: PsiElement, reference: PsiReference, referenceElement: PsiElement): UsageInfo =
        delegateFor(element).createUsageInfo(element, reference, referenceElement)

    override fun getQualifiedNameAfterRename(element: PsiElement, newName: String, nonJava: Boolean): String? =
        delegateFor(element).getQualifiedNameAfterRename(element, newName, nonJava)

    override fun getElementToSearchInStringsAndComments(element: PsiElement): PsiElement? =
        delegateFor(element).getElementToSearchInStringsAndComments(element)

    override fun isToSearchInComments(element: PsiElement): Boolean = delegateFor(element).isToSearchInComments(element)

    override fun setToSearchInComments(element: PsiElement, enabled: Boolean) = delegateFor(element).setToSearchInComments(element, enabled)

    override fun isToSearchForTextOccurrences(element: PsiElement): Boolean = delegateFor(element).isToSearchForTextOccurrences(element)

    override fun setToSearchForTextOccurrences(element: PsiElement, enabled: Boolean) =
        delegateFor(element).setToSearchForTextOccurrences(element, enabled)

    override fun getHelpID(element: PsiElement): String? = delegateFor(element).getHelpID(element)

    /** In-place rename only follows the references the editor highlights: the dialog renames the bindings too. */
    override fun isInplaceRenameSupported(): Boolean = false
}
