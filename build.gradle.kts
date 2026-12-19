plugins {
    java
    id("com.gradleup.shadow") version "9.6.1"
    id("com.diffplug.spotless") version "8.10.4"
}

group = "com.ccnr"
version = "0.3.0"

val velocityVersion = "3.4.0"
val gsonVersion = "2.11.0"
val limboApiVersion = "1.1.26"

// 内置的 LimboAPI 实现 jar：只进 shadowJar，不进编译/运行 classpath（其类文件是 Java 25 版本）。
val embeddedLimbo = configurations.create("embeddedLimbo")

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://maven.elytrium.net/repo/")
}

dependencies {
    compileOnly("com.velocitypowered:velocity-api:$velocityVersion")

    // 虚拟世界等待室：玩家在代理进程内的 limbo 里看到可点击设备码提示，验证后无缝进游戏服。
    // API 只参与编译；LimboAPI 的实现 jar 直接打进本插件（见 libs/），不再要求服务器单独安装 LimboAPI。
    compileOnly("net.elytrium.limboapi:api:$limboApiVersion")
    embeddedLimbo(files("libs/limboapi-1.2.0.jar"))

    // Casdoor 直连：Java 11+ HttpClient（JDK 内置）+ Gson 解析 JSON。
    implementation("com.google.code.gson:gson:$gsonVersion")

    compileOnly("org.slf4j:slf4j-api:2.0.13")
    compileOnly("jakarta.inject:jakarta.inject-api:2.0.1")

    // 测试需要看到 Velocity API 类型（如构造 MaintenanceGate 时的 ProxyServer 参数）
    testImplementation("com.velocitypowered:velocity-api:$velocityVersion")
    testImplementation("org.slf4j:slf4j-api:2.0.13")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.13")
    testImplementation(platform("org.junit:junit-bom:5.10.3"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Werror"))
    options.encoding = "UTF-8"
}

tasks.test {
    useJUnitPlatform()
}

spotless {
    java {
        target("src/**/*.java")
        googleJavaFormat("1.24.0")
        licenseHeaderFile("gradle/spotless/license-header.txt")
        trimTrailingWhitespace()
        endWithNewline()
    }
}

tasks.shadowJar {
    archiveClassifier.set("")
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    // Gson 是唯一打包依赖，重定位避免与其它插件的 gson 冲突。
    relocate("com.google.gson", "com.ccnr.libs.gson")
    mergeServiceFiles()
    exclude("META-INF/LICENSE.txt")
    // 内置 LimboAPI：把实现 jar 的类与资源合并进来，但去掉它自己的插件描述，避免覆盖本插件的 velocity-plugin.json。
    from(embeddedLimbo.map { zipTree(it) }) {
        exclude("velocity-plugin.json")
        exclude("META-INF/MANIFEST.MF")
    }
}
