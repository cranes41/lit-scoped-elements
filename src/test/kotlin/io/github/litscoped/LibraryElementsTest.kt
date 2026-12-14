package io.github.litscoped

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.platform.backend.documentation.DocumentationData
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Elements of packages in node_modules: compiled JavaScript next to TypeScript declarations (imports resolve to the
 * declarations), decorators compiled to `__decorate` calls, and custom-elements.json manifests.
 */
class LibraryElementsTest : BasePlatformTestCase() {

    private val d = "$"

    override fun setUp() {
        super.setUp()
        myFixture.addFileToProject("package.json", """{ "name": "app", "dependencies": { "ui-lib": "1.0.0", "ui-kit": "1.0.0" } }""")
    }

    /** A package whose button is compiled from TypeScript: `.js` with `__decorate` calls, `.d.ts` next to it. */
    private fun compiledPackage() {
        myFixture.addFileToProject(
            "node_modules/ui-lib/package.json",
            """{ "name": "ui-lib", "type": "module", "main": "index.js", "types": "index.d.ts" }""",
        )
        myFixture.addFileToProject("node_modules/ui-lib/index.js", "export * from './button.js';")
        myFixture.addFileToProject("node_modules/ui-lib/index.d.ts", "export * from './button.js';")
        myFixture.addFileToProject(
            "node_modules/ui-lib/button.js",
            """
            var __decorate = function () {};
            import { LitElement, html } from 'lit';
            import { property, state } from 'lit/decorators.js';
            /** A button. @fires lib-press - when pressed */
            export class LibButton extends LitElement {
              render() { return html`<button part="control"><slot name="icon"></slot><slot></slot></button>`; }
            }
            __decorate([property({ type: String })], LibButton.prototype, "label", void 0);
            __decorate([property({ type: Boolean, reflect: true })], LibButton.prototype, "disabled", void 0);
            __decorate([state()], LibButton.prototype, "pressed", void 0);
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "node_modules/ui-lib/button.d.ts",
            """
            import { LitElement } from 'lit';
            export declare class LibButton extends LitElement {
                label: string;
                disabled: boolean;
                private pressed;
                render(): unknown;
            }
            """.trimIndent(),
        )
    }

    /** A package publishing only declarations and a custom-elements.json manifest, which defines `kit-card` globally. */
    private fun manifestPackage() {
        myFixture.addFileToProject(
            "node_modules/ui-kit/package.json",
            """{ "name": "ui-kit", "type": "module", "types": "card.d.ts", "customElements": "custom-elements.json" }""",
        )
        myFixture.addFileToProject(
            "node_modules/ui-kit/card.d.ts",
            """
            export declare class KitCard extends HTMLElement {
                heading: string;
                elevated: boolean;
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "node_modules/ui-kit/custom-elements.json",
            """
            {
              "schemaVersion": "1.0.0",
              "modules": [{
                "kind": "javascript-module",
                "path": "src/card.ts",
                "declarations": [{
                  "kind": "class", "name": "KitCard", "customElement": true, "tagName": "kit-card",
                  "description": "A card with a heading.",
                  "members": [
                    { "kind": "field", "name": "heading", "type": { "text": "string" }, "description": "The title.", "attribute": "heading" },
                    { "kind": "field", "name": "elevated", "type": { "text": "boolean" }, "default": "false" },
                    { "kind": "field", "name": "_internal", "privacy": "private" },
                    { "kind": "method", "name": "toggle" }
                  ],
                  "attributes": [{ "name": "is-elevated", "fieldName": "elevated" }],
                  "events": [{ "name": "kit-open", "type": { "text": "CustomEvent<{ id: string }>" } }],
                  "slots": [{ "name": "" }, { "name": "footer" }],
                  "cssParts": [{ "name": "header" }],
                  "cssProperties": [{ "name": "--kit-card-padding" }]
                }],
                "exports": [
                  { "kind": "js", "name": "KitCard", "declaration": { "name": "KitCard", "module": "src/card.ts" } },
                  { "kind": "custom-element-definition", "name": "kit-card", "declaration": { "name": "KitCard", "module": "src/card.ts" } }
                ]
              }]
            }
            """.trimIndent(),
        )
    }

    private fun template(markup: String, imports: String = "import { LibButton } from 'ui-lib';", scoped: String = "'lib-button': LibButton") {
        myFixture.configureByText(
            "my-el.js",
            """
            $imports
            class MyEl extends ScopedElementsMixin(LitElement) {
              static scopedElements = { $scoped };
              render() { return html`$markup`; }
            }
            """.trimIndent(),
        )
    }

    private fun classesOf(tag: String): List<JSClass> {
        val template = PsiTreeUtil.findChildrenOfType(myFixture.file, JSStringTemplateExpression::class.java).first(ScopedElements::isLitHtmlTemplate)
        return ScopedElements.resolveTagClasses(template, tag)
    }

    fun testDeclarationsAreReadInTheCompiledCode() {
        compiledPackage()
        template("<lib-button></lib-button>")
        val cls = classesOf("lib-button").single()
        assertEquals("button.d.ts", cls.containingFile.name)
        assertEquals(listOf("label", "disabled"), LitProperties.propertiesOf(cls).map { it.name })
        assertEquals("Boolean", LitProperties.propertiesOf(cls)[1].type)
        assertEquals(setOf("lib-press"), LitEvents.eventsFiredBy(cls))
        val shape = ElementShapes.of(cls)
        assertEquals(setOf("icon"), shape.slots)
        assertEquals(setOf("control"), shape.parts)
        assertTrue(shape.complete)
    }

    fun testCompletionOfLibraryProperties() {
        compiledPackage()
        template("<lib-button <caret>></lib-button>")
        val items = myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
        assertContainsElements(items, ".label", "label", "?disabled")
    }

    fun testManifestDescribesADeclarationOnlyPackage() {
        manifestPackage()
        template("<kit-card></kit-card>", imports = "import { KitCard } from 'ui-kit';", scoped = "'kit-card': KitCard")
        val cls = classesOf("kit-card").single()
        val properties = LitProperties.propertiesOf(cls)
        assertEquals(listOf("heading", "elevated"), properties.map { it.name })
        assertEquals("is-elevated", properties[1].attribute)
        assertEquals("The title.", LitProperties.description(properties[0]))
        assertEquals("false", LitProperties.defaultValue(properties[1]))
        assertEquals(setOf("kit-open"), LitEvents.eventsFiredBy(cls))
        val shape = ElementShapes.of(cls)
        assertEquals(setOf("footer"), shape.slots)
        assertTrue(shape.hasDefaultSlot)
        assertEquals(setOf("header"), shape.parts)
        assertTrue(shape.complete)
    }

    fun testManifestEventsAreKnown() {
        manifestPackage()
        myFixture.enableInspections(UnknownEventInspection(), NonBubblingEventInspection())
        template(
            "<kit-card @kit-open=$d{this.h}></kit-card><div @kit-open=$d{this.h}></div>" +
                "<kit-card <weak_warning descr=\"Nothing in the project fires 'kit-shut'\">@kit-shut</weak_warning>=$d{this.h}></kit-card>",
            imports = "import { KitCard } from 'ui-kit';", scoped = "'kit-card': KitCard",
        )
        myFixture.checkHighlighting(false, false, true)
    }

    fun testManifestDefinesTagsGlobally() {
        manifestPackage()
        myFixture.enableInspections(MissingScopedElementInspection())
        template("<kit-card .heading=$d{'x'}></kit-card>", imports = "", scoped = "")
        myFixture.checkHighlighting()
        val cls = classesOf("kit-card").single()
        assertEquals("KitCard", cls.name)
    }

    fun testAddToScopedElementsImportsThePackage() {
        manifestPackage()
        val inspection = MissingScopedElementInspection().apply { ignoreGlobalElements = false }
        myFixture.enableInspections(inspection)
        template("<kit-<caret>card></kit-card>", imports = "", scoped = "")
        myFixture.launchAction(myFixture.findSingleIntention("Add 'kit-card' to scopedElements"))
        val text = InjectedLanguageManager.getInstance(project).getTopLevelFile(myFixture.file).text
        assertTrue(text, Regex("""import \{\s*KitCard\s*} from 'ui-kit';""").containsMatchIn(text))
        assertTrue(text, text.contains("'kit-card': KitCard"))
    }

    fun testImportSpecifierOfDeepModule() {
        compiledPackage()
        val file = myFixture.findFileInTempDir("node_modules/ui-lib/button.d.ts")
        assertEquals("ui-lib/button.js", CustomElementsManifests.importSpecifier(file))
        assertEquals("ui-lib", CustomElementsManifests.importSpecifier(myFixture.findFileInTempDir("node_modules/ui-lib/index.d.ts")))
    }

    fun testApiCardOfALibraryElement() {
        manifestPackage()
        template("<kit-card></kit-card>", imports = "import { KitCard } from 'ui-kit';", scoped = "'kit-card': KitCard")
        val html = tagDocumentation("<kit-card")
        assertTrue(html, html.contains("A card with a heading."))
        assertTrue(html, html.contains("<code>heading</code>: string"))
        assertTrue(html, html.contains("<code>elevated</code>: boolean <i>(is-elevated)</i>"))
        assertTrue(html, html.contains("<code>@kit-open</code>"))
        assertTrue(html, html.contains("(default), <code>footer</code>"))
        assertTrue(html, html.contains("<code>header</code>"))
        assertTrue(html, html.contains("<code>--kit-card-padding</code>"))
    }

    private fun tagDocumentation(marker: String): String {
        val host = InjectedLanguageManager.getInstance(project).getTopLevelFile(myFixture.file)
        val offset = host.text.indexOf(marker) + 2
        val target = ScopedTagDocumentationTargetProvider().documentationTargets(host, offset).single()
        return (target.computeDocumentation() as DocumentationData).html
    }
}
