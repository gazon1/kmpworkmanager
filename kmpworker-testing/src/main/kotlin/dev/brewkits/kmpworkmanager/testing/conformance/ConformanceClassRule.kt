package dev.brewkits.kmpworkmanager.testing.conformance

import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement

/**
 * The rule that owns the lifecycle of the conformance state of a suite class.
 *
 * JUnit runs the test methods of a class and its `@AfterClass` methods between the `before`
 * and the `after` of a class rule, and the description of a class rule names the class - so
 * the rule knows exactly which run starts and which one ends. The state of the class is
 * created when the run starts and released when it ends: the run of one class never sees the
 * results of another one, and a class that runs again starts with an empty state.
 */
internal class ConformanceClassRule : TestRule {

    override fun apply(base: Statement, description: Description): Statement {
        val className = description.className ?: description.displayName
        return object : Statement() {
            override fun evaluate() {
                ConformanceState.begin(className)
                try {
                    base.evaluate()
                } finally {
                    ConformanceState.finish(className)
                }
            }
        }
    }
}
