pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri(file("local-repo")) }
        google()
        mavenCentral()
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "LiveTranslatePro"

include(":app")
include(":core-common")
include(":core-designsystem")
include(":core-audio")
include(":core-glossary")
include(":core-packs")
include(":core-asr")
include(":core-mt")
include(":core-tts")
include(":core-pipeline")
include(":feature-live")
include(":feature-history")
include(":feature-glossary")
include(":feature-packs")
include(":feature-settings")
include(":feature-diagnostics")
include(":feature-onboarding")
include(":benchmark")
