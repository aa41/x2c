plugins {
    id("com.android.library") version "8.11.1"
    id("dev.x2c.codegen")
}

// Differential test fixture: the same layout XML is inflated by Android's LayoutInflater and by
// X2C-generated code (normal mode keeps the real resources), then both view trees are compared.
// The layouts are the plugin showcase's framework matrix, copied at build time so that module
// stays the single source of truth.
val diffResources = layout.buildDirectory.dir("generated/x2c-diff-res")
val syncDiffResources by tasks.registering(Sync::class) {
    from(rootProject.layout.projectDirectory.dir("fixtures/producer/src/main/res"))
    // Custom Views live in the producer's sources; content.xml belongs to its Activity shell.
    exclude("layout/custom_views.xml", "layout/content.xml")
    into(diffResources)
}

android {
    namespace = "dev.x2c.fixture.inflaterdiff"
    compileSdk = 36

    defaultConfig {
        minSdk = 21
    }

    sourceSets["main"].res.srcDir(diffResources)

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        checkReleaseBuilds = false
    }
}

tasks.named("preBuild") { dependsOn(syncDiffResources) }
tasks.matching { it.name.startsWith("x2cGenerate") }.configureEach { dependsOn(syncDiffResources) }

dependencies {
    api(project(":x2c-runtime"))
}

x2c {
    pluginMode.set(false)
    x2cEnable.set(true)
    generatedPackage.set("dev.x2c.fixture.inflaterdiff.generated")
}
