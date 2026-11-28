package io.github.litscoped

import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Slot and part names, and the model of the Lit Components tool window. */
class SlotsPartsAndComponentsTest : BasePlatformTestCase() {

    private val d = "$"

    override fun setUp() {
        super.setUp()
        myFixture.addFileToProject(
            "card.js",
            """
            /**
             * A card.
             * @slot footer - Shown at the bottom.
             * @csspart frame - The outer box.
             */
            export class CardBase extends LitElement {
              render() { return html`<div part="body title"><slot name="header"></slot><slot></slot></div>`; }
            }
            export class CardEl extends CardBase {
              renderExtra() { return html`<span part="badge" exportparts="icon:badge-icon"><slot name="extra"></slot></span>`; }
            }
            export class DynamicEl extends LitElement {
              render() { return html`<slot name=${d}{this.slotName}></slot>`; }
            }
            export class NoTemplateEl extends LitElement {}
            """.trimIndent(),
        )
    }

    private fun host(markup: String, styles: String = "") {
        myFixture.configureByText(
            "my-el.js",
            """
            import { CardEl, DynamicEl, NoTemplateEl } from './card.js';
            class MyEl extends ScopedElementsMixin(LitElement) {
              static scopedElements = { 'card-el': CardEl, 'dynamic-el': DynamicEl, 'empty-el': NoTemplateEl };
              static styles = css`$styles`;
              render() { return html`$markup`; }
            }
            """.trimIndent(),
        )
    }

    fun testShapeOfAClass() {
        host("")
        val file = myFixture.configureFromTempProjectFile("card.js")
        val card = com.intellij.psi.util.PsiTreeUtil.findChildrenOfType(file, com.intellij.lang.javascript.psi.ecmal4.JSClass::class.java)
            .single { it.name == "CardEl" }
        val shape = ElementShapes.of(card)
        assertEquals(setOf("extra", "header", "footer"), shape.slots)
        assertTrue(shape.hasDefaultSlot)
        assertEquals(setOf("badge", "badge-icon", "body", "title", "frame"), shape.parts)
        assertTrue(shape.complete)
    }

    fun testSlotCompletion() {
        host("<card-el><span slot=\"<caret>\"></span></card-el>")
        val items = myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
        assertTrue(items.toString(), items.containsAll(listOf("header", "footer", "extra")))
    }

    fun testUnknownSlot() {
        myFixture.enableInspections(UnknownSlotInspection())
        host(
            "<card-el><span slot=\"header\"></span><span slot=\"footer\"></span>" +
                "<span slot=\"<weak_warning descr=\"<card-el> has no slot named 'heading' (slots: extra, header, footer): this content is not displayed\">heading</weak_warning>\"></span></card-el>" +
                "<dynamic-el><span slot=\"anything\"></span></dynamic-el>" +
                "<empty-el><span slot=\"anything\"></span></empty-el>" +
                "<unknown-el><span slot=\"anything\"></span></unknown-el>",
        )
        myFixture.checkHighlighting(false, false, true)
    }

    fun testPartCompletion() {
        host("<card-el></card-el>", "card-el::part(<caret>) { color: red; }")
        val items = myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
        assertTrue(items.toString(), items.containsAll(listOf("body", "title", "badge", "badge-icon", "frame")))
    }

    fun testComponentGraph() {
        myFixture.addFileToProject(
            "app.js",
            """
            import { CardEl } from './card.js';
            class PanelEl extends ScopedElementsMixin(LitElement) {
              static scopedElements = { 'card-el': CardEl };
              save() { this.dispatchEvent(new CustomEvent('panel-saved')); }
            }
            class AppEl extends ScopedElementsMixin(LitElement) {
              static scopedElements = { 'panel-el': PanelEl, 'missing-el': Missing };
              render() { return html`<panel-el @panel-saved=${d}{this.x} @click=${d}{this.y}></panel-el>`; }
            }
            """.trimIndent(),
        )
        val components = ComponentGraph.build(project)
        assertEquals(listOf("AppEl", "PanelEl"), components.map { it.name })
        val app = components.first { it.name == "AppEl" }
        assertEquals(listOf("missing-el:null", "panel-el:PanelEl"), app.elements.map { "${it.tagName}:${it.className}" })
        assertEquals(listOf("panel-saved"), app.listens)
        val panel = components.first { it.name == "PanelEl" }
        assertEquals(listOf("panel-saved"), panel.fires)
        assertEquals(panel, ComponentGraph.componentOf(app.elements.first { it.tagName == "panel-el" }, components))
    }
}
