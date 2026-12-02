package io.specmatic.core.wsdl.parser.message

import io.specmatic.core.Resolver
import io.specmatic.core.log.logger
import io.specmatic.core.pattern.XMLListPattern
import io.specmatic.core.pattern.XMLUnionPattern
import io.specmatic.core.pattern.parsedPattern
import io.specmatic.core.pattern.resolvedHop
import io.specmatic.core.pattern.ContractException
import io.specmatic.core.pattern.Pattern
import io.specmatic.core.pattern.RegexMatchMode
import io.specmatic.core.pattern.StringPattern
import io.specmatic.core.pattern.XsdStringWhitespace
import io.specmatic.core.pattern.EnumPattern
import io.specmatic.core.pattern.NumberPattern
import io.specmatic.core.pattern.XMLNumericEnumerationPattern
import io.specmatic.core.pattern.XMLStringEnumerationPattern
import io.specmatic.core.pattern.WSDLTypeDerivationMethod
import io.specmatic.core.pattern.XMLPattern
import io.specmatic.core.value.FullyQualifiedName
import io.specmatic.core.value.StringValue
import io.specmatic.core.value.XMLNode
import io.specmatic.core.value.XMLValue
import io.specmatic.core.value.localName
import io.specmatic.core.value.namespacePrefix
import io.specmatic.core.wsdl.parser.WSDL
import io.specmatic.core.wsdl.parser.WSDLTypeInfo
import io.specmatic.core.wsdl.payload.SOAPPayload
import io.specmatic.core.wsdl.payload.SimpleTypedSOAPPayload

data class SimpleElement(
    val wsdlTypeReference: String,
    val element: XMLNode,
    val wsdl: WSDL,
    val simpleTypeNode: XMLNode? = null
) : WSDLElement {
    override fun deriveSpecmaticTypes(specmaticTypeName: String, existingTypes: Map<String, Pattern>, typeStack: Set<String>): WSDLTypeInfo {
        val typeInfo = createSimpleTypeInfo(
            typeSourceNode = simpleTypeNode ?: element,
            wsdl = wsdl,
            existingTypes = existingTypes,
            actualElement = element
        )

        return when {
            (simpleTypeNode ?: element).name == "simpleType" -> {
                val resolvedPattern = typeInfo.effectiveMembers.singleOrNull() ?: return typeInfo
                typeInfo.copy(types = typeInfo.types.plus(specmaticTypeName to resolvedPattern))
            }
            else -> typeInfo
        }
    }

    override fun getSOAPPayload(
        nodeNameForSOAPBody: String,
        specmaticTypeName: String,
        namespaces: Map<String, String>,
        typeInfo: WSDLTypeInfo
    ): SOAPPayload {
        val bodyNode = typeInfo.nodes.first() as XMLNode
        return SimpleTypedSOAPPayload(
            bodyNode,
            namespaces,
            typeInfo.members.firstOrNull() as? XMLPattern ?: XMLPattern(bodyNode),
        )
    }

}

private enum class PrimitiveFamily {
    STRING,
    NUMBER,
    DATETIME,
    DATE,
    BOOLEAN,
    ANYTHING
}

internal data class StringRestrictions(
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val regex: String? = null,
    val enumeration: Set<String>? = null,
    val enumerationPatternGroups: List<List<String>> = emptyList(),
) {
    val isEmpty: Boolean
        get() = minLength == null && maxLength == null && regex == null

    fun merge(narrower: StringRestrictions): StringRestrictions =
        StringRestrictions(
            minLength = listOfNotNull(minLength, narrower.minLength).maxOrNull(),
            maxLength = listOfNotNull(maxLength, narrower.maxLength).minOrNull(),
            regex = narrower.regex ?: regex,
            enumeration = when {
                enumeration == null -> narrower.enumeration
                narrower.enumeration == null -> enumeration
                else -> enumeration intersect narrower.enumeration
            },
            enumerationPatternGroups = enumerationPatternGroups + narrower.enumerationPatternGroups
        )
}

private fun StringRestrictions.withoutUnsupportedDateRegex(): StringRestrictions =
    copy(regex = regex?.takeUnless { expression ->
        expression.any { it in " \t\r\n" } || Regex("""\\[iIcC]|\[[^\]]*-\[""").containsMatchIn(expression)
    })

private data class SimpleTypeReference(
    val fullyQualifiedName: FullyQualifiedName,
    val node: XMLNode,
    val attributeName: String
) {
    val key: SimpleTypeReferenceKey
        get() = SimpleTypeReferenceKey(fullyQualifiedName.namespace, fullyQualifiedName.localName)
}

private data class SimpleTypeReferenceKey(val namespace: String, val localName: String)

private sealed interface ResolvedSimpleType {
    fun withRestrictions(narrower: StringRestrictions): ResolvedSimpleType
    fun value(): StringValue
    fun pattern(): Pattern
    fun xmlPattern(): Pattern = value().exactMatchElseType()
    fun types(): Map<String, Pattern> = emptyMap()
}

private data class ResolvedCompositeSimpleType(private val name: FullyQualifiedName?, val content: Pattern) : ResolvedSimpleType {
    private val key: String? = name?.let {
        "XMLSimpleValue_" + java.util.Base64.getUrlEncoder().withoutPadding()
            .encodeToString("${it.namespace}#${it.localName}".toByteArray(Charsets.UTF_8))
    }

    override fun value() = StringValue("(${checkNotNull(key)})")
    override fun pattern() = content
    override fun xmlPattern(): Pattern = if (name == null) content else super.xmlPattern()
    override fun types() = key?.let { mapOf(it to content) }.orEmpty()
    override fun withRestrictions(narrower: StringRestrictions): ResolvedSimpleType {
        if (!narrower.isEmpty) {
            val restrictions = listOfNotNull(
                narrower.minLength?.let { "minimum-length" },
                narrower.maxLength?.let { "maximum-length" },
                narrower.regex?.let { "regular-expression" }
            ).joinToString(", ")
            throw ContractException("Specmatic does not support $restrictions restrictions on ${content.typeName}.")
        }
        return this
    }
}

private data class ResolvedAtomicSimpleType(
    val primitiveName: String,
    val family: PrimitiveFamily,
    val restrictions: StringRestrictions = StringRestrictions(),
    val numericEnumeration: XMLNumericEnumerationPattern? = null,
) : ResolvedSimpleType {
    override fun withRestrictions(narrower: StringRestrictions): ResolvedSimpleType {
        return when {
            family == PrimitiveFamily.STRING -> {
                val whitespace = enumerationWhitespace
                val normalized = if (whitespace == null) narrower else narrower.copy(
                    enumeration = narrower.enumeration?.map(whitespace::normalize)?.toSet()
                )
                copy(restrictions = restrictions.merge(normalized))
            }
            family == PrimitiveFamily.DATE -> copy(restrictions = restrictions.merge(narrower).withoutUnsupportedDateRegex())
            else -> this
        }
    }

    fun withNumericEnumeration(literals: Set<String>, declaredBase: String): ResolvedAtomicSimpleType =
        copy(numericEnumeration = XMLNumericEnumerationPattern.from(
            baseType = primitiveName,
            declaredBase = declaredBase,
            literals = literals,
            constraints = resolvedHop(parsedPattern(value().string), Resolver()) as NumberPattern,
            inherited = numericEnumeration,
        ))

    override fun pattern(): Pattern = numericEnumeration ?: enumerationPattern ?: parsedPattern(value().string)

    override fun xmlPattern(): Pattern = numericEnumeration ?: enumerationPattern ?: super.xmlPattern()

    val supportsExactLength: Boolean get() = family == PrimitiveFamily.STRING && enumerationWhitespace != null

    private val enumerationWhitespace: XsdStringWhitespace? get() = when (primitiveName) {
        "string" -> XsdStringWhitespace.PRESERVE
        "normalizedString" -> XsdStringWhitespace.REPLACE
        "token", "language", "Name", "NCName", "ID", "IDREF", "ENTITY", "NMTOKEN" -> XsdStringWhitespace.COLLAPSE
        else -> null
    }

    private val enumerationPattern: Pattern? by lazy { buildEnumerationPattern() }

    fun validateStringEnumeration() {
        if (restrictions.enumeration != null) {
            xmlPattern()
        }
    }

    private fun buildEnumerationPattern(): Pattern? {
        val whitespace = enumerationWhitespace
        if (family == PrimitiveFamily.STRING && whitespace != null && restrictions.enumeration != null) {
            val constraints = restrictions.enumerationPatternGroups.map { group ->
                group.map { StringPattern(regex = it, matchMode = RegexMatchMode.WHOLE_VALUE) }
            }
            val resolver = Resolver()
            val values = restrictions.enumeration.map(whitespace::normalize).distinct().filter { value ->
                val length = value.codePointCount(0, value.length)
                length >= (restrictions.minLength ?: 0) &&
                    length <= (restrictions.maxLength ?: Int.MAX_VALUE) &&
                    constraints.all { group -> group.any { it.matches(StringValue(value), resolver).isSuccess() } }
            }
            if (values.isEmpty()) {
                val facets = listOfNotNull(
                    restrictions.minLength?.let { "minLength=$it" },
                    restrictions.maxLength?.let { "maxLength=$it" },
                ) + restrictions.enumerationPatternGroups.flatten().map { "pattern='$it'" }
                val detail = facets.joinToString().takeIf { it.isNotEmpty() }?.let { " ($it)" }.orEmpty()
                throw ContractException("No enumerated values satisfy the combined XSD enumeration restrictions$detail. Check the allowed values and inherited facets.")
            }
            return XMLStringEnumerationPattern(EnumPattern(values.map { StringValue(it, xml = true) }), whitespace)
        }
        return null
    }

    override fun value(): StringValue {
        return when {
            family == PrimitiveFamily.DATE && !restrictions.isEmpty -> constrainedStringValue(restrictions, "xsd-date")
            family == PrimitiveFamily.STRING && !restrictions.isEmpty -> constrainedStringValue(restrictions)
            else -> primitiveTypeValue(primitiveName)
        }
    }
}

fun createSimpleTypeInfo(
    typeSourceNode: XMLNode,
    wsdl: WSDL,
    existingTypes: Map<String, Pattern> = emptyMap(),
    actualElement: XMLNode? = null
): WSDLTypeInfo {
    val resolvedElement = actualElement ?: typeSourceNode

    val namespaceUri = resolvedElement.fullyQualifiedName(wsdl).namespace
    val resolvedType = resolveSimpleType(typeSourceNode, wsdl, emptySet())
    val valuePattern = if (typeSourceNode.findFirstChildByName("simpleType") != null) {
        resolvedType.pattern()
    } else {
        resolvedType.xmlPattern()
    }
    val valueNode = when (valuePattern) {
        is XMLStringEnumerationPattern, is XMLNumericEnumerationPattern -> null
        is XMLUnionPattern -> null
        else -> resolvedType.value()
    }
    val typeInfo = createSimpleType(typeSourceNode, wsdl, resolvedElement, valueNode).let { (nodes, prefix) ->
        toTypeInfo(
            nodes = nodes,
            existingTypes = existingTypes.plus(resolvedType.types()),
            prefix = prefix,
            namespaceUri = namespaceUri,
            valuePattern = valuePattern,
        )
    }

    return typeInfo.withWSDLTypeMetadata(typeSourceNode, wsdl)
}

fun createSimpleType(element: XMLNode, wsdl: WSDL, actualElement: XMLNode? = null): Pair<List<XMLValue>, String?> =
    createSimpleType(element, wsdl, actualElement, simpleTypeValue(element, wsdl))

private fun createSimpleType(element: XMLNode, wsdl: WSDL, actualElement: XMLNode?, value: StringValue?): Pair<List<XMLValue>, String?> {
    val resolvedElement = actualElement ?: element

    val specmaticAttributes = deriveSpecmaticAttributes(resolvedElement)
    val fqname = resolvedElement.fullyQualifiedName(wsdl)
    val prefix = fqname.prefix.ifBlank { null }

    return Pair(listOf(XMLNode(fqname.qName, specmaticAttributes, listOfNotNull(value))), prefix)
}

private fun toTypeInfo(
    nodes: List<XMLValue>,
    existingTypes: Map<String, Pattern>,
    prefix: String?,
    namespaceUri: String? = null,
    valuePattern: Pattern,
): WSDLTypeInfo {
    val members = nodes.map {
        val pattern = XMLPattern(it as XMLNode).plusNamespaceUri(namespaceUri)
        pattern.copy(pattern = pattern.pattern.copy(nodes = listOf(valuePattern)))
    }

    return if (prefix != null) {
        WSDLTypeInfo(
            nodes = nodes,
            members = members,
            types = existingTypes,
            namespacePrefixes = setOf(prefix),
        )
    } else {
        WSDLTypeInfo(
            nodes = nodes,
            members = members,
            types = existingTypes,
        )
    }
}

private fun WSDLTypeInfo.withWSDLTypeMetadata(typeSourceNode: XMLNode, wsdl: WSDL): WSDLTypeInfo {
    val wsdlType = typeSourceNode.typeMetadataName(wsdl)
        ?.takeUnless { it.namespace == primitiveNamespace || (it.namespace.isBlank() && it.localName.isKnownPrimitiveType()) }
    val baseType = typeSourceNode.baseTypeMetadataName()

    return copy(
        members = members.withWSDLTypeMetadata(wsdlType, baseType),
        wsdlTypeNamespace = wsdlType?.namespace,
        wsdlTypeName = wsdlType?.localName,
        wsdlBaseTypeNamespace = baseType?.namespace,
        wsdlBaseTypeName = baseType?.localName,
        wsdlBaseTypeDerivationMethod = typeSourceNode.baseTypeDerivationMethod(),
    )
}

private fun List<Pattern>.withWSDLTypeMetadata(
    wsdlType: FullyQualifiedName?,
    baseType: FullyQualifiedName?
): List<Pattern> =
    map { pattern ->
        when (pattern) {
            is XMLPattern -> pattern.copy(
                pattern = pattern.pattern.copy(
                    wsdlTypeNamespace = wsdlType?.namespace,
                    wsdlTypeName = wsdlType?.localName,
                    wsdlBaseTypeNamespace = baseType?.namespace,
                    wsdlBaseTypeName = baseType?.localName,
                    wsdlBaseTypeDerivationMethod = WSDLTypeDerivationMethod.Restriction.takeIf { baseType != null },
                )
            )
            else -> pattern
        }
    }

private fun XMLNode.typeMetadataName(wsdl: WSDL): FullyQualifiedName? {
    return when (name) {
        "simpleType" -> namedTypeFullyQualifiedName(wsdl)
        else -> attributes["type"]?.let { simpleTypeQualifiedNameFromAttribute("type") }
    }
}

private fun XMLNode.baseTypeMetadataName(): FullyQualifiedName? {
    return restrictionNode(this)?.let { restriction ->
        restriction.attributes["base"]?.let { restriction.simpleTypeQualifiedNameFromAttribute("base") }
    }
}

private fun XMLNode.baseTypeDerivationMethod(): WSDLTypeDerivationMethod? =
    WSDLTypeDerivationMethod.Restriction.takeIf { restrictionNode(this)?.attributes?.containsKey("base") == true }

private fun restrictionFacets(element: XMLNode, supportsExactLength: Boolean): StringRestrictions {
    val restrictionNode = restrictionNode(element) ?: return StringRestrictions()

    val exactLength = if (supportsExactLength) restrictionNode.findNumericRestrictionValue("length") else null
    return StringRestrictions(
        minLength = listOfNotNull(exactLength, restrictionNode.findNumericRestrictionValue("minLength")).maxOrNull(),
        maxLength = listOfNotNull(exactLength, restrictionNode.findNumericRestrictionValue("maxLength")).minOrNull(),
        regex = restrictionNode.findRestrictionPattern(),
        enumerationPatternGroups = restrictionNode.childNodes.filterIsInstance<XMLNode>()
            .filter { it.name == "pattern" }.map { it.getAttributeValue("value") }
            .takeIf { it.isNotEmpty() }?.let { listOf(it) }.orEmpty(),
        enumeration = restrictionNode.childNodes.filterIsInstance<XMLNode>()
            .filter { it.name == "enumeration" }
            .takeIf { it.isNotEmpty() }
            ?.map { it.getAttributeValue("value") }?.toSet()
    )
}

private fun restrictionNode(element: XMLNode): XMLNode? {
    if (element.name == "restriction") {
        return element
    }

    val childElements = element.childNodes.filterIsInstance<XMLNode>()
    return childElements.firstOrNull { it.name == "restriction" }
        ?: childElements.firstOrNull { it.name == "simpleType" }?.let(::restrictionNode)
}

private fun XMLNode.findNumericRestrictionValue(name: String): Int? =
    childNodes.filterIsInstance<XMLNode>()
        .firstOrNull { it.name == name }
        ?.attributes?.get("value")
        ?.toStringLiteral()
        ?.toIntOrNull()

private fun XMLNode.findRestrictionPattern(): String? =
    childNodes.filterIsInstance<XMLNode>()
        .firstOrNull { it.name == "pattern" }
        ?.attributes?.get("value")
        ?.toStringLiteral()

private fun constrainedStringValue(restrictions: StringRestrictions, tokenName: String = "string"): StringValue {
    val restrictionClauses = listOfNotNull(
        restrictions.minLength?.let { "minLength $it" },
        restrictions.maxLength?.let { "maxLength $it" },
        restrictions.regex?.let { "regex $it" },
        restrictions.regex?.let { "matchMode ${RegexMatchMode.WHOLE_VALUE.name}" }
    )

    val token = if (restrictionClauses.isEmpty()) {
        "($tokenName)"
    } else {
        "($tokenName) ${restrictionClauses.joinToString(" ")})"
    }

    return StringValue(token)
}

fun elementTypeValue(element: XMLNode): StringValue =
    primitiveTypeValue(simpleTypeName(element))

fun simpleTypeValue(element: XMLNode, wsdl: WSDL): StringValue = resolveSimpleTypeForValue(element, wsdl).value()

internal fun simpleTypePattern(element: XMLNode, wsdl: WSDL, inline: Boolean = false): Pattern {
    val resolved = resolveSimpleTypeForValue(element, wsdl)
    return if (inline) resolved.pattern() else resolved.xmlPattern()
}

private fun resolveSimpleTypeForValue(element: XMLNode, wsdl: WSDL): ResolvedSimpleType {
    val inlineType = element.findFirstChildByName("simpleType") ?: element.takeUnless { "name" in it.attributes }
    if (inlineType?.findFirstChildByName("union") != null) unsupportedInlineSimpleType("union")
    return resolveSimpleType(element, wsdl, emptySet())
}

private fun unsupportedInlineSimpleType(kind: String): Nothing =
    throw ContractException("Specmatic does not support inline XSD ${kind}s. Define and reference a named XSD $kind.")

private fun resolveSimpleType(element: XMLNode, wsdl: WSDL, visited: Set<SimpleTypeReferenceKey>, requireSupportedPrimitive: Boolean = false): ResolvedSimpleType {
    val inlineType = element.findFirstChildByName("simpleType")
    if (inlineType?.findFirstChildByName("list") != null) unsupportedInlineSimpleType("list")
    val unionType = inlineType ?: element
    unionType.findFirstChildByName("union")?.let { union ->
        val name = unionType.takeIf { it.name == "simpleType" && "name" in it.attributes }
            ?.namedTypeFullyQualifiedName(wsdl)
        val context = name?.let { "XSD union '${it.localName}'" } ?: "XSD union on ${element.oneLineDescription}"
        val references = union.attributes["memberTypes"]?.string.orEmpty()
            .split(Regex("[ \t\r\n]+")).filter(String::isNotEmpty)
        val inlineMembers = union.childNodes.filterIsInstance<XMLNode>().filter { it.name != "annotation" }
        if (references.isEmpty() && inlineMembers.isEmpty())
            throw ContractException("$context must name at least one member type or declare an inline restriction member.")
        val memberReferences = name?.let { visited + SimpleTypeReferenceKey(it.namespace, it.localName) } ?: visited
        val referencedPatterns = references.map { qName ->
            try {
                val reference = union.copy(childNodes = emptyList()).plusAttributes(mapOf("type" to StringValue(qName)))
                resolveSimpleType(reference, wsdl, memberReferences, requireSupportedPrimitive = true).pattern()
            } catch (e: ContractException) {
                throw ContractException("$context cannot use member type '$qName'.", exceptionCause = e)
            }
        }
        val inlineLabels = inlineMembers.indices.map { "inline member ${it + 1}" }
        val inlinePatterns = inlineMembers.mapIndexed { index, member ->
            val label = inlineLabels[index]
            val form = member.childNodes.filterIsInstance<XMLNode>().firstOrNull { it.name != "annotation" }?.name
            if (member.name != "simpleType" || form != "restriction")
                throw ContractException("$context $label uses unsupported XSD form '${form ?: member.name}'. Use a supported named type reference or an inline restriction.")
            try {
                resolveSimpleType(member, wsdl, memberReferences, requireSupportedPrimitive = true).pattern()
            } catch (e: ContractException) {
                throw ContractException("$context cannot use $label.", exceptionCause = e)
            }
        }
        val labels = references.map { "XSD member type '$it'" } + inlineLabels.map { "XSD $it" }
        return ResolvedCompositeSimpleType(name, XMLUnionPattern(referencedPatterns + inlinePatterns, name?.localName, labels))
    }
    element.findFirstChildByName("list")?.let { list ->
        if (element.name != "simpleType" || !element.attributes.containsKey("name"))
            unsupportedInlineSimpleType("list")
        val name = element.namedTypeFullyQualifiedName(wsdl)
        val itemType = list.attributes["itemType"]?.string
        if (list.childNodes.filterIsInstance<XMLNode>().any { it.name != "annotation" })
            throw ContractException("Specmatic does not support inline item definitions in XSD list '${name.localName}'. Reference a named XSD type instead.")
        if (itemType.isNullOrBlank())
            throw ContractException("XSD list '${name.localName}' must name an item type.")
        val item = try {
            resolveSimpleType(list.copy(attributes = list.attributes.plus("type" to StringValue(itemType))), wsdl,
                visited + SimpleTypeReferenceKey(name.namespace, name.localName), requireSupportedPrimitive = true).pattern()
        } catch (e: ContractException) {
            throw ContractException("XSD list '${name.localName}' cannot use item type '$itemType'.", exceptionCause = e)
        }
        return ResolvedCompositeSimpleType(name, XMLListPattern(item, name.localName, itemType))
    }
    val reference = simpleTypeReference(element)
        ?: throw ContractException("Could not find type for node ${element.displayableValue()}")
    val base = reference.fullyQualifiedName

    val resolvedBase = when {
        base.isKnownPrimitiveType() -> ResolvedAtomicSimpleType(base.localName, base.primitiveFamily())
        base.isUnsupportedPrimitiveType() -> {
            if (requireSupportedPrimitive) throw ContractException("Specmatic does not recognize XSD type '${base.qName}'.")
            unsupportedPrimitiveType(base)
        }
        reference.key in visited -> {
            val message = if (requireSupportedPrimitive) "XSD type '${base.qName}' has a circular type reference."
                else "Recursive simple type/simple content base reference ${base.qName} found"
            throw ContractException(message)
        }
        else -> {
            val simpleType = wsdl.findSimpleType(reference.node, reference.attributeName)

            when {
                simpleType != null -> resolveSimpleType(simpleType, wsdl, visited.plus(reference.key), requireSupportedPrimitive)
                else -> resolveComplexSimpleContentBase(reference, base, wsdl, visited.plus(reference.key), requireSupportedPrimitive)
            }
        }
    }

    val supportsExactLength = resolvedBase is ResolvedAtomicSimpleType && resolvedBase.supportsExactLength
    val facets = restrictionFacets(element, supportsExactLength)
    try {
        val literals = facets.enumeration
        if (resolvedBase is ResolvedAtomicSimpleType && resolvedBase.family == PrimitiveFamily.NUMBER &&
            resolvedBase.primitiveName != "numeric" && literals != null
        ) {
            return resolvedBase.withNumericEnumeration(literals, base.qName)
        }

        val resolved = resolvedBase.withRestrictions(facets)
        (resolved as? ResolvedAtomicSimpleType)?.validateStringEnumeration()
        return resolved
    } catch (e: Exception) {
        if (facets.enumeration == null && (resolvedBase as? ResolvedAtomicSimpleType)?.restrictions?.enumeration == null) throw e
        if (e !is ContractException && e !is IllegalArgumentException) throw e
        throw ContractException("Invalid XSD enumeration on ${element.oneLineDescription}.", exceptionCause = e)
    }
}

private fun resolveComplexSimpleContentBase(
    reference: SimpleTypeReference,
    base: FullyQualifiedName,
    wsdl: WSDL,
    visited: Set<SimpleTypeReferenceKey>,
    requireSupportedPrimitive: Boolean
): ResolvedSimpleType {
    val complexType = wsdl.findComplexTypeOrNull(reference.node, reference.attributeName)
        ?: throw ContractException(if (requireSupportedPrimitive) "XSD simple type '${base.qName}' was not found."
            else "Type with name ${base.qName} in ${reference.attributeName} of node ${reference.node.name} could not be found")

    val derivation = complexType.findSimpleContentDerivation(base)

    return when (derivation.name) {
        "extension" -> resolveSimpleType(derivation.baseAsTypeNode(), wsdl, visited)
        "restriction" -> resolveSimpleType(derivation, wsdl, visited)
        else -> throw ContractException("Couldn't recognize simpleContent derivation node $derivation")
    }
}

private fun XMLNode.findSimpleContentDerivation(base: FullyQualifiedName): XMLNode {
    val simpleContent = findFirstChildByName("simpleContent")
        ?: throw ContractException("Complex type ${base.qName} used as simpleContent base does not contain simpleContent/extension or simpleContent/restriction")

    return simpleContent.findFirstChildByName("extension")
        ?: simpleContent.findFirstChildByName("restriction")
        ?: throw ContractException("Complex type ${base.qName} used as simpleContent base does not contain simpleContent/extension or simpleContent/restriction")
}

private fun simpleTypeReference(element: XMLNode): SimpleTypeReference? {
    return when {
        element.attributes.containsKey("type") -> SimpleTypeReference(element.simpleTypeQualifiedNameFromAttribute("type"), element, "type")
        else -> restrictionNode(element)?.let { SimpleTypeReference(it.simpleTypeQualifiedNameFromAttribute("base"), it, "base") }
    }
}

private fun XMLNode.simpleTypeQualifiedNameFromAttribute(attributeName: String): FullyQualifiedName {
    return try {
        fullyQualifiedNameFromAttribute(attributeName)
    } catch (e: ContractException) {
        val qName = getAttributeValue(attributeName)
        val prefix = qName.namespacePrefix()

        if (prefix == "xsd" || prefix == "xs") {
            FullyQualifiedName(prefix, primitiveNamespace, qName.localName())
        } else {
            throw e
        }
    }
}

private fun XMLNode.baseAsTypeNode(): XMLNode =
    copy(attributes = attributes.plus("type" to attributes.getValue("base")))

private fun unsupportedPrimitiveType(base: FullyQualifiedName): ResolvedSimpleType {
    logger.debug("Unsupported XML Schema primitive type ${base.qName}; treating it as string")
    return ResolvedAtomicSimpleType("string", PrimitiveFamily.STRING)
}

private fun FullyQualifiedName.isKnownPrimitiveType(): Boolean {
    return when (namespace) {
        primitiveNamespace -> localName.isKnownPrimitiveType()
        "" -> localName.isKnownPrimitiveType()
        else -> false
    }
}

private fun FullyQualifiedName.isUnsupportedPrimitiveType(): Boolean =
    namespace == primitiveNamespace && !localName.isKnownPrimitiveType()

private fun String.isKnownPrimitiveType(): Boolean =
    this in primitiveTypes || this == "anyType"

private fun FullyQualifiedName.primitiveFamily(): PrimitiveFamily =
    primitiveFamily(localName)

private fun primitiveFamily(typeName: String): PrimitiveFamily = when (typeName) {
    "date" -> PrimitiveFamily.DATE
    in primitiveStringTypes -> PrimitiveFamily.STRING
    in constrainedPrimitiveNumberTypes, in primitiveNumberTypes -> PrimitiveFamily.NUMBER
    in primitiveDateTypes -> PrimitiveFamily.DATETIME
    in primitiveBooleanType -> PrimitiveFamily.BOOLEAN
    "anyType" -> PrimitiveFamily.ANYTHING
    else -> throw ContractException("""Primitive type "$typeName" not recognized""")
}

private fun primitiveTypeValue(typeName: String): StringValue = when (typeName) {
    "date" -> StringValue("(xsd-date)")
    in primitiveStringTypes -> StringValue("(string)")
    in constrainedPrimitiveNumberTypes -> constrainedNumberValue(constrainedPrimitiveNumberTypes.getValue(typeName))
    in primitiveNumberTypes -> StringValue("(number)")
    in primitiveDateTypes -> StringValue("(datetime)")
    in primitiveBooleanType -> StringValue("(boolean)")
    "anyType" -> StringValue("(anything)")
    else -> throw ContractException("""Primitive type "$typeName" not recognized""")
}

private fun constrainedNumberValue(restriction: PrimitiveNumberRestriction): StringValue {
    val clauses = listOfNotNull(
        restriction.minimum?.let { "minimum $it" },
        restriction.maximum?.let { "maximum $it" },
    )

    return if (clauses.isEmpty()) {
        StringValue("(number)")
    } else {
        StringValue("(number) ${clauses.joinToString(" ")})")
    }
}

fun simpleTypeName(element: XMLNode): String {
    return fromTypeAttribute(element) ?: fromRestriction(element) ?: throw ContractException("Could not find type for node ${element.displayableValue()}")
}

fun fromRestriction(element: XMLNode): String? {
    return element.childNodes.find { it is XMLNode && it.name == "restriction" }?.let {
        it as XMLNode
        it.getAttributeValue("base").localName()
    }
}

fun fromTypeAttribute(element: XMLNode): String? {
    return element.attributes["type"]?.toStringLiteral()?.localName()
}
