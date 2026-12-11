import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

// chasm is consumed as raw prebuilt klibs from the checked-in chasmWasmJsDistr directory
// instead of a Maven repository.
val chasmVersion = "2.4.0-SNAPSHOT"

val chasmKlibs = fileTree(rootProject.file("chasmWasmJsDistr")) {
    include("*-wasm-js-$chasmVersion.klib")
}

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
        binaries.executable()
    }

    sourceSets {
        // chasm is only used from wasmJsMain. The klib files carry no Gradle metadata, so
        // transitive dependencies cannot be resolved automatically — instead, all chasm
        // klibs from chasmWasmJsDistr are added as file dependencies (they form a closed
        // dependency group: nothing outside chasm is referenced by them).
        wasmJsMain.dependencies {
            implementation(chasmKlibs)
            // not a chasm artifact: still resolved from Maven Central
            implementation("com.michael-bull.kotlin-result:kotlin-result:2.2.0")
        }
    }
}

// Resolves the skiko resource jar (skiko.mjs / skiko.wasm) that the guest's
// import-object.mjs loads natively in the browser.
val skikoAssets = configurations.create("skikoAssets") {
    isCanBeConsumed = false
    isCanBeResolved = true
    attributes {
        attribute(Attribute.of("org.gradle.category", String::class.java), "library")
        attribute(Attribute.of("org.gradle.jvm.environment", String::class.java), "non-jvm")
        attribute(Attribute.of("org.gradle.usage", String::class.java), "skiko-runtime")
        attribute(Attribute.of("org.jetbrains.kotlin.klib.packaging", String::class.java), "non-packed")
        attribute(KotlinPlatformType.attribute, KotlinPlatformType.wasm)
        attribute(Attribute.of("org.jetbrains.kotlin.wasm.target", String::class.java), "js")
    }
}

dependencies {
    skikoAssets("org.jetbrains.skiko:skiko-wasm-js:0.156.1")
}

val assembleChasmDist = tasks.register<Copy>("assembleChasmDist") {
    group = "chasm"
    description = "Assembles a browser-servable dist: chasm driver + the real compose guest glue + guest wasm."

    dependsOn(
        ":chasmWasm:wasmJsDevelopmentExecutableCompileSync",
        ":webApp:wasmJsProductionExecutableCompileSync",
        ":kotlinWasmNpmInstall",
    )

    into(layout.buildDirectory.dir("chasm-dist"))

    // the chasm driver (this project's wasmJs executable + its glue)
    from(layout.buildDirectory.dir("compileSync/wasmJs/main/developmentExecutable/kotlin"))

    // hand-written host page: index.html + bootstrap.js
    from("dist")

    // the compose guest: its real JS glue (the wasm is produced by translateGuestWasmToExnref)
    from(project(":webApp").layout.buildDirectory.dir("compileSync/wasmJs/main/productionExecutable/optimized")) {
        include(
            "KMPWasmTest-webApp.import-object.mjs",
            "KMPWasmTest-webApp.js-builtins.mjs",
        )
        into("guest")
    }

    // skiko glue + wasm, running natively in the browser (not inside chasm)
    from({ skikoAssets.files.map { zipTree(it) } }) {
        include("skiko.mjs", "skiko.wasm")
        into("guest")
    }

    // @js-joda/core ESM bundle, needed by the guest import-object.mjs (resolved via import map)
    from(rootProject.file("build/wasm/node_modules/@js-joda/core/dist/js-joda.esm.js")) {
        into("npm")
        rename { "js-joda-core.mjs" }
    }
}

// Kotlin/Wasm compiles exception handling with the legacy try/catch opcodes, which
// chasm 2.4.0 cannot decode (it supports the final try_table/exnref form instead).
// Binaryen's --translate-to-exnref pass rewrites the guest into the final form.
val guestWasmInput = project(":webApp").layout.buildDirectory.file(
    "compileSync/wasmJs/main/productionExecutable/optimized/KMPWasmTest-webApp.wasm",
)

val translateGuestWasmToExnref = tasks.register<Exec>("translateGuestWasmToExnref") {
    group = "chasm"
    description = "Rewrites the guest compose wasm from legacy try/catch to try_table/exnref for chasm."
    dependsOn(":webApp:wasmJsProductionExecutableCompileSync")

    val binaryenRoot = File(System.getProperty("user.home")).resolve(".gradle/binaryen")
    val wasmOpt = binaryenRoot.listFiles()
        ?.filter { it.isDirectory && it.name.startsWith("binaryen-version_") }
        ?.maxByOrNull { it.name.removePrefix("binaryen-version_").toIntOrNull() ?: 0 }
        ?.resolve("bin/wasm-opt")
        ?: error("wasm-opt not found in $binaryenRoot")

    inputs.file(guestWasmInput)
    outputs.file(layout.buildDirectory.file("chasm-dist/guest/KMPWasmTest-webApp.wasm"))

    commandLine(
        wasmOpt.absolutePath,
        "--translate-to-exnref",
        "--emit-exnref",
        "--enable-gc",
        "--enable-exception-handling",
        "--enable-tail-call",
        "--enable-reference-types",
        "--enable-bulk-memory",
        "--enable-multivalue",
        "--enable-extended-const",
        "--enable-nontrapping-float-to-int",
        "--enable-simd",
        guestWasmInput.get().asFile.absolutePath,
        "-o",
        layout.buildDirectory.file("chasm-dist/guest/KMPWasmTest-webApp.wasm").get().asFile.absolutePath,
    )
}

// Running the assembly alone must also produce the chasm-decodable guest wasm.
assembleChasmDist.configure {
    finalizedBy(translateGuestWasmToExnref)
}

