package io.github.litscoped

import com.intellij.icons.AllIcons
import com.intellij.lang.javascript.psi.ecma6.JSStringTemplateExpression
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiElement
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.SmartPsiElementPointer
import com.intellij.psi.util.PsiTreeUtil
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.ScrollPaneFactory
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.TreeUIHelper
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.tree.TreeUtil
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel

/**
 * A component of the project: a class with its own `scopedElements`, the elements it registers, the events it
 * fires (or declares) and the events it listens to in its templates.
 */
data class ComponentInfo(
    val name: String,
    val fileName: String,
    val elements: List<RegisteredElement>,
    val fires: List<String>,
    val listens: List<String>,
    val pointer: SmartPsiElementPointer<JSClass>,
)

/** A `scopedElements` entry: [className] is the class it resolves to, null when unresolved. */
data class RegisteredElement(
    val tagName: String,
    val className: String?,
    val entry: SmartPsiElementPointer<PsiElement>,
    val target: SmartPsiElementPointer<JSClass>?,
)

/** Builds the components of a project (see [ComponentInfo]); needs a read action in smart mode. */
object ComponentGraph {

    fun build(project: Project): List<ComponentInfo> {
        val keys = com.intellij.util.indexing.FileBasedIndex.getInstance().getAllKeys(LitIndex.NAME, project)
            .filter { it.startsWith("reg:") }
        val pointers = SmartPointerManager.getInstance(project)
        val result = mutableListOf<ComponentInfo>()
        val seen = HashSet<JSClass>()
        for (file in ProjectSearch.filesWithAnyKey(project, keys, com.intellij.psi.search.GlobalSearchScope.projectScope(project))) {
            for (cls in PsiTreeUtil.findChildrenOfType(file, JSClass::class.java)) {
                ProgressManager.checkCanceled()
                if (ScopedElements.findDeclarationExpressions(cls).isEmpty() || !seen.add(cls)) continue
                result += info(cls, pointers)
            }
        }
        return result.sortedWith(compareBy({ it.name.lowercase() }, { it.fileName }))
    }

    private fun info(cls: JSClass, pointers: SmartPointerManager): ComponentInfo {
        val elements = ScopedElements.getScopedElements(cls).flatMap { (tag, entries) ->
            entries.map { entry ->
                val target = ScopedElements.resolveElementClass(entry) as? JSClass
                RegisteredElement(
                    tag,
                    target?.name,
                    pointers.createSmartPsiElementPointer(entry.property as PsiElement),
                    target?.let(pointers::createSmartPsiElementPointer),
                )
            }
        }.sortedBy { it.tagName }
        val listens = PsiTreeUtil.findChildrenOfType(cls, JSStringTemplateExpression::class.java)
            .filter(ScopedElements::isLitHtmlTemplate)
            .flatMap(LitEvents::findEventBindings)
            .map { it.eventName }
            .filterNot(NativeEvents::isNative)
            .distinct().sorted()
        return ComponentInfo(
            cls.name ?: "?",
            cls.containingFile.name,
            elements,
            LitEvents.eventsFiredBy(cls).sorted(),
            listens,
            pointers.createSmartPsiElementPointer(cls),
        )
    }

    /** The component a registered element is, when its class has its own `scopedElements` (to show its elements). */
    fun componentOf(element: RegisteredElement, components: List<ComponentInfo>): ComponentInfo? {
        val target = element.target?.element ?: return null
        return components.firstOrNull { it.pointer.element == target }
    }
}

/** The "Lit Components" tool window: the components of the project, the elements they use and their events. */
class ComponentsToolWindowFactory : ToolWindowFactory, DumbAware {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ComponentsPanel(project)
        val content = ContentFactory.getInstance().createContent(panel, null, false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
        panel.refresh()
    }
}

private class ComponentsPanel(private val project: Project) : SimpleToolWindowPanel(true, true), com.intellij.openapi.Disposable {

    private val root = DefaultMutableTreeNode()
    private val model = DefaultTreeModel(root)
    private val tree = Tree(model).apply {
        isRootVisible = false
        showsRootHandles = true
        cellRenderer = Renderer()
    }

    init {
        TreeUIHelper.getInstance().installTreeSpeedSearch(tree)
        setContent(ScrollPaneFactory.createScrollPane(tree))
        val refresh = object : AnAction(LitBundle.message("toolwindow.refresh"), null, AllIcons.Actions.Refresh), DumbAware {
            override fun actionPerformed(e: AnActionEvent) = refresh()
        }
        val toolbar = ActionManager.getInstance().createActionToolbar("LitComponents", DefaultActionGroup(refresh), true)
        toolbar.targetComponent = this
        setToolbar(toolbar.component)
        tree.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2) navigate()
            }
        })
        tree.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(e: KeyEvent) {
                if (e.keyCode == KeyEvent.VK_ENTER) navigate()
            }
        })
    }

    fun refresh() {
        ReadAction.nonBlocking<List<ComponentInfo>> { ComponentGraph.build(project) }
            .inSmartMode(project)
            .expireWith(this)
            .finishOnUiThread(com.intellij.openapi.application.ModalityState.any()) { show(it) }
            .submit(AppExecutorUtil.getAppExecutorService())
    }

    private fun show(components: List<ComponentInfo>) {
        root.removeAllChildren()
        if (components.isEmpty()) root.add(DefaultMutableTreeNode(Node.Message(LitBundle.message("toolwindow.empty"))))
        for (component in components) root.add(componentNode(component, components, HashSet()))
        model.reload()
        TreeUtil.expand(tree, 1)
    }

    /** A component and what it uses; an element whose class is a component shows that component's elements in turn. */
    private fun componentNode(component: ComponentInfo, all: List<ComponentInfo>, path: MutableSet<ComponentInfo>): DefaultMutableTreeNode {
        val node = DefaultMutableTreeNode(Node.Component(component))
        if (path.size >= MAX_DEPTH || !path.add(component)) return node // a cycle, or deep enough: stop
        for (element in component.elements) {
            val elementNode = DefaultMutableTreeNode(Node.Element(element))
            ComponentGraph.componentOf(element, all)?.let { nested ->
                val nestedNode = componentNode(nested, all, path)
                while (nestedNode.childCount > 0) elementNode.add(nestedNode.firstChild as DefaultMutableTreeNode)
            }
            node.add(elementNode)
        }
        if (component.fires.isNotEmpty()) node.add(DefaultMutableTreeNode(Node.Events(LitBundle.message("toolwindow.fires"), component.fires)))
        if (component.listens.isNotEmpty()) node.add(DefaultMutableTreeNode(Node.Events(LitBundle.message("toolwindow.listens"), component.listens)))
        path.remove(component)
        return node
    }

    private fun navigate() {
        val node = tree.lastSelectedPathComponent as? DefaultMutableTreeNode ?: return
        val target: PsiElement? = when (val value = node.userObject) {
            is Node.Component -> value.info.pointer.element
            is Node.Element -> value.element.target?.element ?: value.element.entry.element
            else -> null
        }
        (target as? Navigatable)?.takeIf { it.canNavigate() }?.navigate(true)
    }

    override fun dispose() {}

    private companion object {
        /** Nesting of components shown under their parents' elements (each also has its own top-level node). */
        const val MAX_DEPTH = 4
    }

    private sealed class Node {
        class Component(val info: ComponentInfo) : Node()
        class Element(val element: RegisteredElement) : Node()
        class Events(val label: String, val names: List<String>) : Node()
        class Message(val text: String) : Node()
    }

    private class Renderer : ColoredTreeCellRenderer() {
        override fun customizeCellRenderer(tree: JTree, value: Any?, selected: Boolean, expanded: Boolean, leaf: Boolean, row: Int, hasFocus: Boolean) {
            when (val node = (value as? DefaultMutableTreeNode)?.userObject) {
                is Node.Component -> {
                    icon = AllIcons.Nodes.Class
                    append(node.info.name)
                    append("  " + node.info.fileName, SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is Node.Element -> {
                    icon = AllIcons.Nodes.Tag
                    append("<${node.element.tagName}>")
                    append("  " + (node.element.className ?: "?"), SimpleTextAttributes.GRAYED_ATTRIBUTES)
                }
                is Node.Events -> {
                    icon = AllIcons.Nodes.Lambda
                    append(node.label + " ", SimpleTextAttributes.GRAYED_ATTRIBUTES)
                    append(node.names.joinToString(", "))
                }
                is Node.Message -> append(node.text, SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
        }
    }
}
