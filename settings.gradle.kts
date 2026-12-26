pluginManagement {
    repositories {
        maven("https://jitpack.io")
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
    resolutionStrategy {
        eachPlugin {
            if (requested.id.id == "com.xuncorp.spw.workshop") {
                useModule("com.github.Moriafly.spw-workshop-api:spw-workshop-gradle-plugin:${requested.version}")
            }
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        exclusiveContent {
            forRepository {
                ivy("https://api.nuget.org/v3-flatcontainer/") {
                    patternLayout { artifact("[module]/[revision]/[module].[revision].[ext]") }
                    metadataSources { artifact() }
                }
            }
            filter { includeModule("nuget", "microsoft.ml.onnxruntime.directml") }
        }
        google { content { includeGroupByRegex("androidx\\..*") } }
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        maven("https://jitpack.io")
    }
}

rootProject.name = "spw-lyrics"

// A checkout during CI, a sibling build during development, or the published Maven artifact.
val hooks = listOf(file(".spw-helper"), file("../SPW Hook Helper"))
    .firstOrNull { it.resolve("settings.gradle.kts").isFile }
if (hooks != null) includeBuild(hooks)
else dependencyResolutionManagement.repositories.mavenLocal {
    content { includeModule("io.github.gaboron", "spw-hook-helper") }
}
