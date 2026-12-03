plugins {
    id("com.android.library") version "8.11.1"
    `maven-publish`
}

android {
    namespace = "dev.x2c.plugin.runtime"
    compileSdk = 36

    defaultConfig {
        minSdk = 21
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    lint {
        checkReleaseBuilds = false
    }

    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("pluginRuntime") {
                from(components["release"])
                artifactId = "x2c-plugin-runtime"
            }
        }
    }
}

dependencies {
    implementation(project(":x2c-runtime"))
    api(project(":x2c-plugin-api"))
    api(project(":x2c-plugin-loader"))
}

val compileRuntimeCoreTest by tasks.registering(JavaCompile::class) {
    source(
        layout.projectDirectory.file(
            "../x2c-plugin-api/src/main/java/dev/x2c/plugin/api/PluginLaunchMode.java",
        ),
        layout.projectDirectory.file(
            "../x2c-plugin-api/src/main/java/dev/x2c/plugin/api/PluginWindowProfile.java",
        ),
        layout.projectDirectory.file(
            "src/main/java/dev/x2c/plugin/runtime/PluginSlotAllocator.java",
        ),
        layout.projectDirectory.file(
            "src/test/java/dev/x2c/plugin/runtime/PluginSlotAllocatorTest.java",
        ),
    )
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("runtime-core-test/classes"))
    options.release.set(8)
}

val runtimeCoreTest by tasks.registering(JavaExec::class) {
    group = "verification"
    dependsOn(compileRuntimeCoreTest)
    classpath = files(compileRuntimeCoreTest.flatMap { it.destinationDirectory })
    mainClass.set("dev.x2c.plugin.runtime.PluginSlotAllocatorTest")
}

tasks.named("check") {
    dependsOn(runtimeCoreTest)
}

// Verifies the compiler's plugin Activity proxy table against PluginActivity,
// PluginContainerActivity and the compileSdk android.jar. After a compileSdk upgrade, review the
// reported Activity API diff and regenerate the snapshot with -Px2c.updateActivityApi=true.
val compileActivityApiPolicyTest by tasks.registering(JavaCompile::class) {
    source(layout.projectDirectory.dir("src/policyTest/java"))
    classpath = files()
    destinationDirectory.set(layout.buildDirectory.dir("activity-api-policy-test/classes"))
    options.release.set(8)
}

val activityApiPolicyTest by tasks.registering(JavaExec::class) {
    group = "verification"
    val runtimeJavac = tasks.named<JavaCompile>("compileReleaseJavaWithJavac")
    dependsOn(compileActivityApiPolicyTest, runtimeJavac)
    classpath = files(
        compileActivityApiPolicyTest.flatMap { it.destinationDirectory },
        runtimeJavac.flatMap { it.destinationDirectory },
        runtimeJavac.map { it.classpath },
        provider { android.bootClasspath },
    )
    mainClass.set("dev.x2c.plugin.runtime.ActivityApiPolicyTest")
    val compilerResources = rootProject.layout.projectDirectory.dir(
        "x2c-gradle-plugin/activity-compiler/src/main/resources/dev/x2c/plugin/compiler",
    )
    args(
        compilerResources.file("plugin-activity-api.txt").asFile.absolutePath,
        compilerResources.file("activity-api.txt").asFile.absolutePath,
        (findProperty("x2c.updateActivityApi") ?: "false").toString(),
    )
}

tasks.named("check") {
    dependsOn(activityApiPolicyTest)
}
