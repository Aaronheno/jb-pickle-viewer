import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("java")
    id("org.jetbrains.intellij.platform")
}

group = "io.github.aaronheno"
version = "0.1.1"

java {
    toolchain { languageVersion = JavaLanguageVersion.of(21) }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    intellijPlatform {
        // Oldest supported IDE: its classes are Java 21, and a plugin built against it also loads in newer IDEs.
        intellijIdeaCommunity("2025.2.6.5")
        testFramework(TestFrameworkType.Platform)
        pluginVerifier()
    }
}

intellijPlatform {
    // No @NotNull instrumentation or GUI forms here, so skip the extra toolchain it needs.
    instrumentCode = false
    pluginVerification {
        ides {
            recommended()
        }
    }
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "252"
            untilBuild = provider { null }
        }
    }
}
