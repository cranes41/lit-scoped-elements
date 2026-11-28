package io.github.litscoped

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.modcommand.ModPsiUpdater
import com.intellij.modcommand.PsiUpdateModCommandQuickFix
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor

/**
 * Reports bindings in Lit templates that don't do what they seem to, on elements whose class is known:
 * - `?attr=${…}` on a property whose type is known and isn't boolean: `?` only adds or removes the attribute
 * - `attr="…"` or `?attr` for a property declared with `attribute: false`: no attribute sets it
 * - an attribute named after a property whose attribute has another name (`maxcount` for `attribute: 'max-count'`)
 */
class PropertyBindingInspection : LocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element !is JSStringTemplateExpression || !ScopedElements.isLitHtmlTemplate(element)) return
            val classesByTag = HashMap<String, List<com.intellij.lang.javascript.psi.ecmal4.JSClass>>()
            for (binding in TemplateAttributes.ofCustomElements(element)) {
                if (binding.isEvent || binding.isPropertyBinding) continue
                val classes = classesByTag.getOrPut(binding.tagName) { ScopedElements.resolveTagClasses(element, binding.tagName) }
                if (classes.isEmpty()) continue
                check(element, binding, classes.flatMap(LitProperties::propertiesOf).distinctBy { it.declaration })
            }
        }

        private fun check(template: JSStringTemplateExpression, binding: TemplateAttribute, properties: List<LitProperty>) {
            val set = properties.filter { it.isSetBy(binding) }
            if (set.isNotEmpty()) {
                if (binding.isBooleanBinding && set.all { it.isKnownNonBoolean }) {
                    val property = set.first()
                    holder.registerProblem(
                        template, binding.fullRange,
                        LitBundle.message("inspection.binding.not.boolean.message", binding.name, property.owner.name ?: "?", property.type ?: "?"),
                        ReplaceInTemplateFix(binding.fullRange, binding.name, LitBundle.message("fix.binding.attribute", binding.name)),
                    )
                }
                return
            }
            // Nothing is set: a property of that name with no attribute, or with an attribute of another name.
            val named = properties.firstOrNull { it.name.equals(binding.name, ignoreCase = true) } ?: return
            val owner = named.owner.name ?: "?"
            if (named.attribute == null) {
                val fixes = if (binding.interpolated) {
                    arrayOf<LocalQuickFix>(ReplaceInTemplateFix(binding.fullRange, ".${named.name}", LitBundle.message("fix.binding.property", named.name)))
                } else emptyArray()
                holder.registerProblem(
                    template, binding.fullRange,
                    LitBundle.message("inspection.binding.no.attribute.message", named.name, owner),
                    *fixes,
                )
            } else {
                val attribute = binding.prefix + named.attribute
                holder.registerProblem(
                    template, binding.fullRange,
                    LitBundle.message("inspection.binding.other.attribute.message", binding.name, named.name, owner, named.attribute),
                    ReplaceInTemplateFix(binding.fullRange, attribute, LitBundle.message("fix.binding.rename", attribute)),
                )
            }
        }
    }
}

/** Replaces [range] of the template the problem is reported on with [replacement]. */
class ReplaceInTemplateFix(
    private val range: TextRange,
    private val replacement: String,
    private val name: String,
) : PsiUpdateModCommandQuickFix() {

    override fun getFamilyName(): String = LitBundle.message("fix.binding.family")

    override fun getName(): String = name

    override fun applyFix(project: Project, element: PsiElement, updater: ModPsiUpdater) {
        val template = element as? JSStringTemplateExpression ?: return
        TagUsages.replaceInTemplate(template, listOf(range to replacement))
    }
}
