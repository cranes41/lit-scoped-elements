import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import java.time.Duration

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "io.github.litscoped"
version = providers.gradleProperty("pluginVersion").get()

kotlin {
    jvmToolchain(25)
    compilerOptions {
        // Don't generate bridges to the default methods of platform interfaces (e.g. ToolWindowFactory) in classes
        // that implement them: the Plugin Verifier reports those bridges as uses of deprecated or experimental API.
        jvmDefault = org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode.NO_COMPATIBILITY
    }
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        val localIde = providers.gradleProperty("localIdePath").orNull
        if (localIde != null && file(localIde).exists()) {
            local(localIde)
        } else {
            webstorm(providers.gradleProperty("platformVersion"))
        }
        bundledPlugin("JavaScript")
        testFramework(TestFrameworkType.Platform)
    }
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.opentest4j:opentest4j:1.3.0")
    // The Starter dependencies (src/testUi) are added by the IntelliJ Platform plugin; Kodein, used to
    // configure Starter, is only a runtime dependency of theirs.
    "testUiImplementation"("org.kodein.di:kodein-di-jvm:7.26.1")
    // Starter brings the JUnit Vintage engine, which needs JUnit 4 on the classpath.
    "testUiRuntimeOnly"("junit:junit:4.13.2")
    // Starter runs the tests on this classpath, outside the IDE: it needs a Kotlin standard library at least as recent
    // as the compiler (the IDE's own one is older), ahead of the IDE libraries the task appends.
    "testUiImplementation"("org.jetbrains.kotlin:kotlin-stdlib:2.4.21")
}

intellijPlatform {
    pluginConfiguration {
        version = providers.gradleProperty("pluginVersion")
        changeNotes = providers.fileContents(layout.projectDirectory.file("CHANGE_NOTES.html")).asText
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
    }
    buildSearchableOptions = false
}

// `./gradlew runIde` opens the sample Lit project in the sandbox IDE.
// With `-Pscreenshots`, a development-only tour (src/screenshots) runs on a copy of it instead, writes the
// Marketplace screenshots to build/screenshots, and exits. The published plugin never contains it.
val screenshots = providers.gradleProperty("screenshots").isPresent
if (screenshots) {
    sourceSets.main {
        kotlin.srcDir("src/screenshots/kotlin")
        resources.srcDir("src/screenshots/resources")
    }
}
// The sample project shared by the JetBrains and VS Code plugins, next to this repository.
val sampleProject = layout.projectDirectory.dir("../sample-project")

// Outside the git repository, so the IDE doesn't report a nested VCS root.
val screenshotProject = provider { File(System.getProperty("java.io.tmpdir"), "lit-components") }
val prepareScreenshotProject by tasks.registering(Exec::class) {
    // rsync never descends into the node_modules link, so the real folder can't be touched.
    val source = sampleProject.asFile.absolutePath
    val target = screenshotProject.get().absolutePath
    commandLine(
        "sh", "-c",
        "mkdir -p '$target' && rsync -a --delete --exclude node_modules '$source/' '$target/' " +
            "&& ln -sfn '$source/node_modules' '$target/node_modules'",
    )
}
tasks.runIde {
    if (screenshots) {
        dependsOn(prepareScreenshotProject)
        args(screenshotProject.get().absolutePath)
        jvmArgs(
            "-Dlit.screenshots.dir=${layout.buildDirectory.dir("screenshots").get().asFile.absolutePath}",
            "-Didea.trust.all.projects=true",
            "-Dide.show.tips.on.startup.default.value=false",
            "-Djb.consents.confirmation.enabled=false",
            "-Djb.privacy.policy.text=<!--999.999-->",
            "-Didea.fatal.error.notification=disabled",
        )
    } else {
        args(sampleProject.asFile.absolutePath)
    }
}

// `./gradlew testUi`: UI tests (src/testUi) that start a real WebStorm with the built plugin zip through the
// IntelliJ Starter + Driver framework and drive it on a temporary copy of the sample project. Not part of `test`/`check`.
// -PuiTestIdePath=/path/to/WebStorm.app runs them against an installed IDE instead of downloading `platformVersion`.
tasks.named<Test>("testUi") {
    systemProperty("lit.sampleProject", sampleProject.asFile.absolutePath)
    systemProperty("lit.uiTest.dir", layout.buildDirectory.dir("ui-test").get().asFile.absolutePath)
    providers.gradleProperty("uiTestIdePath").orNull?.let { systemProperty("lit.uiTest.idePath", it) }
    timeout = Duration.ofMinutes(30)
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = providers.gradleProperty("uiTestVerbose").isPresent
    }
}

// SampleProjectTest reads the sample sources: changing them must rerun the tests.
// It is skipped when the sample project is missing (a clone of this repository alone).
tasks.test {
    inputs.files(sampleProject.dir("src").asFileTree).withPropertyName("sampleProject").optional()
    systemProperty("lit.sampleProject", sampleProject.asFile.absolutePath)
}
