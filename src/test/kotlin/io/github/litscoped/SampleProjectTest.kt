package io.github.litscoped

import com.intellij.codeInsight.daemon.impl.HighlightInfo
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lang.injection.InjectedLanguageManager
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ThrowableRunnable
import java.io.File

/**
 * Runs the plugin on the real sources of `../sample-project/` (shared with the VS Code extension) and checks what its
 * comments promise. Skipped when the folder is missing.
 */
class SampleProjectTest : BasePlatformTestCase() {

    private val sampleProject = File(System.getProperty("lit.sampleProject") ?: "../sample-project").absoluteFile

    override fun getTestDataPath(): String = sampleProject.path

    override fun runTestRunnable(testRunnable: ThrowableRunnable<Throwable>) {
        if (!sampleProject.isDirectory) return println("$name skipped: no sample project at $sampleProject")
        super.runTestRunnable(testRunnable)
    }

    override fun setUp() {
        super.setUp()
        if (sampleProject.isDirectory) myFixture.copyDirectoryToProject("src", "src")
        myFixture.enableInspections(MissingScopedElementInspection())
    }

    private fun reportedTags(path: String): List<String> {
        myFixture.configureFromTempProjectFile(path)
        return myFixture.doHighlighting(HighlightSeverity.WARNING)
            .filter { it.description?.contains("scopedElements") == true }
            .map(HighlightInfo::getDescription)
            .map { Regex("<([^>]+)>").find(it)!!.groupValues[1] }
            .sorted()
    }

    fun testMyApp() = assertEquals(listOf("ui-avatar", "ui-tooltip"), reportedTags("src/my-app.js"))

    fun testUserCard() = assertEquals(listOf("ui-button"), reportedTags("src/features/user-card.js"))

    fun testTeamPanel() = assertEquals(listOf("ui-avatar", "ui-badge"), reportedTags("src/features/team-panel.js"))

    fun testDashboardTs() = assertEquals(listOf("ui-avatar"), reportedTags("src/features/my-dashboard.ts"))

    fun testEdgeCases() = assertEquals(listOf("sl-button", "ui-button"), reportedTags("src/features/edge-cases.js"))

    fun testNotifications() {
        val path = "src/features/notifications.js"
        // <app-toast> is defined globally: not reported, and navigation falls back to its definition.
        assertEmpty(reportedTags(path))
        assertTarget(path, "<app-toast\n", "AppToast", "app-toast.js")
        // Helper call and Event subclass.
        assertEquals(listOf("app-toast.js:'toast-closed'"), eventTargets(path, "@toast-closed="))
        assertEquals(listOf("app-toast.js:new ToastShownEvent()"), eventTargets(path, "@toast-shown="))
        // Template literal name -> its listener.
        assertEquals(listOf("notifications.js:@notify"), eventTargets(path, "`notify`"))

        myFixture.enableInspections(UnusedScopedElementInspection(), UnknownEventInspection(), UnheardEventInspection())
        myFixture.configureFromTempProjectFile(path)
        val problems = myFixture.doHighlighting(HighlightSeverity.WEAK_WARNING).mapNotNull { it.description }.toSet()
        assertTrue(problems.toString(), "Scoped element <ui-icon> is not used in any template" in problems)
        assertTrue(problems.toString(), "Nothing in the project fires 'toast-vanished'" in problems)
        assertTrue(problems.toString(), "Nothing in the project listens to 'never-heard'" in problems)
        assertEquals(
            problems.toString(), 3,
            problems.count { it.startsWith("Scoped element") || it.startsWith("Nothing in the project") },
        )
    }

    fun testProductEditor() {
        val path = "src/features/product-editor.js"
        myFixture.enableInspections(
            PropertyBindingInspection(), ScopedElementsDeclarationInspection(), NonBubblingEventInspection(), UnknownSlotInspection(),
        )
        myFixture.configureFromTempProjectFile(path)
        val problems = myFixture.doHighlighting(HighlightSeverity.WEAK_WARNING).mapNotNull { it.description }.toSet()
        val expected = listOf(
            "'heading' of UiDialog has type String, not Boolean: ?heading only adds or removes the attribute",
            "Property 'size' of UiDialog is declared with attribute: false: no attribute sets it",
            "'dismissLabel' doesn't set 'dismissLabel' of UiDialog, whose attribute is 'dismiss-label'",
            "'dialog-opened' is fired without bubbles: true and <section> doesn't fire it itself, so this listener never hears it",
            "<ui-dialog> has no slot named 'heading' (slots: header, footer): this content is not displayed",
            "ScopedElementsMixin is not applied to WithoutMixin: its scopedElements are ignored",
            "scopedElements must be static: an instance member is ignored",
            "'ui-badge' is registered again later in this object: this entry is ignored",
            "Formatter is not a custom element class: <ui-formatter> can't be registered with it",
        )
        for (message in expected) assertTrue("$message\n$problems", message in problems)

        // Property bindings -> the properties of UiDialog.
        val host = InjectedLanguageManager.getInstance(project).getTopLevelFile(myFixture.file)
        for ((marker, property) in listOf(".open=" to "open", "heading=\"Edit" to "heading", "dismiss-label=\"Cancel" to "dismissLabel")) {
            val offset = host.text.indexOf(marker) + 2
            val target = PropertyGotoDeclarationHandler().getGotoDeclarationTargets(host.findElementAt(offset), offset, null)?.singleOrNull()
            assertEquals(marker, "ui-dialog.js:$property", target?.let { "${it.containingFile.name}:${(it as com.intellij.psi.PsiNamedElement).name}" })
        }

        // Slot and part names, and the keys of the event's detail.
        assertTrue(completionsAt(host.text.indexOf("slot=\"footer\"") + 6).containsAll(listOf("header", "footer")))
        assertTrue(completionsAt(host.text.indexOf("::part(frame)") + 7).containsAll(listOf("backdrop", "frame", "header", "close")))
        assertTrue(completionsAt(host.text.indexOf("detail.reason") + 7).containsAll(listOf("reason", "heading")))

        val editor = ComponentGraph.build(project).single { it.name == "ProductEditor" }
        assertEquals(listOf("ui-button:UiButton", "ui-dialog:UiDialog"), editor.elements.map { "${it.tagName}:${it.className}" })
        assertEquals(listOf("dialog-closed", "dialog-opened"), editor.listens)
    }

    fun testNoNewProblemsInOtherFiles() {
        myFixture.enableInspections(
            PropertyBindingInspection(), ScopedElementsDeclarationInspection(), NonBubblingEventInspection(), UnknownSlotInspection(),
        )
        val newMessages = Regex("not Boolean|attribute: false|whose attribute is|without bubbles|no slot named|ScopedElementsMixin is not|must be static|registered again|not a custom element class")
        for (path in listOf("src/my-app.js", "src/features/notifications.js", "src/features/team-panel.js", "src/components/ui-dialog.js")) {
            myFixture.configureFromTempProjectFile(path)
            val found = myFixture.doHighlighting(HighlightSeverity.WEAK_WARNING).mapNotNull { it.description }.filter { newMessages.containsMatchIn(it) }
            assertEmpty(path, found)
        }
    }

    /** The sample's bindings and handlers are all correct: the template checks must find nothing in it. */
    fun testTemplateChecksFindNothingInTheSample() {
        myFixture.enableInspections(UnknownPropertyInspection(), MissingEventHandlerInspection(), NonComposedEventInspection())
        val tools = setOf("LitUnknownProperty", "LitMissingEventHandler", "LitNonComposedEvent")
        val sources = File(sampleProject, "src")
        val files = sources.walk().filter { it.isFile && (it.extension == "js" || it.extension == "ts") }
            .map { "src/" + it.relativeTo(sources).invariantSeparatorsPath }.sorted().toList()
        assertTrue(files.size >= 10)
        for (path in files) {
            myFixture.configureFromTempProjectFile(path)
            val found = myFixture.doHighlighting(HighlightSeverity.INFORMATION).filter { it.inspectionToolId in tools }.map { it.description }
            assertEmpty(path, found)
        }
    }

    private fun completionsAt(offset: Int): List<String> {
        myFixture.editor.caretModel.moveToOffset(offset)
        return myFixture.completeBasic()?.map { it.lookupString }.orEmpty()
    }

    fun testScopedElementKeyToTemplates() {
        // MyApp's entry: its own template + the toolbar sub function it calls.
        assertEquals(listOf("my-app.js", "renderers.js"), usageFiles("src/my-app.js", "'ui-button': UiButton"))
        // BasePanel's entry: used by TeamPanel (spread), SimplePanel (inherited) and the toolbar called by TeamPanel.
        assertEquals(
            listOf("renderers.js", "team-panel.js", "team-panel.js", "team-panel.js"),
            usageFiles("src/features/base-panel.js", "'ui-button': UiButton"),
        )
    }

    private fun usageFiles(path: String, marker: String): List<String> {
        val file = myFixture.configureFromTempProjectFile(path)
        val offset = file.text.indexOf(marker) + 2
        return ScopedElementUsagesGotoHandler().getGotoDeclarationTargets(file.findElementAt(offset), offset, null)
            .orEmpty()
            .map { it.containingFile.name }
            .sorted()
    }

    fun testSubRenderFunctions() {
        myFixture.configureFromTempProjectFile("src/features/renderers.js")
        val warnings = myFixture.doHighlighting(HighlightSeverity.WARNING)
            .mapNotNull { it.description }
            .filter { it.contains("scopedElements") }
        assertEquals(
            listOf("Custom element <ui-tooltip> is not declared in MyApp.scopedElements, TeamPanel.scopedElements"),
            warnings,
        )
        val fixes = myFixture.getAllQuickFixes().map { it.text }.filter { it.startsWith("Add 'ui-tooltip'") }.sorted()
        assertEquals(listOf("Add 'ui-tooltip' to MyApp.scopedElements", "Add 'ui-tooltip' to TeamPanel.scopedElements"), fixes)

        assertTarget("src/features/renderers.js", "<ui-button>\${", "UiButton", "ui-button.js")
        assertTarget("src/features/renderers.js", "<user-card .user", "UserCard", "user-card.js")
        assertEquals(listOf("user-card.js:'user-selected'"), eventTargets("src/features/renderers.js", "@user-selected="))
    }

    fun testNavigationAcrossSample() {
        assertTarget("src/my-app.js", "<ui-button @click", "UiButton", "ui-button.js")
        assertTarget("src/my-app.js", "<user-card .user", "UserCard", "user-card.js")
        assertTarget("src/features/user-card.js", "<ui-badge>admin", "UiBadge", "ui-badge.js")   // via ...sharedElements
        assertTarget("src/features/team-panel.js", "<ui-button>Invite", "UiButton", "ui-button.js") // via ...super
        assertTarget("src/features/my-dashboard.ts", "<ui-badge>\${", "UiBadge", "ui-badge.js")
    }

    fun testEventNavigationAcrossSample() {
        // @event -> where it is fired
        assertEquals(listOf("user-card.js:'user-selected'"), eventTargets("src/my-app.js", "@user-selected="))
        assertEquals(listOf("base-panel.js:PANEL_CLOSE"), eventTargets("src/my-app.js", "@panel-close="))
        // new CustomEvent('user-selected') -> who listens
        assertEquals(
            listOf("my-app.js:@user-selected", "renderers.js:@user-selected", "team-panel.js:'user-selected'"),
            eventTargets("src/features/user-card.js", "'user-selected'"),
        )
        // addEventListener('user-selected') -> where it is fired
        assertEquals(listOf("user-card.js:'user-selected'"), eventTargets("src/features/team-panel.js", "'user-selected'"))
    }

    private fun eventTargets(path: String, marker: String): List<String> {
        val file = myFixture.configureFromTempProjectFile(path)
        val manager = InjectedLanguageManager.getInstance(project)
        val hostFile = manager.getTopLevelFile(file)
        // Last occurrence: the sample files mention the markers in their comments first.
        val offset = hostFile.text.lastIndexOf(marker) + 2
        return LitEventGotoDeclarationHandler().getGotoDeclarationTargets(hostFile.findElementAt(offset), offset, null)
            .orEmpty()
            .map { "${manager.getTopLevelFile(it).name}:${it.text.substringBefore('=')}" }
            .sorted()
    }

    private fun assertTarget(path: String, marker: String, className: String, fileName: String) {
        val file = myFixture.configureFromTempProjectFile(path)
        val hostFile = InjectedLanguageManager.getInstance(project).getTopLevelFile(file)
        val offset = hostFile.text.indexOf(marker) + 2
        val handler = ScopedElementGotoDeclarationHandler()
        val injected = InjectedLanguageManager.getInstance(project).findInjectedElementAt(hostFile, offset)
        for (element in listOfNotNull(hostFile.findElementAt(offset), injected)) {
            val target = handler.getGotoDeclarationTargets(element, offset, null)?.singleOrNull()
            assertTrue("$path $marker -> $target", target is JSClass)
            assertEquals(className, (target as JSClass).name)
            assertEquals(fileName, target.containingFile.name)
        }
    }
}
