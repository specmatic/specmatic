package io.specmatic.core.pattern

import io.specmatic.core.Resolver
import io.specmatic.core.pattern.fold.DelegatedPatternCase
import io.specmatic.core.pattern.fold.PatternVisitor
import io.specmatic.core.value.StringValue
import io.specmatic.core.value.Value

internal enum class XsdStringWhitespace {
    PRESERVE,
    REPLACE,
    COLLAPSE;

    fun normalize(value: String): String = when (this) {
        PRESERVE -> value
        REPLACE -> value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')
        COLLAPSE -> value.split(' ', '\t', '\n', '\r').filter(String::isNotEmpty).joinToString(" ")
    }
}

internal data class XMLStringEnumerationPattern(
    private val enumeration: EnumPattern,
    private val whitespace: XsdStringWhitespace,
) : Pattern by enumeration, ScalarType {
    override fun <C, R> accept(visitor: PatternVisitor<C, R>, context: C): R =
        visitor.delegated(DelegatedPatternCase(this, context, enumeration, EnumPattern::class.java) {
            copy(enumeration = it)
        })

    override fun parse(value: String, resolver: Resolver): Value = StringValue(whitespace.normalize(value))

    override fun matches(sampleData: Value?, resolver: Resolver) =
        enumeration.matches(
            if (sampleData is StringValue) StringValue(whitespace.normalize(sampleData.string)) else sampleData,
            resolver,
        )
}
