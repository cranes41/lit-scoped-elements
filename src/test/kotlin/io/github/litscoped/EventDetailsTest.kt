package io.github.litscoped

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.platform.backend.documentation.DocumentationData
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Hover on `@event` bindings and completion of `event.detail`. */
class EventDetailsTest : BasePlatformTestCase() {

    private val d = "$"

    override fun setUp() {
        super.setUp()
        myFixture.addFileToProject(
            "emitters.ts",
            """
            export class PickerEl extends LitElement {
              pick() {
                this.dispatchEvent(new CustomEvent('item-picked', { detail: { itemId: 1, pickedLabel: 'x' }, bubbles: true, composed: true }));
              }
            }
            export class TypedEl extends LitElement {
              go() { this.dispatchEvent(new CustomEvent<{ when: Date }>('typed-event')); }
            }
            """.trimIndent(),
        )
    }

    private fun documentation(markup: String, marker: String): String? {
        myFixture.configureByText(
            "listener.ts",
            """
            import { PickerEl, TypedEl } from './emitters';
            class L extends ScopedElementsMixin(LitElement) {
              static scopedElements = { 'picker-el': PickerEl, 'typed-el': TypedEl };
              render() { return html`$markup`; }
            }
            """.trimIndent(),
        )
        val host = InjectedLanguageManager.getInstance(project).getTopLevelFile(myFixture.file)
        val offset = host.text.indexOf(marker) + 2
        val target = EventDocumentationTargetProvider().documentationTargets(host, offset).singleOrNull() ?: return null
        return (target.computeDocumentation() as DocumentationData).html
    }

    fun testHoverShowsFiringClassTypeDetailAndOptions() {
        val html = documentation("<picker-el @item-picked=$d{h}></picker-el>", "@item-picked")!!
        assertTrue(html, html.contains("<b>PickerEl — emitters.ts</b>"))
        assertTrue(html, html.contains("CustomEvent&lt;"))
        assertTrue(html, html.contains("pickedLabel"))
        assertTrue(html, html.contains("bubbles, composed"))
    }

    fun testHoverShowsAWrittenTypeArgument() {
        val html = documentation("<typed-el @typed-event=$d{h}></typed-el>", "@typed-event")!!
        assertTrue(html, html.contains("CustomEvent&lt;{ when: Date }&gt;"))
        assertTrue(html, html.contains("doesn&#39;t bubble"))
    }

    fun testNoHoverForAnEventFiredNowhere() {
        assertNull(documentation("<picker-el @nothing=$d{h}></picker-el>", "@nothing"))
    }

    private fun detailCompletions(source: String): List<String> {
        myFixture.configureByText("listener.ts", source)
        // Only this plugin's items: on an untyped parameter the IDE also offers every property name of the project.
        return myFixture.completeBasic().orEmpty()
            .filter { com.intellij.codeInsight.lookup.LookupElementPresentation.renderElement(it).tailText.orEmpty().contains("detail of") }
            .map { it.lookupString }
    }

    fun testDetailKeysInAnInlineHandler() {
        val items = detailCompletions(
            """
            class L extends LitElement {
              render() { return html`<picker-el @item-picked=$d{(e) => e.detail.<caret>}></picker-el>`; }
            }
            """.trimIndent(),
        )
        assertTrue(items.toString(), items.containsAll(listOf("itemId", "pickedLabel")))
    }

    fun testDetailKeysInABoundMethod() {
        val items = detailCompletions(
            """
            class L extends LitElement {
              render() { return html`<picker-el @item-picked=$d{this.onPick}></picker-el>`; }
              onPick(event) { return event.detail.<caret> }
            }
            """.trimIndent(),
        )
        assertTrue(items.toString(), items.containsAll(listOf("itemId", "pickedLabel")))
    }

    fun testNoDetailKeysOutsideAHandler() {
        val items = detailCompletions(
            """
            class L extends LitElement {
              other(event) { return event.detail.<caret> }
            }
            """.trimIndent(),
        )
        assertFalse(items.toString(), items.contains("pickedLabel"))
    }
}
