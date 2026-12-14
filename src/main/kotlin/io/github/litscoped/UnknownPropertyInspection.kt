package io.github.litscoped

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.LocalQuickFix
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.lang.javascript.psi.JSCallExpression
import com.intellij.lang.javascript.psi.JSExpression
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.lang.javascript.psi.resolve.JSResolveUtil
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil

/**
 * The members of an element class and its super classes, when all of them can be known: what a `.name=${…}`
 * binding can set, or a `this.name` handler can refer to.
 */
object ElementMembers {
    /** Base classes whose members are the DOM's (see [DOM_PROPERTIES]): the walk stops there. */
    private val BASE_CLASSES = setOf("LitElement", "ReactiveElement", "HTMLElement")

    /** Mixins that add no property an element sets from a template. */
    private val TRANSPARENT_MIXINS = setOf("ScopedElementsMixin")

    /**
     * Member names of [cls] and its super classes (fields, accessors, methods and Lit properties), or null when a
     * super class can't be read: a mixin other than `ScopedElementsMixin`, an unresolved class, or a declaration
     * without implementation nor `custom-elements.json` manifest. A manifest lists inherited members: it ends the walk.
     */
    fun of(cls: JSClass): Set<String>? = CachedValuesManager.getCachedValue(cls) {
        CachedValueProvider.Result.create(compute(cls), PsiModificationTracker.MODIFICATION_COUNT)
    }

    private fun compute(start: JSClass): Set<String>? {
        val names = LinkedHashSet<String>()
        val queue = ArrayDeque(listOf(start))
        val visited = HashSet<JSClass>()
        while (queue.isNotEmpty()) {
            val cls = LibrarySources.implementationOf(queue.removeFirst())
            if (!visited.add(cls) || cls.name in BASE_CLASSES) continue
            if (visited.size > 32) return null
            val manifest = CustomElementsManifests.elementFor(cls)
            if (manifest != null) {
                names += manifest.fields
                manifest.properties.mapTo(names) { it.name }
                continue
            }
            if (LibrarySources.isDeclarationOnly(cls)) return null
            cls.fields.mapNotNullTo(names) { it.name }
            cls.functions.mapNotNullTo(names) { it.name }
            assignedFields(cls, names)
            val extendsList = cls.extendsList ?: continue
            val outermost = PsiTreeUtil.findChildrenOfType(extendsList, JSExpression::class.java).filter { it.parent !is JSExpression }
            for (expression in outermost) {
                if (!superClasses(expression, queue)) return null
            }
        }
        LitProperties.propertiesOf(start).mapTo(names) { it.name }
        return names
    }

    /** Fields JavaScript creates by assignment only: `this.items = []` in the constructor or another method. */
    private fun assignedFields(cls: JSClass, names: MutableSet<String>) {
        for (assignment in PsiTreeUtil.findChildrenOfType(cls, com.intellij.lang.javascript.psi.JSAssignmentExpression::class.java)) {
            val target = assignment.lOperand
            val reference = (target as? com.intellij.lang.javascript.psi.JSDefinitionExpression)?.expression as? JSReferenceExpression
                ?: target as? JSReferenceExpression
                ?: continue
            if (reference.qualifier is com.intellij.lang.javascript.psi.JSThisExpression) reference.referenceName?.let(names::add)
        }
    }

    /** Adds the classes [expression] extends to [queue]; false when one of them can't be known. */
    private fun superClasses(expression: JSExpression, queue: ArrayDeque<JSClass>): Boolean = when (expression) {
        is JSReferenceExpression -> when {
            expression.referenceName in BASE_CLASSES -> true
            else -> (ScopedElements.resolveDeep(expression) as? JSClass)?.let { queue += it; true } ?: false
        }
        is JSCallExpression -> {
            val mixin = (expression.methodExpression as? JSReferenceExpression)?.referenceName
            mixin in TRANSPARENT_MIXINS && expression.arguments.all { superClasses(it, queue) }
        }
        is com.intellij.lang.javascript.psi.JSParenthesizedExpression -> expression.innerExpression?.let { superClasses(it, queue) } ?: false
        else -> false
    }

    /** Properties of `HTMLElement`, `Element` and `Node` a template may set (`.hidden`, `.textContent`…). */
    val DOM_PROPERTIES: Set<String> = """
        accessKey autocapitalize autofocus className classList contentEditable dataset dir draggable enterKeyHint
        hidden id inert innerHTML innerText inputMode lang nonce outerHTML outerText part popover role slot
        spellcheck style tabIndex textContent title translate nodeValue scrollTop scrollLeft writingSuggestions
    """.trim().split(Regex("""\s+""")).toSet()

    /** True for a property every element has: [DOM_PROPERTIES], ARIA reflection (`ariaLabel`), handlers (`onclick`). */
    fun isDomProperty(name: String): Boolean =
        name in DOM_PROPERTIES ||
            (name.startsWith("aria") && name.length > 4 && name[4].isUpperCase()) ||
            (name.startsWith("on") && name.length > 2 && name.all { it.isLowerCase() })

    /** Attributes every element accepts (global attributes, `aria-*`, `data-*`, event handlers). */
    private val GLOBAL_ATTRIBUTES: Set<String> = """
        accesskey autocapitalize autofocus class contenteditable dir draggable enterkeyhint exportparts hidden id
        inert inputmode is itemid itemprop itemref itemscope itemtype lang nonce part popover role slot spellcheck
        style tabindex title translate writingsuggestions
    """.trim().split(Regex("""\s+""")).toSet()

    fun isGlobalAttribute(name: String): Boolean {
        val lower = name.lowercase()
        return lower in GLOBAL_ATTRIBUTES || lower.startsWith("aria-") || lower.startsWith("data-") || lower.startsWith("on")
    }

    /** The candidate closest to [name] (case-insensitive), if close enough to be a typo of it. */
    fun closest(name: String, candidates: Collection<String>): String? {
        val lower = name.lowercase()
        val limit = if (name.length <= 4) 1 else 2
        return candidates.distinct()
            .map { it to distance(lower, it.lowercase()) }
            .filter { (candidate, d) -> d in 1..limit || (d == 0 && candidate != name) }
            .minByOrNull { it.second }?.first
    }

    /** Levenshtein distance, with a swap of two adjacent letters counted once. */
    private fun distance(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            val cost = if (a[i - 1] == b[j - 1]) 0 else 1
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + cost)
            if (i > 1 && j > 1 && a[i - 1] == b[j - 2] && a[i - 2] == b[j - 1]) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
        }
        return d[a.length][b.length]
    }

    /** True when [cls] can be edited: a source of the project, not a package or a declaration file. */
    fun isEditable(cls: JSClass): Boolean {
        val file = cls.containingFile?.virtualFile ?: return false
        if ("/node_modules/" in file.path || file.name.contains(".d.")) return false
        return ProjectFileIndex.getInstance(cls.project).isInContent(file)
    }
}

/**
 * Reports bindings to members an element doesn't have, on elements whose class and super classes are all known
 * (see [ElementMembers]):
 * - `.name=${…}` when the class has no property, field or accessor `name`, and elements don't have one either
 * - `attribute="…"` and `?attribute=${…}` when no property uses that attribute and one has a close name (a typo):
 *   global attributes and attributes read in other ways are common, so others are not reported
 *
 * Quick fixes use the closest name, or add the property to the class.
 */
class UnknownPropertyInspection : LocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element !is JSStringTemplateExpression || !ScopedElements.isLitHtmlTemplate(element)) return
            val classesByTag = HashMap<String, List<JSClass>>()
            for (binding in TemplateAttributes.ofCustomElements(element)) {
                if (binding.isEvent) continue
                val classes = classesByTag.getOrPut(binding.tagName) { ScopedElements.resolveTagClasses(element, binding.tagName) }
                if (classes.isEmpty()) continue
                val members = classes.map { ElementMembers.of(it) ?: return@map null }
                if (members.any { it == null }) continue
                val properties = classes.flatMap(LitProperties::propertiesOf).distinctBy { it.declaration }
                if (binding.isPropertyBinding) checkProperty(element, binding, classes, members.flatMap { it!! }.toSet(), properties)
                else checkAttribute(element, binding, properties)
            }
        }

        private fun checkProperty(
            template: JSStringTemplateExpression,
            binding: TemplateAttribute,
            classes: List<JSClass>,
            members: Set<String>,
            properties: List<LitProperty>,
        ) {
            val name = binding.name
            if (name in members || ElementMembers.isDomProperty(name)) return
            val owners = classes.mapNotNull { it.name }.distinct().joinToString(", ")
            val suggestion = ElementMembers.closest(name, properties.map { it.name } + members)
            val fixes = mutableListOf<LocalQuickFix>()
            if (suggestion != null) {
                fixes += ReplaceInTemplateFix(binding.nameRange, suggestion, LitBundle.message("fix.unknown.use", ".$suggestion"))
            }
            classes.singleOrNull()?.takeIf(ElementMembers::isEditable)?.let { cls ->
                val type = LitTypes.ofExpression(TemplateAttributes.valueExpression(template, binding))
                fixes += AddLitPropertyFix(SmartPointerManager.createPointer(cls), name, type)
            }
            val message = if (suggestion != null) {
                LitBundle.message("inspection.unknown.property.suggestion.message", binding.tagName, name, owners, suggestion)
            } else LitBundle.message("inspection.unknown.property.message", binding.tagName, name, owners)
            holder.registerProblem(template, binding.fullRange, message, *fixes.toTypedArray())
        }

        private fun checkAttribute(template: JSStringTemplateExpression, binding: TemplateAttribute, properties: List<LitProperty>) {
            val name = binding.name
            if (ElementMembers.isGlobalAttribute(name)) return
            if (properties.any { it.isSetBy(binding) || it.name.equals(name, ignoreCase = true) }) return
            val suggestion = ElementMembers.closest(name, properties.mapNotNull { it.attribute }) ?: return
            holder.registerProblem(
                template,
                LitBundle.message("inspection.unknown.attribute.message", binding.tagName, name, suggestion),
                ProblemHighlightType.WEAK_WARNING,
                binding.nameRange,
                ReplaceInTemplateFix(binding.nameRange, suggestion, LitBundle.message("fix.unknown.use", binding.prefix + suggestion)),
            )
        }
    }
}

/** Lit `type` options (`String`, `Number`…) for the values bound to properties. */
object LitTypes {
    /** The Lit type of the value [expression] evaluates to, or null when it can't be told. */
    fun ofExpression(expression: JSExpression?): String? {
        val type = expression?.let { JSResolveUtil.getExpressionJSType(it)?.typeText }?.trim() ?: return null
        return when {
            type == "string" || type.startsWith("\"") || type.startsWith("'") -> "String"
            type == "number" || type.firstOrNull()?.isDigit() == true -> "Number"
            type == "boolean" || type == "true" || type == "false" -> "Boolean"
            type.endsWith("[]") || type.startsWith("Array<") -> "Array"
            type == "any" || type == "unknown" || type == "*" || type.isEmpty() -> null
            else -> "Object"
        }
    }

    /** The TypeScript type of a Lit type. */
    fun typeScriptType(litType: String?): String = when (litType) {
        "String" -> "string"
        "Number" -> "number"
        "Boolean" -> "boolean"
        "Array" -> "unknown[]"
        "Object" -> "object"
        else -> "unknown"
    }
}
