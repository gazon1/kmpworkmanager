package dev.brewkits.kmpworkmanager.ksp

import com.google.devtools.ksp.processing.CodeGenerator
import com.google.devtools.ksp.processing.Dependencies
import com.google.devtools.ksp.processing.Resolver
import com.google.devtools.ksp.processing.SymbolProcessor
import com.google.devtools.ksp.processing.SymbolProcessorProvider
import com.google.devtools.ksp.symbol.KSAnnotated
import com.google.devtools.ksp.symbol.KSClassDeclaration
import com.tschuchort.compiletesting.JvmCompilationResult
import com.tschuchort.compiletesting.KotlinCompilation
import com.tschuchort.compiletesting.SourceFile
import com.tschuchort.compiletesting.configureKsp
import org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi
import org.junit.Test
import java.io.File
import java.io.OutputStream
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The incremental behaviour of [WorkerProcessor] (issue #80).
 *
 * **The defect.** The generated factories are aggregating outputs: each of them is built
 * from *all* the `@Worker` classes of its platform. They were nevertheless declared as
 * `Dependencies(aggregating = true)` *without* naming the files they were built from. On an
 * incremental build KSP shows a processor only the files that changed plus the files the
 * previous outputs declared as their dependencies — so a factory that declared no file lost
 * every worker that had been declared in an unchanged file. The regenerated factory was
 * missing them, and the tasks of those workers failed with "worker not found" until the
 * next clean build.
 *
 * **How the test exercises it.** `kotlin-compile-testing` compiles from scratch on every
 * run: it has no state to carry over between two compilations, so it cannot drive KSP's own
 * incremental machinery. The test therefore drives the *documented KSP contract* directly:
 * the symbols the processor gets to see are restricted to the changed files plus the files
 * the previous outputs declared as their dependencies — exactly what KSP does on an
 * incremental build. The processor, the code generator and the generated files are the real
 * ones: every round is a real compilation with a real KSP run.
 *
 * **What this is not.** This is a simulation of the incremental contract, not an
 * end-to-end incremental Gradle build. A real one would have to carry the state of KSP
 * between two compilations — the compiler plugin only knows which files are dirty when
 * the Gradle plugin tells it, and the harness has no hook for that: kotlin-compile-testing
 * offers a working directory for the *KAPT* incremental data only, and no equivalent for
 * KSP. Driving a real incremental build would need the KSP Gradle plugin and a test
 * project — that is, new dependencies — so the contract is checked here instead, and the
 * check is not presented as an end-to-end incremental build.
 *
 * What the rounds cover:
 * - a clean build: both factories are generated and declare their source files;
 * - a change of one worker: the *unchanged* worker must survive in the factory;
 * - the addition of a worker: it must appear in the factory;
 * - the removal of a worker: its registration must not survive;
 * - the Android and the portable factory are checked independently.
 *
 * Against the unfixed processor every round after the first fails: the factory declares no
 * source file, so the harness shows the processor only the changed file and the unchanged
 * workers disappear from the factory.
 */
@OptIn(ExperimentalCompilerApi::class)
class WorkerProcessorIncrementalTest {

    // ── The stubs every compilation needs ─────────────────────────────────────

    private fun workerAnnotationSource() = SourceFile.kotlin("WorkerAnnotation.kt", """
        package dev.brewkits.kmpworkmanager.annotations
        annotation class Worker(val name: String = "", val aliases: Array<String> = [])
    """.trimIndent())

    private fun androidWorkerSource() = SourceFile.kotlin("AndroidWorkerStub.kt", """
        package dev.brewkits.kmpworkmanager.background.domain
        interface AndroidWorker
        interface AndroidWorkerFactory {
            fun createWorker(workerClassName: String): AndroidWorker?
        }
    """.trimIndent())

    private fun portableWorkerSource() = SourceFile.kotlin("WorkerStub.kt", """
        package dev.brewkits.kmpworkmanager.background.domain
        interface Worker
        interface WorkerFactory {
            fun createWorker(workerClassName: String): Worker?
        }
    """.trimIndent())

    /** An Android worker in its own file — the unit of change of an incremental build. */
    private fun androidWorker(name: String, body: String = "") = SourceFile.kotlin("$name.kt", """
        package dev.brewkits.kmpworkmanager.test
        import dev.brewkits.kmpworkmanager.annotations.Worker
        import dev.brewkits.kmpworkmanager.background.domain.AndroidWorker

        @Worker("$name")
        class $name : AndroidWorker {
            $body
        }
    """.trimIndent())

    /** A portable (Core SPI) worker in its own file. */
    private fun portableWorker(name: String) = SourceFile.kotlin("$name.kt", """
        package dev.brewkits.kmpworkmanager.test
        import dev.brewkits.kmpworkmanager.annotations.Worker
        import dev.brewkits.kmpworkmanager.background.domain.Worker as CoreWorker

        @Worker("$name")
        class $name : CoreWorker
    """.trimIndent())

    // ── The harness ──────────────────────────────────────────────────────────

    /**
     * The dependencies a generated file was written with, captured while the compilation was
     * still alive: the KSP symbols behind them may not be touched after the compilation has
     * finished (the analysis API invalidates their lifetime).
     */
    private class RecordedDependencies(val aggregating: Boolean, val originatingFiles: List<String>)

    /** What one round produced: the generated files and the dependencies they declared. */
    private class Round(
        val exitCode: KotlinCompilation.ExitCode,
        val messages: String,
        val generated: Map<String, String>,
        val dependencies: Map<String, RecordedDependencies>
    ) {
        fun content(fileName: String): String = generated[fileName]
            ?: error("No generated file '$fileName' in this round. Generated: ${generated.keys}")

        fun dependenciesOf(fileName: String): RecordedDependencies = dependencies[fileName]
            ?: error("No dependencies recorded for '$fileName'. Generated: ${dependencies.keys}")

        /** The source files the generated file declared as its dependencies. */
        fun originatingFilesOf(fileName: String): Set<String> =
            dependenciesOf(fileName).originatingFiles.toSet()
    }

    /** Records the dependencies every generated file was written with. */
    private class DependencyRecorder {
        private val recorded = mutableMapOf<String, RecordedDependencies>()

        fun wrap(delegate: CodeGenerator): CodeGenerator = object : CodeGenerator by delegate {
            override fun createNewFile(
                dependencies: Dependencies,
                packageName: String,
                fileName: String,
                extensionName: String
            ): OutputStream {
                // Read the sources out of the dependencies right here: the KSP symbols they
                // hold are only valid while the compilation runs.
                recorded[fileName] = RecordedDependencies(
                    aggregating = dependencies.aggregating,
                    originatingFiles = dependencies.originatingFiles.map { it.fileName }
                )
                return delegate.createNewFile(dependencies, packageName, fileName, extensionName)
            }
        }

        fun recorded(): Map<String, RecordedDependencies> = recorded.toMap()
    }

    /**
     * Runs one round: a real compilation with a real KSP run of the real processor.
     *
     * [visibleFiles] is the set of source files the processor is allowed to see — `null` means
     * "everything", which is what a clean build does. See the class KDoc for why the harness
     * has to say it itself.
     */
    private fun runRound(workerSources: List<SourceFile>, visibleFiles: Set<String>?): Round {
        val recorder = DependencyRecorder()
        val compilation = KotlinCompilation().apply {
            sources = listOf(workerAnnotationSource(), androidWorkerSource(), portableWorkerSource()) +
                workerSources
            languageVersion = "2.1"
            inheritClassPath = true
            messageOutputStream = System.out
            configureKsp(useKsp2 = true) {
                symbolProcessorProviders += SymbolProcessorProvider { env ->
                    val processor = WorkerProcessor(recorder.wrap(env.codeGenerator), env.logger)
                    if (visibleFiles == null) processor else VisibleFilesProcessor(processor, visibleFiles)
                }
                // The regression is about incremental processing: the processor runs with
                // incremental processing enabled, not with it switched off.
                incremental = true
                withCompilation = true
            }
        }
        val result = compilation.compile()
        return Round(
            exitCode = result.exitCode,
            messages = result.messages,
            generated = generatedFiles(result),
            dependencies = recorder.recorded()
        )
    }

    /** The generated Kotlin files of a compilation, by file name. */
    private fun generatedFiles(result: JvmCompilationResult): Map<String, String> {
        var baseDir: File? = result.outputDirectory
        while (baseDir != null && !baseDir.name.startsWith("Kotlin-Compilation")) {
            baseDir = baseDir.parentFile
        }
        val searchDir = baseDir ?: result.outputDirectory.parentFile
        return searchDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.path.contains("${File.separator}ksp${File.separator}") }
            .associate { it.name to it.readText() }
    }

    /**
     * The symbols of the files KSP would show the processor on an incremental build.
     *
     * The resolver is wrapped rather than reimplemented: only `getSymbolsWithAnnotation` is
     * intercepted, every other call is delegated to the real resolver of the compilation.
     */
    private class VisibleFilesProcessor(
        private val delegate: SymbolProcessor,
        private val visibleFiles: Set<String>
    ) : SymbolProcessor by delegate {
        override fun process(resolver: Resolver): List<KSAnnotated> =
            delegate.process(restrictTo(resolver, visibleFiles))

        private fun restrictTo(resolver: Resolver, visibleFiles: Set<String>): Resolver {
            val handler = InvocationHandler { _, method, args ->
                val callArgs = args ?: emptyArray<Any?>()
                if (method.name == "getSymbolsWithAnnotation") {
                    // The result of the real call is the sequence of annotated symbols; the
                    // arguments are the annotation name and the inDepth flag.
                    @Suppress("UNCHECKED_CAST")
                    val symbols = method.invoke(resolver, *callArgs) as Sequence<KSAnnotated>
                    symbols.filter { symbol ->
                        symbol is KSClassDeclaration && symbol.containingFile?.fileName in visibleFiles
                    }
                } else {
                    method.invoke(resolver, *callArgs)
                }
            }
            return Proxy.newProxyInstance(
                Resolver::class.java.classLoader,
                arrayOf(Resolver::class.java),
                handler
            ) as Resolver
        }
    }

    // ── The rounds ───────────────────────────────────────────────────────────

    @Test
    fun factoriesDeclareTheSourceFilesTheyAreBuiltFrom() {
        val round = runRound(
            listOf(androidWorker("AlphaWorker"), androidWorker("BetaWorker"), portableWorker("PortableWorker")),
            visibleFiles = null
        )

        assertEquals(KotlinCompilation.ExitCode.OK, round.exitCode, round.messages)

        // Both factories exist and hold the right workers.
        assertTrue(round.content("AndroidWorkerFactoryGenerated.kt").contains("\"AlphaWorker\""))
        assertTrue(round.content("AndroidWorkerFactoryGenerated.kt").contains("\"BetaWorker\""))
        assertTrue(round.content("WorkerFactoryGenerated.kt").contains("\"PortableWorker\""))

        // And each of them declares exactly the files its workers were declared in.
        assertEquals(
            setOf("AlphaWorker.kt", "BetaWorker.kt"),
            round.originatingFilesOf("AndroidWorkerFactoryGenerated")
        )
        assertEquals(
            setOf("PortableWorker.kt"),
            round.originatingFilesOf("WorkerFactoryGenerated")
        )

        // The factories stay aggregating outputs — they are built from every worker of
        // their platform.
        assertTrue(round.dependenciesOf("AndroidWorkerFactoryGenerated").aggregating)
        assertTrue(round.dependenciesOf("WorkerFactoryGenerated").aggregating)
    }

    @Test
    fun anUnchangedWorkerSurvivesAnIncrementalRebuild() {
        // Round 1 — a clean build.
        val clean = runRound(
            listOf(androidWorker("AlphaWorker"), androidWorker("BetaWorker"), portableWorker("PortableWorker")),
            visibleFiles = null
        )
        assertEquals(KotlinCompilation.ExitCode.OK, clean.exitCode, clean.messages)

        // Round 2 — AlphaWorker.kt changed. KSP shows the processor the changed file and
        // the files the previous outputs depend on.
        val changed = runRound(
            listOf(
                androidWorker("AlphaWorker", body = "fun changed() = Unit"),
                androidWorker("BetaWorker"),
                portableWorker("PortableWorker")
            ),
            visibleFiles = visibleFilesAfter(clean, dirty = setOf("AlphaWorker.kt"))
        )
        assertEquals(KotlinCompilation.ExitCode.OK, changed.exitCode, changed.messages)

        // The worker of the unchanged file must still be in the factory — this is the
        // regression: without the originating files as dependencies, BetaWorker is gone.
        assertTrue(
            changed.content("AndroidWorkerFactoryGenerated.kt").contains("\"BetaWorker\""),
            "The unchanged worker must survive an incremental rebuild"
        )
        assertTrue(changed.content("AndroidWorkerFactoryGenerated.kt").contains("\"AlphaWorker\""))

        // The portable factory is untouched by the change of an Android worker, and it
        // keeps its own worker.
        assertTrue(changed.content("WorkerFactoryGenerated.kt").contains("\"PortableWorker\""))

        assertEquals(
            setOf("AlphaWorker.kt", "BetaWorker.kt"),
            changed.originatingFilesOf("AndroidWorkerFactoryGenerated")
        )
        assertEquals(setOf("PortableWorker.kt"), changed.originatingFilesOf("WorkerFactoryGenerated"))
    }

    @Test
    fun anAddedWorkerAppearsInTheFactory() {
        val clean = runRound(
            listOf(androidWorker("AlphaWorker"), androidWorker("BetaWorker"), portableWorker("PortableWorker")),
            visibleFiles = null
        )
        assertEquals(KotlinCompilation.ExitCode.OK, clean.exitCode, clean.messages)

        // Round 2 — a new worker file appears.
        val added = runRound(
            listOf(
                androidWorker("AlphaWorker"),
                androidWorker("BetaWorker"),
                androidWorker("GammaWorker"),
                portableWorker("PortableWorker")
            ),
            visibleFiles = visibleFilesAfter(clean, dirty = setOf("GammaWorker.kt"))
        )
        assertEquals(KotlinCompilation.ExitCode.OK, added.exitCode, added.messages)

        val content = added.content("AndroidWorkerFactoryGenerated.kt")
        assertTrue(content.contains("\"GammaWorker\""), "The added worker must be in the factory")
        assertTrue(content.contains("\"AlphaWorker\""), "The existing workers must still be there")
        assertTrue(content.contains("\"BetaWorker\""), "The existing workers must still be there")
        assertTrue(added.content("WorkerFactoryGenerated.kt").contains("\"PortableWorker\""))

        assertEquals(
            setOf("AlphaWorker.kt", "BetaWorker.kt", "GammaWorker.kt"),
            added.originatingFilesOf("AndroidWorkerFactoryGenerated")
        )
    }

    @Test
    fun aRemovedWorkerDoesNotSurviveInTheFactory() {
        val clean = runRound(
            listOf(
                androidWorker("AlphaWorker"),
                androidWorker("BetaWorker"),
                androidWorker("GammaWorker"),
                portableWorker("PortableWorker")
            ),
            visibleFiles = null
        )
        assertEquals(KotlinCompilation.ExitCode.OK, clean.exitCode, clean.messages)

        // Round 2 — BetaWorker.kt is gone. Its registration must not survive: a factory
        // that still holds "BetaWorker" would try to instantiate a class that does not
        // exist any more.
        val removed = runRound(
            listOf(
                androidWorker("AlphaWorker"),
                androidWorker("GammaWorker"),
                portableWorker("PortableWorker")
            ),
            visibleFiles = visibleFilesAfter(clean, dirty = setOf("BetaWorker.kt"))
        )
        assertEquals(KotlinCompilation.ExitCode.OK, removed.exitCode, removed.messages)

        val content = removed.content("AndroidWorkerFactoryGenerated.kt")
        assertFalse(content.contains("\"BetaWorker\""), "A removed worker must not stay registered")
        assertTrue(content.contains("\"AlphaWorker\""))
        assertTrue(content.contains("\"GammaWorker\""))
        assertTrue(removed.content("WorkerFactoryGenerated.kt").contains("\"PortableWorker\""))

        assertEquals(
            setOf("AlphaWorker.kt", "GammaWorker.kt"),
            removed.originatingFilesOf("AndroidWorkerFactoryGenerated")
        )
    }

    /**
     * The files KSP shows the processor on an incremental build: the changed files plus the
     * files the previous outputs declared as their dependencies.
     */
    private fun visibleFilesAfter(previous: Round, dirty: Set<String>): Set<String> {
        val declared = previous.dependencies.values.flatMap { it.originatingFiles }
        return dirty + declared
    }
}
