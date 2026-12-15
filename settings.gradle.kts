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
        google()
        if (providers.environmentVariable("VYNKOR_ROBOLECTRIC_REPO1").orNull == "1") {
            exclusiveContent {
                forRepository {
                    maven("https://repo1.maven.org/maven2/")
                }
                filter {
                    includeModule("org.robolectric", "nativeruntime-dist-compat")
                }
            }
        }
        mavenCentral()
    }
}

rootProject.name = "vynkor-client-android"
include(":app")
