package io.github.litscoped

import com.intellij.codeInspection.LocalInspectionTool
import com.intellij.codeInspection.ProblemHighlightType
import com.intellij.codeInspection.ProblemsHolder
import com.intellij.codeInspection.options.OptPane
import com.intellij.codeInspection.options.OptPane.pane
import com.intellij.codeInspection.options.OptPane.stringList
import com.intellij.lang.javascript.psi.JSLiteralExpression
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.DialectDetector
import com.intellij.lang.javascript.psi.JSReferenceExpression
import com.intellij.lang.javascript.psi.JSThisExpression
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiElementVisitor
import com.intellij.psi.util.PsiTreeUtil

/** Event names of the DOM platform: listening to them never needs a dispatch in the project. */
internal object NativeEvents {
    val NAMES: Set<String> = """
        abort afterprint animationcancel animationend animationiteration animationstart auxclick beforeinput
        beforematch beforeprint beforetoggle beforeunload blur cancel canplay canplaythrough change click close
        compositionend compositionstart compositionupdate contentvisibilityautostatechange contextlost
        contextmenu contextrestored copy cuechange cut dblclick DOMContentLoaded drag dragend dragenter dragleave
        dragover dragstart drop durationchange emptied ended error focus focusin focusout formdata
        fullscreenchange fullscreenerror gotpointercapture hashchange input invalid keydown keypress keyup load
        loadeddata loadedmetadata loadstart lostpointercapture message messageerror mousedown mouseenter
        mouseleave mousemove mouseout mouseover mouseup offline online pagehide pagereveal pageshow pageswap
        paste pause play playing pointercancel pointerdown pointerenter pointerleave pointermove pointerout
        pointerover pointerrawupdate pointerup popstate progress ratechange readystatechange reset resize scroll
        scrollend search securitypolicyviolation seeked seeking select selectionchange selectstart slotchange
        stalled storage submit suspend timeupdate toggle touchcancel touchend touchmove touchstart
        transitioncancel transitionend transitionrun transitionstart unload visibilitychange volumechange
        waiting wheel
    """.trim().split(Regex("""\s+""")).toSet()

    fun isNative(name: String) = name in NAMES

    /** The DOM interface of the native event [name] (`MouseEvent` for `click`), `Event` when it has no specific one. */
    fun typeOf(name: String): String = when {
        name in setOf("click", "dblclick", "auxclick", "contextmenu") || name.startsWith("mouse") -> "MouseEvent"
        name.startsWith("pointer") || name.endsWith("pointercapture") -> "PointerEvent"
        name.startsWith("key") -> "KeyboardEvent"
        name in setOf("focus", "blur", "focusin", "focusout") -> "FocusEvent"
        name in setOf("input", "beforeinput") -> "InputEvent"
        name.startsWith("drag") || name == "drop" -> "DragEvent"
        name.startsWith("touch") -> "TouchEvent"
        name.startsWith("composition") -> "CompositionEvent"
        name.startsWith("animation") -> "AnimationEvent"
        name.startsWith("transition") -> "TransitionEvent"
        name == "wheel" -> "WheelEvent"
        name == "submit" -> "SubmitEvent"
        name in setOf("copy", "cut", "paste") -> "ClipboardEvent"
        name == "toggle" || name == "beforetoggle" -> "ToggleEvent"
        else -> "Event"
    }
}

/**
 * Reports `@my-event=${this.onSelect}` when the class rendering the template has no member `onSelect` (in its
 * super classes neither), when all of them can be read (see [ElementMembers]). The quick fix creates the method,
 * with the type of the event. TypeScript reports the missing member itself: there, only the quick fix is offered.
 */
class MissingEventHandlerInspection : LocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            if (element !is JSStringTemplateExpression || !ScopedElements.isLitHtmlTemplate(element)) return
            val cls = PsiTreeUtil.getParentOfType(element, JSClass::class.java) ?: return
            var members: Set<String>? = null
            for (argument in element.arguments) {
                val reference = argument as? JSReferenceExpression ?: continue
                if (reference.qualifier !is JSThisExpression) continue
                val name = reference.referenceName ?: continue
                val eventName = EventDetails.bindingOf(element, argument) ?: continue
                if (members == null) members = ElementMembers.of(cls) ?: return
                if (name in members) continue
                val typeScript = DialectDetector.isTypeScript(element)
                if (typeScript && !isOnTheFly) continue
                holder.registerProblem(
                    reference.referenceNameElement ?: reference,
                    LitBundle.message("inspection.handler.missing.message", name, cls.name ?: "?", eventName),
                    if (typeScript) ProblemHighlightType.INFORMATION else ProblemHighlightType.GENERIC_ERROR_OR_WARNING,
                    CreateEventHandlerFix(name, eventName),
                )
            }
        }
    }
}

/**
 * Reports `@my-event` bindings in Lit templates when nothing in the project fires `my-event` (often a typo).
 * DOM events are never reported.
 */
class UnknownEventInspection : LocalInspectionTool() {

    /** Regular expressions for event names fired outside the project (e.g. by a library). */
    @JvmField
    var ignoredEvents: MutableList<String> = mutableListOf()

    override fun getOptionsPane(): OptPane = pane(
        stringList("ignoredEvents", LitBundle.message("inspection.unknown.event.option.ignored")),
    )

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor {
        val ignored = ignoredEvents.mapNotNull { runCatching { Regex(it) }.getOrNull() }
        return object : PsiElementVisitor() {
            override fun visitElement(element: PsiElement) {
                if (element !is JSStringTemplateExpression || !ScopedElements.isLitHtmlTemplate(element)) return
                for (binding in LitEvents.findEventBindings(element)) {
                    val name = binding.eventName
                    if (NativeEvents.isNative(name) || ignored.any { it.matches(name) }) continue
                    if (LitEvents.findDispatches(element.project, name).isNotEmpty()) continue
                    holder.registerProblem(
                        element,
                        LitBundle.message("inspection.unknown.event.message", name),
                        ProblemHighlightType.WEAK_WARNING,
                        binding.range,
                    )
                }
            }
        }
    }
}

/**
 * Reports events fired with `new CustomEvent('x')` (or another dispatch form) that nothing in the project listens
 * to. Off by default: components often fire events for consumers outside the project.
 */
class UnheardEventInspection : LocalInspectionTool() {

    override fun buildVisitor(holder: ProblemsHolder, isOnTheFly: Boolean): PsiElementVisitor = object : PsiElementVisitor() {
        override fun visitElement(element: PsiElement) {
            val literal = element as? JSLiteralExpression ?: return
            val name = LitEvents.dispatchedEventName(literal) ?: return
            if (LitEvents.findListeners(element.project, name).isNotEmpty()) return
            holder.registerProblem(literal, LitBundle.message("inspection.unheard.event.message", name), ProblemHighlightType.WEAK_WARNING)
        }
    }
}
