package io.github.litscoped.ui

import com.intellij.driver.client.Driver
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.components.common.popups.documentationHintEditorPane
import com.intellij.driver.sdk.ui.components.common.toolWindow
import com.intellij.driver.sdk.ui.components.elements.tree
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.waitForIndicators
import com.intellij.ide.starter.driver.engine.BackgroundRun
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.opentest4j.TestAbortedException
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Drives a real WebStorm with the built plugin installed, on a temporary copy of `../sample-project`, through the
 * IDE's own actions (Go to Declaration, Quick Documentation, completion, Alt+Enter, Rename) and its UI (popups,
 * dialogs, tool window). One IDE serves all the tests, in order: the two tests editing a file (Alt+Enter on my-app.js,
 * Rename in notifications.js) come last, and the copy of the project is made again at each run.
 *
 * Completion and Alt+Enter need the keyboard focus in the editor: they are skipped when the IDE window can't get it
 * (screen locked, or another application kept in front on macOS).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class LitScopedElementsUiTest {

    private lateinit var run: BackgroundRun
    private val driver: Driver get() = run.driver

    /** Runs [block] with the driver, keeping the IDE objects it references alive until it returns. */
    private fun ide(block: Driver.() -> Unit) {
        try {
            driver.withContext { block() }
        } catch (e: Throwable) {
            // Starter wraps exceptions: let JUnit see a failed assumption as a skipped test, not a failure.
            generateSequence(e) { it.cause }.firstOrNull { it is TestAbortedException }?.let { throw it }
            throw e
        }
    }

    @BeforeAll
    fun startIde() {
        run = LitIde.start()
        driver.waitForIndicators(10.minutes)
    }

    @AfterAll
    fun closeIde() {
        if (::run.isInitialized) run.closeIdeAndWait()
    }

    @AfterEach
    fun cleanUp() = ide { closePopupsAndDialogs() }

    // Navigation

    @Test
    @Order(1)
    fun `Go to Declaration on a scoped tag opens the class registered in scopedElements`() = ide {
        val editor = openEditor("src/my-app.js")
        editor.caretAt("<ui-button @click", 2)
        invokeInEditor(editor, "GotoDeclaration")
        waitUntil("ui-button.js is opened") { selectedFile() == "src/components/ui-button.js" }
        assertTrue(caretLine().contains("class UiButton"), "caret line: ${caretLine()}")
    }

    @Test
    @Order(2)
    fun `Go to Declaration on an event binding opens the code firing the event`() = ide {
        val editor = openEditor("src/my-app.js")
        editor.caretAt("@user-selected=", 2)
        invokeInEditor(editor, "GotoDeclaration")
        waitUntil("user-card.js is opened") { selectedFile() == "src/features/user-card.js" }
        assertTrue(caretLine().contains("'user-selected'"), "caret line: ${caretLine()}")
    }

    // Inspections

    @Test
    @Order(3)
    fun `elements missing from scopedElements are highlighted`() = ide {
        val problems = problems(openEditor("src/my-app.js", analysed = true))
        assertTrue("Custom element <ui-avatar> is not declared in MyApp.scopedElements" in problems, "$problems")
        assertTrue("Custom element <ui-tooltip> is not declared in MyApp.scopedElements" in problems, "$problems")
    }

    @Test
    @Order(4)
    fun `binding, event, slot and declaration problems of product-editor are highlighted`() = ide {
        val problems = problems(openEditor("src/features/product-editor.js", analysed = true))
        val expected = listOf(
            "?heading only adds or removes the attribute",
            "Property 'size' of",
            "is declared with attribute: false",
            "whose attribute is 'dismiss-label'",
            "'dialog-opened' is fired without bubbles: true",
            "has no slot named 'heading'",
            "ScopedElementsMixin is not applied to WithoutMixin",
            "scopedElements must be static",
            "Formatter is not a custom element class",
            "'ui-badge' is registered again later in this object",
        )
        val missing = expected.filter { fragment -> problems.none { it.contains(fragment) } }
        assertTrue(missing.isEmpty(), "Not reported: $missing\nReported: $problems")
    }

    // Quick documentation

    @Test
    @Order(5)
    fun `Quick Documentation on a property binding shows the Lit property`() = ide {
        val editor = openEditor("src/features/product-editor.js")
        editor.caretAt("heading=\"Edit product\"", 2)
        val doc = quickDocumentation(editor)
        listOf("UiDialog.<b>heading</b>: String", "Attribute", "'Dialog'", "The title, shown in the header").forEach {
            assertTrue(doc.contains(it), "'$it' not in: $doc")
        }
    }

    @Test
    @Order(6)
    fun `Quick Documentation on an event binding shows who fires it and its detail`() = ide {
        val editor = openEditor("src/features/product-editor.js")
        editor.caretAt("@dialog-closed=", 2)
        val doc = quickDocumentation(editor)
        listOf("Fired by", "UiDialog", "reason", "heading").forEach { assertTrue(doc.contains(it), "'$it' not in: $doc") }
    }

    private fun Driver.quickDocumentation(editor: JEditorUiComponent): String {
        invokeInEditor(editor, "QuickJavaDoc")
        val pane = ideFrame().documentationHintEditorPane()
        val text = pane.getText()
        utility(PopupUtilRef::class).getPopupContainerFor(pane.component)?.let { popup ->
            withContext(OnDispatcher.EDT) { popup.cancel() }
        }
        return text
    }

    // Tool window

    @Test
    @Order(7)
    fun `the Lit Components tool window lists ProductEditor with its elements and events`() = ide {
        val editor = openEditor("src/features/product-editor.js")
        invokeInEditor(editor, "ActivateLitComponentsToolWindow")
        val tree = ideFrame().toolWindow("Lit Components").tree()
        tree.expandAll()
        val rows = tree.collectExpandedPaths().map { it.path.joinToString(" / ") }
        val productEditor = rows.filter { it.startsWith("ProductEditor") }
        listOf("<ui-dialog>", "UiDialog", "<ui-button>", "dialog-closed", "dialog-opened").forEach { expected ->
            assertTrue(productEditor.any { it.contains(expected) }, "'$expected' not under ProductEditor: $productEditor")
        }
        invokeInEditor(editor, "HideActiveWindow")
    }

    // Completion and Alt+Enter: they need the keyboard focus in the editor.

    @Test
    @Order(8)
    fun `completion of scoped tags, events and properties`() = ide {
        val editor = openEditor("src/features/notifications.js")
        assumeTrue(tryFocusEditor(editor), NO_FOCUS)

        editor.caretAt("<ui-badge>2", "<ui".length)
        assertContainsAll(complete(editor), "ui-badge", "ui-icon")
        closePopupsAndDialogs()

        editor.caretAt("@toast-closed", 1)
        assertContainsAll(complete(editor), "toast-shown", "toast-closed")
        closePopupsAndDialogs()

        editor.caretAt("message=\"Saved\"", 0)
        assertContainsAll(complete(editor), "message")
    }

    @Test
    @Order(9)
    fun `completion of slot names, part names and event detail keys`() = ide {
        val editor = openEditor("src/features/product-editor.js")
        assumeTrue(tryFocusEditor(editor), NO_FOCUS)

        editor.caretAt("event.detail.reason", "event.detail.".length)
        assertContainsAll(complete(editor), "reason", "heading")
        closePopupsAndDialogs()

        editor.caretAt("slot=\"footer\"", "slot=\"".length)
        assertContainsAll(complete(editor), "header", "footer")
        closePopupsAndDialogs()

        editor.caretAt("ui-dialog::part(frame)", "ui-dialog::part(".length)
        assertContainsAll(complete(editor), "backdrop", "frame", "header", "close")
    }

    // Tests editing a file (last)

    @Test
    @Order(10)
    fun `Alt+Enter on a missing element adds it to scopedElements with its import`() = ide {
        val editor = openEditor("src/my-app.js")
        assumeTrue(tryFocusEditor(editor), NO_FOCUS)
        editor.caretAt("<ui-avatar initials", 4)
        invokeInEditor(editor, "ShowIntentionActions")

        val list = ui.x("//div[@class='MyList']")
        val fix = "Add 'ui-avatar' to scopedElements"
        val items = list.getAllTexts().map { it.text }
        val index = items.indexOfFirst { it.contains(fix) }
        assertTrue(index >= 0, "'$fix' not in the Alt+Enter popup: $items")
        val popup = cast(utility(PopupUtilRef::class).getPopupContainerFor(list.component)!!, ListPopupRef::class)
        withContext(OnDispatcher.EDT) {
            popup.getList().setSelectedIndex(index)
            popup.handleSelect(true)
        }

        waitUntil("the entry is added") { editor.text.contains("'ui-avatar': UiAvatar") }
        val import = Regex("""import \{\s*UiAvatar\s*\} from './components/ui-avatar\.js';""")
        assertTrue(import.containsMatchIn(editor.text), editor.text)
        waitUntil("the warning is gone", 60.seconds) { problems(editor).none { it.contains("<ui-avatar>") } }
    }

    @Test
    @Order(11)
    fun `Rename of a scopedElements key renames the tags in the template`() = ide {
        val editor = openEditor("src/features/notifications.js")
        editor.caretAt("'ui-badge': UiBadge", 2)
        invokeInEditor(editor, "RenameElement")

        val dialog = ui.x("//div[@class='MyDialog']")
        waitUntil("the Rename dialog is shown") { dialog.present() }
        val texts = dialog.getAllTexts().map { it.text }
        assertTrue(texts.any { it.startsWith("Rename property") }, "dialog: $texts")
        val field = cast(dialog.x { byType("com.intellij.ui.EditorTextField") }.component, EditorTextFieldRef::class)
        // Only the code: the comments of notifications.js mention <ui-badge> too.
        for (option in listOf("Search in comments and strings", "Search for text occurrences")) {
            val checkBox = cast(dialog.x { and(byType("javax.swing.JCheckBox"), byVisibleText(option)) }.component, CheckBoxRef::class)
            withContext(OnDispatcher.EDT) { checkBox.setSelected(false) }
        }
        val refactor = cast(dialog.x { and(byType("javax.swing.JButton"), byVisibleText("Refactor")) }.component, ButtonRef::class)
        withContext(OnDispatcher.EDT) { field.setText("ui-counter") }
        withContext(OnDispatcher.EDT) { refactor.doClick() }
        waitUntil("the Rename dialog is closed") { ui.xx("//div[@class='MyDialog']").list().isEmpty() }

        // WebStorm shows the usages in a Refactoring Preview first: press its Refactor button.
        val renamed = { editor.text.contains("<ui-counter>2</ui-counter>") }
        val preview = ideFrame().xx { and(byType("javax.swing.JButton"), byVisibleText("Do Refactor")) }
        val previewRefactor = ideFrame().xx { and(byType("javax.swing.JButton"), byVisibleText("Refactor")) }
        waitUntil("the tags are renamed, or the Refactoring Preview is shown") {
            renamed() || preview.list().isNotEmpty() || previewRefactor.list().isNotEmpty()
        }
        if (!renamed()) {
            val button = (preview.list() + previewRefactor.list()).first()
            withContext(OnDispatcher.EDT) { cast(button.component, ButtonRef::class).doClick() }
        }
        waitUntil("the key and the tags are renamed") { renamed() }
        assertTrue(editor.text.contains("'ui-counter': UiBadge"), editor.text)
        assertFalse(editor.text.contains("<ui-badge>2</ui-badge>"), editor.text)
    }

    /** Runs Basic completion at the caret, waits for its popup, and returns the items it shows. */
    private fun Driver.complete(editor: JEditorUiComponent): List<String> {
        val before = editor.text
        assumeTrue(tryFocusEditor(editor), NO_FOCUS)
        invokeInEditor(editor, "CodeCompletion")
        var items = emptyList<String>()
        var state = ""
        runCatching {
            waitUntil("the completion popup is shown") {
                val lists = ui.xx("//div[@class='LookupList']").list()
                val lookup = utility(LookupManagerRef::class).getInstance(singleProject()).getActiveLookup()
                state = "lookup=${lookup != null}, calculating=${lookup?.isCalculating()}, popups=${lists.size}, " +
                    "editor changed=${editor.text != before}, focus=${editor.component.isFocusOwner()}"
                if (lookup == null || lookup.isCalculating() || lists.isEmpty()) return@waitUntil false
                items = lookup.getItems().map { it.getLookupString() }
                items.isNotEmpty()
            }
        }.onFailure { throw AssertionError("No completion popup ($state)", it) }
        return items
    }

    private fun assertContainsAll(items: List<String>, vararg expected: String) {
        val missing = expected.filter { name -> items.none { it == name || it.trimStart('@', '.', '?') == name } }
        assertTrue(missing.isEmpty(), "Missing $missing in the completion popup: $items")
    }

    private fun Driver.caretLine(): String = withReadAction {
        val editor = service(FileEditorManagerRef::class, singleProject()).getSelectedTextEditor()!!
        val text = editor.getDocument().getText()
        val offset = editor.getCaretModel().getOffset()
        val start = text.lastIndexOf('\n', offset - 1) + 1
        val end = text.indexOf('\n', offset).let { if (it < 0) text.length else it }
        text.substring(start, end)
    }
}

