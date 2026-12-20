pluginManagement {
    repositories {
        mavenCentral()
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("file:///C:/Users/hepburn/.gradle/offline-m2") }
        google()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        mavenCentral()
        maven { url = uri("file:///C:/Users/hepburn/.gradle/offline-m2") }
        google()
    }
}

rootProject.name = "FlowFree"
include(":app")
