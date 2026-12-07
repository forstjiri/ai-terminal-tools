import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.gradle.api.tasks.compile.JavaCompile
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.2.21"
    id("org.jetbrains.intellij.platform") version "2.12.0"
}

group = "io.github.forstjiri"
version = "0.7.6"

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

val platformVersion = providers.gradleProperty("platformVersion").getOrElse("2025.1")
val platformType = providers.gradleProperty("platformType").getOrElse("IU")

dependencies {
    intellijPlatform {
        when (platformType.uppercase()) {
            "IC", "IU" -> intellijIdea(platformVersion)
            "PY"       -> pycharm(platformVersion)
            "WS"       -> webstorm(platformVersion)
            "GO"       -> goland(platformVersion)
            "PS"       -> phpstorm(platformVersion)
            "RM"       -> rubymine(platformVersion)
            "RD"       -> rider(platformVersion)
            "CL"       -> clion(platformVersion)
            "DG"       -> datagrip(platformVersion)
            else       -> intellijIdea(platformVersion)
        }
        bundledPlugin("org.jetbrains.plugins.terminal")
        testFramework(TestFrameworkType.Platform)
    }

    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    pluginVerification {
        ides {
            create(platformType, platformVersion)
        }
    }

    publishing {
        token.set(providers.environmentVariable("PUBLISH_TOKEN"))
        channels.set(listOf("default"))
    }

    signing {
        certificateChain.set(providers.environmentVariable("CERTIFICATE_CHAIN"))
        privateKey.set(providers.environmentVariable("PRIVATE_KEY"))
        password.set(providers.environmentVariable("PRIVATE_KEY_PASSWORD"))
    }

    pluginConfiguration {
        id = "io.github.forstjiri.aiterminaltool"
        name = "OpenCode / Claude Code / Pi / Codex TUI integration"
        version = project.version.toString()
        description = """
            Use your favorite TUI AI coding agent inside IntelliJ with superpowers!

            <p>
              🛠️ There are many tools that integrate OpenCode, Claude Code, Pi, or Codex, but complex GUIs never perfectly mirror TUI functionality. On the flip side, pure TUI tools often lack seamless interaction between the IDE and the terminal.
              <br><br>
              💡 To bridge this gap, I forked <a href="https://github.com/Q-110/ai-terminal-tools">🍴 this</a> Chinese plugin, translated it, and modified it for a comfortable, seamless workflow. Feedback is highly welcome!
            </p>
            
            <h4>✨ Features</h4>
            <ul>
              <li>🎯 <strong>Jump to code:</strong> Instantly jump from terminal or console file references to exact editor locations, including line numbers and ranges.</li>
              <li>📤 <strong>Send context:</strong> Easily send editor selections, file paths, dragged files, and console error blocks directly to your active OpenCode, Claude Code, Pi, or Codex terminal.</li>
              <li>🔍 <strong>Diff review:</strong> Review file changes from each OpenCode, Claude Code, Pi, or Codex turn side-by-side using the native IntelliJ diff window.</li>
              <li>↩️ <strong>One-click revert:</strong> Instantly revert AI changes and append the context to your next message.</li>
              <li>📝 <strong>Generate commit messages:</strong> Generate concise commit messages from selected files in the Commit panel, with a configurable AI tool, model, and custom prompt.</li>
              <li>🔔 <strong>Post-turn actions:</strong> Run custom commands automatically after a turn ends (e.g., play sounds using <code>pw-play</code>).</li>              
            </ul>
        """.trimIndent()
        changeNotes = """
            Fix Send Diagnostic to AI Terminal availability by reading document diagnostic highlighters.

            Add arrow overlays for Markdown and OSC 8 links to local files (e.g. OpenCode plans in ~/.opencode/plan), with file-name fallback outside the project.

            Fix file references followed by a sentence period, blocked turn events on the single-threaded event server, the OpenCode V2 scan fallback for turns without write events, snapshots now captured via synchronous execute.before/after tool hooks, and console error inlays rescheduled from write actions.
        """.trimIndent()

        ideaVersion {
            sinceBuild = "251"
        }
    }
}
