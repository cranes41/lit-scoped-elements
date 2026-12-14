package io.github.litscoped

import com.intellij.lang.javascript.DialectDetector
import com.intellij.lang.javascript.JSTokenTypes
import com.intellij.lang.javascript.psi.JSElement
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.lang.javascript.psi.impl.JSChangeUtil
import com.intellij.modcommand.ModPsiUpdater
import com.intellij.modcommand.PsiUpdateModCommandQuickFix
import com.intellij.openapi.project.Project
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.codeStyle.CodeStyleManager
import com.intellij.psi.impl.source.codeStyle.CodeEditUtil
import com.intellij.psi.util.PsiTreeUtil

/** Adds class members, formatted by the code style. */
internal object ClassMembers {

    /** Adds [text], a class member, as the first member of [cls]. */
    fun addFirst(cls: JSClass, text: String): PsiElement? {
        val brace = cls.node.findChildByType(JSTokenTypes.LBRACE)?.psi ?: return null
        val member = JSChangeUtil.createClassMemberPsiFromTextWithContext(text, cls, JSElement::class.java) ?: return null
        return format(cls, cls.addAfter(member, brace))
    }

    /** Adds [text] before [anchor] (a member of [cls]), or last when [anchor] is null. */
    fun addBefore(cls: JSClass, text: String, anchor: PsiElement?): PsiElement? {
        val member = JSChangeUtil.createClassMemberPsiFromTextWithContext(text, cls, JSElement::class.java) ?: return null
        val before = anchor ?: cls.node.findChildByType(JSTokenTypes.RBRACE)?.psi ?: return null
        // Added after what precedes the anchor: adding before a member trips the JS PSI's whitespace handling.
        var previous = before.prevSibling
        while (previous is com.intellij.psi.PsiWhiteSpace) previous = previous.prevSibling
        val after = previous ?: return format(cls, cls.addBefore(member, before))
        return format(cls, cls.addAfter(member, after))
    }

    private fun format(cls: JSClass, added: PsiElement): PsiElement {
        CodeEditUtil.markToReformat(added.node, true)
        CodeStyleManager.getInstance(cls.project).reformatNewlyAddedElement(cls.node, added.node)
        return added
    }
}

/**
 * Adds the reactive property [name] to [classPointer]'s class, the way the class declares its properties: an entry
 * of `static properties` (field or getter), an `@property()` field, or a new `static properties` field.
 */
class AddLitPropertyFix(
    private val classPointer: SmartPsiElementPointer<JSClass>,
    private val name: String,
    private val litType: String?,
) : PsiUpdateModCommandQuickFix() {

    override fun getFamilyName(): String = LitBundle.message("fix.add.property.family")

    override fun getName(): String = LitBundle.message("fix.add.property.name", name, classPointer.element?.name ?: "?")

    override fun applyFix(project: Project, element: PsiElement, updater: ModPsiUpdater) {
        val original = classPointer.element ?: return
        if (LitProperties.propertiesOf(original).any { it.name == name && it.owner == original }) return
        val options = litType?.let { "{ type: $it }" } ?: "{}"
        // Found in the original class (its members come from stubs), then edited in the fix's copy.
        val literal = LitProperties.propertiesObject(original)?.let(updater::getWritable)
        if (literal != null) {
            val property = JSChangeUtil.createObjectLiteralPropertyFromText("$name: $options", literal)
            val last = literal.propertiesIncludingSpreads.lastOrNull()
            val added = if (last != null) literal.addAfter(property, last) else literal.addAfter(property, literal.firstChild)
            CodeStyleManager.getInstance(project).reformat(literal)
            if (added.containingFile == element.containingFile) updater.moveCaretTo(added.textRange.endOffset)
            return
        }
        val cls = updater.getWritable(original)
        val text = if (LitProperties.declaresWithDecorators(original)) {
            val typeScript = DialectDetector.isTypeScript(original)
            "@property($options) $name" + (if (typeScript) "?: ${LitTypes.typeScriptType(litType)};" else ";")
        } else {
            "static properties = { $name: $options };"
        }
        ClassMembers.addFirst(cls, text)
    }
}

/**
 * Creates the method [name] in the class of the template binding it to `@event`: `onSelect(event) {}`, with the type
 * of the event when every dispatch creates the same one (`CustomEvent<{ id: number }>`): a parameter type in
 * TypeScript, a JSDoc `@param` in JavaScript. The method goes before `render()`, or last.
 */
class CreateEventHandlerFix(private val name: String, private val eventName: String) : PsiUpdateModCommandQuickFix() {

    override fun getFamilyName(): String = LitBundle.message("fix.create.handler.family")

    override fun getName(): String = LitBundle.message("fix.create.handler.name", name)

    override fun applyFix(project: Project, element: PsiElement, updater: ModPsiUpdater) {
        val cls = PsiTreeUtil.getParentOfType(element, JSClass::class.java) ?: return
        if (cls.functions.any { it.name == name }) return
        val type = eventType(project)
        val text = when {
            DialectDetector.isTypeScript(cls) -> "$name(event: ${type ?: "Event"}) {\n}"
            type != null && type != "Event" -> "/**\n * @param {$type} event\n */\n$name(event) {\n}"
            else -> "$name(event) {\n}"
        }
        // The copy's own tree: stub-backed `cls.functions` may return the original file's members.
        val render = PsiTreeUtil.getChildrenOfTypeAsList(cls, JSFunction::class.java).firstOrNull { it.name == "render" && !it.isGetProperty }
        val added = ClassMembers.addBefore(cls, text, render?.let(::memberStart)) ?: return
        val function = added as? JSFunction ?: PsiTreeUtil.findChildOfType(added, JSFunction::class.java)
        function?.block?.firstChild?.let { updater.moveCaretTo(it.textRange.endOffset) }
    }

    /** The member [function] starts with: its doc comment, when the parser puts it before the function. */
    private fun memberStart(function: JSFunction): PsiElement {
        var previous = function.prevSibling
        while (previous is com.intellij.psi.PsiWhiteSpace) previous = previous.prevSibling
        return if (previous is com.intellij.psi.PsiComment && previous.text.startsWith("/**")) previous else function
    }

    /** The type of the event: the one all its dispatches create, or the DOM event type of a native event. */
    private fun eventType(project: Project): String? {
        if (NativeEvents.isNative(eventName)) return NativeEvents.typeOf(eventName)
        val types = LitEvents.dispatchSummary(project, eventName).dispatches.map(EventDetails::eventType).distinct()
        return types.singleOrNull()
    }
}
