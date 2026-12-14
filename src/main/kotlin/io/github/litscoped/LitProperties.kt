package io.github.litscoped

import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSFunction
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.JSObjectLiteralExpression
import com.intellij.lang.javascript.psi.JSParenthesizedExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSReturnStatement
import com.intellij.lang.javascript.psi.JSVariable
import com.intellij.lang.javascript.psi.ecma6.ES6Decorator
import com.intellij.lang.javascript.psi.ecma6.TypeScriptAsExpression
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.lang.javascript.documentation.JSDocumentationUtils
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.util.Key
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil

/**
 * A reactive property of a Lit element.
 *
 * @param attribute the attribute it is set from (lowercased name by default), null with `attribute: false`
 * @param type the `type` option (`String`, `Boolean`…) or the TypeScript type, when known
 * @param attributeExplicit true when [attribute] is given by an `attribute: '…'` option, so it doesn't follow the name
 * @param description, [defaultValue] given by a `custom-elements.json` manifest (read from the code otherwise)
 */
data class LitProperty(
    val name: String,
    val attribute: String?,
    val type: String?,
    val owner: JSClass,
    val declaration: PsiElement,
    val attributeExplicit: Boolean = false,
    val description: String? = null,
    val defaultValue: String? = null,
) {
    val isBoolean: Boolean get() = type == "Boolean" || type == "boolean"

    /** True when [type] is known and is not a boolean (`boolean | undefined` still counts as one). */
    val isKnownNonBoolean: Boolean get() = type != null && !BOOLEAN_TYPE.containsMatchIn(type)

    /** True when [binding] sets this property: `.name`, or `attribute` / `?attribute` (case-insensitive, as in HTML). */
    fun isSetBy(binding: TemplateAttribute): Boolean = when (binding.prefix) {
        "." -> binding.name == name
        "", "?" -> attribute != null && attribute.equals(binding.name, ignoreCase = true)
        else -> false
    }

    private companion object {
        val BOOLEAN_TYPE = Regex("""\b[Bb]oolean\b""")
    }
}

/**
 * Public reactive properties of Lit elements, declared with:
 * - `static properties = { name: { type: String } }`, or a `static get properties()` getter returning one
 * - the `@property({...})` decorator on a field or accessor
 *
 * Internal state (`state: true`, `@state()`, `@internalProperty()`) is left out: it can't be set from a template.
 *
 * Classes of packages are read in their compiled JavaScript (see [LibrarySources]), where decorators become
 * `__decorate([property(…)], Cls.prototype, "name")` calls, and in their `custom-elements.json` manifest.
 */
object LitProperties {

    /** Marks the completion items for properties (used by tests). */
    val PROPERTY_ITEM: Key<Boolean> = Key.create("lit.scoped.propertyItem")

    private const val PROPERTIES = "properties"
    private val STATE_DECORATORS = setOf("state", "internalProperty")

    /** Properties of [cls] and its super classes; a redeclared property comes from the most derived class. */
    fun propertiesOf(cls: JSClass): List<LitProperty> = CachedValuesManager.getCachedValue(cls) {
        val result = LinkedHashMap<String, LitProperty>()
        val queue = ArrayDeque(listOf(cls))
        val visited = HashSet<JSClass>()
        while (queue.isNotEmpty() && visited.size < 32) {
            val current = LibrarySources.implementationOf(queue.removeFirst())
            if (!visited.add(current)) continue
            ProgressManager.checkCanceled()
            for (property in ownProperties(current)) result.putIfAbsent(property.name, property)
            for (property in fromManifest(current)) result.putIfAbsent(property.name, property)
            queue.addAll(ScopedElements.superClassesOf(current))
        }
        CachedValueProvider.Result.create(result.values.toList(), PsiModificationTracker.MODIFICATION_COUNT)
    }

    /** The properties of [classes] that [binding] sets (see [LitProperty.isSetBy]). */
    fun propertiesSetBy(classes: Collection<JSClass>, binding: TemplateAttribute): List<LitProperty> =
        classes.flatMap(::propertiesOf).filter { it.isSetBy(binding) }.distinctBy { it.declaration }

    /**
     * The Lit property [element] declares, if any: the entry of `static properties`, the decorated field or
     * accessor, or a field, accessor or method of the same class named like one of its properties (the
     * `userName = ''` field going with a `static properties` entry).
     */
    fun propertyDeclaredBy(element: PsiElement): LitProperty? {
        val cls = PsiTreeUtil.getParentOfType(element, JSClass::class.java) ?: return null
        val properties = propertiesOf(cls).filter { it.owner == cls }
        properties.firstOrNull { it.declaration == element }?.let { return it }
        if (element !is com.intellij.lang.javascript.psi.JSField && element !is JSFunction) return null
        if (PsiTreeUtil.getParentOfType(element, JSClass::class.java) != cls) return null
        val name = (element as com.intellij.psi.PsiNamedElement).name ?: return null
        return properties.firstOrNull { it.name == name }
    }

    /**
     * The default value of [property], as written: the initializer of its field (`size = 'small'`), or the value
     * assigned to `this.<name>` in the constructor.
     */
    fun defaultValue(property: LitProperty): String? {
        property.defaultValue?.let { return it }
        val cls = property.owner
        cls.findFieldByName(property.name)?.initializer?.let { return it.text }
        val constructor = cls.constructor ?: return null
        for (assignment in PsiTreeUtil.findChildrenOfType(constructor, com.intellij.lang.javascript.psi.JSAssignmentExpression::class.java)) {
            // `this.size = …`: the target is a definition wrapping the reference.
            val target = assignment.lOperand
            val reference = (target as? com.intellij.lang.javascript.psi.JSDefinitionExpression)?.expression as? JSReferenceExpression
                ?: target as? JSReferenceExpression
                ?: continue
            if (reference.referenceName == property.name && reference.qualifier is com.intellij.lang.javascript.psi.JSThisExpression) {
                return assignment.rOperand?.text
            }
        }
        return null
    }

    /**
     * The description in the doc comment of [property]: on its declaration, or on the field of the same name.
     * Block tags (`@type`, …) are left out.
     */
    fun description(property: LitProperty): String? {
        property.description?.let { return it }
        val candidates = listOfNotNull(property.declaration, property.owner.findFieldByName(property.name))
        for (candidate in candidates) {
            val comment = docCommentOf(candidate) ?: continue
            return docText(comment.text).takeIf { it.isNotBlank() }
        }
        return null
    }

    /**
     * The `/** … */` comment of a declaration: right before it, before the statement holding it (a decorated
     * field), or as their first child, where the parser sometimes puts it.
     */
    private fun docCommentOf(element: PsiElement): PsiComment? {
        var current: PsiElement? = element
        repeat(2) {
            val node = current ?: return null
            (node.firstChild as? PsiComment)?.takeIf { it.text.startsWith("/**") }?.let { return it }
            var previous = node.prevSibling
            while (previous is PsiWhiteSpace) previous = previous.prevSibling
            (previous as? PsiComment)?.takeIf { it.text.startsWith("/**") }?.let { return it }
            if (node is JSClass) return null
            current = node.parent
        }
        return JSDocumentationUtils.findDocComment(element)?.takeIf { it.text.startsWith("/**") }
    }

    /** The description of a `/** … */` comment: leading `*` and block tags removed. */
    fun docText(comment: String): String {
        val lines = comment.removePrefix("/**").removeSuffix("*/").lines()
            .map { it.trim().removePrefix("*").trim() }
        return lines.takeWhile { !it.startsWith("@") }.joinToString(" ").trim().replace(Regex("""\s+"""), " ")
    }

    /**
     * The object literal of [cls]'s own `static properties` (field initializer, or the only object a
     * `static get properties()` getter returns), where a new property can be added.
     */
    fun propertiesObject(cls: JSClass): JSObjectLiteralExpression? {
        cls.fields.filter { it.name == PROPERTIES }.firstNotNullOfOrNull { objectLiteral(it.initializer) }?.let { return it }
        val getter = cls.functions.firstOrNull { it.name == PROPERTIES && it.isGetProperty } ?: return null
        return PsiTreeUtil.findChildrenOfType(getter, JSReturnStatement::class.java)
            .filter { PsiTreeUtil.getParentOfType(it, JSFunction::class.java) == getter }
            .mapNotNull { objectLiteral(it.expression) }
            .singleOrNull()
    }

    /** True when [cls] declares its own properties with `@property()` decorators. */
    fun declaresWithDecorators(cls: JSClass): Boolean = fromDecorators(cls).isNotEmpty()

    private fun ownProperties(cls: JSClass): List<LitProperty> = fromStaticProperties(cls) + fromDecorators(cls) + fromCompiledDecorators(cls)

    /**
     * The properties the `custom-elements.json` manifest of [cls]'s package describes. The declaration is the field
     * of the class when it has one, the manifest otherwise.
     */
    private fun fromManifest(cls: JSClass): List<LitProperty> {
        val element = CustomElementsManifests.elementFor(cls) ?: return emptyList()
        val manifestFile by lazy { cls.containingFile?.originalFile?.virtualFile?.let(CustomElementsManifests::packageRootOf) }
        return element.properties.mapNotNull { property ->
            val declaration: PsiElement = cls.findFieldByName(property.name)
                ?: manifestFile?.let { root -> manifestPsi(cls, root) }
                ?: return@mapNotNull null
            LitProperty(
                property.name, property.attribute, property.type, cls, declaration,
                attributeExplicit = property.attribute != null && property.attribute != property.name.lowercase(),
                description = property.description, defaultValue = property.default,
            )
        }
    }

    private fun manifestPsi(cls: JSClass, packageRoot: com.intellij.openapi.vfs.VirtualFile): PsiElement? {
        val manifest = CustomElementsManifests.all(cls.project).firstOrNull { it.packageRoot == packageRoot } ?: return null
        return com.intellij.psi.PsiManager.getInstance(cls.project).findFile(manifest.file)
    }

    /**
     * Decorators as TypeScript and esbuild compile them, after the class:
     * `__decorate([property({ type: String })], MyEl.prototype, "label", void 0)` (`__decorateClass` for esbuild).
     */
    private fun fromCompiledDecorators(cls: JSClass): List<LitProperty> {
        val name = cls.name ?: return emptyList()
        val file = cls.containingFile ?: return emptyList()
        if (!file.text.contains("__decorate")) return emptyList()
        val result = mutableListOf<LitProperty>()
        for (call in PsiTreeUtil.findChildrenOfType(file, JSCallExpression::class.java)) {
            val callee = (call.methodExpression as? JSReferenceExpression)?.referenceName ?: continue
            if (callee != "__decorate" && callee != "__decorateClass") continue
            val arguments = call.arguments
            val target = arguments.getOrNull(1) as? JSReferenceExpression ?: continue
            if (target.referenceName != "prototype" || (target.qualifier as? JSReferenceExpression)?.referenceName != name) continue
            val member = LitEvents.literalString(arguments.getOrNull(2)) ?: continue
            val decorators = (arguments.firstOrNull() as? com.intellij.lang.javascript.psi.JSArrayLiteralExpression)?.expressions.orEmpty()
                .filterIsInstance<JSCallExpression>()
            val names = decorators.map { (it.methodExpression as? JSReferenceExpression)?.referenceName }
            if (names.any { it in STATE_DECORATORS }) continue
            val decorator = decorators.firstOrNull { (it.methodExpression as? JSReferenceExpression)?.referenceName == "property" } ?: continue
            result += property(member, objectLiteral(decorator.arguments.firstOrNull()), null, cls, arguments[2])
        }
        return result.distinctBy { it.name }
    }

    private fun fromStaticProperties(cls: JSClass): List<LitProperty> {
        val objects = mutableListOf<JSObjectLiteralExpression>()
        cls.fields.filter { it.name == PROPERTIES }.mapNotNullTo(objects) { objectLiteral(it.initializer) }
        for (getter in cls.functions.filter { it.name == PROPERTIES && it.isGetProperty }) {
            PsiTreeUtil.findChildrenOfType(getter, JSReturnStatement::class.java)
                .filter { PsiTreeUtil.getParentOfType(it, JSFunction::class.java) == getter }
                .mapNotNullTo(objects) { objectLiteral(it.expression) }
        }
        return objects.flatMap { literal ->
            literal.properties.mapNotNull { entry ->
                val name = entry.name ?: return@mapNotNull null
                val options = objectLiteral(entry.value)
                if (options != null && isTrue(options.findProperty("state")?.value)) return@mapNotNull null
                property(name, options, null, cls, entry)
            }
        }
    }

    private fun fromDecorators(cls: JSClass): List<LitProperty> {
        val members: List<PsiElement> = cls.fields.toList() + cls.functions.filter { it.isGetProperty || it.isSetProperty }
        return members.mapNotNull { member ->
            val name = (member as? com.intellij.psi.PsiNamedElement)?.name ?: return@mapNotNull null
            val decorators = decoratorsOf(member)
            if (decorators.any { decoratorName(it) in STATE_DECORATORS }) return@mapNotNull null
            val decorator = decorators.firstOrNull { decoratorName(it) == "property" } ?: return@mapNotNull null
            val call = PsiTreeUtil.findChildOfType(decorator, JSCallExpression::class.java)
            val options = objectLiteral(call?.arguments?.firstOrNull())
            property(name, options, (member as? JSVariable)?.typeElement?.text, cls, member)
        }.distinctBy { it.name } // a getter and its setter
    }

    /** Decorators of a field or accessor: in its own attribute list or in its statement's. */
    private fun decoratorsOf(member: PsiElement): List<ES6Decorator> {
        val own = PsiTreeUtil.getChildrenOfTypeAsList(member, com.intellij.lang.javascript.psi.ecmal4.JSAttributeList::class.java)
            .flatMap { PsiTreeUtil.getChildrenOfTypeAsList(it, ES6Decorator::class.java) }
        if (own.isNotEmpty() || member is JSFunction) return own
        val statement = member.parent ?: return own
        return PsiTreeUtil.getChildrenOfTypeAsList(statement, com.intellij.lang.javascript.psi.ecmal4.JSAttributeList::class.java)
            .flatMap { PsiTreeUtil.getChildrenOfTypeAsList(it, ES6Decorator::class.java) }
    }

    private fun decoratorName(decorator: ES6Decorator): String? {
        val call = PsiTreeUtil.getChildOfType(decorator, JSCallExpression::class.java)
        val reference = (call?.methodExpression ?: PsiTreeUtil.getChildOfType(decorator, JSReferenceExpression::class.java))
        return (reference as? JSReferenceExpression)?.referenceName
    }

    private fun property(name: String, options: JSObjectLiteralExpression?, typeText: String?, owner: JSClass, declaration: PsiElement): LitProperty {
        val attributeValue = options?.findProperty("attribute")?.value
        val explicit = attributeValue?.let(LitEvents::literalString)
        val attribute = when {
            attributeValue == null -> name.lowercase()
            isFalse(attributeValue) -> null
            else -> explicit ?: name.lowercase()
        }
        val type = options?.findProperty("type")?.value?.text ?: typeText
        return LitProperty(name, attribute, type, owner, declaration, attributeExplicit = explicit != null)
    }

    private fun objectLiteral(expression: PsiElement?): JSObjectLiteralExpression? = when (expression) {
        is JSObjectLiteralExpression -> expression
        is JSParenthesizedExpression -> objectLiteral(expression.innerExpression)
        is TypeScriptAsExpression -> objectLiteral(expression.expression)
        else -> null
    }

    private fun isTrue(expression: PsiElement?) = (expression as? JSLiteralExpression)?.text == "true"

    private fun isFalse(expression: PsiElement?) = (expression as? JSLiteralExpression)?.text == "false"
}
