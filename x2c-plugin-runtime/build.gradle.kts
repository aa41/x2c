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

    testOptions {
        // PublicApiSafetyTest runs the host facades against no-op framework classes.
        unitTests.isReturnDefaultValues = true
        // X2C binds once per process, so every test class needs its own.
        unitTests.all { it.setForkEvery(1) }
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

// JUnit for the two JVM test suites below, which compile outside the Android variants.
val jvmTestLibraries by configurations.creating

dependencies {
    jvmTestLibraries("junit:junit:4.13.2")
    testImplementation("junit:junit:4.13.2")
    api(project(":x2c-runtime"))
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
            "../x2c-plugin-api/src/main/java/dev/x2c/plugin/api/PluginConfigChange.java",
        ),
        layout.projectDirectory.file(
            "src/main/java/dev/x2c/plugin/runtime/PluginSlotAllocator.java",
        ),
        layout.projectDirectory.file(
            "src/main/java/dev/x2c/plugin/runtime/PluginServiceSlots.java",
        ),
        layout.projectDirectory.file(
            "src/coreTest/java/dev/x2c/plugin/runtime/PluginServiceSlotsTest.java",
        ),
        layout.projectDirectory.file(
            "src/main/java/dev/x2c/plugin/runtime/ContainerFamily.java",
        ),
        layout.projectDirectory.file(
            "src/main/java/dev/x2c/plugin/runtime/ConfigChangePolicy.java",
        ),
        layout.projectDirectory.file(
            "src/coreTest/java/dev/x2c/plugin/runtime/PluginSlotAllocatorTest.java",
        ),
    )
    classpath = jvmTestLibraries
    destinationDirectory.set(layout.buildDirectory.dir("runtime-core-test/classes"))
    options.release.set(8)
}

val runtimeCoreTest by tasks.registering(Test::class) {
    group = "verification"
    dependsOn(compileRuntimeCoreTest)
    testClassesDirs = files(compileRuntimeCoreTest.flatMap { it.destinationDirectory })
    classpath = files(compileRuntimeCoreTest.flatMap { it.destinationDirectory }) + jvmTestLibraries
    useJUnit()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

tasks.named("check") {
    dependsOn(runtimeCoreTest)
}

// Verifies the compiler's plugin Activity proxy table against PluginActivity,
// PluginContainerActivity and the compileSdk android.jar. After a compileSdk upgrade, review the
// reported Activity API diff and regenerate the snapshot with -Px2c.updateActivityApi=true.
val compileActivityApiPolicyTest by tasks.registering(JavaCompile::class) {
    source(layout.projectDirectory.dir("src/policyTest/java"))
    classpath = jvmTestLibraries
    destinationDirectory.set(layout.buildDirectory.dir("activity-api-policy-test/classes"))
    options.release.set(8)
}

val activityApiPolicyTest by tasks.registering(Test::class) {
    group = "verification"
    val runtimeJavac = tasks.named<JavaCompile>("compileReleaseJavaWithJavac")
    dependsOn(compileActivityApiPolicyTest, runtimeJavac)
    testClassesDirs = files(compileActivityApiPolicyTest.flatMap { it.destinationDirectory })
    classpath = files(
        compileActivityApiPolicyTest.flatMap { it.destinationDirectory },
        runtimeJavac.flatMap { it.destinationDirectory },
        runtimeJavac.map { it.classpath },
        provider { android.bootClasspath },
    ) + jvmTestLibraries
    useJUnit()
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    val compilerResources = rootProject.layout.projectDirectory.dir(
        "x2c-gradle-plugin/activity-compiler/src/main/resources/dev/x2c/plugin/compiler",
    )
    systemProperty("x2c.policyFile",
        compilerResources.file("plugin-activity-api.txt").asFile.absolutePath)
    systemProperty("x2c.snapshotFile",
        compilerResources.file("activity-api.txt").asFile.absolutePath)
    systemProperty("x2c.updateActivityApi",
        (findProperty("x2c.updateActivityApi") ?: "false").toString())
    inputs.file(compilerResources.file("plugin-activity-api.txt"))
    inputs.file(compilerResources.file("activity-api.txt"))
    inputs.file(compilerResources.file("plugin-reserved-methods.txt"))
    // System properties are task inputs, so -Px2c.updateActivityApi=true always reruns it.
}

tasks.named("check") {
    dependsOn(activityApiPolicyTest)
}
