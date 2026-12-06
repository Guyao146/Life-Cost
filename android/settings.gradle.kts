// CI 环境（GitHub Actions）直连官方源；本地（国内网络）走阿里云镜像加速
// 注意：pluginManagement 块先于脚本主体执行，isCi 需在各块内单独声明
pluginManagement {
    val isCi = System.getenv("CI") != null
    repositories {
        if (!isCi) {
            maven { url = uri("https://maven.aliyun.com/repository/google") }
            maven { url = uri("https://maven.aliyun.com/repository/central") }
            maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    val isCi = System.getenv("CI") != null
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (!isCi) {
            maven { url = uri("https://maven.aliyun.com/repository/google") }
            maven { url = uri("https://maven.aliyun.com/repository/central") }
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "LifeCost"
include(":app")
