// 糖然科技 TangranTech —— 独立 Slimefun 附属插件构建脚本
// 双线兼容构建：同一份源码编译两个产物
//   - 默认（legacy）：Paper 1.21.x API + Slimefun4-347d926，Java 21 → TangranTech-<v>-standalone.jar
//   - mc26（modern）：Paper 26.3 API   + Slimefun-8c866e3，  Java 25 → TangranTech-<v>-standalone-mc26.jar
// 仅依赖 Paper API 与本地 Slimefun jar，不联网下载 Slimefun。
import org.gradle.api.attributes.java.TargetJvmVersion

plugins {
    java
}

group = "com.tangran"
version = "2.2.0-standalone"

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(21))
}

tasks.compileJava {
    options.encoding = "UTF-8"
    // 目标服务端为 1.21.x（Paper 要求 Java 21），编译基线直接取 21。
    options.release.set(21)
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

tasks.withType<Javadoc>().configureEach {
    options.encoding = "UTF-8"
}

// ---------------------------------------------------------------------------
// mc26 源集：与 main 编译同一份源码，只是依赖与基线换成 26.3 / Java 25。
// 若某处 API 在两代间分叉，放 src/mc26/java 覆写（同包同类名，源集后写者胜）。
// ---------------------------------------------------------------------------
val mc26 = sourceSets.create("mc26") {
    java {
        srcDir("src/main/java")
        srcDir("src/mc26/java")
    }
    resources {
        srcDir("src/main/resources")
    }
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    // ===== legacy（1.21.x / Java 21）=====
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    // @Nullable/@NotNull 仅用于标注可空契约，编译期可见即可，不打入产物
    compileOnly("org.jetbrains:annotations:24.1.0")
    // 本地 Slimefun 依赖（compileOnly，运行期由服务器提供）
    compileOnly(files("libs/Slimefun4-347d926-Beta.jar"))
    // LuckPerms 官方 API：只编译用，运行期由服务端插件提供（plugin.yml 里 softdepend）
    compileOnly("net.luckperms:api:5.4")
    // SQLite JDBC：服务端不提供驱动，必须自带 → 打进产物（运行期用 DriverManager 连库）。
    // slf4j 由服务端提供（Paper 自带 2.x），不打进产物以免与平台日志实现冲突。
    implementation("org.xerial:sqlite-jdbc:3.47.1.0") {
        exclude(group = "org.slf4j")
    }

    // ===== mc26（26.3 / Java 25）=====
    "mc26CompileOnly"("io.papermc.paper:paper-api:26.3.build.273-stable")
    "mc26CompileOnly"("org.jetbrains:annotations:24.1.0")
    "mc26CompileOnly"(files("libs/Slimefun-8c866e3-Beta.jar"))
    "mc26CompileOnly"("net.luckperms:api:5.4")
    "mc26Implementation"("org.xerial:sqlite-jdbc:3.47.1.0") {
        exclude(group = "org.slf4j")
    }
}

// paper-api 只发布单一 JVM variant，显式指定以正常选中依赖。
configurations.compileClasspath {
    attributes {
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 21)
    }
}
configurations.matching { it.name == "mc26CompileClasspath" }.configureEach {
    attributes {
        attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
    }
}

// mc26 编译单独走 Java 25 工具链（Gradle 9.1+ 支持 Java 25）。
tasks.named<JavaCompile>("compileMc26Java") {
    javaCompiler.set(
        javaToolchains.compilerFor {
            languageVersion.set(JavaLanguageVersion.of(25))
        }
    )
    options.encoding = "UTF-8"
    options.release.set(25)
}

// 把 content/ 下的内容 YAML 与数据文件一并打入 jar（插件运行期从自身资源读取）。
val contentFiles = listOf(
    "groups.yml", "recipe_types.yml", "items.yml", "machines.yml", "mob_drops.yml",
    "recipe_machines.yml", "mb_machines.yml", "template_machines.yml", "menus.yml",
    "generators.yml", "mat_generators.yml", "super_multi_block_machines.yml",
    // 新增 content 时必须加进这个白名单，否则不会拷进 jar，
    // 运行期 plugin.getResource() 拿不到 → 对应 loader 读到空配置（静默失效）
    "geo_resources.yml", "super_mb_machine.yml"
)

tasks.processResources {
    filteringCharset = "UTF-8"
    from(rootProject.projectDir.resolve("content")) {
        include(contentFiles)
        include("data/**")
        into("") // 置于 jar 根目录
    }
}

// mc26 的资源处理：plugin.yml（src/main/resources）+ 同一份 content 文件
tasks.named<ProcessResources>("processMc26Resources") {
    filteringCharset = "UTF-8"
    from(rootProject.projectDir.resolve("content")) {
        include(contentFiles)
        include("data/**")
        into("")
    }
}

// sqlite-jdbc 打包时排除冷门平台原生库（两个产物共用这份清单）。
val sqliteExcludes = listOf(
    "org/sqlite/native/Linux-Android/**",
    "org/sqlite/native/FreeBSD/**",
    "org/sqlite/native/Linux/arm/**",
    "org/sqlite/native/Linux/armv7/**",
    "org/sqlite/native/Linux/ppc64/**",
    "org/sqlite/native/Linux/riscv64/**",
    "org/sqlite/native/Linux/x86/**",
    "org/sqlite/native/Linux-Musl/x86/**",
    "org/sqlite/native/Windows/aarch64/**",
    "META-INF/maven/**",
    "META-INF/LICENSE*",
    "META-INF/NOTICE*"
)

tasks.jar {
    archiveBaseName.set("TangranTech")
    archiveVersion.set(project.version.toString())
    archiveClassifier.set("")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE

    // 把 sqlite-jdbc 的类与原生库打进产物（服务端不会提供 SQLite 驱动）。
    from({ configurations.runtimeClasspath.get().map { zipTree(it) } })
    exclude(sqliteExcludes)
}

// mc26 产物：同源编译 + 同样的 sqlite 打包策略
tasks.register<Jar>("mc26Jar") {
    archiveBaseName.set("TangranTech")
    archiveVersion.set(project.version.toString())
    archiveClassifier.set("mc26")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    dependsOn(tasks.named("mc26Classes"))
    from(mc26.output)
    from({ configurations.getByName("mc26RuntimeClasspath").map { zipTree(it) } })
    exclude(sqliteExcludes)
}

tasks.build {
    dependsOn(tasks.jar)
    dependsOn(tasks.named("mc26Jar"))
}
