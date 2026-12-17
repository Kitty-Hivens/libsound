import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.plugins.signing.SigningExtension
import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import com.vanniktech.maven.publish.MavenPublishBaseExtension
import com.vanniktech.maven.publish.SourcesJar
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.ReturnValueCheckerMode
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.mavenPublish) apply false
    alias(libs.plugins.dokka) apply false
}

// Releases pass -PappVersion=<tag> (tag first, then publish -- the libtray
// flow). The git-describe fallback keeps a local build honest about being a
// build off some commit rather than claiming a release number.
//
// runCatching because isIgnoreExitValue covers a git that answers non-zero and
// not a git that is not on PATH at all: that one throws before there is an exit
// code to ignore, and took the configuration phase down with it -- which is how
// a build inside a container without the binary fails, nowhere near the version
// string it was computing.
val appVersion: String = providers.gradleProperty("appVersion").orNull
    ?: runCatching {
        providers.exec {
            commandLine("git", "describe", "--tags", "--always", "--dirty")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
    }.getOrNull()?.ifEmpty { null }
    ?: "0.0.0-SNAPSHOT"

// Present only where the key cannot come from a keyring -- see the signing
// block below.
val inMemoryKey = providers.gradleProperty("signingInMemoryKey")

// Where native-image and the tracing agent come from. GRAALVM_HOME first, so a
// machine whose JAVA_HOME is an ordinary JDK can still run these by naming the
// GraalVM it also has.
val graalHome = providers.environmentVariable("GRAALVM_HOME").orElse(providers.environmentVariable("JAVA_HOME"))

val onWindows = System.getProperty("os.name", "").lowercase().contains("windows")

/**
 * What the image builder is allowed to take. Enough for the images here, which
 * were built in a quarter of it, and little enough that whatever the check then
 * needs to talk to is still alive.
 */
val NATIVE_IMAGE_HEAP = "4g"

// The check programs, by the module whose test source set holds them and the
// jar whose reachability metadata each one records.
//
// Every downcall in this library is linked from a descriptor built at runtime,
// so a native image's static analysis can infer none of them: what the jars
// carry under META-INF/native-image is what a consumer's image has, and a shape
// missing from it aborts the call that needs it. These tasks are how the
// metadata is recorded and how it is proved to be complete.
//
// The bus module's program lives in the session module because that module has
// no test source set of its own, which its build file explains. What matters is
// that each program reaches one jar's calls and no other's, so the recorded
// shapes can be attributed to the jar that makes them.
data class NativeCheckProgram(
    /** The task name prefix, empty for the module's own check. */
    val prefix: String,
    val mainClass: String,
    /** Which module's resources the recorded metadata belongs in. */
    val records: String,
)

val nativeCheckPrograms: Map<String, List<NativeCheckProgram>> = mapOf(
    "libsound-audio" to listOf(
        NativeCheckProgram("", "dev.hivens.libsound.audio.nativecheck.NativeCheckKt", "libsound-audio"),
    ),
    "libsound-session" to listOf(
        NativeCheckProgram("", "dev.hivens.libsound.session.nativecheck.SessionNativeCheckKt", "libsound-session"),
        NativeCheckProgram("dbus", "dev.hivens.libsound.dbus.nativecheck.DBusNativeCheckKt", "libsound-dbus"),
    ),
)

allprojects {
    group = "dev.hivens"
    version = appVersion
}

subprojects {
    // CI logs carry only the console, and without the message a failed assertion
    // is a bare file:line, on every module that ever fails.
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        testLogging {
            events("failed")
            exceptionFormat = TestExceptionFormat.FULL
        }
    }

    // Every warning is an error. Warnings otherwise pile up unseen behind the
    // build cache, which replays a cached compile without re-emitting them. As
    // errors none of them ever caches green.
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.allWarningsAsErrors.set(true)
    }

    // Kotlin 2.5's unused return value checker stays on for the published code,
    // where a dropped answer is a defect somebody else gets to find, and is off
    // for everything else, which is what the Kotlin documentation's own example
    // does. A suite calls a thing to see that it does not throw and has no use
    // for what it returned, and a fixture asserts on the call rather than on the
    // value: holding those to the rule would mean writing the discard out by
    // hand a hundred times in code no consumer compiles against.
    //
    // What the main source sets say instead is ignoringFailure, one per module,
    // which is the cleanup paths saying plainly what they always meant.
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            @OptIn(ExperimentalKotlinGradlePluginApi::class)
            returnValueCheckerModeForTests.set(ReturnValueCheckerMode.Disabled)
        }
    }

    // A public symbol with no documentation is a gap a reader finds instead of
    // an answer, and the javadoc jar is where they go looking. Dokka can say
    // which ones they are, so it does, on every module that publishes.
    plugins.withId("org.jetbrains.dokka") {
        extensions.configure<org.jetbrains.dokka.gradle.DokkaExtension> {
            dokkaSourceSets.configureEach {
                reportUndocumented.set(true)
            }
            // And a warning is a failure, for the reason every Kotlin warning
            // here is one: a warning that does not fail piles up unseen behind
            // the build cache, which replays a cached run without re-emitting
            // it. The javadoc jar is where a reader goes for an answer, and a
            // symbol with nothing on it sends them to the source instead.
            dokkaPublications.configureEach {
                failOnWarning.set(true)
            }
        }
        // And it runs as part of `check`, so the failure lands where every
        // other warning-as-error does. It used to run only in a job of its own,
        // which meant an undocumented symbol, or a link to something the
        // published pages cannot reach, survived a green local build and every
        // push until that job got to it. That is the pile-up the comment above
        // objects to, arriving by a different route.
        tasks.named("check") { dependsOn("dokkaGeneratePublicationHtml") }
    }

    tasks.withType<Jar>().configureEach {
        manifest {
            attributes(
                "Implementation-Title" to project.name,
                "Implementation-Version" to project.version,
                "Implementation-Vendor" to "Kitty-Hivens",
            )
        }
    }

    // The GraalVM tasks, for the modules that carry a check program. Three per
    // program and one per module:
    //
    //   nativeCheckBuild  the program as a native image, against the jars
    //   nativeCheck       that image, run
    //   nativeAgentRun    the same program on the JVM under the tracing agent
    //   nativeAgentTest   the module's own suites under the agent
    //
    // The agent tasks are how the metadata in the jars is recorded and the check
    // tasks are how it is proved complete: an image is where a missing shape
    // becomes a failure, since on the JVM every one of them links.
    //
    // None of them is part of `check`. An image takes minutes to build, and both
    // halves need a server and a bus the way the hardware suites do.
    nativeCheckPrograms[name]?.let { programs ->
        plugins.withId("org.jetbrains.kotlin.jvm") {
            // The library and the check program, without the test frameworks:
            // JUnit and kotest carry native-image metadata of their own, and an
            // image built with theirs on the classpath proves nothing about what
            // a consumer's image gets from ours.
            val checkRuntime = configurations.create("nativeCheckRuntime") {
                extendsFrom(configurations.getByName("runtimeClasspath"))
            }
            dependencies.add(checkRuntime.name, libs.slf4j.simple.get())

            val testOutput = the<SourceSetContainer>()["test"].output
            val testRuntime = the<SourceSetContainer>()["test"].runtimeClasspath

            programs.forEach { program ->
                val prefix = program.prefix
                fun taskName(base: String): String =
                    if (prefix.isEmpty()) base else prefix + base.replaceFirstChar { it.uppercase() }

                val image = layout.buildDirectory.file("native-check/${program.records}-check")

                val build = tasks.register<Exec>(taskName("nativeCheckBuild")) {
                    group = "verification"
                    description = "Build ${program.records}'s check program as a GraalVM native image."
                    dependsOn(tasks.named("testClasses"), tasks.named("jar"))
                    // Locals rather than script references, so the task action
                    // carries values instead of the build script object.
                    val classpath = files(tasks.named("jar"), testOutput, checkRuntime)
                    val home = graalHome
                    val main = program.mainClass
                    val windows = onWindows
                    val target = image
                    inputs.files(classpath)
                    inputs.property("graalvmHome", home.orElse(""))
                    // The whole directory, because the build writes more than the
                    // executable into it and a missing companion has to rebuild.
                    outputs.dir(layout.buildDirectory.dir("native-check"))
                    doFirst {
                        val homeDir = home.orNull
                            ?: throw GradleException(
                                "neither GRAALVM_HOME nor JAVA_HOME is set, point GRAALVM_HOME at a GraalVM",
                            )
                        val nativeImage = File(homeDir, if (windows) "bin/native-image.cmd" else "bin/native-image")
                        check(nativeImage.exists()) { "no native-image at $nativeImage, set GRAALVM_HOME to a GraalVM" }
                        (this as Exec).commandLine(
                            nativeImage.absolutePath,
                            "--enable-native-access=ALL-UNNAMED",
                            // Left to itself the builder takes about three
                            // quarters of the machine's memory: 12.66 GB on a
                            // hosted runner, measured, which left nothing for
                            // the sound server and the bus the check then needs
                            // and killed both without a word. The run after it
                            // reported every backend as absent, which is what a
                            // machine with no server looks like. A cap also
                            // keeps a build off a workstation's own watchdog.
                            "-J-Xmx$NATIVE_IMAGE_HEAP",
                            "-cp", classpath.asPath,
                            "-o", target.get().asFile.absolutePath,
                            main,
                        )
                    }
                }

                tasks.register<Exec>(taskName("nativeCheck")) {
                    group = "verification"
                    description = "Run ${program.records}'s check program as a GraalVM native image."
                    dependsOn(build)
                    val target = image
                    val windows = onWindows
                    doFirst {
                        val binary = target.get().asFile.absolutePath + if (windows) ".exe" else ""
                        // At debug, because the backends report a library that
                        // would not open or a symbol that was not there on that
                        // level and say only "not available here" above it. On a
                        // row whose whole output is a transcript somebody reads
                        // after a failure, the reason is the point: the first
                        // runs of this one said two backends were absent on a
                        // machine whose graph was up and answering, and the log
                        // could not say why.
                        (this as Exec).commandLine(binary, "-Dorg.slf4j.simpleLogger.defaultLogLevel=debug")
                    }
                }

                tasks.register<JavaExec>(taskName("nativeAgentRun")) {
                    group = "verification"
                    description = "Run ${program.records}'s check program on the JVM under the native-image agent."
                    classpath = testRuntime
                    mainClass.set(program.mainClass)
                    val output = layout.buildDirectory.dir("native-agent/${program.records}-check")
                        .get().asFile.absolutePath
                    jvmArgs("--enable-native-access=ALL-UNNAMED", "-agentlib:native-image-agent=config-output-dir=$output")
                    // The agent ships with GraalVM and with nothing else, so the
                    // run goes to that JVM rather than to Gradle's. A build whose
                    // own JVM is an ordinary JDK can still record.
                    val home = graalHome
                    doFirst {
                        val homeDir = home.orNull
                            ?: throw GradleException(
                                "neither GRAALVM_HOME nor JAVA_HOME is set, point GRAALVM_HOME at a GraalVM",
                            )
                        (this as JavaExec).setExecutable(File(homeDir, "bin/java").absolutePath)
                    }
                }
            }

            // The suites under the agent, which is where the breadth comes from.
            // A check program walks the paths a consumer is most likely to take
            // and the suites walk the rest: capture, per-stream recording,
            // virtual devices, every channel layout and every encoding. Running
            // them under the agent is the only way the shapes behind those end up
            // in the jar.
            tasks.register<Test>("nativeAgentTest") {
                group = "verification"
                description = "Run this module's suites on the JVM under the native-image agent."
                testClassesDirs = testOutput.classesDirs
                classpath = testRuntime
                val output = layout.buildDirectory.dir("native-agent/${project.name}-suites")
                    .get().asFile.absolutePath
                jvmArgs("--enable-native-access=ALL-UNNAMED", "-agentlib:native-image-agent=config-output-dir=$output")
                val home = graalHome
                doFirst {
                    val homeDir = home.orNull
                        ?: throw GradleException(
                            "neither GRAALVM_HOME nor JAVA_HOME is set, point GRAALVM_HOME at a GraalVM",
                        )
                    (this as Test).setExecutable(File(homeDir, "bin/java").absolutePath)
                }
            }
        }
    }

    // Shared Central Portal publishing for every module that opts in by
    // applying the vanniktech plugin. Modules add only their description.
    plugins.withId("com.vanniktech.maven.publish") {
        configure<MavenPublishBaseExtension> {
            // The javadoc jar carries the KDoc, because otherwise it carries
            // nothing. Left to itself the publish plugin falls back to
            // plainJavadocJar, which runs the *Java* javadoc tool over a project
            // with no Java sources: the jar it produced held a manifest and no
            // other entry, 25 bytes in total. Central's requirement was
            // satisfied and every word of the documentation stayed on the
            // machine that wrote it.
            //
            // Dokka is applied by each module rather than here: applied from
            // inside this block it would land while the publish plugin is still
            // being applied, and the task named below would not exist yet.
            configure(KotlinJvm(javadocJar = JavadocJar.Dokka("dokkaGeneratePublicationHtml"), sourcesJar = SourcesJar.Sources()))
            // Explicit auto-release: the no-arg form leaves the deployment
            // VALIDATED in the portal, waiting for a manual Publish click.
            publishToMavenCentral(automaticRelease = true)
            signAllPublications()
            coordinates("dev.hivens", project.name, project.version.toString())
            pom {
                name.set(project.name)
                url.set("https://github.com/Kitty-Hivens/libsound")
                licenses {
                    license {
                        name.set("Apache-2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                }
                developers {
                    developer {
                        id.set("kitty-hivens")
                        name.set("Kitty-Hivens")
                    }
                }
                scm {
                    url.set("https://github.com/Kitty-Hivens/libsound")
                    connection.set("scm:git:https://github.com/Kitty-Hivens/libsound.git")
                }
            }
        }
    }

    plugins.withId("signing") {
        // CI hands the key over as signingInMemoryKey and the publish plugin
        // wires that up itself. A machine with the key in its keyring has no
        // such property and signs through the gpg agent. Setting both would
        // leave whichever ran last in charge.
        if (!inMemoryKey.isPresent) {
            configure<SigningExtension> {
                useGpgCmd()
            }
        }
    }
}
