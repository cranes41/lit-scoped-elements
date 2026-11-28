package io.github.litscoped

import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.lang.javascript.psi.JSField
import com.intellij.lang.javascript.psi.JSProperty
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.platform.backend.documentation.DocumentationData
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiNamedElement
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** Navigation, hover, Find Usages and rename of Lit properties from their bindings in templates. */
class PropertyNavigationTest : BasePlatformTestCase() {

    override fun setUp() {
        super.setUp()
        myFixture.addFileToProject(
            "elements.js",
            """
            export class BaseItem extends LitElement {
              static properties = {
                /** The text shown in the item. */
                label: { type: String },
              };
              constructor() { super(); this.label = 'OK'; }
            }
            export class ChildEl extends BaseItem {
              static properties = {
                userName: { type: String },
                maxCount: { type: Number, attribute: 'max-count' },
                items: { type: Array, attribute: false },
              };
            }
            export class OtherEl extends LitElement {
              static properties = { userName: { type: String } };
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "decorated.ts",
            """
            export class DecoratedEl extends LitElement {
              /** How big it is. */
              @property() size: 'small' | 'large' = 'small';
            }
            """.trimIndent(),
        )
        myFixture.addFileToProject(
            "my-el.ts",
            """
            import { ChildEl, OtherEl } from './elements.js';
            import { DecoratedEl } from './decorated';
            class MyEl extends ScopedElementsMixin(LitElement) {
              static scopedElements = { 'child-el': ChildEl, 'other-el': OtherEl, 'decorated-el': DecoratedEl };
              render() {
                return html`
                  <child-el .userName=${"$"}{a} username="b" label="c" max-count="3" .items=${"$"}{[]}></child-el>
                  <child-el .userName=${"$"}{d}></child-el>
                  <other-el username="x"></other-el>
                  <decorated-el size="small"></decorated-el>
                `;
              }
            }
            """.trimIndent(),
        )
    }

    private fun hostOffset(marker: String, occurrence: Int = 0): Int {
        val file = myFixture.configureFromTempProjectFile("my-el.ts")
        val text = InjectedLanguageManager.getInstance(project).getTopLevelFile(file).text
        var index = -1
        repeat(occurrence + 1) { index = text.indexOf(marker, index + 1) }
        assertTrue(marker, index >= 0)
        return index + 1
    }

    private fun gotoTargets(marker: String): List<PsiElement> {
        val offset = hostOffset(marker)
        val host = InjectedLanguageManager.getInstance(project).getTopLevelFile(myFixture.file)
        val fromHost = PropertyGotoDeclarationHandler().getGotoDeclarationTargets(host.findElementAt(offset), offset, null)?.toList().orEmpty()
        // The same from the injected HTML.
        val injected = InjectedLanguageManager.getInstance(project).findInjectedElementAt(host, offset)
        val fromInjected = PropertyGotoDeclarationHandler().getGotoDeclarationTargets(injected, offset, null)?.toList().orEmpty()
        assertEquals(fromHost, fromInjected)
        return fromHost
    }

    private fun name(element: PsiElement): String {
        val cls = PsiTreeUtil.getParentOfType(element, JSClass::class.java)?.name
        return "$cls.${(element as PsiNamedElement).name}"
    }

    fun testGotoPropertyBinding() = assertEquals(listOf("ChildEl.userName"), gotoTargets(".userName").map(::name))

    fun testGotoAttributeOfInheritedProperty() = assertEquals(listOf("BaseItem.label"), gotoTargets("label=").map(::name))

    fun testGotoExplicitAttribute() = assertEquals(listOf("ChildEl.maxCount"), gotoTargets("max-count=").map(::name))

    fun testGotoResolvesThroughTheElementClass() = assertEquals(listOf("OtherEl.userName"), gotoTargets("username=\"x\"").map(::name))

    fun testGotoDecoratedProperty() {
        val targets = gotoTargets("size=")
        assertTrue(targets.single() is JSField)
        assertEquals("DecoratedEl.size", name(targets.single()))
    }

    private fun documentation(marker: String): String {
        val offset = hostOffset(marker)
        val host = InjectedLanguageManager.getInstance(project).getTopLevelFile(myFixture.file)
        val target = PropertyDocumentationTargetProvider().documentationTargets(host, offset).single()
        return (target.computeDocumentation() as DocumentationData).html
    }

    fun testHoverShowsDescriptionDefaultAndClass() {
        val html = documentation("label=")
        assertTrue(html, html.contains("BaseItem.<b>label</b>: String"))
        assertTrue(html, html.contains("The text shown in the item."))
        assertTrue(html, html.contains("<code>&#39;OK&#39;</code>"))
        assertTrue(html, html.contains("<b>BaseItem</b> — elements.js"))
    }

    fun testHoverOnDecoratedProperty() {
        val html = documentation("size=")
        assertTrue(html, html.contains("DecoratedEl.<b>size</b>: &#39;small&#39; | &#39;large&#39;"))
        assertTrue(html, html.contains("How big it is."))
        assertTrue(html, html.contains("<code>&#39;small&#39;</code>"))
    }

    fun testHoverOnPropertyWithoutAttribute() {
        assertTrue(documentation(".items").contains("none (attribute: false)"))
    }

    private fun declaration(className: String, name: String): PsiElement {
        val file = psiManager.findFile(myFixture.findFileInTempDir("elements.js"))!!
        val cls = PsiTreeUtil.findChildrenOfType(file, JSClass::class.java).single { it.name == className }
        return LitProperties.propertiesOf(cls).single { it.name == name }.declaration
    }

    fun testFindUsagesOfProperty() {
        val usages = ReferencesSearch.search(declaration("ChildEl", "userName")).findAll()
            .filterIsInstance<PropertyBindingReference>()
            .map { it.rangeInElement.substring(it.element.text) }
            .sorted()
        // Both bindings on child-el; not the one on other-el, whose class declares its own userName.
        assertEquals(listOf("userName", "userName", "username"), usages)
    }

    fun testDeclarationIsAProperty() {
        assertTrue(declaration("ChildEl", "userName") is JSProperty)
    }

    fun testRenameUpdatesBindingsAndDefaultAttributes() {
        myFixture.renameElement(declaration("ChildEl", "userName"), "fullName")
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val text = psiManager.findFile(myFixture.findFileInTempDir("my-el.ts"))!!.text
        assertTrue(text, text.contains("<child-el .fullName=\${a} fullname=\"b\" label=\"c\""))
        assertTrue(text, text.contains("<child-el .fullName=\${d}></child-el>"))
        assertTrue(text, text.contains("<other-el username=\"x\">"))
    }

    fun testRenameKeepsAnExplicitAttribute() {
        myFixture.renameElement(declaration("ChildEl", "maxCount"), "limit")
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val text = psiManager.findFile(myFixture.findFileInTempDir("my-el.ts"))!!.text
        assertTrue(text, text.contains("max-count=\"3\""))
    }

    fun testRenameDecoratedField() {
        val file = psiManager.findFile(myFixture.findFileInTempDir("decorated.ts"))!!
        val field = PsiTreeUtil.findChildrenOfType(file, JSField::class.java).single { it.name == "size" }
        myFixture.renameElement(field, "dimension")
        PsiDocumentManager.getInstance(project).commitAllDocuments()
        val text = psiManager.findFile(myFixture.findFileInTempDir("my-el.ts"))!!.text
        assertTrue(text, text.contains("<decorated-el dimension=\"small\">"))
        assertTrue(psiManager.findFile(myFixture.findFileInTempDir("decorated.ts"))!!.text.contains("dimension: 'small'"))
    }
}
