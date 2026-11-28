package io.github.litscoped

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.lang.javascript.psi.JSArrayLiteralExpression
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSObjectLiteralExpression
import com.intellij.lang.javascript.psi.JSParenthesizedExpression
import com.intellij.lang.javascript.psi.JSProperty
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeList
import com.intellij.lang.javascript.psi.ecmal4.JSAttributeListOwner
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.PsiNameIdentifierOwner
import com.intellij.psi.util.PsiTreeUtil

/**
 * Reports `scopedElements` declarations that can't work:
 * - not `static`: the mixin reads the static member, so an instance field or getter is ignored
 * - on a class to which `ScopedElementsMixin` is not applied (when its whole hierarchy is known)
 * - a key registered twice in the same object: only the last entry counts
 * - a value that is not an element class: a literal, or a class whose hierarchy is known and doesn't extend anything
 */
class ScopedElementsDeclarationInspection : LocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            val cls = element as? JSClass ?: return
            val member = declaringMember(cls) ?: return
            val name = (member as? PsiNameIdentifierOwner)?.nameIdentifier ?: member
            val className = cls.name ?: LitBundle.message("inspection.missing.the.class")

            if ((member as? JSAttributeListOwner)?.attributeList?.hasModifier(JSAttributeList.ModifierType.STATIC) != true) {
                holder.registerProblem(name, LitBundle.message("inspection.declaration.not.static.message"))
            } else if (ScopedElementsMixin.isAppliedTo(cls) == false) {
                holder.registerProblem(name, LitBundle.message("inspection.declaration.no.mixin.message", className))
            }

            for (expression in ScopedElements.findDeclarationExpressions(cls)) {
                val literal = unwrap(expression) as? JSObjectLiteralExpression ?: continue
                checkEntries(literal)
            }
        }

        private fun checkEntries(literal: JSObjectLiteralExpression) {
            val properties = literal.properties.toList()
            for ((index, property) in properties.withIndex()) {
                val tagName = property.name ?: continue
                if (properties.drop(index + 1).any { it.name == tagName }) {
                    holder.registerProblem(
                        property.nameIdentifier ?: property,
                        LitBundle.message("inspection.declaration.duplicate.message", tagName),
                        ProblemHighlightType.LIKE_UNUSED_SYMBOL,
                        RemoveScopedElementFix(tagName),
                    )
                }
                val value = property.value ?: continue
                if (isNotAnElementClass(property)) {
                    holder.registerProblem(value, LitBundle.message("inspection.declaration.not.element.message", value.text, tagName))
                }
            }
        }

        private fun isNotAnElementClass(property: JSProperty): Boolean {
            return when (val value = unwrap(property.value)) {
                is JSLiteralExpression, is JSObjectLiteralExpression, is JSArrayLiteralExpression, is JSStringTemplateExpression -> true
                is JSReferenceExpression -> (ScopedElements.resolveDeep(value) as? JSClass)?.let { ElementClasses.isElementClass(it) == false } == true
                else -> false
            }
        }
    }

    /** The `scopedElements` field or getter of [cls] itself. */
    private fun declaringMember(cls: JSClass): PsiElement? =
        cls.findFieldByName(ScopedElements.MEMBER_NAME)
            ?: cls.functions.firstOrNull { it.name == ScopedElements.MEMBER_NAME && it.isGetProperty }

    private fun unwrap(expression: JSExpression?): JSExpression? {
        var current = expression
        while (current is JSParenthesizedExpression) current = current.innerExpression
        return current
    }
}

/** Whether a class is a custom element, as far as its source tells. */
object ElementClasses {
    private const val MAX_CLASSES = 32

    /**
     * False when every class in the hierarchy of [cls] is known and the topmost one extends nothing: such a class
     * can't be an element. Null when that can't be told (an unresolved super class, or a mixin call, which can
     * add anything); true when the hierarchy reaches a known element base class.
     */
    fun isElementClass(cls: JSClass): Boolean? {
        val queue = ArrayDeque(listOf(cls))
        val visited = HashSet<JSClass>()
        while (queue.isNotEmpty() && visited.size < MAX_CLASSES) {
            val current = queue.removeFirst()
            if (!visited.add(current)) continue
            if (current.name in ELEMENT_BASES) return true
            val extendsList = current.extendsList ?: continue // extends nothing: a root
            val expressions = PsiTreeUtil.findChildrenOfType(extendsList, JSExpression::class.java)
            if (expressions.any { it is JSCallExpression }) return null
            val names = expressions.filterIsInstance<JSReferenceExpression>().mapNotNull { it.referenceName }
            if (names.any { it in ELEMENT_BASES }) return true
            val supers = ScopedElements.superClassesOf(current)
            if (supers.isEmpty()) return null // the super class is not in the sources
            queue.addAll(supers)
        }
        return if (queue.isEmpty()) false else null
    }

    private val ELEMENT_BASES = setOf("HTMLElement", "LitElement", "ReactiveElement")
}

/** Whether `ScopedElementsMixin` is applied to a class, as far as its source tells. */
object ScopedElementsMixin {
    private const val MIXIN_NAME = "ScopedElementsMixin"
    private const val MAX_CLASSES = 32
    private val KNOWN_BASES = setOf("HTMLElement", "LitElement", "ReactiveElement")

    /**
     * True when [cls] or a super class applies the mixin, false when its whole hierarchy is known without it (plain
     * classes up to `LitElement`, `HTMLElement` or nothing), null when it can't be told (another mixin, which may
     * apply it, or an unresolved super class).
     */
    fun isAppliedTo(cls: JSClass): Boolean? {
        val queue = ArrayDeque(listOf(cls))
        val visited = HashSet<JSClass>()
        var unknown = false
        while (queue.isNotEmpty() && visited.size < MAX_CLASSES) {
            val current = queue.removeFirst()
            if (!visited.add(current)) continue
            val extendsList = current.extendsList ?: continue
            if (extendsList.text.contains(MIXIN_NAME)) return true
            val expressions = PsiTreeUtil.findChildrenOfType(extendsList, JSExpression::class.java)
            val calls = expressions.filterIsInstance<JSCallExpression>()
            // A mixin held in a variable: `const Base = ScopedElementsMixin(LitElement)` + `extends Base`.
            val variables = expressions.filterIsInstance<JSReferenceExpression>()
                .mapNotNull { (ScopedElements.resolveDeep(it) as? com.intellij.lang.javascript.psi.JSVariable)?.initializer }
            if (variables.any { it.text.contains(MIXIN_NAME) }) return true
            if (calls.isNotEmpty() || variables.any { it is JSCallExpression || it is JSFunction }) unknown = true
            val supers = ScopedElements.superClassesOf(current)
            val names = expressions.filterIsInstance<JSReferenceExpression>().mapNotNull { it.referenceName }
            if (supers.isEmpty() && names.none { it in KNOWN_BASES }) unknown = true
            queue.addAll(supers)
        }
        return if (unknown || queue.isNotEmpty()) null else false
    }
}
