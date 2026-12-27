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
        mavenCentral()
    }
}
rootProject.name = "TuMeManque"
include(":app")
include(":admin")
include(":voice")
include(":transfert")
include(":statut")
include(":journal")
include(":srvcore")
include(":server")
include(":server2")
