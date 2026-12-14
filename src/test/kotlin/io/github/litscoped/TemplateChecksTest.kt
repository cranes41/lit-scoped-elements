package io.github.litscoped

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Unknown properties, missing event handlers and events stopped by a shadow root, with their quick fixes. */
class TemplateChecksTest : BasePlatformTestCase() {

    private val d = "$"

    private fun hostText(): String = InjectedLanguageManager.getInstance(project).getTopLevelFile(myFixture.file).text

    private fun fileText(path: String): String = psiManager.findFile(myFixture.findFileInTempDir(path))!!.text

    // ------------------------------------------------------------ unknown properties

    private fun addCard(body: String = "") {
        myFixture.addFileToProject(
            "card.js",
            """
            export class UserCard extends LitElement {
              static properties = {
                userName: { type: String },
                maxCount: { type: Number, attribute: 'max-count' },
                open: { type: Boolean },
              };
              plainField = 1;
              set avatar(value) {}
              constructor() { super(); this.assigned = []; }
              $body
            }
            """.trimIndent(),
        )
    }

    private fun cardTemplate(markup: String, element: String = "UserCard", from: String = "./card.js") {
        myFixture.configureByText(
            "my-el.js",
            """
            import { $element } from '$from';
            class MyEl extends ScopedElementsMixin(LitElement) {
              static scopedElements = { 'user-card': $element };
              render() { return html`$markup`; }
            }
            """.trimIndent(),
        )
    }

    fun testUnknownProperties() {
        addCard()
        myFixture.enableInspections(UnknownPropertyInspection())
        cardTemplate(
            "<user-card .userName=$d{a} .plainField=$d{b} .avatar=$d{c} .assigned=$d{c} .hidden=$d{e} .textContent=$d{f} .ariaLabel=$d{g} " +
                "<warning descr=\"<user-card> has no property 'userNmae' (UserCard): did you mean 'userName'?\">.userNmae</warning>=$d{h} " +
                "<warning descr=\"<user-card> has no property 'somethingElse' (UserCard)\">.somethingElse</warning>=$d{i} " +
                "username=\"x\" max-count=\"2\" ?open=$d{j} id=\"k\" class=\"l\" aria-label=\"m\" data-x=\"n\" unrelated=\"o\" " +
                "<weak_warning descr=\"<user-card> has no attribute 'usrname': did you mean 'username'?\">usrname</weak_warning>=\"p\" " +
                "?<weak_warning descr=\"<user-card> has no attribute 'opne': did you mean 'open'?\">opne</weak_warning>=$d{q}></user-card>" +
                "<other-el .whatever=$d{r}></other-el>",
        )
        myFixture.checkHighlighting(true, false, true)
    }

    fun testUnknownMixinIsNotChecked() {
        myFixture.addFileToProject(
            "card.js",
            """
            export class UserCard extends FormMixin(LitElement) {
              static properties = { userName: { type: String } };
            }
            """.trimIndent(),
        )
        myFixture.enableInspections(UnknownPropertyInspection())
        cardTemplate("<user-card .value=$d{a} .userNmae=$d{b}></user-card>")
        myFixture.checkHighlighting(true, false, true)
    }

    fun testUseTheClosestName() {
        addCard()
        myFixture.enableInspections(UnknownPropertyInspection())
        cardTemplate("<user-card .userN<caret>mae=$d{'x'}></user-card>")
        myFixture.launchAction(myFixture.findSingleIntention("Use '.userName'"))
        assertTrue(hostText(), hostText().contains("<user-card .userName=$d{'x'}>"))
    }

    fun testAddPropertyToStaticProperties() {
        addCard()
        myFixture.enableInspections(UnknownPropertyInspection())
        cardTemplate("<user-card .sel<caret>ected=$d{true}></user-card>")
        myFixture.launchAction(myFixture.findSingleIntention("Add property 'selected' to UserCard"))
        val card = fileText("card.js")
        assertTrue(card, Regex("""open: \{type: Boolean},\s+selected: \{type: Boolean}""").containsMatchIn(card))
    }

    fun testAddPropertyWithDecorators() {
        myFixture.addFileToProject(
            "card.ts",
            """
            export class UserCard extends LitElement {
              @property({ type: String }) userName = '';
            }
            """.trimIndent(),
        )
        myFixture.enableInspections(UnknownPropertyInspection())
        cardTemplate("<user-card .cou<caret>nt=$d{3}></user-card>", from = "./card.ts")
        myFixture.launchAction(myFixture.findSingleIntention("Add property 'count' to UserCard"))
        val card = fileText("card.ts")
        assertTrue(card, Regex("""@property\(\{type: Number}\) count\?: number;""").containsMatchIn(card))
    }

    fun testAddStaticProperties() {
        myFixture.addFileToProject("card.js", "export class UserCard extends LitElement {\n  render() {}\n}")
        myFixture.enableInspections(UnknownPropertyInspection())
        cardTemplate("<user-card .lab<caret>el=$d{'x'}></user-card>")
        myFixture.launchAction(myFixture.findSingleIntention("Add property 'label' to UserCard"))
        val card = fileText("card.js")
        assertTrue(card, Regex("""class UserCard extends LitElement \{\s+static properties = \{label: \{type: String}};\s+render\(\)""").containsMatchIn(card))
    }

    // ------------------------------------------------------------ event handlers

    private fun addPicker() {
        myFixture.addFileToProject(
            "picker.js",
            """
            export class ItemPicker extends LitElement {
              pick() { this.dispatchEvent(new CustomEvent('item-picked', { detail: { id: 1 }, bubbles: true, composed: true })); }
            }
            """.trimIndent(),
        )
    }

    fun testMissingHandler() {
        addPicker()
        myFixture.enableInspections(MissingEventHandlerInspection())
        myFixture.configureByText(
            "my-el.js",
            """
            import { ItemPicker } from './picker.js';
            class Base extends LitElement { inherited() {} }
            class MyEl extends ScopedElementsMixin(Base) {
              static scopedElements = { 'item-picker': ItemPicker };
              field = () => {};
              existing() {}
              render() {
                return html`<item-picker @item-picked=$d{this.existing} @a=$d{this.field} @b=$d{this.inherited}
                  @c=$d{(e) => this.whatever(e)} @d=$d{this.<warning descr="Method 'onPicked' doesn't exist in MyEl (handler of 'd')">onPicked</warning>}></item-picker>`;
              }
            }
            class Mixed extends OtherMixin(LitElement) {
              render() { return html`<div @click=$d{this.fromMixin}></div>`; }
            }
            """.trimIndent(),
        )
        myFixture.checkHighlighting(true, false, false)
    }

    fun testCreateHandlerInJavaScript() {
        addPicker()
        myFixture.enableInspections(MissingEventHandlerInspection())
        myFixture.configureByText(
            "my-el.js",
            """
            class MyEl extends LitElement {
              render() { return html`<item-picker @item-picked=$d{this.onPi<caret>cked}></item-picker>`; }
            }
            """.trimIndent(),
        )
        myFixture.launchAction(myFixture.findSingleIntention("Create method 'onPicked'"))
        val text = hostText()
        assertTrue(text, Regex("""/\*\*\s+\* @param \{CustomEvent<\{ ?id: number ?}>} event\s+\*/\s+onPicked\(event\) \{\s*}\s+render\(\)""").containsMatchIn(text))
    }

    fun testCreateHandlerInTypeScript() {
        myFixture.enableInspections(MissingEventHandlerInspection())
        myFixture.configureByText(
            "my-el.ts",
            """
            class MyEl extends LitElement {
              render() { return html`<button @click=$d{this.onCl<caret>ick}></button>`; }
            }
            """.trimIndent(),
        )
        myFixture.launchAction(myFixture.findSingleIntention("Create method 'onClick'"))
        val text = hostText()
        assertTrue(text, Regex("""onClick\(event: MouseEvent\) \{\s*}\s+render\(\)""").containsMatchIn(text))
    }

    // ------------------------------------------------------------ composed

    private fun addList(options: String) {
        myFixture.addFileToProject(
            "list.js",
            """
            export class ItemRow extends LitElement {
              pick() { this.dispatchEvent(new CustomEvent('row-picked', $options)); }
            }
            export class ItemList extends ScopedElementsMixin(LitElement) {
              static scopedElements = { 'item-row': ItemRow };
              render() { return html`<item-row></item-row>`; }
            }
            """.trimIndent(),
        )
    }

    private fun listTemplate(markup: String) {
        myFixture.configureByText(
            "my-el.js",
            """
            import { ItemList, ItemRow } from './list.js';
            class MyEl extends ScopedElementsMixin(LitElement) {
              static scopedElements = { 'item-list': ItemList, 'item-row': ItemRow };
              render() { return html`$markup`; }
            }
            """.trimIndent(),
        )
    }

    fun testNonComposedEvent() {
        addList("{ bubbles: true }")
        myFixture.enableInspections(NonComposedEventInspection(), NonBubblingEventInspection())
        listTemplate(
            "<item-list <weak_warning descr=\"'row-picked' is fired without composed: true, and <item-list> doesn't fire it itself nor contain an element that could: the event stops at the shadow root and this listener never hears it\">@row-picked</weak_warning>=$d{this.h}></item-list>" +
                "<item-list @row-picked=$d{this.h}><item-row></item-row></item-list>" +
                "<item-list @row-picked=$d{this.h}>$d{this.rows}</item-list>" +
                "<item-row @row-picked=$d{this.h}></item-row>" +
                "<div @row-picked=$d{this.h}></div>",
        )
        myFixture.checkHighlighting(false, false, true)
    }

    fun testComposedOrNonBubblingIsNotReported() {
        addList("{ bubbles: true, composed: true }")
        myFixture.enableInspections(NonComposedEventInspection())
        listTemplate("<item-list @row-picked=$d{this.h}></item-list>")
        myFixture.checkHighlighting(false, false, true)
    }

    fun testAddComposed() {
        addList("{ bubbles: true }")
        myFixture.enableInspections(NonComposedEventInspection())
        listTemplate("<item-list @row-pi<caret>cked=$d{this.h}></item-list>")
        myFixture.launchAction(myFixture.findSingleIntention("Add 'composed: true' to the event"))
        val list = fileText("list.js")
        assertTrue(list, Regex("""new CustomEvent\('row-picked', \{\s*bubbles: true,\s*composed: true\s*}\)""").containsMatchIn(list))
    }

    // ------------------------------------------------------------ API card

    fun testApiCardOfAProjectElement() {
        myFixture.addFileToProject(
            "card.js",
            """
            /**
             * Shows a user.
             * @cssprop --card-gap - space between items
             */
            export class UserCard extends LitElement {
              static properties = { userName: { type: String }, maxCount: { type: Number, attribute: 'max-count' } };
              select() { this.dispatchEvent(new CustomEvent('card-selected')); }
              render() { return html`<div part="body"><slot></slot><slot name="actions"></slot></div>`; }
            }
            """.trimIndent(),
        )
        cardTemplate("<user-card></user-card>")
        val host = InjectedLanguageManager.getInstance(project).getTopLevelFile(myFixture.file)
        val target = ScopedTagDocumentationTargetProvider().documentationTargets(host, host.text.indexOf("<user-card") + 2).single()
        val html = (target.computeDocumentation() as com.intellij.platform.backend.documentation.DocumentationData).html
        assertTrue(html, html.contains("Shows a user."))
        assertTrue(html, html.contains("<code>userName</code>: String"))
        assertTrue(html, html.contains("<code>maxCount</code>: Number <i>(max-count)</i>"))
        assertTrue(html, html.contains("<code>@card-selected</code>"))
        assertTrue(html, html.contains("(default), <code>actions</code>"))
        assertTrue(html, html.contains("<code>body</code>"))
        assertTrue(html, html.contains("<code>--card-gap</code>"))
    }
}
