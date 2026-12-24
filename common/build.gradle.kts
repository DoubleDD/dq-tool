import org.gradle.api.attributes.Bundling
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage

plugins {
    // 版本在根 build.gradle.kts 统一声明(kotlin 2.4.0)
    kotlin("jvm")
}

group = "com.example"
version = "0.1.3"

kotlin {
    jvmToolchain(25)
}

// 数据中台 dpa-jdbc 驱动:消费 dpa-jdbc-shaded 的 shadow 变体(Bundling=shadowed),
// 不能直接 runtimeOnly(project(...))——那会解析到默认的未重定位普通 jar。
val dpaJdbcShaded = configurations.create("dpaJdbcShaded") {
    isCanBeResolved = true
    isCanBeConsumed = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements.JAR))
        attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.SHADOWED))
    }
}

dependencies {
    add("dpaJdbcShaded", project(":dpa-jdbc-shaded"))
    // 本地 H2 存储 + 连接池(HikariDataSource 暴露在 ServiceEnv 公共 API 上,需 api 传递)
    implementation(libs.h2)
    api(libs.hikari)

    // JSON(null_rules / col_stats / AI 接口);内核统一用 Jackson 2,不依赖 server web 层的 Jackson 3
    implementation(libs.jackson2.module.kotlin)

    // 数据库迁移(Flyway;H2 支持内置于 flyway-core)
    implementation(libs.flyway.core)

    // Excel 导出 / Word 报告模板导出(poi-tl 底层同为 POI)
    implementation(libs.poi.ooxml)
    implementation(libs.poi.tl) {
        // batik 仅用于 SVG 图片转 PNG(SVGConvertor,只在渲染 SVG 图片标签时触达),报告无此场景,排除掉庞大的 batik 链
        exclude(group = "org.apache.xmlgraphics")
    }

    // SSH 隧道(数据源经跳板机连接目标库,本地端口转发)
    implementation(libs.sshj)

    // 入参校验注解:模型类携带 @field:NotNull 等注解,由 server web 层的 hibernate-validator 触发
    compileOnly(libs.jakarta.validation.api)

    // 日志门面(api 暴露:供 server 壳层统一使用)
    api(libs.slf4j.api)

    // 8 个目标数据库 JDBC 驱动(版本与 server 统一在 gradle/libs.versions.toml 管理)
    runtimeOnly(libs.jdbc.mysql)
    runtimeOnly(libs.jdbc.postgresql)
    runtimeOnly(libs.jdbc.mssql)
    runtimeOnly(libs.jdbc.oracle)
    // orai18n:23c 起 ojdbc 移除了部分 NLS 字符集支持,Oracle 老库(ZHS16GBK 等)连接需要,否则报 ORA-17056
    runtimeOnly(libs.jdbc.oracle.nls)
    runtimeOnly(libs.jdbc.dameng)
    runtimeOnly(libs.jdbc.kingbase)
    runtimeOnly(libs.jdbc.oceanbase)
    runtimeOnly(libs.jdbc.highgo)

    // 数据中台 dpa-jdbc 驱动:原始 fat jar 由 dpa-jdbc-shaded 子工程用 Shadow 重定位三方依赖后引入(避免 Jackson 2.13.2 与内核 Jackson 2.20.0 冲突)
    runtimeOnly(files(dpaJdbcShaded))

    // 测试
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.assertj.core)
    testImplementation(libs.mockk)
    testImplementation(libs.testcontainers.junit)
    testImplementation(libs.testcontainers.mysql)
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.mssqlserver)
    // Jackson3KotlinSpikeTest:验证 server web 层(Jackson 3 + hibernate-validator)能直接消费内核 Kotlin 模型
    testImplementation(libs.jackson3.databind)
    testImplementation(libs.jackson3.module.kotlin)
    testImplementation("org.jetbrains.kotlin:kotlin-reflect")
    testImplementation(libs.hibernate.validator)
    testImplementation(libs.logback.classic)
    testRuntimeOnly(libs.tomcat.embed.el)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        freeCompilerArgs.add("-Xjvm-default=all")
    }
}

tasks.test {
    useJUnitPlatform()
    // 显式指定测试 worker 堆:Gradle Test 任务默认仅 512m,全量套件(600+ 用例,含 Testcontainers
    // 端到端与大量 DB_CLOSE_DELAY=-1 的 H2 内存库)会以「Gradle Test Executor N > Java heap space」
    // 失败——不是用例错,是 worker 堆不够。发版铁律要求全量 make test 通过,故必须给足。
    maxHeapSize = "2g"
    testLogging {
        events("passed", "failed", "skipped")
    }
}
