package dev.brewkits.kmpworkmanager.ksp

import com.google.devtools.ksp.processing.*
import com.google.devtools.ksp.symbol.*
import com.squareup.kotlinpoet.*
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import com.squareup.kotlinpoet.ksp.toClassName
import com.squareup.kotlinpoet.ksp.writeTo

/** Fully qualified name of the marker annotation this processor reacts to. */
private const val WORKER_ANNOTATION_QUALIFIED_NAME =
    "dev.brewkits.kmpworkmanager.annotations.Worker"

/**
 * KSP processor for @Worker annotation.
 *
 * Generates:
 * - `AndroidWorkerFactoryGenerated` — for classes extending the Android-only `AndroidWorker`
 * - `WorkerFactoryGenerated`        — for classes extending the portable Core `Worker`
 *   (JVM backend consumers, and any module that mixes portable and Android workers)
 *
 * The generated factories use a `providers: MutableMap<String, () -> WorkerType?>` so
 * consumers can override individual entries for DI (e.g. Koin, Hilt) without forking the
 * generated file.
 *
 * There is no iOS factory: first-party iOS support was retired (issue #25/#27), and a
 * future iOS backend is a separate SPI implementation (see
 * `docs/future-backends/ios-backend-guide.md`) that consumes the same portable factories.
 */
class WorkerProcessor(
    private val codeGenerator: CodeGenerator,
    private val logger: KSPLogger
) : SymbolProcessor {

    override fun process(resolver: Resolver): List<KSAnnotated> {
        logger.warn("WorkerProcessor KSP is executing. Finding symbols...")
        val workerSymbols = resolver
            .getSymbolsWithAnnotation("dev.brewkits.kmpworkmanager.annotations.Worker")
            .filterIsInstance<KSClassDeclaration>()

        if (!workerSymbols.iterator().hasNext()) return emptyList()

        val androidWorkers = mutableListOf<WorkerInfo>()
        val portableWorkers = mutableListOf<WorkerInfo>()

        workerSymbols.forEach { classDecl ->
            val annotation = classDecl.findWorkerAnnotation()

            if (annotation == null) {
                logger.error(
                    "@Worker on ${classDecl.qualifiedName?.asString() ?: classDecl.simpleName.asString()} " +
                        "could not be resolved - skipped.",
                    classDecl
                )
                return@forEach
            }

            val explicitName = (annotation.arguments
                .firstOrNull { it.name?.asString() == "name" }
                ?.value as? String)
                ?.ifEmpty { null }

            if (explicitName == null) {
                // Using simpleName as factory key is fragile: a class rename or ProGuard
                // obfuscation changes the key, silently breaking worker lookup for any
                // tasks already persisted under the old name.
                // Fix: add @Worker(name = "StableIdentifier") to prevent breakage on rename.
                logger.warn(
                    "@Worker on ${classDecl.qualifiedName?.asString() ?: classDecl.simpleName.asString()} " +
                    "has no explicit `name`. The factory key will be the simple class name " +
                    "(\"${classDecl.simpleName.asString()}\"). " +
                    "Rename or ProGuard obfuscation will silently break persisted tasks. " +
                    "Add @Worker(name = \"${classDecl.simpleName.asString()}\") to fix this.",
                    classDecl
                )
            }

            val workerName = explicitName ?: classDecl.simpleName.asString()

            @Suppress("UNCHECKED_CAST")
            val aliases = (annotation.arguments
                .firstOrNull { it.name?.asString() == "aliases" }
                ?.value as? List<*>)
                ?.filterIsInstance<String>()
                ?.filter { it.isNotEmpty() }
                ?: emptyList()

            val info = WorkerInfo(
                name = workerName,
                className = classDecl.toClassName(),
                aliases = aliases,
                // The file the worker was declared in. The generated factories are built
                // from the workers, so this file is what the factory depends on — see
                // dependenciesOf(). Without it an incremental build drops every worker
                // that was declared in a file the build did not touch (issue #80).
                originatingFile = classDecl.containingFile
            )

            when {
                classDecl.extendsWorkerType("AndroidWorker") -> androidWorkers.add(info)
                classDecl.extendsWorkerType("Worker")       -> portableWorkers.add(info)
                else -> logger.warn(
                    "@Worker on ${classDecl.simpleName.asString()} doesn't extend Worker (or AndroidWorker) " +
                    "(checked full inheritance chain) — skipped. " +
                    "Ensure your class extends Worker or AndroidWorker directly or indirectly."
                )
            }
        }

        if (androidWorkers.isNotEmpty()) {
            validateNoDuplicateKeys(androidWorkers, "Android")
            generateAndroidFactory(androidWorkers)
        }
        if (portableWorkers.isNotEmpty()) {
            validateNoDuplicateKeys(portableWorkers, "portable")
            generatePortableFactory(portableWorkers)
        }

        logger.info(
            "KmpWorker KSP: generated factories for " +
                "${androidWorkers.size} Android + ${portableWorkers.size} portable workers"
        )
        return emptyList()
    }

    /**
     * Fails the build if two different `@Worker` classes claim the same factory key on the
     * same platform — either two classes sharing an explicit or default `name`, or one
     * worker's `aliases` colliding with another worker's `name`/`aliases`.
     *
     * Without this check, `generateAndroidFactory`/`generatePortableFactory` emit
     * `put(key) { ... }` once per (name + alias) entry into the same map; a second `put()`
     * with the same key silently overwrites the first with no compile error and no KSP
     * warning. One of the two workers becomes permanently unreachable at runtime — its
     * tasks resolve to the *other* worker's implementation, or `createWorker()` returns the
     * wrong instance. Since `@Worker(name = ...)` is documented as the stable identifier
     * persisted tasks are looked up by, this is exactly the kind of collision this project
     * has been burned by before (see `PendingIntentCodes` — String.hashCode() collisions
     * splitting alarms across reboots).
     *
     * Reports every colliding key with all classes that claim it — the same class appearing
     * twice for a key (e.g. `@Worker(name = "X", aliases = ["X"])`) is redundant, not
     * harmful, and is not flagged.
     */
    internal fun validateNoDuplicateKeys(workers: List<WorkerInfo>, platform: String) {
        val keyToClasses = mutableMapOf<String, MutableSet<String>>()
        workers.forEach { worker ->
            (listOf(worker.name) + worker.aliases).forEach { key ->
                keyToClasses.getOrPut(key) { mutableSetOf() }.add(worker.className.canonicalName)
            }
        }
        keyToClasses.forEach { (key, classes) ->
            if (classes.size > 1) {
                logger.error(
                    "@Worker key \"$key\" ($platform) is claimed by multiple classes: " +
                        "${classes.sorted().joinToString(", ")}. Each @Worker name and alias must " +
                        "be unique per platform — the generated factory's providers map holds one " +
                        "entry per key, so all but one of these workers would be silently " +
                        "unreachable at runtime. Give each a distinct @Worker(name = ...) or " +
                        "remove the colliding alias."
                )
            }
        }
    }

    // ── Android factory ────────────────────────────────────────────────────────

    private fun generateAndroidFactory(workers: List<WorkerInfo>) {
        val packageName = "dev.brewkits.kmpworkmanager.generated"
        val workerFactoryClass = ClassName("dev.brewkits.kmpworkmanager.background.domain", "AndroidWorkerFactory")
        val androidWorkerClass = ClassName("dev.brewkits.kmpworkmanager.background.domain", "AndroidWorker")
        val concurrentHashMapClass = ClassName("java.util.concurrent", "ConcurrentHashMap")

        // ConcurrentHashMap: providers may be read by worker threads concurrently with
        // app-startup writes (DI container overrides). mutableMapOf() (LinkedHashMap) is
        // not thread-safe for concurrent reads during structural modification.
        val providersInit = CodeBlock.builder().apply {
            add("%T<String, () -> %T?>().apply {\n", concurrentHashMapClass, androidWorkerClass)
            workers.forEach { worker ->
                add("    put(%S) { %T() as %T }\n", worker.name, worker.className, androidWorkerClass)
                // Alias entries resolve to the same factory lambda as the canonical name
                worker.aliases.forEach { alias ->
                    add("    put(%S) { %T() as %T }  // alias for %S\n", alias, worker.className, androidWorkerClass, worker.name)
                }
            }
            add("}")
        }.build()

        val fileSpec = FileSpec.builder(packageName, "AndroidWorkerFactoryGenerated")
            .addFileComment(AUTO_GENERATED_HEADER.format(workers.size, "Android"))
            .addType(
                TypeSpec.classBuilder("AndroidWorkerFactoryGenerated")
                    .addSuperinterface(workerFactoryClass)
                    .addKdoc(
                        "Auto-generated Android worker factory.\n\n" +
                        "Override individual [providers] entries to supply workers from a DI container:\n" +
                        "```kotlin\n" +
                        "AndroidWorkerFactoryGenerated().also {\n" +
                        "    it.providers[\"SyncWorker\"] = { get<SyncWorker>() }\n" +
                        "}\n" +
                        "```"
                    )
                    .addProperty(
                        PropertySpec.builder(
                            "providers",
                            ClassName("java.util.concurrent", "ConcurrentHashMap").parameterizedBy(
                                String::class.asClassName(),
                                LambdaTypeName.get(returnType = androidWorkerClass.copy(nullable = true))
                            )
                        )
                            .initializer(providersInit)
                            .build()
                    )
                    .addFunction(
                        FunSpec.builder("createWorker")
                            .addModifiers(KModifier.OVERRIDE)
                            .addParameter("workerClassName", String::class)
                            .returns(androidWorkerClass.copy(nullable = true))
                            .addStatement("return providers[workerClassName]?.invoke()")
                            .build()
                    )
                    .build()
            )
            .build()

        // The factory is built from ALL @Worker-annotated classes of its platform, so it is
        // an aggregating output — and it declares the files it was built from. See
        // dependenciesOf() for why the second half is not optional.
        fileSpec.writeTo(codeGenerator, dependenciesOf(workers))
        logger.info("Generated: $packageName.AndroidWorkerFactoryGenerated")
    }

    // ── Portable factory ────────────────────────────────────────────────────────

    /**
     * Generates `WorkerFactoryGenerated` — a factory for workers that extend the portable
     * Core `Worker` interface.
     *
     * Unlike the Android factory, this one references Core types only, so the generated
     * source compiles in a JVM source set as well as an Android one. That is what makes the
     * JVM backend usable with `@Worker`-annotated workers without a second annotation or a
     * second processor.
     *
     * The providers map is a plain `mutableMapOf` (not `ConcurrentHashMap`) so the generated
     * file stays platform-neutral; the Android factory keeps the concurrent map because it
     * is only ever compiled against a JVM runtime.
     */
    private fun generatePortableFactory(workers: List<WorkerInfo>) {
        val packageName = "dev.brewkits.kmpworkmanager.generated"
        val workerFactoryClass = ClassName("dev.brewkits.kmpworkmanager.background.domain", "WorkerFactory")
        val workerClass = ClassName("dev.brewkits.kmpworkmanager.background.domain", "Worker")

        val providersInit = CodeBlock.builder().apply {
            // The explicit type arguments matter: without them Kotlin infers the map's value
            // type as `() -> Worker` (non-null), which does not match the declared
            // `MutableMap<String, () -> Worker?>` property type (the map is invariant).
            add("mutableMapOf<String, () -> %T?>(\n", workerClass)
            workers.forEach { worker ->
                add("    %S to { %T() as %T },\n", worker.name, worker.className, workerClass)
                worker.aliases.forEach { alias ->
                    add(
                        "    %S to { %T() as %T },  // alias for %S\n",
                        alias, worker.className, workerClass, worker.name
                    )
                }
            }
            add(")")
        }.build()

        val typeBuilder = TypeSpec.classBuilder("WorkerFactoryGenerated")
            .addSuperinterface(workerFactoryClass)
            .addKdoc(
                "Auto-generated portable worker factory.\n\n" +
                "Override individual [providers] entries to supply workers from a DI container:\n" +
                "```kotlin\n" +
                "WorkerFactoryGenerated().also {\n" +
                "    it.providers[\"SyncWorker\"] = { get<SyncWorker>() }\n" +
                "}\n" +
                "```"
            )

        typeBuilder
            .addProperty(
                PropertySpec.builder(
                    "providers",
                    ClassName("kotlin.collections", "MutableMap").parameterizedBy(
                        String::class.asClassName(),
                        LambdaTypeName.get(returnType = workerClass.copy(nullable = true))
                    )
                )
                    .initializer(providersInit)
                    .build()
            )
            .addFunction(
                FunSpec.builder("createWorker")
                    .addModifiers(KModifier.OVERRIDE)
                    .addParameter("workerClassName", String::class)
                    .returns(workerClass.copy(nullable = true))
                    .addStatement("return providers[workerClassName]?.invoke()")
                    .build()
            )

        val fileSpec = FileSpec.builder(packageName, "WorkerFactoryGenerated")
            .addFileComment(AUTO_GENERATED_HEADER.format(workers.size, "portable"))
            .addType(typeBuilder.build())
            .build()

        // The factory is built from ALL @Worker-annotated classes of its platform, so it is
        // an aggregating output — and it declares the files it was built from. See
        // dependenciesOf() for why the second half is not optional.
        fileSpec.writeTo(codeGenerator, dependenciesOf(workers))
        logger.info("Generated: $packageName.WorkerFactoryGenerated")
    }

    /**
     * The dependencies of a generated factory: the source files the workers of that factory
     * were declared in.
     *
     * The factory is an *aggregating* output — it is built from every `@Worker` of its
     * platform, so a change of one of them concerns the whole file. Isolating it would be
     * wrong: a `@Worker` added in a new file would leave the factory stale, and the task
     * would fail at runtime with "worker not found".
     *
     * Aggregating is not enough on its own, though. On an incremental build KSP hands the
     * processor only the files that changed plus the files the previous outputs declared as
     * their dependencies. A factory that declares no source file therefore loses every
     * worker that was declared in an unchanged file: the regenerated factory is missing
     * them, and the tasks of those workers fail with "worker not found" until the next
     * clean build (issue #80). Naming the originating files keeps the unchanged workers
     * visible to the processor, so the regenerated factory still contains them.
     *
     * A worker whose originating file is unknown cannot be part of a correct dependency
     * set, so it is reported as an error instead of being silently dropped from the
     * dependencies — a factory that quietly depends on nothing is exactly the bug this
     * function exists to prevent.
     */
    @Suppress("SpreadOperator") // KSP has no other way to pass the sources.
    private fun dependenciesOf(workers: List<WorkerInfo>): Dependencies {
        val originatingFiles = workers.mapNotNull { worker ->
            worker.originatingFile ?: run {
                logger.error(
                    "Cannot determine the source file of @Worker \"${worker.name}\" " +
                        "(${worker.className.canonicalName}). The generated factory would depend " +
                        "on no source file, and an incremental build would drop every worker that " +
                        "was declared in an unchanged file. This is a bug in the KSP plugin — " +
                        "please report it."
                )
                null
            }
        }.distinct()
        return Dependencies(aggregating = true, *originatingFiles.toTypedArray())
    }

    companion object {
        private val AUTO_GENERATED_HEADER = """
            AUTO-GENERATED by KSP WorkerProcessor — do not edit manually.
            Regenerate by rebuilding the project.
            Generated from %d @Worker annotated %s classes.
        """.trimIndent()
    }
}

/**
 * Returns true if [this] class (or any ancestor up the hierarchy) has the given simple name.
 *
 * The original check used `classDecl.superTypes.map { simpleName }` which only inspects
 * *direct* parents. A class like `class MyWorker : BaseAppWorker()` where
 * `BaseAppWorker : AndroidWorker` would be silently skipped — it would never appear in the
 * generated factory and its tasks would fail at runtime with "worker not found".
 *
 * Guarded against cycles (interface/abstract hierarchies can be deep) via [visited].
 */
private fun KSClassDeclaration.extendsWorkerType(
    targetSimpleName: String,
    visited: MutableSet<String> = mutableSetOf()
): Boolean {
    val qualifiedName = qualifiedName?.asString() ?: return false
    if (!visited.add(qualifiedName)) return false  // cycle guard
    for (superType in superTypes) {
        val resolved = superType.resolve().declaration as? KSClassDeclaration ?: continue
        if (resolved.simpleName.asString() == targetSimpleName) return true
        if (resolved.extendsWorkerType(targetSimpleName, visited)) return true
    }
    return false
}

/**
 * Finds the `@Worker` annotation on this class.
 *
 * Matching is done on the *resolved* annotation type, not only on the simple name in
 * scope: a consumer that clashes with the Core `Worker` interface has to alias the
 * annotation (`import ...annotations.Worker as WorkerAnnotation`), and in that case
 * `shortName` is the alias, not "Worker". Matching the qualified name as well keeps
 * such consumers working instead of crashing the build with an opaque
 * `NoSuchElementException`.
 */
private fun KSClassDeclaration.findWorkerAnnotation(): KSAnnotation? =
    annotations.firstOrNull { annotation ->
        annotation.shortName.asString() == "Worker" ||
            annotation.annotationType.resolve().declaration.qualifiedName?.asString() ==
            WORKER_ANNOTATION_QUALIFIED_NAME
    }

internal data class WorkerInfo(
    val name: String,
    val className: ClassName,
    val aliases: List<String> = emptyList(),
    /**
     * The file the `@Worker` was declared in — the source the generated factory depends on.
     *
     * Nullable because a worker without a source file cannot be part of a correct
     * dependency set: the processor reports that as an error instead of pretending the
     * factory depends on nothing.
     */
    val originatingFile: KSFile? = null
)
