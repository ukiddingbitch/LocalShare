pluginManagement { repositories { gradlePluginPortal(); mavenCentral() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { mavenCentral() } }
rootProject.name = "LocalShareDesktop"
val shared = providers.gradleProperty("localshare.androidRoot").orNull?.let(::file) ?: file("../android")
val bundled = file("shared/core")
include(":core")
project(":core").projectDir = if (bundled.isDirectory) bundled else shared.resolve("core")
