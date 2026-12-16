package io.specmatic.conversions

import io.specmatic.conversions.lenient.CollectorContext
import io.specmatic.core.Resolver
import io.specmatic.core.pattern.DeferredPattern
import io.specmatic.core.pattern.EnumPattern
import io.specmatic.core.pattern.ExactValuePattern
import io.specmatic.core.pattern.JSONObjectPattern
import io.specmatic.core.pattern.Pattern
import io.specmatic.core.pattern.resolvedHop
import io.specmatic.core.pattern.withOptionality
import io.specmatic.core.pattern.withPatternDelimiters
import io.specmatic.core.value.StringValue

internal class OneOfDiscriminatorRecovery(
    private val property: String,
    targetsByAlias: Map<String, String>,
    collectorContext: CollectorContext,
    private val explicitAliases: Set<String>,
    componentPatterns: Map<String, Pattern>,
) {
    private val resolver = Resolver(newPatterns = componentPatterns)
    private val mappingContext = collectorContext.at("discriminator").at("mapping")
    private val aliasesByTarget = targetsByAlias.entries.groupBy(valueTransform = { it.key }, keySelector = { it.value })

    fun recover(componentName: String?, candidate: Pattern, branchContext: CollectorContext): Pattern {
        val target = componentName ?: return candidate
        val aliases = aliasesByTarget[target] ?: return candidate
        val resolved = resolveObject(candidate) ?: return candidate
        val (fieldKey, boundValue) = synthesizedDiscriminatorField(resolved) ?: return candidate

        val conflicts = aliases.filterNot { it == boundValue }
        if (conflicts.isEmpty()) {
            return candidate
        }

        conflicts.forEach {
            reportConflict(target, it, boundValue, branchContext)
        }

        return resolved.copy(
            typeAlias = withPatternDelimiters(target),
            pattern = resolved.pattern + (fieldKey to EnumPattern(values = aliases.map(::StringValue))),
        )
    }

    private fun resolveObject(candidate: Pattern): JSONObjectPattern? {
        if (candidate is DeferredPattern && !resolver.hasPattern(candidate.pattern)) {
            return null
        }

        return try {
            resolvedHop(candidate, resolver) as? JSONObjectPattern
        } catch (_: Throwable) {
            // Leave unresolved reference chains on the existing conversion path.
            null
        }
    }

    private fun synthesizedDiscriminatorField(pattern: JSONObjectPattern): Pair<String, String>? {
        val fieldKey = if (property in pattern.pattern) {
            property
        } else {
            withOptionality(property)
        }

        val field = pattern.pattern[fieldKey] as? ExactValuePattern ?: return null
        if (!field.discriminator) {
            return null
        }

        val boundValue = (field.pattern as? StringValue)?.string ?: return null
        return fieldKey to boundValue
    }

    private fun reportConflict(target: String, alias: String, boundValue: String, branchContext: CollectorContext) {
        val context = if (alias in explicitAliases) {
            mappingContext.at(alias)
        } else {
            branchContext
        }

        context.record(
            ruleViolation = OpenApiLintViolations.CONFLICTING_DISCRIMINATOR_MAPPING,
            message = "Discriminator '$property' maps '$alias' to '$target' schema, but '$target' schema already uses '$boundValue' as its discriminator value",
        )
    }
}
