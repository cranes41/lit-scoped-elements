package io.github.litscoped.ui

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.sdk.getHighlights
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.findFile
import com.intellij.driver.sdk.waitForCodeAnalysis
import kotlin.time.Duration.Companion.minutes
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.components.common.codeEditorForFile
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.ui.ui
import com.intellij.ide.starter.di.di
import com.intellij.ide.starter.driver.engine.BackgroundRun
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.ide.IdeDownloader
import com.intellij.ide.starter.ide.IdeInstaller
import com.intellij.ide.starter.ide.installer.ExistingIdeInstaller
import com.intellij.ide.starter.ide.installer.IdeInstallerFactory
import com.intellij.ide.starter.models.IdeInfo
import com.intellij.ide.starter.models.TestCase
import com.intellij.ide.starter.path.GlobalPaths
import com.intellij.ide.starter.plugins.PluginConfigurator
import com.intellij.ide.starter.project.LocalProjectInfo
import com.intellij.ide.starter.runner.Starter
import com.intellij.tools.ide.starter.product.webstorm.WebStorm
import org.kodein.di.DI
import org.kodein.di.bindSingleton
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.name
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Starts one real WebStorm, with the plugin zip built by `buildPlugin` installed, on a temporary copy of the
 * sample project (outside any git repository; `node_modules` is a link to the sample's).
 */
object LitIde {

    /** The copy of the sample project the IDE opens. Tests may edit its files. */
    val projectDir: Path = Path(System.getProperty("java.io.tmpdir"), "lit-ui-test-project")

    fun start(): BackgroundRun {
        val home = Path(requiredProperty("lit.uiTest.dir"))
        val idePath = System.getProperty("lit.uiTest.idePath")
        di = DI {
            extend(di)
            // Downloads, IDE installs and logs go to build/ui-test (by default Starter uses <git root>/out).
            bindSingleton<GlobalPaths>(overrides = true) { object : GlobalPaths(home) {} }
            if (idePath != null) {
                bindSingleton<IdeInstallerFactory>(overrides = true) {
                    object : IdeInstallerFactory() {
                        override fun createInstaller(ideInfo: IdeInfo, downloader: IdeDownloader): IdeInstaller =
                            ExistingIdeInstaller(Path(idePath))
                    }
                }
            }
        }
        copySampleProject(Path(requiredProperty("lit.sampleProject")))

        var case = TestCase(IdeInfo.WebStorm, LocalProjectInfo(projectDir))
        if (idePath == null) case = case.withVersion(requiredProperty("ide.test.version"))
        val context = Starter.newContext("lit-scoped-elements", case).apply {
            PluginConfigurator(this).installPluginFromPath(Path(requiredProperty("path.to.build.plugin")))
        }.applyVMOptionsPatch {
            addSystemProperty("idea.trust.all.projects", true)
            addSystemProperty("ide.show.tips.on.startup.default.value", false)
        }
        return context.runIdeWithDriver()
    }

    private fun copySampleProject(source: Path) {
        check(source.resolve("src/my-app.js").toFile().isFile) { "No sample project at $source" }
        val script = "rm -rf '$projectDir' && mkdir -p '$projectDir' " +
            "&& rsync -a --exclude node_modules --exclude .idea/workspace.xml --exclude .idea/vcs.xml '$source/' '$projectDir/' " +
            "&& ln -s '$source/node_modules' '$projectDir/node_modules'"
        val exit = ProcessBuilder("sh", "-c", script).inheritIO().start().waitFor()
        check(exit == 0) { "Copying the sample project failed ($exit)" }
    }

    private fun requiredProperty(name: String): String =
        System.getProperty(name) ?: error("System property $name is not set: run the UI tests with ./gradlew testUi")
}

/**
 * Opens [relativePath] of the project in the editor and returns the editor; with [analysed], also waits for the
 * file's highlighting (inspections) to be done.
 */
fun Driver.openEditor(relativePath: String, analysed: Boolean = false): JEditorUiComponent {
    openFile(relativePath, waitForCodeAnalysis = false)
    if (analysed) waitForCodeAnalysis(file = findFile(relativePath = relativePath)!!, timeout = 3.minutes)
    return ideFrame().codeEditorForFile(Path(relativePath).name)
}

/** Puts the caret [shift] characters after the start of the first occurrence of [marker]. */
fun JEditorUiComponent.caretAt(marker: String, shift: Int = 0) {
    val at = text.indexOf(marker)
    check(at >= 0) { "'$marker' not found in the editor" }
    moveCaretToOffset(at + shift)
}

/**
 * Invokes an IDE action in the context of the editor the way its shortcut does: later on the event thread, outside
 * the driver's read action (actions opening a modal dialog would otherwise block the call).
 */
fun Driver.invokeInEditor(editor: JEditorUiComponent, actionId: String) {
    invokeAction(actionId, now = false, component = editor.component)
}

/** The descriptions of the problems (warnings and weak warnings) highlighted in the editor. */
fun Driver.problems(editor: JEditorUiComponent): List<String> =
    getHighlights(editor.document).filter { it.getSeverity().getName() in PROBLEM_SEVERITIES }.mapNotNull { it.getDescription() }

private val PROBLEM_SEVERITIES = setOf("WARNING", "WEAK WARNING", "ERROR")

/** The path of the file in the selected editor, relative to the project. */
fun Driver.selectedFile(): String? {
    val editor = service(FileEditorManagerRef::class, singleProject()).getSelectedTextEditor() ?: return null
    return editor.getVirtualFile().getPath().removePrefix(LitIde.projectDir.toRealPath().toString() + "/")
        .removePrefix(LitIde.projectDir.toString() + "/")
}

fun waitUntil(message: String, timeout: Duration = 15.seconds, condition: () -> Boolean) =
    waitFor(message, timeout, condition = condition)

@Remote("com.intellij.openapi.fileEditor.FileEditorManager")
interface FileEditorManagerRef {
    fun getSelectedTextEditor(): EditorRef?
}

@Remote("com.intellij.openapi.editor.Editor")
interface EditorRef {
    fun getVirtualFile(): VirtualFileRef
    fun getCaretModel(): CaretModelRef
    fun getDocument(): DocumentRef
}

@Remote("com.intellij.openapi.editor.CaretModel")
interface CaretModelRef {
    fun getOffset(): Int
}

@Remote("com.intellij.openapi.editor.Document")
interface DocumentRef {
    fun getText(): String
}

@Remote("com.intellij.openapi.vfs.VirtualFile")
interface VirtualFileRef {
    fun getPath(): String
}

@Remote("com.intellij.openapi.ui.popup.util.PopupUtil")
interface PopupUtilRef {
    fun getPopupContainerFor(component: com.intellij.driver.sdk.ui.remote.Component?): JBPopupRef?
}

@Remote("com.intellij.openapi.ui.popup.JBPopup")
interface JBPopupRef {
    fun cancel()
    fun isVisible(): Boolean
}

@Remote("com.intellij.ui.popup.list.ListPopupImpl")
interface ListPopupRef {
    fun getList(): JListRef
    fun handleSelect(handleFinalChoices: Boolean)
}

@Remote("javax.swing.JList")
interface JListRef {
    fun setSelectedIndex(index: Int)
}

@Remote("com.intellij.ui.EditorTextField")
interface EditorTextFieldRef {
    fun setText(text: String?)
    fun getText(): String
}

@Remote("javax.swing.AbstractButton")
interface ButtonRef {
    fun doClick()
}

@Remote("com.intellij.codeInsight.lookup.LookupManager")
interface LookupManagerStatics {
    fun hideActiveLookup(project: com.intellij.driver.sdk.Project)
}

@Remote("com.intellij.codeInsight.lookup.LookupManager")
interface LookupManagerRef {
    fun getInstance(project: com.intellij.driver.sdk.Project): LookupManagerRef
    fun getActiveLookup(): LookupRef?
}

@Remote("com.intellij.codeInsight.lookup.impl.LookupImpl")
interface LookupRef {
    fun getItems(): List<LookupElementRef>
    fun isCalculating(): Boolean
    fun getComponent(): com.intellij.driver.sdk.ui.remote.Component
}

@Remote("com.intellij.codeInsight.lookup.LookupElement")
interface LookupElementRef {
    fun getLookupString(): String
}

@Remote("java.awt.KeyboardFocusManager")
interface KeyboardFocusManagerRef {
    fun getCurrentKeyboardFocusManager(): KeyboardFocusManagerRef
    fun getActiveWindow(): com.intellij.driver.sdk.ui.remote.Component?
    fun getFocusOwner(): com.intellij.driver.sdk.ui.remote.Component?
}

@Remote("com.intellij.ui.AppIcon")
interface AppIconRef {
    fun getInstance(): AppIconRef
    fun requestFocus(window: WindowRef)
}

@Remote("javax.swing.SwingUtilities")
interface SwingUtilitiesRef {
    fun getWindowAncestor(component: com.intellij.driver.sdk.ui.remote.Component): WindowRef?
}

@Remote("java.awt.Window")
interface WindowRef {
    fun toFront()
    fun isActive(): Boolean
}

/**
 * Brings the IDE to the front and focuses [editor]; false when that is impossible. The completion and Alt+Enter
 * popups only open in a focused editor, and no window can get the focus while the screen is locked, or (macOS)
 * while the user works in another application, which keeps an application started in the background inactive.
 */
fun Driver.tryFocusEditor(editor: JEditorUiComponent): Boolean {
    val window = utility(SwingUtilitiesRef::class).getWindowAncestor(editor.component) ?: return false
    withContext(com.intellij.driver.model.OnDispatcher.EDT) {
        window.toFront()
        utility(AppIconRef::class).getInstance().requestFocus(window)
        editor.component.requestFocus()
    }
    return runCatching {
        waitFor("The IDE window is active and the editor focused", 5.seconds) { window.isActive() && editor.component.isFocusOwner() }
    }.isSuccess
}

const val NO_FOCUS = "The IDE window can't get the keyboard focus (screen locked, or another application in front " +
    "on macOS): the completion and Alt+Enter popups don't open. Rerun with the screen unlocked and the IDE window in front."


@Remote("com.intellij.openapi.ui.popup.JBPopupFactory")
interface JBPopupFactoryRef {
    fun getInstance(): JBPopupFactoryRef
    fun getChildPopups(parent: com.intellij.driver.sdk.ui.remote.Component): List<JBPopupRef>
}

@Remote("com.intellij.openapi.ui.DialogWrapper")
interface DialogWrapperRef {
    fun findInstance(component: com.intellij.driver.sdk.ui.remote.Component?): DialogWrapperRef?
    fun close(exitCode: Int)
}

@Remote("javax.swing.AbstractButton")
interface CheckBoxRef {
    fun setSelected(selected: Boolean)
    fun isSelected(): Boolean
}

/** Closes the popups and dialogs a test left open, so that the next test starts from the editor. */
fun Driver.closePopupsAndDialogs() {
    for (dialog in ui.xx("//div[@class='MyDialog']").list()) {
        utility(DialogWrapperRef::class).findInstance(dialog.component)?.let { wrapper ->
            withContext(com.intellij.driver.model.OnDispatcher.EDT) { wrapper.close(1) }
        }
    }
    waitFor("No dialog is left open", 10.seconds) { ui.xx("//div[@class='MyDialog']").list().isEmpty() }
    val frame = ideFrame().component
    utility(JBPopupFactoryRef::class).getInstance().getChildPopups(frame).forEach { popup ->
        withContext(com.intellij.driver.model.OnDispatcher.EDT) { popup.cancel() }
    }
    withContext(com.intellij.driver.model.OnDispatcher.EDT) {
        utility(LookupManagerStatics::class).hideActiveLookup(singleProject())
    }
}
