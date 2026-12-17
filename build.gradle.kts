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
