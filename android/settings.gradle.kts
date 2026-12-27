pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "ActivityBridge"
// :app = Activity launcher (gr.seemsfunny.activitybridge), unchanged.
// :zelda = standalone Ζelda app (gr.seemsfunny.zelda), rebuilt from scratch.
include(":app")
include(":zelda")
