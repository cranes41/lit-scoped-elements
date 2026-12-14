package io.github.litscoped

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.lang.javascript.psi.JSFile
import com.intellij.lang.javascript.psi.ecmal4.JSClass
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.psi.util.PsiTreeUtil

/**
 * Elements published in packages: most ship compiled JavaScript with TypeScript declarations next to it, and imports
 * resolve to the declarations (`button.d.ts`), which say nothing of reactive properties, events, slots or parts.
 * [implementationOf] finds the compiled class (`button.js`) the plugin can read instead.
 */
object LibrarySources {
    private val DECLARATION_FILE = Regex("""\.d\.(m|c)?ts$""")

    /** The class compiled from [cls] when [cls] is declared in a `.d.ts` file and the `.js` next to it defines it; [cls] otherwise. */
    fun implementationOf(cls: JSClass): JSClass {
        val file = cls.containingFile ?: return cls
        if (!DECLARATION_FILE.containsMatchIn(file.name)) return cls
        return CachedValuesManager.getCachedValue(cls) {
            CachedValueProvider.Result.create(findImplementation(cls) ?: cls, PsiModificationTracker.MODIFICATION_COUNT)
        }
    }

    /** True when [cls] is only declared (a `.d.ts` file without a readable implementation). */
    fun isDeclarationOnly(cls: JSClass): Boolean {
        val name = cls.containingFile?.name ?: return false
        return DECLARATION_FILE.containsMatchIn(name) && implementationOf(cls) == cls
    }

    private fun findImplementation(cls: JSClass): JSClass? {
        val name = cls.name ?: return null
        val file = cls.containingFile?.originalFile?.virtualFile ?: return null
        val folder = file.parent ?: return null
        val base = DECLARATION_FILE.replace(file.name, "")
        val psiManager = PsiManager.getInstance(cls.project)
        for (extension in listOf(".js", ".mjs", ".cjs")) {
            val compiled = folder.findChild(base + extension) ?: continue
            val psi = psiManager.findFile(compiled) as? JSFile ?: continue
            PsiTreeUtil.findChildrenOfType(psi, JSClass::class.java).firstOrNull { it.name == name }?.let { return it }
        }
        return null
    }
}

/** A custom element as a `custom-elements.json` manifest describes it (https://github.com/webcomponents/custom-elements-manifest). */
data class ManifestElement(
    val className: String,
    val tagName: String?,
    val description: String?,
    val modulePath: String,
    val properties: List<ManifestProperty>,
    /** Every public field name, reactive or not: what `.name=${…}` can set. */
    val fields: Set<String>,
    val events: List<ManifestItem>,
    val slots: List<ManifestItem>,
    val parts: List<ManifestItem>,
    val cssProperties: List<ManifestItem>,
)

/** A public property of a manifest element; [attribute] is null for a property no attribute sets. */
data class ManifestProperty(val name: String, val attribute: String?, val type: String?, val description: String?, val default: String?)

data class ManifestItem(val name: String, val description: String?, val type: String? = null)

/** A manifest file of a package: [packageRoot] is the folder of its `package.json`. */
class Manifest(
    val file: VirtualFile,
    val packageRoot: VirtualFile,
    val packageName: String?,
    val elements: List<ManifestElement>,
    /** Tags the package defines globally (`custom-element-definition` exports), with the class name. */
    val definitions: Map<String, String>,
)

/**
 * Reads the `custom-elements.json` manifests of packages in `node_modules`: the published description of their
 * elements (properties, attributes, events, slots, CSS parts and custom properties). A package's manifest is the file
 * its `package.json` names in `customElements`, else `custom-elements.json` at its root or in `dist/`.
 */
object CustomElementsManifests {
    private val LOG = logger<CustomElementsManifests>()
    private const val FILE_NAME = "custom-elements.json"
    private val PARSED = Key.create<Pair<Long, Manifest?>>("io.github.litscoped.manifest")

    /** The manifest entry for [cls], a class of a package that publishes a manifest. */
    fun elementFor(cls: JSClass): ManifestElement? {
        val name = cls.name ?: return null
        val file = cls.containingFile?.originalFile?.virtualFile ?: return null
        if (!isInNodeModules(file)) return null
        val manifest = manifestOfPackage(packageRootOf(file) ?: return null) ?: return null
        val candidates = manifest.elements.filter { it.className == name }
        if (candidates.size <= 1) return candidates.firstOrNull()
        val base = baseName(file.name)
        return candidates.firstOrNull { baseName(it.modulePath.substringAfterLast('/')) == base } ?: candidates.first()
    }

    /** The manifests of the packages in `node_modules`. */
    fun all(project: Project): List<Manifest> = ProjectSearch.cached(project, "manifests") {
        val files = FilenameIndex.getVirtualFilesByName(FILE_NAME, GlobalSearchScope.allScope(project))
        files.filter(::isInNodeModules).mapNotNull { file ->
            ProgressManager.checkCanceled()
            val root = packageRootOf(file) ?: return@mapNotNull null
            manifestOfPackage(root)?.takeIf { it.file == file }
        }
    }

    /** Elements of all manifests registered or described with [tagName]. */
    fun elementsForTag(project: Project, tagName: String): List<Pair<Manifest, ManifestElement>> =
        all(project).flatMap { manifest ->
            val defined = manifest.definitions[tagName]
            manifest.elements.filter { it.tagName == tagName || (defined != null && it.className == defined) }.map { manifest to it }
        }

    /** The class [element] describes: in its module, its declarations next to it, or anywhere in the package. */
    fun classOf(project: Project, manifest: Manifest, element: ManifestElement): JSClass? =
        ProjectSearch.cached(project, "manifestClass:${manifest.file.path}:${element.modulePath}:${element.className}") {
            listOfNotNull(findClass(project, manifest, element))
        }.firstOrNull()

    /** The manifest as a PSI file, and the range of `"name"` in it (an event name, for navigation). */
    fun locate(project: Project, manifest: Manifest, name: String): Pair<PsiFile, TextRange>? {
        val psi = PsiManager.getInstance(project).findFile(manifest.file) ?: return null
        val index = psi.text.indexOf("\"$name\"")
        return psi to if (index < 0) TextRange(0, 0) else TextRange(index + 1, index + 1 + name.length)
    }

    private fun findClass(project: Project, manifest: Manifest, element: ManifestElement): JSClass? {
        val psiManager = PsiManager.getInstance(project)
        val module = element.modulePath.removePrefix("./").removePrefix("/")
        val withoutExtension = module.replace(Regex("""\.(d\.)?[mc]?[jt]sx?$"""), "")
        val folders = listOfNotNull(manifest.packageRoot, manifest.file.parent).distinct()
        for (folder in folders) {
            for (extension in listOf(".js", ".mjs", ".d.ts", ".ts")) {
                val file = folder.findFileByRelativePath(withoutExtension + extension) ?: continue
                val psi = psiManager.findFile(file) as? JSFile ?: continue
                PsiTreeUtil.findChildrenOfType(psi, JSClass::class.java).firstOrNull { it.name == element.className }?.let { return it }
            }
        }
        // Module paths often name the sources, which are not published: look for the class in the package, in a file
        // of the same name (compiled code or declarations).
        var found: JSClass? = null
        val wanted = baseName(withoutExtension.substringAfterLast('/'))
        VfsUtilCore.iterateChildrenRecursively(manifest.packageRoot, { it.name != "node_modules" }) { file ->
            ProgressManager.checkCanceled()
            if (!file.isDirectory && SCRIPT.containsMatchIn(file.name) && baseName(file.name) == wanted) {
                val psi = psiManager.findFile(file) as? JSFile
                found = psi?.let { PsiTreeUtil.findChildrenOfType(it, JSClass::class.java).firstOrNull { c -> c.name == element.className } }
            }
            found == null
        }
        return found
    }

    private val SCRIPT = Regex("""\.(d\.)?[mc]?[jt]s$""")

    private fun isInNodeModules(file: VirtualFile): Boolean = "/node_modules/" in file.path

    private fun baseName(fileName: String): String = fileName.replace(Regex("""(\.d)?\.[mc]?[jt]sx?$"""), "")

    /** The nearest folder with a `package.json`, not leaving `node_modules`. */
    fun packageRootOf(file: VirtualFile): VirtualFile? {
        var folder = if (file.isDirectory) file else file.parent
        while (folder != null && folder.name != "node_modules") {
            if (folder.findChild("package.json") != null) return folder
            folder = folder.parent
        }
        return null
    }

    /** The package name in [root]'s `package.json`. */
    fun packageName(root: VirtualFile): String? =
        readJson(root.findChild("package.json") ?: return null)?.string("name")

    /**
     * How code imports [file] of a package in `node_modules`: the package name when [file] is its entry point (`main`,
     * `module`, `types`, or the declarations of one), `name/path/file.js` otherwise.
     */
    fun importSpecifier(file: VirtualFile): String? {
        if (!isInNodeModules(file)) return null
        val root = packageRootOf(file) ?: return null
        val packageJson = root.findChild("package.json")?.let(::readJson)
        val name = packageJson?.string("name") ?: root.name
        val relative = VfsUtilCore.getRelativePath(file, root) ?: return null
        val entries = listOf("types", "typings", "module", "main")
            .mapNotNull { packageJson?.string(it)?.removePrefix("./") }
            .map(::baseNameWithFolder)
        if (baseNameWithFolder(relative) in entries) return name
        return "$name/" + relative.replace(Regex("""(\.d)?\.[mc]?tsx?$"""), ".js")
    }

    private fun baseNameWithFolder(path: String): String = path.replace(Regex("""(\.d)?\.[mc]?[jt]sx?$"""), "")

    private fun manifestOfPackage(root: VirtualFile): Manifest? {
        val packageJson = root.findChild("package.json")?.let(::readJson)
        val declared = packageJson?.string("customElements")?.let { root.findFileByRelativePath(it.removePrefix("./")) }
        val file = declared ?: root.findChild(FILE_NAME) ?: root.findFileByRelativePath("dist/$FILE_NAME") ?: return null
        file.getUserData(PARSED)?.let { (stamp, manifest) -> if (stamp == file.modificationStamp) return manifest }
        val manifest = runCatching { parse(file, root, packageJson?.string("name")) }
            .onFailure { LOG.debug("Unreadable manifest ${file.path}", it) }
            .getOrNull()
        file.putUserData(PARSED, file.modificationStamp to manifest)
        return manifest
    }

    private fun readJson(file: VirtualFile): JsonObject? = runCatching {
        JsonParser.parseString(VfsUtilCore.loadText(file)).asJsonObject
    }.getOrNull()

    private fun parse(file: VirtualFile, root: VirtualFile, packageName: String?): Manifest {
        val json = JsonParser.parseString(VfsUtilCore.loadText(file)).asJsonObject
        val elements = mutableListOf<ManifestElement>()
        val definitions = LinkedHashMap<String, String>()
        for (module in json.array("modules")) {
            val moduleObject = module as? JsonObject ?: continue
            val path = moduleObject.string("path") ?: continue
            for (declaration in moduleObject.array("declarations")) {
                val element = (declaration as? JsonObject)?.let { element(it, path) } ?: continue
                elements += element
            }
            for (export in moduleObject.array("exports")) {
                val exportObject = export as? JsonObject ?: continue
                if (exportObject.string("kind") != "custom-element-definition") continue
                val tag = exportObject.string("name") ?: continue
                val className = exportObject.obj("declaration")?.string("name") ?: continue
                definitions[tag] = className
            }
        }
        return Manifest(file, root, packageName, elements, definitions)
    }

    private fun element(declaration: JsonObject, modulePath: String): ManifestElement? {
        if (declaration.string("kind") != "class") return null
        val name = declaration.string("name") ?: return null
        val tagName = declaration.string("tagName")
        if (declaration.bool("customElement") != true && tagName == null) return null

        val attributesByField = HashMap<String, String>()
        for (attribute in declaration.array("attributes")) {
            val attributeObject = attribute as? JsonObject ?: continue
            val field = attributeObject.string("fieldName") ?: continue
            attributeObject.string("name")?.let { attributesByField[field] = it }
        }
        val properties = mutableListOf<ManifestProperty>()
        val fields = LinkedHashSet<String>()
        for (member in declaration.array("members")) {
            val memberObject = member as? JsonObject ?: continue
            if (memberObject.string("kind") != "field" || memberObject.bool("static") == true) continue
            val privacy = memberObject.string("privacy")
            val fieldName = memberObject.string("name") ?: continue
            if (privacy == "private" || privacy == "protected" || fieldName.startsWith("#") || fieldName.startsWith("_")) continue
            fields += fieldName
            val attribute = memberObject.string("attribute") ?: attributesByField[fieldName]
            // A field the manifest gives no attribute for may still be a property set from code: keep it as one.
            properties += ManifestProperty(
                fieldName, attribute, memberObject.obj("type")?.string("text"),
                memberObject.string("description")?.takeIf { it.isNotBlank() }, memberObject.string("default"),
            )
        }
        return ManifestElement(
            className = name,
            tagName = tagName,
            description = (declaration.string("description") ?: declaration.string("summary"))?.takeIf { it.isNotBlank() },
            modulePath = modulePath,
            properties = properties,
            fields = fields,
            events = items(declaration, "events"),
            slots = items(declaration, "slots"),
            parts = items(declaration, "cssParts"),
            cssProperties = items(declaration, "cssProperties"),
        )
    }

    private fun items(declaration: JsonObject, key: String): List<ManifestItem> = declaration.array(key).mapNotNull { item ->
        val itemObject = item as? JsonObject ?: return@mapNotNull null
        val name = itemObject.string("name") ?: return@mapNotNull null
        ManifestItem(name, itemObject.string("description")?.takeIf { it.isNotBlank() }, itemObject.obj("type")?.string("text"))
    }

    private fun JsonObject.string(key: String): String? = get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private fun JsonObject.bool(key: String): Boolean? =
        get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

    private fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject

    private fun JsonObject.array(key: String): List<JsonElement> = (get(key) as? JsonArray)?.toList().orEmpty()
}
