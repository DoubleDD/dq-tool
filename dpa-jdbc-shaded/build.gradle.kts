// 数据中台 dpa-jdbc 驱动(原始 fat jar 未做依赖 relocate,内含 Jackson 2.13.2 等)的构建期重定位包。
// 用 Shadow 把 fat jar 内三方依赖全部搬到 com.yunli.dpa.shaded.* 下,再供 common 以 runtimeOnly 引入,
// 避免与 dq-tool 自己的 Jackson 2.20.0 / commons-lang3 3.14.0 等版本冲突。
// 原始 jar 不入库(*.jar 被 .gitignore 忽略),约定放在仓库根目录: dpa-jdbc-1.0-SNAPSHOT-all.jar
plugins {
    java
    id("com.gradleup.shadow")
}

val rawJar = rootProject.layout.projectDirectory.file("dpa-jdbc-1.0-SNAPSHOT-all.jar")

// 原始 jar 单独放一个可解析配置,不进入本工程默认 runtimeClasspath
val rawDpa by configurations.creating {
    isCanBeResolved = true
    isCanBeConsumed = false
}

dependencies {
    rawDpa(files(rawJar))
}

tasks.shadowJar {
    archiveBaseName.set("dpa-jdbc-shaded")
    archiveVersion.set("")
    archiveClassifier.set("")
    configurations.set(listOf(rawDpa))

    // 包重定位:fat jar 自带的依赖全部改名,防止和宿主应用的同名类冲突
    relocate("com.fasterxml.jackson", "com.yunli.dpa.shaded.jackson")
    relocate("com.google", "com.yunli.dpa.shaded.google")
    relocate("org.apache.commons", "com.yunli.dpa.shaded.apachecommons")
    relocate("com.opencsv", "com.yunli.dpa.shaded.opencsv")
    relocate("com.neovisionaries", "com.yunli.dpa.shaded.neovisionaries")
    relocate("javax.annotation", "com.yunli.dpa.shaded.javax.annotation")

    // 驱动 SPI 注册(META-INF/services/java.sql.Driver)必须保留
    mergeServiceFiles()

    doFirst {
        check(rawJar.asFile.isFile) {
            "缺少数据中台 dpa-jdbc 原始 jar: $rawJar (请放到仓库根目录)"
        }
    }
}

// 本工程只产出重定位后的 shadowJar;不需要普通空 jar
tasks.jar {
    enabled = false
}
