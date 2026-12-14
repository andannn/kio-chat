plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.serialization)
}

kotlin {
    jvm {
        mainRun {
            mainClass.set("kio.chat.ApplicationKt")
        }
    }

    linuxX64 {
        binaries {
            executable {
                entryPoint = "main"
            }
        }
    }

    sourceSets {
        compilerOptions {
            freeCompilerArgs.set(listOf("-Xcontext-parameters"))
        }
        jvmMain.dependencies {
            implementation(libs.kio.poller.select)
            implementation(libs.cryptography.provider.optimal)
        }
        linuxMain.dependencies {
            implementation(libs.kio.poller.uring)
            implementation(libs.cryptography.provider.openssl3.api)
        }
        commonMain.dependencies {
            implementation(project(":domain"))
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.serialization.cbor)
            implementation(libs.kio.http)
            implementation(libs.kio.compression)
            implementation(libs.hash.sha2)
            implementation(libs.cryptography.core)
            implementation(libs.kio.tls)
            implementation(libs.kio.postgres.connection)
            implementation(libs.kio.io)
        }
        commonTest.dependencies {
            implementation(project(":web:db:schema"))
            implementation(libs.kotlin.test)
        }
    }
}

tasks.register<Sync>("prepareKchatDist") {
    dependsOn("linkReleaseExecutableLinuxX64")

    val executableDir =
        layout.buildDirectory.dir("bin/linuxX64/releaseExecutable")
    val executable = executableDir.map { it.file("app.kexe") }

    doFirst {
        val file = executable.get().asFile
        if (!file.isFile) {
            throw GradleException("no executable：${file.absolutePath}")
        }
    }

    from(layout.buildDirectory.dir("bin/linuxX64/releaseExecutable")) {
        include("app.kexe")
        rename("app.kexe", "kchat")
    }

    from(layout.projectDirectory.dir("resource")) {
        into("resource")
    }

    into(layout.buildDirectory.dir("dist/kchat"))
}