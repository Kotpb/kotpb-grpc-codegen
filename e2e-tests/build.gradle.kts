import com.google.protobuf.gradle.id

plugins {
    id("kotpb.kotlin-conventions")
    alias(libs.plugins.protobuf)
}

dependencies {
    implementation(platform(libs.grpc.bom))
    implementation(libs.protobuf.kotlin)
    implementation(libs.grpc.kotlin.stub)
    implementation(libs.grpc.protobuf)
    implementation(libs.grpc.stub)
    implementation(libs.grpc.api)
    implementation(libs.coroutines.core)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.assertj)
    testImplementation(libs.grpc.inprocess)
    testImplementation(libs.coroutines.test)
}

val isWindows = System.getProperty("os.name").lowercase().contains("windows")
val grpcKotlinPluginExe = if (isWindows) "protoc-gen-grpc-kotlin.bat" else "protoc-gen-grpc-kotlin"
val grpcKotlinPluginPath: String =
    rootProject.layout.projectDirectory
        .dir("plugin/build/install/protoc-gen-grpc-kotlin/bin")
        .file(grpcKotlinPluginExe)
        .asFile
        .absolutePath

val grpcKotlinInstallLibDir =
    rootProject.layout.projectDirectory.dir("plugin/build/install/protoc-gen-grpc-kotlin/lib")

val grpcVersion: String = libs.versions.grpc.asProvider().get()

// A fixture generated with --grpc-kotlin_opt=abstract_server_methods. protoc's
// plugin options apply to a whole generate task, so it has a source set, and
// a task, of its own, which the tests compile and run against.
val abstractServerMethods: SourceSet = sourceSets.create("abstractServerMethods")
configurations.named(abstractServerMethods.implementationConfigurationName) {
    extendsFrom(configurations.implementation.get())
}

fun registerInteropSourceSet(
    name: String,
    protoDir: String = "src/interop/proto",
    inheritImplementation: Boolean = true,
    extraClasspath: FileCollection? = null,
): SourceSet {
    val sourceSet = sourceSets.create(name)
    sourceSet.extensions.configure<SourceDirectorySet>("proto") {
        setSrcDirs(listOf(protoDir))
    }
    if (inheritImplementation) {
        configurations.named(sourceSet.implementationConfigurationName) {
            extendsFrom(configurations.implementation.get())
        }
    }
    if (extraClasspath != null) {
        dependencies {
            add(sourceSet.implementationConfigurationName, extraClasspath)
        }
    }
    return sourceSet
}

val interopMessages: SourceSet = registerInteropSourceSet("interopMessages")
val interopMessagesClasses: FileCollection = files(interopMessages.java.classesDirectory)
val interopUpstream: SourceSet = registerInteropSourceSet("interopUpstream", extraClasspath = interopMessagesClasses)
val interopKotpb: SourceSet = registerInteropSourceSet("interopKotpb", extraClasspath = interopMessagesClasses)
val interopKotpbLite: SourceSet = registerInteropSourceSet("interopKotpbLite", extraClasspath = interopMessagesClasses)
dependencies {
    add(interopKotpbLite.implementationConfigurationName, libs.grpc.protobuf.lite.get().toString()) {
        exclude(group = "com.google.protobuf", module = "protobuf-javalite")
    }
}

// Isolated compile-only verification for lite=true output against genuine
// protobuf-javalite + grpc-protobuf-lite (no protobuf-java, Descriptors, or *Grpc).
val interopKotpbLiteVerify: SourceSet = registerInteropSourceSet(
    name = "interopKotpbLiteVerify",
    protoDir = "src/interopLiteVerify/proto",
    inheritImplementation = false,
)
dependencies {
    add(interopKotpbLiteVerify.implementationConfigurationName, platform(libs.grpc.bom))
    add(interopKotpbLiteVerify.implementationConfigurationName, libs.grpc.api)
    add(interopKotpbLiteVerify.implementationConfigurationName, libs.grpc.stub)
    add(interopKotpbLiteVerify.implementationConfigurationName, libs.grpc.kotlin.stub)
    add(interopKotpbLiteVerify.implementationConfigurationName, libs.grpc.protobuf.lite)
    add(interopKotpbLiteVerify.implementationConfigurationName, libs.protobuf.javalite)
    add(interopKotpbLiteVerify.implementationConfigurationName, libs.coroutines.core)
}

sourceSets.test {
    compileClasspath += abstractServerMethods.output +
        interopMessages.output +
        interopUpstream.output +
        interopKotpb.output +
        interopKotpbLite.output
    runtimeClasspath += abstractServerMethods.output +
        interopMessages.output +
        interopUpstream.output +
        interopKotpb.output +
        interopKotpbLite.output
}

tasks.named("test") {
    dependsOn(interopKotpbLiteVerify.classesTaskName)
}

tasks.named("check") {
    dependsOn(interopKotpbLiteVerify.classesTaskName)
}

protobuf {
    protoc {
        artifact = libs.protobuf.protoc.get().toString()
    }
    plugins {
        id("grpckt") {
            path = grpcKotlinPluginPath
        }
        id("grpc") {
            artifact = "io.grpc:protoc-gen-grpc-java:$grpcVersion"
        }
        id("upstreamGrpckt") {
            artifact = "${libs.grpc.protoc.gen.kotlin.get()}:jdk8@jar"
        }
    }
    generateProtoTasks {
        all().forEach { task ->
            when (task.sourceSet.name) {
                interopMessages.name -> Unit
                interopUpstream.name -> {
                    task.builtins {
                        removeIf { it.name == "java" }
                    }
                    task.plugins {
                        id("grpc")
                        id("upstreamGrpckt")
                    }
                }
                interopKotpb.name -> {
                    task.builtins {
                        removeIf { it.name == "java" }
                    }
                    task.plugins {
                        id("grpckt") {
                            option("java_package=com.example.dual_generator_interop.kotpb")
                        }
                    }
                    task.inputs.dir(grpcKotlinInstallLibDir)
                    task.dependsOn(":plugin:installDist")
                }
                interopKotpbLite.name -> {
                    task.builtins {
                        removeIf { it.name == "java" }
                    }
                    task.plugins {
                        id("grpckt") {
                            option(
                                "lite=true,abstract_server_methods=true," +
                                    "java_package=com.example.dual_generator_interop.kotpb_lite",
                            )
                        }
                    }
                    task.inputs.dir(grpcKotlinInstallLibDir)
                    task.dependsOn(":plugin:installDist")
                }
                interopKotpbLiteVerify.name -> {
                    task.builtins {
                        named("java") {
                            option("lite")
                        }
                    }
                    task.plugins {
                        id("grpckt") {
                            option("lite=true,abstract_server_methods=true")
                        }
                    }
                    task.inputs.dir(grpcKotlinInstallLibDir)
                    task.dependsOn(":plugin:installDist")
                }
                else -> {
                    task.plugins {
                        id("grpckt") {
                            option("comments=true")
                            if (task.sourceSet.name == abstractServerMethods.name) {
                                option("abstract_server_methods")
                            }
                        }
                    }
                    task.inputs.dir(grpcKotlinInstallLibDir)
                    task.dependsOn(":plugin:installDist")
                }
            }
        }
    }
}
