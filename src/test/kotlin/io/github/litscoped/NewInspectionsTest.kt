package io.github.litscoped

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Property bindings, scopedElements declarations and non-bubbling events. */
class NewInspectionsTest : BasePlatformTestCase() {

    private val d = "$"

    private fun hostText(): String = InjectedLanguageManager.getInstance(project).getTopLevelFile(myFixture.file).text

    // ------------------------------------------------------------ property bindings

    private fun addElements() {
        myFixture.addFileToProject(
            "elements.js",
            """
            export class ChildEl extends LitElement {
              static properties = {
                open: { type: Boolean },
                size: { type: String },
                items: { type: Array, attribute: false },
                maxCount: { type: Number, attribute: 'max-count' },
                untyped: {},
              };
            }
            """.trimIndent(),
        )
    }

    private fun bindingTemplate(markup: String) {
        myFixture.configureByText(
            "my-el.js",
            """
            import { ChildEl } from './elements.js';
            class MyEl extends ScopedElementsMixin(LitElement) {
              static scopedElements = { 'child-el': ChildEl };
              render() { return html`$markup`; }
            }
            """.trimIndent(),
        )
    }

    fun testBindingProblems() {
        addElements()
        myFixture.enableInspections(PropertyBindingInspection())
        bindingTemplate(
            "<child-el ?open=$d{a} .size=$d{b} size=\"c\" ?untyped=$d{x} id=\"i\" class=\"k\" " +
                "<warning descr=\"'size' of ChildEl has type String, not Boolean: ?size only adds or removes the attribute\">?size</warning>=$d{d} " +
                "<warning descr=\"Property 'items' of ChildEl is declared with attribute: false: no attribute sets it\">items</warning>=$d{e} " +
                "<warning descr=\"'maxcount' doesn't set 'maxCount' of ChildEl, whose attribute is 'max-count'\">maxcount</warning>=\"3\"></child-el>" +
                "<other-el ?size=$d{f}></other-el>",
        )
        myFixture.checkHighlighting(true, false, true)
    }

    fun testUseThePropertyBinding() {
        addElements()
        myFixture.enableInspections(PropertyBindingInspection())
        bindingTemplate("<child-el it<caret>ems=$d{e}></child-el>")
        myFixture.launchAction(myFixture.findSingleIntention("Use the property binding .items="))
        assertTrue(hostText(), hostText().contains("<child-el .items=$d{e}></child-el>"))
    }

    fun testUseTheAttributeBinding() {
        addElements()
        myFixture.enableInspections(PropertyBindingInspection())
        bindingTemplate("<child-el ?si<caret>ze=$d{e}></child-el>")
        myFixture.launchAction(myFixture.findSingleIntention("Use the attribute binding size="))
        assertTrue(hostText(), hostText().contains("<child-el size=$d{e}></child-el>"))
    }

    fun testUseTheDeclaredAttribute() {
        addElements()
        myFixture.enableInspections(PropertyBindingInspection())
        bindingTemplate("<child-el max<caret>count=\"3\"></child-el>")
        myFixture.launchAction(myFixture.findSingleIntention("Use 'max-count'"))
        assertTrue(hostText(), hostText().contains("<child-el max-count=\"3\"></child-el>"))
    }

    // ---------------------------------------------------- scopedElements declarations

    fun testDeclarationProblems() {
        myFixture.addFileToProject("plain.js", "export class Plain {}\nexport class Child extends Plain {}\nexport class Mixed extends SomeMixin(Plain) {}")
        myFixture.addFileToProject("el.js", "export class XEl extends HTMLElement {}")
        myFixture.enableInspections(ScopedElementsDeclarationInspection())
        myFixture.configureByText(
            "decl.js",
            """
            import { Plain, Child, Mixed } from './plain.js';
            import { XEl } from './el.js';
            class A extends ScopedElementsMixin(LitElement) {
              static scopedElements = {
                <warning descr="'x-el' is registered again later in this object: this entry is ignored">'x-el'</warning>: XEl,
                'x-el': XEl,
                'y-el': <warning descr="'YEl' is not a custom element class: <y-el> can't be registered with it">'YEl'</warning>,
                'p-el': <warning descr="Plain is not a custom element class: <p-el> can't be registered with it">Plain</warning>,
                'c-el': <warning descr="Child is not a custom element class: <c-el> can't be registered with it">Child</warning>,
                'm-el': Mixed,
                'u-el': Unknown,
              };
            }
            class B extends ScopedElementsMixin(LitElement) {
              <warning descr="scopedElements must be static: an instance member is ignored">scopedElements</warning> = {};
            }
            class C extends LitElement {
              static <warning descr="ScopedElementsMixin is not applied to C: its scopedElements are ignored">scopedElements</warning> = {};
            }
            const Scoped = ScopedElementsMixin(LitElement);
            class D extends Scoped { static scopedElements = {}; }
            class E extends OtherMixin(LitElement) { static scopedElements = {}; }
            class F extends A { static get scopedElements() { return {}; } }
            """.trimIndent(),
        )
        myFixture.checkHighlighting(true, false, true)
    }

    // ------------------------------------------------------------ non-bubbling events

    private fun addEmitters() {
        myFixture.addFileToProject(
            "emitters.ts",
            """
            export class FlatEl extends LitElement {
              a() { this.dispatchEvent(new CustomEvent('flat', { detail: { id: 1, label: 'x' } })); }
            }
            export class BubblyEl extends LitElement {
              a() { this.dispatchEvent(new CustomEvent('bubbly', { bubbles: true, composed: true })); }
            }
            export class HelperEl extends LitElement {
              a() { this.fire('helped'); }
            }
            export class NoOptionsEl extends LitElement {
              a() { this.dispatchEvent(new Event('bare')); }
            }
            """.trimIndent(),
        )
    }

    private fun listener(markup: String) {
        myFixture.configureByText(
            "listener.js",
            """
            import { FlatEl, BubblyEl } from './emitters';
            class L extends ScopedElementsMixin(LitElement) {
              static scopedElements = { 'flat-el': FlatEl, 'bubbly-el': BubblyEl };
              render() { return html`$markup`; }
            }
            """.trimIndent(),
        )
    }

    fun testNonBubblingEvents() {
        addEmitters()
        myFixture.enableInspections(NonBubblingEventInspection())
        listener(
            "<flat-el @flat=$d{h}></flat-el>" +
                "<div <weak_warning descr=\"'flat' is fired without bubbles: true and <div> doesn't fire it itself, so this listener never hears it\">@flat</weak_warning>=$d{h}>" +
                "<flat-el></flat-el></div>" +
                "<bubbly-el <weak_warning descr=\"'flat' is fired without bubbles: true and <bubbly-el> doesn't fire it itself, so this listener never hears it\">@flat</weak_warning>=$d{h}></bubbly-el>" +
                "<div @bubbly=$d{h} @helped=$d{h} @click=$d{h}></div>" +
                "<unknown-el @flat=$d{h}></unknown-el>",
        )
        myFixture.checkHighlighting(false, false, true)
    }

    fun testAddBubblesToOptions() {
        addEmitters()
        myFixture.enableInspections(NonBubblingEventInspection())
        listener("<div @fl<caret>at=$d{h}></div>")
        myFixture.launchAction(myFixture.findSingleIntention("Add 'bubbles: true' to the event"))
        val emitters = psiManager.findFile(myFixture.findFileInTempDir("emitters.ts"))!!.text
        // Spaces inside the braces follow the code style.
        assertTrue(emitters, Regex("""new CustomEvent\('flat', \{ detail: \{ id: 1, label: 'x' },\s*bubbles: true\s*}\)""").containsMatchIn(emitters))
    }

    fun testAddBubblesWithoutOptions() {
        addEmitters()
        myFixture.enableInspections(NonBubblingEventInspection())
        listener("<div @ba<caret>re=$d{h}></div>")
        myFixture.launchAction(myFixture.findSingleIntention("Add 'bubbles: true' to the event"))
        val emitters = psiManager.findFile(myFixture.findFileInTempDir("emitters.ts"))!!.text
        assertTrue(emitters, Regex("""new Event\('bare', \{\s*bubbles: true\s*}\)""").containsMatchIn(emitters))
    }
}
