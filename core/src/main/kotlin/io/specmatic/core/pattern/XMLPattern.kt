package io.specmatic.core.pattern

import io.specmatic.core.*
import io.specmatic.core.Result.Failure
import io.specmatic.core.Result.Success
import io.specmatic.core.pattern.config.NegativePatternConfiguration
import io.specmatic.core.pattern.fold.PatternVisitor
import io.specmatic.core.pattern.fold.XmlElementPatternCase
import io.specmatic.core.utilities.mapZip
import io.specmatic.core.utilities.parseXML
import io.specmatic.core.value.*
import io.specmatic.core.value.fold.Item
import io.specmatic.core.value.fold.XmlAttribute
import io.specmatic.core.wsdl.parser.message.MULTIPLE_ATTRIBUTE_VALUE
import io.specmatic.core.wsdl.parser.message.OCCURS_ATTRIBUTE_NAME
import org.xml.sax.SAXException

const val SPECMATIC_XML_ATTRIBUTE_PREFIX = "${APPLICATION_NAME_LOWER_CASE}_"
const val SOAP_HEADER_REQUIRED_REASON_ATTRIBUTE = "specmatic_soap_header_required_reason"
const val OMIT_EMPTY_SOAP_HEADER_ATTRIBUTE = "specmatic_omit_empty_soap_header"
const val TYPE_ATTRIBUTE_NAME = "specmatic_type"
const val SOAP_BODY = "body"
const val SOAP_FAULT = "fault"
private const val SOAP_ENVELOPE = "Envelope"
private const val SOAP_HEADER = "Header"
private const val SOAP_ENVELOPE_NAMESPACE = "http://schemas.xmlsoap.org/soap/envelope/"
private const val SOAP12_ENVELOPE_NAMESPACE = "http://www.w3.org/2003/05/soap-envelope"

private sealed class WSDLTypeSelection {
    data class Use(val pattern: Pattern) : WSDLTypeSelection()
    data class MalformedQName(val value: String, val reason: String) : WSDLTypeSelection()
    data class Unknown(val assertedType: WSDLTypeName, val declaredType: WSDLTypeName) : WSDLTypeSelection()
    data class Invalid(val assertedType: WSDLTypeName, val declaredType: WSDLTypeName) : WSDLTypeSelection()
    data class Abstract(val assertedType: WSDLTypeName, val declaredType: WSDLTypeName) : WSDLTypeSelection()
}

private data class XMLHeaderName(
    val namespaceUri: String?,
    val localName: String
)

fun toTypeData(node: XMLNode, isSOAP: Boolean? = null, isSOAPHeader: Boolean = false): XMLTypeData {
    val xmlNode = node.copy(attributes = node.attributes - OMIT_EMPTY_SOAP_HEADER_ATTRIBUTE - SOAP_HEADER_REQUIRED_REASON_ATTRIBUTE)
    val attributes = attributeTypeMap(xmlNode)
    val isSOAP = isSOAP ?: (attributes["xmlns"] == ExactValuePattern(StringValue("http://schemas.xmlsoap.org/wsdl/")))
    return XMLTypeData(
        name = node.name,
        realName = node.realName,
        attributes = attributes,
        nodes = nodeTypes(node, isSOAP, isSOAPHeader),
        isSOAP = isSOAP,
        namespaceUri = node.elementNamespaceUriOrNull(),
        isSOAPHeader = isSOAPHeader,
        attributeNamespaceUris = attributeNamespaceUriMap(xmlNode),
        omitEmptySOAPHeader = node.attributes[OMIT_EMPTY_SOAP_HEADER_ATTRIBUTE]?.toStringLiteral() == "true",
        soapHeaderRequiredReason = node.attributes[SOAP_HEADER_REQUIRED_REASON_ATTRIBUTE]?.toStringLiteral(),
        namespaceBindings = node.namespaces,
    )
}

private fun nodeTypes(node: XMLNode, isSOAP: Boolean, isSOAPHeader: Boolean): List<Pattern> {
    return node.childNodes.map { value ->
        when (value) {
            is XMLNode -> XMLPattern(value, isSOAP = isSOAP && !isSOAPHeader, isSOAPHeader = isSOAPHeader(node, value, isSOAP))
            is StringValue, is CDATAValue, is BinaryValue -> value.exactMatchElseType()
        }
    }
}

private fun isSOAPHeader(parentNode: XMLNode, childNode: XMLNode, isSOAP: Boolean): Boolean {
    return isSOAP && isSOAPHeader(
        parentNode.name, parentNode.elementNamespaceUriOrNull(),
        childNode.name, childNode.elementNamespaceUriOrNull()
    )
}

private fun isSOAPHeader(parentName: String, parentNamespace: String?, childName: String, childNamespace: String?): Boolean =
    isSOAPEnvelope(parentName, parentNamespace) &&
        childName == SOAP_HEADER && childNamespace == parentNamespace

private fun isSOAPEnvelope(name: String, namespace: String?): Boolean =
    name == SOAP_ENVELOPE && isSOAPNamespace(namespace)

private fun isSOAPNamespace(namespace: String?): Boolean =
    namespace == SOAP_ENVELOPE_NAMESPACE || namespace == SOAP12_ENVELOPE_NAMESPACE

private fun attributeTypeMap(node: XMLNode): Map<String, Pattern> {
    return node.attributes.mapValues { (key, value) ->
        when {
            value.isPatternToken() -> DeferredPattern(value.trimmed().toStringLiteral(), key)
            else -> ExactValuePattern(value)
        }
    }
}

private fun attributeNamespaceUriMap(node: XMLNode): Map<String, String?> {
    return node.attributes.keys
        .filterNot(::isNamespaceDeclarationAttribute)
        .associate { attributeName ->
            withoutOptionality(attributeName) to node.attributeNamespaceUri(attributeName)
        }
}

private fun isNamespaceDeclarationAttribute(attributeName: String): Boolean =
    attributeName == "xmlns" || attributeName.startsWith("xmlns:")

data class XMLPattern(
    override val pattern: XMLTypeData = XMLTypeData(realName = ""),
    override val typeAlias: String? = null,
    val schemaPointer: String? = null,
    val attributePointers: Map<String, String> = emptyMap()
) : Pattern, XMLChildGenerationPattern {
    override fun <C, R> accept(visitor: PatternVisitor<C, R>, context: C): R {
        return visitor.xmlElement(
            case = XmlElementPatternCase(
                pattern = this,
                context = context,
                children = pattern.nodes.mapIndexed { index, childPattern -> Item(index, childPattern) },
                attributes = pattern.attributes.map { (name, attributePattern) -> XmlAttribute(name, attributePattern) },
                rebuildPattern = { attributes, children ->
                    copy(
                        pattern = pattern.copy(
                            nodes = children.map { it.value },
                            attributes = attributes.associate { it.name to it.value },
                        ),
                    )
                },
            ),
        )
    }

    constructor(
        node: XMLNode,
        typeAlias: String? = null,
        isSOAP: Boolean? = null,
        isSOAPHeader: Boolean = false
    ) : this(toTypeData(node, isSOAP, isSOAPHeader), typeAlias)

    constructor(
        xmlString: String,
        typeAlias: String? = null,
        isSOAP: Boolean? = null,
        isSOAPHeader: Boolean = false
    ) : this(toXMLNode(parseXML(xmlString)), typeAlias, isSOAP, isSOAPHeader)

    fun plusNamespaceUri(namespaceUri: String?): XMLPattern {
        return copy(pattern = pattern.copy(namespaceUri = namespaceUri?.takeIf { it.isNotBlank() }))
    }

    fun withCurrentWSDLTypeOnly(): XMLPattern =
        copy(pattern = pattern.copy(wsdlTypeSelectionMode = WSDLTypeSelectionMode.CurrentTypeOnly))

    // Share repetition mechanics with groups, without exposing a wrapper to XML element consumers.
    private fun occurrenceParticle(): XMLParticlePattern = XMLParticlePattern(
        copy(pattern = pattern.copy(occurrences = null)), requireNotNull(pattern.occurrences)
    )

    internal fun matchCandidates(values: List<Value>, resolver: Resolver): List<ConsumeResult<Value, Value>> =
        if (pattern.occurrences != null) occurrenceParticle().matchCandidates(values, resolver)
        else listOf(matches(values, resolver))

    private fun restoreElementOccurrence(variant: Pattern): XMLPattern = when (variant) {
        is XMLParticlePattern -> elementVariant(variant.member).let {
            it.copy(pattern = it.pattern.copy(occurrences = variant.occurrences))
        }
        is XMLSequencePattern -> copy(pattern = pattern.copy(occurrences = XMLOccurrenceRange(0, 0)))
        else -> elementVariant(variant)
    }

    private fun elementVariant(variant: Pattern): XMLPattern = variant as? XMLPattern
        ?: copy(pattern = pattern.copy(attributes = pattern.attributes - TYPE_ATTRIBUTE_NAME, nodes = listOf(variant)))

    override fun matches(sampleData: List<Value>, resolver: Resolver): ConsumeResult<Value, Value> {
        if (pattern.occurrences != null) return occurrenceParticle().matches(sampleData, resolver)
        val xmlValues = sampleData.filterIsInstance<XMLValue>()
        if (xmlValues.size != sampleData.size)
            return ConsumeResult(Failure("XMLPattern can only match XML values"))

        if (canSkipRecursiveXMLReference(xmlValues, resolver)) {
            return ConsumeResult(Success(), sampleData)
        }

        return when {
            pattern.isOptionalNode() -> matchesOptionalNode(xmlValues, resolver)
            pattern.isMultipleNode() -> matchesMultipleNodes(xmlValues, resolver)
            else -> matchesRequiredNode(xmlValues, sampleData, resolver)
        }
    }

    private fun canSkipRecursiveXMLReference(xmlValues: List<XMLValue>, resolver: Resolver): Boolean {
        if (!hasXMLReferenceCycle(resolver)) {
            return false
        }

        val nextXMLValue = xmlValues.firstOrNull() ?: return true
        return nextXMLValue !is XMLNode || !hasSameExpandedName(nextXMLValue)
    }

    private fun matchesRequiredNode(
        xmlValues: List<XMLValue>,
        sampleData: List<Value>,
        resolver: Resolver
    ): ConsumeResult<Value, Value> = if (xmlValues.isEmpty())
        ConsumeResult(Failure("Didn't get enough values").breadCrumb(this.pattern.name, resolver.locate(schemaPointer)), sampleData)
    else
        ConsumeResult(matches(xmlValues.first(), resolver), xmlValues.drop(1))

    private fun matchesMultipleNodes(
        xmlValues: List<XMLValue>,
        resolver: Resolver
    ): ConsumeResult<Value, Value> {
        val remainder = xmlValues.dropWhile {
            matches(it, resolver) is Success
        }

        return if (remainder.isNotEmpty() && remainder.first().let { it is XMLNode && hasSameExpandedName(it) }) {
            ConsumeResult(matches(remainder.first(), resolver), remainder)
        } else if (remainder.isNotEmpty()) {
            val provisionalError = ProvisionalError<Value>(
                matches(remainder.first(), resolver) as Failure,
                this,
                remainder.first()
            )
            ConsumeResult(Success(), remainder, provisionalError)
        } else {
            ConsumeResult(Success(), remainder)
        }
    }

    private fun matchesOptionalNode(
        xmlValues: List<XMLValue>,
        resolver: Resolver
    ): ConsumeResult<Value, Value> = if (xmlValues.isEmpty())
        ConsumeResult(Success())
    else {
        val xmlValue = xmlValues.first()
        when (val result = matches(xmlValue, resolver)) {
            is Success -> ConsumeResult(Success(), xmlValues.drop(1))
            is Failure -> when {
                xmlValue is XMLNode && hasSameExpandedName(xmlValue) -> ConsumeResult(result, xmlValues)
                else -> ConsumeResult(Success(), xmlValues, ProvisionalError(result, this, xmlValue))
            }
        }
    }

    internal fun hasSameExpandedName(xmlValue: XMLNode): Boolean =
        xmlValue.name == pattern.name && (pattern.requiredNamespaceUri == null ||
            xmlValue.elementNamespaceUriOrNull().orEmpty() == pattern.requiredNamespaceUri)

    override fun matches(sampleData: Value?, resolver: Resolver): Result {
        if (sampleData !is XMLNode) return dataTypeMismatchResult(
            this,
            sampleData,
            resolver.mismatchMessages
        ).breadCrumb(pattern.name, resolver.locate(schemaPointer))

        val cyclePreventionPattern = cyclePreventionPattern()
        if (cyclePreventionPattern != this && !resolver.hasCycle(cyclePreventionPattern)) {
            return resolver.withCyclePrevention(cyclePreventionPattern) { cyclePreventedResolver ->
                matchesXMLNode(sampleData, cyclePreventedResolver)
            }
        }

        return matchesXMLNode(sampleData, resolver)
    }

    private fun matchesXMLNode(sampleData: XMLNode, resolver: Resolver): Result {
        if (pattern.isSOAP && isSOAPEnvelope(pattern.name, pattern.requiredNamespaceUri)) {
            sampleData.namespaceValidationFailure()?.let { return it.breadCrumb(pattern.name, resolver.locate(schemaPointer)) }
            missingRequiredSOAPHeader(sampleData)?.let { return it }
        }
        val matchingType = dereferenceType(resolver)
        val sampleDataWithoutUndeclaredHeader = dropUndeclaredSOAPHeader(sampleData)

        if (matchingType is XMLPattern && matchingType.pattern.anyTypeContent != null) {
            return matchName(sampleData, resolver).ifSuccess {
                matchingType.matchNamespaces(sampleData)
            }.ifSuccess {
                matchingType.pattern.anyTypeContent.matches(sampleData, resolver)
            }.breadCrumb(pattern.name, resolver.locate(schemaPointer))
        }

        if (matchingType.wsdlTypeSelectionMode() == WSDLTypeSelectionMode.Polymorphic) {
            selectWSDLType(sampleData, matchingType, resolver)?.let { selectedType ->
                val matchResult = when (selectedType) {
                    is WSDLTypeSelection.Unknown,
                    is WSDLTypeSelection.Invalid,
                    is WSDLTypeSelection.MalformedQName,
                    is WSDLTypeSelection.Abstract -> failureForWSDLTypeSelection(selectedType)

                    is WSDLTypeSelection.Use -> matchWithSelectedType(selectedType.pattern, sampleDataWithoutUndeclaredHeader, resolver)
                }

                return matchResult.breadCrumb(pattern.name, resolver.locate(schemaPointer))
            }

            if (matchingType.isAbstractWSDLType()) {
                val declaredType = matchingType.wsdlTypeName()
                if (declaredType != null) {
                    return missingXSITypeForAbstractTypeResult(declaredType)
                        .breadCrumb(pattern.name, resolver.locate(schemaPointer))
                }
            }
        }

        if (pattern.isNillable() && sampleData.childNodes.isEmpty()) {
            return when {
                pattern.requiredNamespaceUri == null -> Success()
                matchingType is XMLPattern -> matchingType.matchEmptyNillableNode(sampleData, resolver)
                matchingType is AnyPattern -> matchingType.matches(sampleData, resolver)
                else -> matchEmptyNillableNode(sampleData, resolver)
            }
        }

        return when (matchingType) {
            is XMLPattern -> {
                matchName(sampleDataWithoutUndeclaredHeader, resolver).ifSuccess {
                    matchingType.matchNamespaces(sampleDataWithoutUndeclaredHeader)
                }.ifSuccess {
                    matchingType.matchAttributes(sampleDataWithoutUndeclaredHeader, resolver)
                }.ifSuccess {
                    matchingType.matchNodes(sampleDataWithoutUndeclaredHeader, resolver)
                }
            }

            is AnyPattern -> matchingType.matches(sampleDataWithoutUndeclaredHeader, resolver)
            else -> {
                if (sampleDataWithoutUndeclaredHeader.childNodes.size != 1) {
                    return valueMismatchResult("single node", sampleDataWithoutUndeclaredHeader, resolver.mismatchMessages)
                }

                val valueToMatch =
                    matchingType.parse(sampleDataWithoutUndeclaredHeader.firstChild().toStringLiteral(), resolver)
                matchingType.matches(valueToMatch, resolver)
            }
        }.breadCrumb(pattern.name, resolver.locate(schemaPointer))
    }

    private fun matchWithSelectedType(matchingType: Pattern, sampleData: XMLNode, resolver: Resolver): Result {
        return when (matchingType) {
            is XMLPattern -> {
                if (matchingType.pattern.isNillable() && sampleData.childNodes.isEmpty()) {
                    return matchingType.matchEmptyNillableNode(sampleData, resolver)
                }

                matchingType.matchName(sampleData, resolver).ifSuccess {
                    matchingType.matchNamespaces(sampleData)
                }.ifSuccess {
                    matchingType.matchAttributes(sampleData, resolver)
                }.ifSuccess {
                    matchingType.matchNodes(sampleData, resolver)
                }
            }

            else -> matchWithType(matchingType, sampleData, resolver)
        }
    }

    private fun matchEmptyNillableNode(sampleData: XMLNode, resolver: Resolver): Result {
        if (pattern.requiredNamespaceUri == null) return Success()
        val sampleWithoutNilMetadata = sampleData.copy(attributes = sampleData.attributes.filterNot { (name, _) ->
            name.localName() == "nil" && sampleData.attributeNamespaceUri(name) == XML_SCHEMA_INSTANCE_NAMESPACE
        })
        return matchName(sampleData, resolver).ifSuccess {
            matchNamespaces(sampleData)
        }.ifSuccess {
            matchAttributes(sampleWithoutNilMetadata, resolver)
        }
    }

    private fun matchWithType(matchingType: Pattern, sampleData: XMLNode, resolver: Resolver): Result {
        return when (matchingType) {
            is XMLPattern -> matchWithSelectedType(matchingType.withElementNameFrom(pattern), sampleData, resolver)

            is AnyPattern -> matchingType.matches(sampleData, resolver)
            else -> {
                if (sampleData.childNodes.size != 1) {
                    return valueMismatchResult("single node", sampleData, resolver.mismatchMessages)
                }

                val valueToMatch = matchingType.parse(sampleData.firstChild().toStringLiteral(), resolver)
                matchingType.matches(valueToMatch, resolver)
            }
        }
    }

    private fun invalidXSITypeResult(assertedType: WSDLTypeName, declaredType: WSDLTypeName): Failure {
        return Failure(
            "Invalid type ${assertedType.displayNameForError()}; " +
                "it is not compatible with base type ${declaredType.displayNameForError()}.",
            ruleViolation = StandardRuleViolation.TYPE_MISMATCH
        )
    }

    private fun unknownXSITypeResult(assertedType: WSDLTypeName, declaredType: WSDLTypeName): Failure {
        return Failure(
            "Unknown type ${assertedType.displayNameForError()}; " +
                "no matching type was found in the WSDL/schema set for base type ${declaredType.displayNameForError()}.",
            ruleViolation = StandardRuleViolation.TYPE_MISMATCH
        )
    }

    private fun abstractXSITypeResult(assertedType: WSDLTypeName, declaredType: WSDLTypeName): Failure {
        return Failure(
            "Invalid type ${assertedType.displayNameForError()}; " +
                "it is abstract and cannot be used as a concrete WSDL type for the ${declaredType.displayNameForError()} element.",
            ruleViolation = StandardRuleViolation.TYPE_MISMATCH
        )
    }

    private fun missingXSITypeForAbstractTypeResult(declaredType: WSDLTypeName): Failure {
        return Failure(
            "Missing type for abstract WSDL type ${declaredType.displayNameForError()}; a concrete subtype is required.",
            ruleViolation = StandardRuleViolation.REQUIRED_PROPERTY_MISSING
        )
    }

    private fun failureForWSDLTypeSelection(selectedType: WSDLTypeSelection): Failure {
        return when (selectedType) {
            is WSDLTypeSelection.MalformedQName -> Failure("Invalid xsi:type '${selectedType.value}': ${selectedType.reason}",
                ruleViolation = StandardRuleViolation.INVALID_XML_NAMESPACE_USAGE)
            is WSDLTypeSelection.Unknown -> unknownXSITypeResult(selectedType.assertedType, selectedType.declaredType)
            is WSDLTypeSelection.Invalid -> invalidXSITypeResult(selectedType.assertedType, selectedType.declaredType)
            is WSDLTypeSelection.Abstract -> abstractXSITypeResult(selectedType.assertedType, selectedType.declaredType)
            is WSDLTypeSelection.Use -> error("Cannot convert a valid WSDL type selection to a failure")
        }
    }

    private fun selectWSDLType(sampleData: XMLNode, declaredType: Pattern, resolver: Resolver): WSDLTypeSelection? {
        val assertedType = try {
            sampleData.xsiTypeName()
        } catch (exception: ContractException) {
            if (pattern.requiredNamespaceUri != null) {
                return WSDLTypeSelection.MalformedQName(
                    sampleData.attributeValueByNamespace(XML_SCHEMA_INSTANCE_NAMESPACE, "type")!!.string,
                    exception.message.orEmpty()
                )
            }
            null
        }
        assertedType?.let {
            return selectWSDLType(it, declaredType, resolver)
        }

        return selectWSDLTypeUsingSubstitutionGroupElementName(sampleData, declaredType, resolver)
    }

    private fun selectWSDLType(assertedType: WSDLTypeName?, declaredType: Pattern, resolver: Resolver): WSDLTypeSelection? {
        assertedType ?: return null

        if (assertedType.namespace == XML_SCHEMA_NAMESPACE) {
            return null
        }

        val declaredWSDLType = declaredType.wsdlTypeName() ?: return null
        val payloadAssertedTypePattern = resolver.findPatternForWSDLType(assertedType)
        val payloadAssertedTypePatternCompatibleWithDeclaredType = declaredType.findPatternForWSDLType(assertedType, resolver)
            ?: payloadAssertedTypePattern
                ?.takeIf { it.wsdlTypeName() == declaredWSDLType || it.isDerivedFrom(declaredWSDLType, resolver) }
        val assertedTypeIsKnown = declaredType.knowsWSDLType(assertedType) ||
                payloadAssertedTypePattern != null

        return when {
            assertedType == declaredWSDLType && declaredType.isAbstractWSDLType() ->
                WSDLTypeSelection.Abstract(assertedType, declaredWSDLType)

            payloadAssertedTypePatternCompatibleWithDeclaredType == null && !assertedTypeIsKnown ->
                WSDLTypeSelection.Unknown(assertedType, declaredWSDLType)

            payloadAssertedTypePatternCompatibleWithDeclaredType == null ->
                WSDLTypeSelection.Invalid(assertedType, declaredWSDLType)

            payloadAssertedTypePatternCompatibleWithDeclaredType.isAbstractWSDLType() ->
                WSDLTypeSelection.Abstract(assertedType, declaredWSDLType)

            else ->
                WSDLTypeSelection.Use(mergeReferredPattern(payloadAssertedTypePatternCompatibleWithDeclaredType))
        }
    }

    private fun selectWSDLTypeUsingSubstitutionGroupElementName(sampleData: XMLNode, declaredType: Pattern, resolver: Resolver): WSDLTypeSelection? {
        val declaredWSDLType = declaredType.wsdlTypeName() ?: return null
        val payloadElementName = sampleData.wsdlElementName()
        val substitutionGroupMember = declaredType.wsdlSubstitutionGroupMembers()[payloadElementName] ?: return null
        if (substitutionGroupMember.headBlocksSubstitution) {
            return WSDLTypeSelection.Invalid(substitutionGroupMember.elementName, declaredWSDLType)
        }
        if (substitutionGroupMember.isAbstract) {
            return WSDLTypeSelection.Abstract(substitutionGroupMember.elementName, declaredWSDLType)
        }

        val selectedPattern = declaredType.findPatternForWSDLType(substitutionGroupMember.typeName, resolver)
            ?: resolver.findPatternForWSDLType(substitutionGroupMember.typeName)
            ?: return WSDLTypeSelection.Unknown(substitutionGroupMember.typeName, declaredWSDLType)
        val compatiblePattern = selectedPattern.takeIf {
            it.wsdlTypeName() == declaredWSDLType || it.isDerivedFrom(declaredWSDLType, resolver)
        } ?: return WSDLTypeSelection.Invalid(substitutionGroupMember.typeName, declaredWSDLType)
        if (compatiblePattern.usesDerivationBlockedBySubstitutionHead(declaredWSDLType, substitutionGroupMember, resolver)) {
            return WSDLTypeSelection.Invalid(substitutionGroupMember.typeName, declaredWSDLType)
        }

        if (compatiblePattern.isAbstractWSDLType()) {
            return WSDLTypeSelection.Abstract(substitutionGroupMember.typeName, declaredWSDLType)
        }

        val mergedPatterns = xmlPatternAlternatives(declaredType).flatMap { declaredXMLPattern ->
            declaredXMLPattern.mergeWSDLDerivedPatternAlternatives(compatiblePattern)
        }.map {
            it.withSubstitutionMemberElementDeclaration(substitutionGroupMember).withElementNameFrom(sampleData)
        }.distinct()

        if (mergedPatterns.isEmpty()) {
            return WSDLTypeSelection.Invalid(substitutionGroupMember.typeName, declaredWSDLType)
        }

        val materializedPattern: Pattern = when (mergedPatterns.size) {
            1 -> mergedPatterns.single()
            else -> AnyPattern(pattern = mergedPatterns, extensions = emptyMap())
        }

        return when {
            materializedPattern.isAbstractWSDLType() -> WSDLTypeSelection.Abstract(payloadElementName, declaredWSDLType)
            else -> WSDLTypeSelection.Use(materializedPattern)
        }
    }

    private fun missingRequiredSOAPHeader(sampleData: XMLNode): Failure? {
        val declaration = pattern.nodes.filterIsInstance<XMLPattern>().firstOrNull { it.pattern.isSOAPHeader } ?: return null
        val supplied = sampleData.childNodes.filterIsInstance<XMLNode>().firstOrNull { declaration.hasSameExpandedName(it) }
        val missing = declaration.pattern.nodes.filterIsInstance<XMLPattern>().firstOrNull { block ->
            block.pattern.soapHeaderRequiredReason != null &&
                supplied?.childNodes?.filterIsInstance<XMLNode>()?.none { block.hasSameExpandedName(it) } != false
        } ?: return null
        val name = "{${missing.pattern.requiredNamespaceUri.orEmpty()}}${missing.pattern.name}"
        return Failure("SOAP header block $name is missing. It is required by ${missing.pattern.soapHeaderRequiredReason}.")
            .breadCrumb("Header.${missing.pattern.name}")
    }

    private fun dropUndeclaredSOAPHeader(sampleData: XMLNode): XMLNode {
        if (!pattern.isSOAP || (pattern.requiredNamespaceUri != null && !isSOAPEnvelope(pattern.name, pattern.requiredNamespaceUri))) {
            return sampleData
        }

        if (pattern.nodes.any { it is XMLPattern && it.pattern.name == "Header" }) {
            return sampleData
        }

        val soapHeader =
            sampleData
                .childNodes
                .asSequence()
                .filterIsInstance<XMLNode>()
                .firstOrNull { mightBeSOAPHeader ->
                    mightBeSOAPHeader.name == "Header" &&
                        (mightBeSOAPHeader.childNodes.isEmpty() ||
                            (pattern.requiredNamespaceUri != null && sampleData.childNodes.firstOrNull() === mightBeSOAPHeader && mightBeSOAPHeader.childNodes.all {
                                it is XMLNode && !it.elementNamespaceUriOrNull().isNullOrBlank()
                            })) &&
                        (pattern.requiredNamespaceUri == null || mightBeSOAPHeader.elementNamespaceUriOrNull().orEmpty() == pattern.requiredNamespaceUri)
                }

        val sampleDataWithoutUndeclaredHeader = soapHeader?.let { sampleData.remove(it) } ?: sampleData
        return sampleDataWithoutUndeclaredHeader
    }

    private fun matchNodes(
        sampleData: XMLNode,
        resolver: Resolver,
    ): Result {
        val firstNode = sampleData.firstNode() as? XMLNode
        if (sampleData.name.lowercase() == SOAP_BODY && firstNode?.name?.lowercase() == SOAP_FAULT &&
            (pattern.requiredNamespaceUri == null ||
                (pattern.isSOAP && isSOAPNamespace(pattern.requiredNamespaceUri) && firstNode.elementNamespaceUriOrNull() == pattern.requiredNamespaceUri)))
            return Success()

        val sampleChildNodes = childNodesForMatching(sampleData)

        if (pattern.nodes.any { it is XMLChildGenerationPattern && (it !is XMLPattern || it.pattern.occurrences != null) }) {
            val candidates = xmlSequenceCandidates(pattern.nodes, sampleChildNodes, resolver)
            val complete = candidates.firstOrNull { it.result.isSuccess() && it.remainder.isEmpty() }
            if (complete != null) return complete.result
            val closest = candidates.first()
            return if (!closest.result.isSuccess()) closest.result
                else closest.provisionalError?.result ?: (closest.remainder.first() as XMLValue).matchFailure()
        }

        val results = pattern.nodes.scanIndexed(
            ConsumeResult<XMLValue, Value>(
                Success(),
                sampleChildNodes,
            ),
        ) { index, consumeResult, type ->
            when (val resolvedType = resolvedHop(type, resolver)) {
                is ListPattern -> ConsumeResult(
                    resolvedType.matches(
                        this.listOf(
                            consumeResult.remainder,
                            resolver
                        ), resolver
                    ),
                    emptyList()
                )

                else -> {
                    try {
                        if (sampleChildNodes.size == 1 && consumeResult.remainder.size == 1 && sampleChildNodes.first() is StringValue) {
                            val childValue = when (val childNode = sampleChildNodes[index]) {
                                is StringValue -> when {
                                    childNode.isPatternToken() -> childNode.trimmed()
                                    resolvedType is XMLUnionPattern -> resolvedType.parse(childNode.string, resolver)
                                    else -> {
                                        attempt(
                                            "Couldn't read value ${childNode.string} as type ${resolvedType.pattern}",
                                            breadCrumb = breadCrumbIfXMLTag(resolvedType)
                                        ) { resolvedType.parse(childNode.string, resolver) }
                                    }
                                }

                                else -> childNode
                            }

                            ConsumeResult(resolver.matchesPattern(resolvedType, childValue), emptyList())
                        } else if (sampleChildNodes.isEmpty() && pattern.nodes.size == 1 && resolvedType is XMLUnionPattern) {
                            val emptyValue = resolvedType.parse("", resolver)
                            ConsumeResult(resolver.matchesPattern(resolvedType, emptyValue), emptyList())
                        } else if (expectingEmpty(sampleData, resolvedType, resolver)) {
                            ConsumeResult(Success())
                        } else {
                            resolvedType.matches(consumeResult.remainder, resolver).cast("xml")
                        }
                    } catch (e: ContractException) {
                        ConsumeResult(e.failure(), consumeResult.remainder)
                    }
                }
            }
        }

        return failureFrom(results) ?: Success()
    }

    private fun childNodesForMatching(sampleData: XMLNode): List<XMLValue> {
        if (!pattern.isSOAPHeader || !sampleData.name.equals(SOAP_HEADER, ignoreCase = true)) {
            return sampleData.childNodes
        }

        val headerOrder = soapHeaderOrder() ?: return sampleData.childNodes

        if (sampleData.childNodes.any { it !is XMLNode }) {
            return sampleData.childNodes
        }

        val children = if (pattern.requiredNamespaceUri != null) sampleData.childNodes.filter { child ->
            child !is XMLNode || child.elementNamespaceUriOrNull().isNullOrBlank() || child.headerName() in headerOrder
        } else sampleData.childNodes

        return children.withIndex().sortedWith(
            compareBy<IndexedValue<XMLValue>> { indexedValue ->
                val childNode = indexedValue.value as XMLNode
                headerOrder[childNode.headerName()] ?: Int.MAX_VALUE
            }.thenBy { indexedValue ->
                indexedValue.index
            }
        ).map { it.value }
    }

    private fun soapHeaderOrder(): Map<XMLHeaderName, Int>? {
        val headerPatterns = pattern.nodes.filterIsInstance<XMLPattern>()

        if (headerPatterns.size != pattern.nodes.size) {
            return null
        }

        return headerPatterns.map { it.headerName() }.distinct().withIndex().associate { indexedValue ->
            indexedValue.value to indexedValue.index
        }
    }

    private fun headerName(): XMLHeaderName = XMLHeaderName(pattern.namespaceUri, pattern.name)

    private fun XMLNode.headerName(): XMLHeaderName = XMLHeaderName(elementNamespaceUriOrNull(), name)

    private fun breadCrumbIfXMLTag(resolvedType: Pattern): String {
        return when (resolvedType) {
            is XMLPattern -> resolvedType.pattern.name
            else -> ""
        }
    }

    private fun failureFrom(results: List<ConsumeResult<XMLValue, Value>>): Result? {
        val nodeStructureMismatchError = results.find {
            it.result is Failure
        }?.result

        val nothingEvenCameCloseError = lazy {
            when {
                results.isNotEmpty() && results.last().remainder.isNotEmpty() -> {
                    val unexpectedValue = results.last().remainder.first()
                    unexpectedValue.matchFailure()
                }

                else -> null
            }
        }

        return (nodeStructureMismatchError ?: nothingEvenCameCloseError.value)
    }

    private fun matchNamespaces(sampleData: XMLNode): Result {
        val requiredNamespace = pattern.requiredNamespaceUri ?: return Success()
        val actualNamespace = sampleData.elementNamespaceUriOrNull().orEmpty()
        return when {
            sampleData.namespacePrefix.isNotBlank() && sampleData.elementNamespaceUriOrNull().isNullOrBlank() ->
                Failure("XML namespace prefix ${sampleData.namespacePrefix} cannot be resolved for ${sampleData.realName}",
                    ruleViolation = StandardRuleViolation.INVALID_XML_NAMESPACE_USAGE)
            requiredNamespace != actualNamespace -> namespaceMismatchFailure(requiredNamespace, actualNamespace)
            else -> Success()
        }
    }

    private fun namespaceMismatchFailure(requiredNamespace: String, actualNamespace: String?): Failure {
        val expected = if (requiredNamespace.isEmpty()) "no XML namespace" else "XML namespace '$requiredNamespace'"
        val message = if (actualNamespace == null)
            "Expected $expected for element '${pattern.name}', but the other pattern has no namespace requirement."
        else {
            val actual = if (actualNamespace.isEmpty()) "no namespace" else "'$actualNamespace'"
            "Expected $expected for element '${pattern.name}', got $actual."
        }
        return Failure(message, ruleViolation = StandardRuleViolation.XML_NAMESPACE_MISMATCH)
    }

    private fun matchAttributes(sampleData: XMLNode, resolver: Resolver): Result {
        val patternAttributesWithoutXmlns = pattern.attributes.filterNot {
            it.key == "xmlns" || it.key.startsWith("xmlns:") || it.key.startsWith(SPECMATIC_XML_ATTRIBUTE_PREFIX)
        }.let { attributesWithoutXmlns ->
            dropSOAP11MetadataAttributes(attributesWithoutXmlns, pattern::attributeNamespaceUri)
        }.let { attributesWithoutXmlns ->
            dropPolymorphicXSITypeAttribute(attributesWithoutXmlns, pattern::attributeNamespaceUri)
        }
        val sampleAttributesWithoutXmlns: Map<String, StringValue> = sampleData.attributes.filterNot {
            it.key == "xmlns" ||
                    it.key.startsWith("xmlns:") ||
                    it.key.startsWith(SPECMATIC_XML_ATTRIBUTE_PREFIX)
        }.let { attributesWithoutXmlns ->
            dropSOAP11MetadataAttributes(attributesWithoutXmlns, sampleData::attributeNamespaceUri)
        }.let { attributesWithoutXmlns ->
            dropPolymorphicXSITypeAttribute(attributesWithoutXmlns, sampleData::attributeNamespaceUri)
        }

        val sampleAttributesForKeyCheck = sampleAttributesWithoutXmlns.filterNot { (key, _) ->
            isAllowedByAttributeWildcard(key, sampleData, patternAttributesWithoutXmlns)
        }
        val sampleAttributeNamesByIdentity = sampleAttributesWithoutXmlns.keys.associateBy { sampleAttributeName(it, sampleData) }

        val keyErrors = resolver.findKeyErrorList(
            patternAttributesWithoutXmlns.mapKeys { patternAttributeName(it.key) },
            sampleAttributesForKeyCheck.mapKeys { sampleAttributeName(it.key, sampleData) }
        )
        if (keyErrors.isNotEmpty()) {
            return Failure.fromFailures(keyErrors.map { keyError ->
                val declaredName = patternAttributesWithoutXmlns.keys.firstOrNull {
                    withoutOptionality(patternAttributeName(it)) == withoutOptionality(keyError.canonicalKey)
                }
                val sampleName = sampleAttributeNamesByIdentity[keyError.name]
                val keyLocation = resolver.locate(attributePointers[declaredName] ?: attributePointers[declaredName?.let(::withoutOptionality)])
                val failure = when {
                    pattern.requiredNamespaceUri != null && keyError is MissingKeyError && declaredName != null ->
                        Failure(
                            "Required attribute '${withoutOptionality(declaredName).localName()}' ${attributeNamespaceDescription(pattern.attributeNamespaceUri(declaredName))} is missing.",
                            ruleViolation = StandardRuleViolation.REQUIRED_PROPERTY_MISSING
                        )
                    pattern.requiredNamespaceUri != null && keyError is UnexpectedKeyError && sampleName != null ->
                        Failure(
                            "Unexpected attribute '$sampleName' ${attributeNamespaceDescription(sampleData.attributeNamespaceUri(sampleName))}.",
                            ruleViolation = StandardRuleViolation.UNKNOWN_PROPERTY
                        )
                    else -> keyError.missingKeyToResult("attribute", resolver.mismatchMessages)
                }
                failure.breadCrumb(sampleName
                    ?: if (pattern.requiredNamespaceUri == null) keyError.name else "", keyLocation)
            })
        }

        return matchAttributes(
            patternAttributesWithoutXmlns.mapKeys { patternAttributeName(it.key) },
            sampleAttributesWithoutXmlns.mapKeys { sampleAttributeName(it.key, sampleData) },
            resolver,
            sampleAttributeNamesByIdentity
        )
    }

    private fun isAllowedByAttributeWildcard(
        attributeName: String,
        sampleData: XMLNode,
        declaredAttributes: Map<String, Pattern>
    ): Boolean {
        val declaredAttributeNames = declaredAttributes.keys.map { withoutOptionality(patternAttributeName(it)) }.toSet()

        return withoutOptionality(sampleAttributeName(attributeName, sampleData)) !in declaredAttributeNames &&
                pattern.attributeWildcards.any { it.allows(attributeName, sampleData) }
    }

    private fun attributeNamespaceDescription(namespaceUri: String?): String =
        if (namespaceUri.isNullOrEmpty()) "with no XML namespace" else "in XML namespace '$namespaceUri'"

    private fun patternAttributeName(name: String): String =
        if (pattern.requiredNamespaceUri == null) name else expandedAttributeName(name, pattern.attributeNamespaceUri(name))

    private fun sampleAttributeName(name: String, owner: XMLNode): String =
        if (pattern.requiredNamespaceUri == null) name else expandedAttributeName(name, owner.attributeNamespaceUri(name))

    private fun <T> dropSOAP11MetadataAttributes(
        attributes: Map<String, T>,
        attributeNamespaceUri: (String) -> String?,
    ): Map<String, T> =
        attributes.filterNot { (key, _) ->
            val namespaceUri = runCatching { attributeNamespaceUri(key) }.getOrNull()
            isSOAP11MetadataAttribute(key, namespaceUri)
        }

    private fun isSOAP11MetadataAttribute(attributeName: String, namespaceUri: String?): Boolean {
        val name = attributeName.substringAfter(":")

        return when (name) {
            "encodingStyle" -> namespaceUri == SOAP_ENVELOPE_NAMESPACE
            else -> false
        }
    }

    private fun <T> dropPolymorphicXSITypeAttribute(
        attributes: Map<String, T>,
        attributeNamespaceUri: (String) -> String?,
    ): Map<String, T> {
        if (!shouldDropPolymorphicXSITypeAttribute()) {
            return attributes
        }

        return attributes.filterNot { (key, _) ->
            val namespaceUri = runCatching { attributeNamespaceUri(key) }.getOrNull()
            isXMLSchemaInstanceTypeAttribute(key, namespaceUri)
        }
    }

    private fun shouldDropPolymorphicXSITypeAttribute(): Boolean =
        pattern.wsdlTypeSelectionMode == WSDLTypeSelectionMode.Polymorphic

    private fun matchName(sampleData: XMLNode, resolver: Resolver): Result {
        if (sampleData.name != pattern.name)
            return valueMismatchResult(pattern.name, sampleData.name, resolver.mismatchMessages)

        return Success()
    }

    private fun matchAttributes(
        patternAttributesWithoutXmlns: Map<String, Pattern>,
        sampleAttributesWithoutXmlns: Map<String, StringValue>,
        resolver: Resolver,
        sampleAttributeNamesByIdentity: Map<String, String>
    ): Result =
        mapZip(
            ignoreXMLNamespaces(patternAttributesWithoutXmlns),
            ignoreXMLNamespaces(sampleAttributesWithoutXmlns)
        ).asSequence().map { (key, patternValue, sampleValue) ->
            try {
                val resolvedValue: Value = when {
                    sampleValue.isPatternToken() -> sampleValue.trimmed()
                    else -> patternValue.parse(sampleValue.string, resolver)
                }
                resolver.matchesPattern(patternValue, resolvedValue)
            } catch (e: ContractException) {
                e.failure()
            }.breadCrumb(sampleAttributeNamesByIdentity[key] ?: key)
        }.find { it is Failure } ?: Success()

    private fun <ValueType> ignoreXMLNamespaces(attributes: Map<String, ValueType>): Map<String, ValueType> =
        attributes.filterNot { it.key.lowercase().startsWith("xmlns:") }

    private fun expectingEmpty(sampleData: XMLNode, type: Pattern, resolver: Resolver): Boolean {
        if (sampleData.childNodes.isNotEmpty() || pattern.nodes.size != 1) return false

        val empty = StringValue("")
        val resolvedPatternSet = type.patternSet(resolver).map { resolvedHop(it, resolver) }
        return EmptyStringPattern in resolvedPatternSet ||
            resolvedPatternSet.any { it is StringPattern && it.matches(empty, resolver).isSuccess() } ||
            ((type is XMLListPattern || type is XMLStringEnumerationPattern) && type.matches(empty, resolver).isSuccess())
    }

    override fun listOf(valueList: List<Value>, resolver: Resolver): Value {
        return XMLNode.container(valueList.map { it as XMLNode })
    }

    override fun generate(resolver: Resolver): XMLNode =
        generateXMLNodes(resolver, XMLGenerationState()).asSingleXMLNode()

    override fun generateXML(resolver: Resolver, decisions: XMLGenerationDecisions): Value =
        generateXMLNodes(resolver, XMLGenerationState(decisions)).asSingleXMLNode()

    override fun generateXMLNodes(resolver: Resolver, state: XMLGenerationState): GeneratedNodes {
        if (pattern.occurrences != null) return occurrenceParticle().generateXMLNodes(resolver, state)
        val patternBeingGenerated = cyclePreventionPattern()
        if (patternBeingGenerated == this) {
            return generateXMLAfterDereferencing(resolver, state)
        }

        if (resolver.hasCycle(patternBeingGenerated)) {
            if (canReturnNullOnCycle()) {
                return emptyGeneratedXMLNode(state)
            }

            throw recursiveGenerationException(this)
        }

        return resolver.withCyclePrevention(
            patternBeingGenerated,
            returnNullOnCycle = canReturnNullOnCycle()
        ) { cyclePreventedResolver ->
            generateXMLAfterDereferencing(cyclePreventedResolver, state)
        } ?: emptyGeneratedXMLNode(state)
    }

    private fun generateXMLAfterDereferencing(resolver: Resolver, state: XMLGenerationState): GeneratedNodes {
        if (!pattern.isConcrete()) {
            val dereferenced = dereferenceType(resolver)
            if (dereferenced !is XMLPattern) {
                return generateXMLNodesFrom(dereferenced, resolver, state)
            }
        }

        val concreteWSDLType = concreteWSDLTypeCandidates(resolver).randomOrNull()
        if (concreteWSDLType != null) {
            return concreteWSDLType.generateXMLAfterDereferencing(resolver, state)
        }

        val resolvedPattern = dereferenceType(resolver) as XMLPattern
        val generatedAttributes = resolvedPattern.generateAttributesForXMLNode(resolver, pattern.name)
        val generatedChildNodes = resolvedPattern.generateChildrenForCurrentNode(resolver, state, pattern.name)

        if (resolvedPattern.canOmitEmptySOAPHeader(generatedChildNodes.nodes.isEmpty(), generatedAttributes.keys))
            return GeneratedNodes.none(generatedChildNodes.nextState)

        return GeneratedNodes.fromGeneratedValue(
            resolvedPattern.pattern.generatedXMLNode(generatedAttributes, generatedChildNodes.nodes),
            generatedChildNodes.nextState
        )
    }

    private fun generateAttributesForXMLNode(resolver: Resolver, attributeBreadCrumbName: String): Map<String, StringValue> {
        val nonSpecmaticAttributes = pattern.attributes.filterNot {
            it.key.startsWith(SPECMATIC_XML_ATTRIBUTE_PREFIX)
        }
        val generatedAttributes = nonSpecmaticAttributes.mapKeys { entry ->
            withoutOptionality(entry.key)
        }.mapValues { (key, attributePattern) ->
            attempt(breadCrumb = "$attributeBreadCrumbName.$key") {
                resolver.withCyclePrevention(attributePattern) { cyclePreventedResolver ->
                    cyclePreventedResolver.generate(attributePattern)
                }
            }
        }.mapValues {
            StringValue(it.value.toStringLiteral())
        }

        return generatedAttributes
    }

    private fun generateChildrenForCurrentNode(
        resolver: Resolver,
        state: XMLGenerationState,
        childBreadCrumbName: String
    ): GeneratedNodes =
        pattern.nodes.asSequence().map {
            resolvedHop(it, resolver)
        }.fold(GeneratedNodes.none(state)) { generatedChildrenSoFar, childPattern ->
            val generatedChildNodes = attempt(breadCrumb = childBreadCrumbName) {
                generateXMLNodesOrRecursiveFallback(childPattern, resolver, generatedChildrenSoFar.nextState)
            }
            generatedChildrenSoFar.followedBy(generatedChildNodes)
        }

    private fun generateXMLNodesOrRecursiveFallback(
        childPattern: Pattern,
        resolver: Resolver,
        state: XMLGenerationState
    ): GeneratedNodes {
        val generatedChildNodes = generateXMLNodesIfAllowed(childPattern, resolver, state)
        return generatedChildNodes ?: GeneratedNodes.fromGeneratedValues(recursiveGenerationFallback(childPattern), state)
    }

    private fun generateXMLNodesIfAllowed(
        childPattern: Pattern,
        resolver: Resolver,
        state: XMLGenerationState
    ): GeneratedNodes? =
        when {
            childPattern is XMLPattern && childPattern.pattern.occurrences != null -> childPattern.generateXMLNodes(resolver, state)
            childPattern.shouldSkipXMLNodeDueToCycleCutoff(resolver) -> GeneratedNodes.none(state)
            childPattern is XMLPattern && childPattern.isOptional() -> childPattern.generateOptionalChildWhenSelected(resolver, state)
            childPattern is XMLPattern && childPattern.occurMultipleTimes() -> childPattern.generateRepeatedChildXMLNodes(resolver, state)
            childPattern is XMLPattern && childPattern.hasTypeReference() -> generateXMLNodesForPattern(childPattern, resolver, state)
            else -> resolver.withCyclePrevention(
                childPattern.cyclePreventionPattern(),
                returnNullOnCycle = childPattern.canReturnNullOnCycle()
            ) { cyclePreventedResolver ->
                generateXMLNodesForPattern(childPattern, cyclePreventedResolver, state)
            }
        }

    private fun emptyGeneratedXMLNode(state: XMLGenerationState): GeneratedNodes =
        GeneratedNodes.fromGeneratedValue(XMLNode(pattern.realName, emptyMap(), emptyList()), state)

    override fun newBasedOn(row: Row, resolver: Resolver): Sequence<ReturnValue<Pattern>> =
        newBasedOnWithOccurrences(row, resolver).map { generatedPattern ->
            generatedPattern.ifValue { it.withoutXMLOccurrenceMarkers() }
        }.distinctSOAPVariants()

    private fun <T> Sequence<T>.distinctSOAPVariants(): Sequence<T> = if (pattern.isSOAP) distinct() else this

    private fun newBasedOnWithOccurrences(
        row: Row,
        resolver: Resolver
    ): Sequence<ReturnValue<Pattern>> {
        if (pattern.occurrences != null) return occurrenceParticle().newBasedOn(row, resolver).map { variant ->
            variant.ifValue { restoreElementOccurrence(it) }
        }
        if (!pattern.isConcrete()) {
            val dereferenced = dereferenceType(resolver)
            if (dereferenced !is XMLPattern) {
                return resolver.withCyclePrevention(dereferenced) { cyclePreventedResolver ->
                    dereferenced.newBasedOn(row, cyclePreventedResolver)
                }
            }
        }

        val concreteWSDLTypeCandidates = concreteWSDLTypeCandidates(resolver)
        if (concreteWSDLTypeCandidates.isNotEmpty()) {
            return concreteWSDLTypeCandidates.asSequence().flatMap { selectedPattern ->
                selectedPattern.newBasedOnWithOccurrences(row, resolver)
            }
        }

        return forEachKeyCombinationIn(
            pattern.attributes,
            row, returnValues { attributePattern: Map<String, Pattern> ->
                attempt(breadCrumb = pattern.name) {
                    newMapBasedOn(attributePattern, row, resolver).map { it.value }.map {
                        it.mapKeys { entry -> withoutOptionality(entry.key) }
                    }
                }
            }).map { it.value }.flatMap { newAttributes ->
            val newNodesList = when {
                row.containsField(pattern.name) -> {
                    attempt(breadCrumb = pattern.name) {
                        val dereferenced = dereferenceType(resolver)
                        val parsedData = when (dereferenced) {
                            is XMLPattern -> {
                                if (dereferenced.pattern.nodes.isEmpty())
                                    throw ContractException("Node ${pattern.name} is empty but an example with this name exists")

                                dereferenced.pattern.nodes[0].parse(row.getField(dereferenced.pattern.name), resolver)
                            }

                            else -> dereferenced.parse(row.getField(pattern.name), resolver)
                        }
                        val matchResult = when (dereferenced) {
                            is XMLPattern -> dereferenced.pattern.nodes[0].matches(parsedData, resolver)
                            else -> dereferenced.matches(parsedData, resolver)
                        }

                        if (matchResult is Failure)
                            throw ContractException(matchResult.toFailureReport())

                        sequenceOf(listOf(ExactValuePattern(parsedData)))
                    }
                }

                else -> {
                    listCombinations(pattern.nodes.map { childPattern ->
                        attempt(breadCrumb = pattern.name) {
                            when (childPattern) {
                                is XMLPattern -> {
                                    val returnNullOnCycle = childPattern.canBeOmittedAfterCycle()
                                    val generatedPatterns = when {
                                        childPattern.hasXMLReferenceCycle(resolver) -> sequenceOf(null)
                                        else -> resolver.withCyclePrevention(
                                            childPattern.cyclePreventionPattern(),
                                            returnNullOnCycle = returnNullOnCycle
                                        ) { childResolver ->
                                            val dereferenced = childPattern.dereferenceType(childResolver)

                                            childResolver.withCyclePrevention(
                                                childPattern.cyclePreventionPattern(),
                                                returnNullOnCycle = returnNullOnCycle
                                            ) { cyclePreventedResolver ->
                                                when (dereferenced) {
                                                    is XMLPattern -> when {
                                                        dereferenced.occurMultipleTimes() -> {
                                                            dereferenced.newBasedOnWithOccurrences(row, cyclePreventedResolver)
                                                                .map {
                                                                    (it.value as XMLPattern).withTypeReferenceFrom(
                                                                        childPattern
                                                                    )
                                                                }
                                                        }

                                                        dereferenced.isOptional() -> {
                                                            dereferenced.newBasedOnWithOccurrences(row, cyclePreventedResolver)
                                                                .map {
                                                                    (it.value as XMLPattern).withTypeReferenceFrom(
                                                                        childPattern
                                                                    )
                                                                }.plus(null)
                                                        }

                                                        else -> dereferenced.newBasedOnWithOccurrences(row, cyclePreventedResolver)
                                                            .map {
                                                                (it.value as XMLPattern).withTypeReferenceFrom(
                                                                    childPattern
                                                                )
                                                            }
                                                    }

                                                    else -> dereferenced.newBasedOn(row, cyclePreventedResolver)
                                                        .map {
                                                            it.value
                                                        }
                                                }
                                            }
                                        }
                                    }

                                    generatedPatterns ?: recursiveExampleFallback(childPattern)
                                }

                                else -> resolver.withCyclePrevention(childPattern) { cyclePreventedResolver ->
                                    childPattern.newBasedOn(row, cyclePreventedResolver).map { it.value }
                                }
                            }
                        }
                    }.map { HasValue(it) }).map { it.value }
                }
            }

            newNodesList.map { newNodes ->
                XMLPattern(pattern.copy(attributes = newAttributes, nodes = newNodes))
            }
        }.map { HasValue(it) }
    }

    override fun newBasedOn(resolver: Resolver): Sequence<XMLPattern> =
        newBasedOnWithOccurrences(resolver).map { it.withoutXMLOccurrenceMarkers() as XMLPattern }.distinctSOAPVariants()

    private fun newBasedOnWithOccurrences(resolver: Resolver): Sequence<XMLPattern> {
        if (pattern.occurrences != null) return occurrenceParticle().newBasedOn(resolver).map { restoreElementOccurrence(it) }
        val concreteWSDLTypeCandidates = concreteWSDLTypeCandidates(resolver)
        if (concreteWSDLTypeCandidates.isNotEmpty()) {
            return concreteWSDLTypeCandidates.asSequence().flatMap { selectedPattern ->
                selectedPattern.newBasedOnWithOccurrences(resolver)
            }
        }

        return allOrNothingCombinationIn(
            pattern.attributes,
            Row(),
            null,
            null, returnValues { attributePattern: Map<String, Pattern> ->
                attempt(breadCrumb = this.pattern.name) {
                    newBasedOn(attributePattern, resolver).map {
                        it.mapKeys { entry -> withoutOptionality(entry.key) }
                    }
                }
            }).map { it.value }.flatMap { newAttributes ->
            val newNodesList = allOrNothingListCombinations(pattern.nodes.map { childPattern ->
                attempt(breadCrumb = this.pattern.name) {
                    when (childPattern) {
                        is XMLPattern -> {
                            val returnNullOnCycle = childPattern.canBeOmittedAfterCycle()
                            val generatedPatterns = when {
                                childPattern.hasXMLReferenceCycle(resolver) -> sequenceOf(null)
                                else -> resolver.withCyclePrevention(
                                    childPattern.cyclePreventionPattern(),
                                    returnNullOnCycle = returnNullOnCycle
                                ) { childResolver ->
                                    val dereferenced = childPattern.dereferenceType(childResolver)

                                    childResolver.withCyclePrevention(
                                        childPattern.cyclePreventionPattern(),
                                        returnNullOnCycle = returnNullOnCycle
                                    ) { cyclePreventedResolver ->
                                        when (dereferenced) {
                                            is XMLPattern -> when {
                                                dereferenced.occurMultipleTimes() -> {
                                                    dereferenced.newBasedOnWithOccurrences(cyclePreventedResolver)
                                                        .map { it.withTypeReferenceFrom(childPattern) }
                                                }

                                                dereferenced.isOptional() -> {
                                                    dereferenced.newBasedOnWithOccurrences(cyclePreventedResolver)
                                                        .map { it.withTypeReferenceFrom(childPattern) }
                                                        .plus(null)
                                                }

                                                else -> dereferenced.newBasedOnWithOccurrences(cyclePreventedResolver)
                                                    .map { it.withTypeReferenceFrom(childPattern) }
                                            }

                                            else -> dereferenced.newBasedOn(cyclePreventedResolver)
                                        }
                                    }
                                }
                            }

                            generatedPatterns ?: recursiveExampleFallback(childPattern)
                        }

                        else -> resolver.withCyclePrevention(childPattern) { cyclePreventedResolver ->
                            childPattern.newBasedOn(cyclePreventedResolver)
                        }
                    }
                }
            }
            )

            newNodesList.map { newNodes ->
                XMLPattern(pattern.copy(attributes = newAttributes, nodes = newNodes.toList()))
            }
        }
    }

    private fun concreteWSDLTypeCandidates(resolver: Resolver): List<XMLPattern> {
        val declaredPattern = try {
            dereferenceType(resolver)
        } catch (e: ContractException) {
            return emptyList()
        }

        val lookupPattern = when {
            containsWSDLTypeLookupMetadata(declaredPattern) -> declaredPattern
            containsWSDLTypeLookupMetadata(this) -> this
            else -> declaredPattern
        }

        val declaredWSDLType = lookupPattern.wsdlTypeName() ?: return emptyList()

        if (lookupPattern.wsdlTypeSelectionMode() == WSDLTypeSelectionMode.CurrentTypeOnly) {
            return emptyList()
        }

        when (val selectedType = selectWSDLType(pattern.xsiTypeName(), lookupPattern, resolver)) {
            is WSDLTypeSelection.Use -> {
                if (pattern.xsiTypeName() == declaredWSDLType) {
                    return emptyList()
                }

                return xmlPatternAlternatives(selectedType.pattern).map { it.withCurrentWSDLTypeOnly() }
            }

            is WSDLTypeSelection.Unknown,
            is WSDLTypeSelection.Invalid,
            is WSDLTypeSelection.MalformedQName,
            is WSDLTypeSelection.Abstract -> throw ContractException(
                failureForWSDLTypeSelection(selectedType).toFailureReport()
            )

            null -> Unit
        }

        val basePatterns = concreteBaseWSDLTypeCandidates(lookupPattern)
        val concreteDerivedTypes = lookupPattern.concreteDerivedWSDLPatterns(resolver)

        val derivedPatterns = xmlPatternAlternatives(lookupPattern).flatMap { declaredXMLPattern ->
            concreteDerivedTypes.flatMap { (derivedType, derivedPattern) ->
                declaredXMLPattern.mergeWSDLDerivedPatternAlternatives(derivedPattern).map { mergedPattern ->
                    mergedPattern.withXSIType(derivedType).withCurrentWSDLTypeOnly()
                }
            }
        }

        val candidatePatterns = (basePatterns + derivedPatterns).distinct()

        if (candidatePatterns.isEmpty() && lookupPattern.isAbstractWSDLType()) {
            throw ContractException("Cannot select a concrete WSDL type for abstract type ${declaredWSDLType.namespace}#${declaredWSDLType.localName}; no concrete derived types were found.")
        }

        return candidatePatterns
    }

    private fun concreteBaseWSDLTypeCandidates(declaredPattern: Pattern): List<XMLPattern> {
        if (declaredPattern.isAbstractWSDLType()) {
            return emptyList()
        }

        val declaredType = declaredPattern.wsdlTypeName() ?: return emptyList()
        if (declaredType.namespace == XML_SCHEMA_NAMESPACE) {
            return emptyList()
        }

        return xmlPatternAlternatives(declaredPattern).map { it.withCurrentWSDLTypeOnly() }
    }

    private fun mergeWSDLDerivedPattern(derivedPattern: Pattern): XMLPattern? {
        return when (derivedPattern) {
            is XMLPattern -> mergeReferredPattern(derivedPattern) as? XMLPattern
            else -> wrapDerivedSimpleContentInDeclaredElement(derivedPattern)
        }
    }

    private fun mergeWSDLDerivedPatternAlternatives(derivedPattern: Pattern): List<XMLPattern> {
        return when (derivedPattern) {
            is AnyPattern -> derivedPattern.pattern.flatMap(::mergeWSDLDerivedPatternAlternatives)
            else -> listOfNotNull(mergeWSDLDerivedPattern(derivedPattern))
        }.distinct()
    }

    private fun wrapDerivedSimpleContentInDeclaredElement(derivedPattern: Pattern): XMLPattern =
        copy(pattern = pattern.copy(nodes = listOf(derivedPattern)))

    private fun withSubstitutionMemberElementDeclaration(member: WSDLSubstitutionGroupMember): XMLPattern =
        copy(pattern = pattern.withSubstitutionMemberElementDeclaration(member))

    private fun withXSIType(typeName: WSDLTypeName): XMLPattern {
        val typePrefix = pattern.prefixForNamespace(typeName.namespace) ?: pattern.prefixForElementNamespace(typeName.namespace) ?: pattern.availableNamespacePrefix()
        val typeAttributeValue = listOf(typePrefix, typeName.localName).filter(String::isNotBlank).joinToString(":")
        val schemaInstancePrefix = pattern.prefixForNamespace(XML_SCHEMA_INSTANCE_NAMESPACE) ?: pattern.availableNamespacePrefix("xsi")
        val schemaInstanceTypeAttributeName = "$schemaInstancePrefix:type"
        val namespaceAttributes = pattern.namespaceAttributesForXSIType(typeName.namespace, typePrefix, schemaInstancePrefix)
        val xsiTypeAttribute = schemaInstanceTypeAttributeName to ExactValuePattern(StringValue(typeAttributeValue))

        return copy(
            pattern = pattern.copy(
                attributes = pattern.attributes + namespaceAttributes + xsiTypeAttribute,
                attributeNamespaceUris = pattern.attributeNamespaceUris + mapOf(schemaInstanceTypeAttributeName to XML_SCHEMA_INSTANCE_NAMESPACE)
            )
        )
    }

    private fun withElementNameFrom(node: XMLNode): XMLPattern =
        withElementName(node.name, node.realName, node.elementNamespaceUriOrNull(),
            if (pattern.requiredNamespaceUri != null) node.elementNamespaceUriOrNull().orEmpty() else null)

    private fun withElementNameFrom(typeData: XMLTypeData): XMLPattern =
        withElementName(typeData.name, typeData.realName, typeData.namespaceUri, typeData.requiredNamespaceUri)

    private fun withElementName(name: String, realName: String, namespaceUri: String?, requiredNamespaceUri: String?): XMLPattern =
        copy(
            pattern = pattern.copy(
                name = name,
                realName = realName,
                namespaceUri = namespaceUri,
                requiredNamespaceUri = requiredNamespaceUri,
            )
        )

    override fun negativeBasedOn(
        row: Row,
        resolver: Resolver,
        config: NegativePatternConfiguration
    ): Sequence<ReturnValue<Pattern>> {
        if (pattern.occurrences != null) return occurrenceParticle().negativeBasedOn(row, resolver, config).map { variant ->
            variant.ifValue { restoreElementOccurrence(it) }
        }
        if (!pattern.isConcrete()) {
            return resolver.withCyclePrevention(cyclePreventionPattern(), returnNullOnCycle = canBeOmittedAfterCycle()) { childResolver ->
                dereferenceType(childResolver).negativeBasedOn(row, childResolver, config)
            } ?: emptySequence()
        }
        val occurrenceNegatives = pattern.nodes.asSequence().flatMapIndexed { index, child ->
            resolver.withCyclePrevention(child, returnNullOnCycle = child is XMLPattern && child.canBeOmittedAfterCycle()) { childResolver ->
                child.negativeBasedOn(row, childResolver, config).map { negative ->
                    negative.ifValue<Pattern> { copy(pattern = pattern.copy(nodes = pattern.nodes.toMutableList().apply { this[index] = it })) }
                }
            } ?: emptySequence()
        }
        return newBasedOn(row, resolver).map { HasValue(it.value) } + occurrenceNegatives
    }

    private fun dereferenceType(resolver: Resolver): Pattern {
        if (pattern.isConcrete()) {
            return this
        }

        val specmaticType = pattern.attributes[TYPE_ATTRIBUTE_NAME]
        val resolved = resolver.getPattern("($specmaticType)")
        return mergeReferredPattern(resolved)
    }

    private fun mergeReferredPattern(referred: Pattern): Pattern {
        return when (referred) {
            is XMLPattern -> {
                val attributes = mergeReferringElementAndReferredTypeAttributes(
                    referringElementAttributes = pattern.attributes,
                    referredTypeAttributes = referred.pattern.attributes
                )
                referred.copy(
                    pattern = referred.pattern.copy(
                        name = this.pattern.name,
                        realName = this.pattern.realName,
                        attributes = attributes,
                        namespaceUri = this.pattern.namespaceUri,
                        requiredNamespaceUri = this.pattern.requiredNamespaceUri,
                        occurrences = this.pattern.occurrences,
                        omitEmptySOAPHeader = this.pattern.omitEmptySOAPHeader || referred.pattern.omitEmptySOAPHeader,
                        soapHeaderRequiredReason = this.pattern.soapHeaderRequiredReason ?: referred.pattern.soapHeaderRequiredReason,
                        wsdlSubstitutionGroupMembers = referred.pattern.wsdlSubstitutionGroupMembers + this.pattern.wsdlSubstitutionGroupMembers,
                    ),
                )
            }

            is AnyPattern -> referred.copy(pattern = referred.pattern.map(::mergeReferredPattern))
            else -> referred
        }
    }

    private fun mergeReferringElementAndReferredTypeAttributes(
        referringElementAttributes: Map<String, Pattern>,
        referredTypeAttributes: Map<String, Pattern>
    ): Map<String, Pattern> {
        val referringAttributes = referringElementAttributes.filterKeys { it != TYPE_ATTRIBUTE_NAME }
        val referredAttributesWithoutType = referredTypeAttributes.filterKeys { it != TYPE_ATTRIBUTE_NAME }

        val referringMetadata = referringAttributes.filterKeys(::isXMLPatternMetadataAttribute)
        val referringXMLAttributes = referringAttributes.filterKeys { !isXMLPatternMetadataAttribute(it) }
        val referredMetadata = referredAttributesWithoutType.filterKeys(::isXMLPatternMetadataAttribute)
        val referredXMLAttributes = referredAttributesWithoutType.filterKeys { !isXMLPatternMetadataAttribute(it) }

        return referredMetadata + referringXMLAttributes + referredXMLAttributes + referringMetadata
    }

    private fun isXMLPatternMetadataAttribute(attributeName: String): Boolean =
        attributeName == "xmlns" ||
                attributeName.startsWith("xmlns:") ||
                attributeName.startsWith(SPECMATIC_XML_ATTRIBUTE_PREFIX)

    private fun withTypeReferenceFrom(original: XMLPattern): XMLPattern {
        val referencedType = original.pattern.attributes[TYPE_ATTRIBUTE_NAME] ?: return this
        return copy(pattern = pattern.copy(attributes = pattern.attributes + mapOf(TYPE_ATTRIBUTE_NAME to referencedType)))
    }

    private fun Pattern.withoutXMLOccurrenceMarkers(): Pattern =
        when (this) {
            is XMLPattern -> copy(
                pattern = pattern.copy(
                    attributes = pattern.attributes - OCCURS_ATTRIBUTE_NAME,
                    nodes = pattern.nodes.map { it.withoutXMLOccurrenceMarkers() }.filterNot {
                        it is XMLPattern && it.canOmitEmptySOAPHeader(it.pattern.nodes.isEmpty(), it.pattern.attributes.keys)
                    }
                )
            )

            is XMLSequencePattern -> copy(members = members.map { it.withoutXMLOccurrenceMarkers() })
            is XMLChoiceGroupPattern -> copy(choices = choices.map { choice ->
                choice.map { it.withoutXMLOccurrenceMarkers() }
            })
            is ListPattern -> copy(pattern = pattern.withoutXMLOccurrenceMarkers())
            is AnyPattern -> copy(pattern = pattern.map { it.withoutXMLOccurrenceMarkers() })
            else -> this
        }

    private fun canOmitEmptySOAPHeader(childrenEmpty: Boolean, attributeNames: Set<String>): Boolean =
        pattern.isSOAPHeader && pattern.omitEmptySOAPHeader &&
            childrenEmpty && attributeNames.all(::isXMLPatternMetadataAttribute)

    fun occurMultipleTimes(): Boolean = pattern.getNodeOccurrence() == NodeOccurrence.Multiple

    private fun isOptional(): Boolean = pattern.getNodeOccurrence() == NodeOccurrence.Optional

    private fun recursiveGenerationFallback(pattern: Pattern): List<Value> {
        if (pattern is XMLPattern && pattern.canBeOmittedAfterCycle()) {
            return emptyList()
        }

        throw recursiveGenerationException(pattern)
    }

    private fun recursiveExampleFallback(pattern: Pattern): Sequence<Pattern?> {
        if (pattern is XMLPattern && pattern.canBeOmittedAfterCycle()) {
            return sequenceOf(null)
        }

        throw recursiveGenerationException(pattern)
    }

    private fun canBeOmittedAfterCycle(): Boolean = pattern.occurrences?.allowsZero ?: (occurMultipleTimes() || isOptional())

    private fun Pattern.canReturnNullOnCycle(): Boolean = this is XMLPattern && canBeOmittedAfterCycle()

    private fun Pattern.hasXMLReferenceCycle(resolver: Resolver): Boolean {
        val cyclePreventionPattern = cyclePreventionPattern()
        return cyclePreventionPattern != this && resolver.hasCycle(cyclePreventionPattern)
    }

    private fun Pattern.shouldSkipXMLNodeDueToCycleCutoff(resolver: Resolver): Boolean =
        hasXMLReferenceCycle(resolver)

    private fun generateOptionalChildWhenSelected(resolver: Resolver, state: XMLGenerationState): GeneratedNodes {
        if (resolver.hasCycle(cyclePreventionPattern())) return GeneratedNodes.none(state)

        val optionalTypeKey = optionalTypeKeyForGenerationState(resolver)
        if (!state.decisions.includeOptionalXMLNode()) return GeneratedNodes.none(state)
        if (state.shouldSkipRepeatedOptionalType(optionalTypeKey)) {
            return GeneratedNodes.none(state)
        }

        val stateAfterRememberingOptionalType = state.afterGeneratingOptionalType(optionalTypeKey)

        val generated = resolver.withCyclePrevention(
            cyclePreventionPattern(),
            returnNullOnCycle = true
        ) { cyclePreventedResolver ->
            generateOptionalChildXMLNodes(cyclePreventedResolver, stateAfterRememberingOptionalType)
        } ?: return GeneratedNodes.none(stateAfterRememberingOptionalType)

        return generated
    }

    private fun generateOptionalChildXMLNodes(resolver: Resolver, state: XMLGenerationState): GeneratedNodes {
        val dereferenced = dereferenceType(resolver)
        return when (dereferenced) {
            is XMLPattern -> dereferenced.generateXMLAfterDereferencing(resolver, state)
            else -> generateXMLNodesFrom(dereferenced, resolver, state)
        }
    }

    private fun generateRepeatedChildXMLNodes(resolver: Resolver, state: XMLGenerationState): GeneratedNodes {
        if (resolver.hasCycle(cyclePreventionPattern())) return GeneratedNodes.none(state)

        val generatedOccurrences = 0.until(state.decisions.numberOfMultipleXMLNodes().coerceAtLeast(0))
            .fold(GeneratedNodes.none(state)) { generatedOccurrencesSoFar, _ ->
                val generated = generateXMLNodes(resolver, generatedOccurrencesSoFar.nextState)
                generatedOccurrencesSoFar.followedBy(generated)
            }

        return generatedOccurrences
    }

    private fun optionalTypeKeyForGenerationState(resolver: Resolver): String? {
        referredType?.let { return it }
        pattern.wsdlTypeName()?.let { return it.generationKey() }

        val dereferenced = dereferenceType(resolver) as? XMLPattern ?: return null
        return dereferenced.referredType ?: dereferenced.pattern.wsdlTypeName()?.generationKey()
    }

    private fun generateXMLNodesForPattern(pattern: Pattern, resolver: Resolver, state: XMLGenerationState): GeneratedNodes {
        return when {
            pattern is XMLPattern && pattern.isOptional() -> pattern.generateOptionalChildWhenSelected(resolver, state)
            pattern is XMLPattern && pattern.occurMultipleTimes() -> pattern.generateRepeatedChildXMLNodes(resolver, state)
            else -> generateXMLNodesFrom(pattern, resolver, state)
        }
    }

    private fun hasTypeReference(): Boolean = referredType != null

    private fun Pattern.cyclePreventionPattern(): Pattern {
        val referredType = (this as? XMLPattern)?.referredType ?: return this
        return DeferredPattern(withPatternDelimiters(referredType))
    }

    private fun recursiveGenerationException(pattern: Pattern): ContractException {
        return when (pattern) {
            is XMLPattern -> ContractException("Cannot generate XML for required recursive node ${pattern.pattern.realName}")
            else -> ContractException("Cannot generate recursive XML value for $pattern")
        }
    }

    override fun parse(value: String, resolver: Resolver): Value {
        val document = try {
            parseXML(value)
        } catch (e: SAXException) {
            throw ContractException("Could not parse xml, got error: ${e.localizedMessage ?: e.message}", exceptionCause = e)
        }
        return toXMLNode(document)
    }

    override fun parseToType(valueString: String, resolver: Resolver): Pattern =
        patternFrom(parse(valueString, resolver), resolver) { it.exactMatchElseType() }

    override fun patternFrom(value: Value, resolver: Resolver, parseValueToType: (Value) -> Pattern): Pattern {
        val examplePattern = super<Pattern>.patternFrom(value, resolver, parseValueToType)
        if (pattern.requiredNamespaceUri == null || examplePattern !is XMLPattern) return examplePattern
        return examplePattern.withExampleNamespaces(pattern.isSOAP)
    }

    internal fun withAdditionalSOAPHeaders(example: Value?): XMLPattern {
        if (!pattern.isSOAP || !isSOAPEnvelope(pattern.name, pattern.requiredNamespaceUri)) return this
        val envelope = when (example) {
            is XMLNode -> example
            is StringValue -> runCatching { toXMLNode(parseXML(example.string)) }.getOrNull()
            else -> null
        } ?: return this
        if (envelope.name != pattern.name || envelope.elementNamespaceUriOrNull() != pattern.requiredNamespaceUri) return this
        val header = envelope.childNodes.filterIsInstance<XMLNode>().singleOrNull {
            isSOAPHeader(envelope.name, envelope.elementNamespaceUriOrNull(), it.name, it.elementNamespaceUriOrNull())
        } ?: return this
        val declaredHeader = pattern.nodes.filterIsInstance<XMLPattern>().singleOrNull { it.pattern.isSOAPHeader }
        val declaredNames = declaredHeader?.pattern?.nodes.orEmpty().filterIsInstance<XMLPattern>().map { it.headerName() }.toSet()
        val additional = header.childNodes.filterIsInstance<XMLNode>().filter {
            !it.elementNamespaceUriOrNull().isNullOrBlank() && it.headerName() !in declaredNames
        }.map { XMLPattern(it).withExampleNamespaces(isSOAP = false) }
        if (additional.isEmpty()) return this

        val specializedHeader = if (declaredHeader != null) {
            declaredHeader.copy(pattern = declaredHeader.pattern.copy(
                nodes = declaredHeader.pattern.nodes + additional,
                attributes = declaredHeader.pattern.attributes - OCCURS_ATTRIBUTE_NAME,
                occurrences = null,
            ))
        } else {
            XMLPattern(header, isSOAP = true, isSOAPHeader = true).withExampleNamespaces(isSOAP = true, isSOAPHeader = true)
                .let { it.copy(pattern = it.pattern.copy(nodes = additional)) }
        }
        val nodes = if (declaredHeader != null) pattern.nodes.map { if (it === declaredHeader) specializedHeader else it }
        else listOf(specializedHeader) + pattern.nodes
        return copy(pattern = pattern.copy(nodes = nodes))
    }

    private fun withExampleNamespaces(isSOAP: Boolean, isSOAPHeader: Boolean = false): XMLPattern =
        copy(pattern = pattern.copy(
            requiredNamespaceUri = pattern.namespaceUri.orEmpty(),
            isSOAP = isSOAP,
            isSOAPHeader = isSOAPHeader,
            nodes = pattern.nodes.map { child ->
                if (child is XMLPattern)
                    child.withExampleNamespaces(isSOAP && !isSOAPHeader, isSOAP && isSOAPHeader(
                        pattern.name, pattern.namespaceUri, child.pattern.name, child.pattern.namespaceUri
                    ))
                else child
            }
        ))

    override fun encompasses(
        otherPattern: Pattern,
        thisResolver: Resolver,
        otherResolver: Resolver,
        typeStack: TypeStack
    ): Result {
        val otherResolvedPattern = resolvedHop(otherPattern, otherResolver)
        if (!pattern.isConcrete() || (otherResolvedPattern is XMLPattern && !otherResolvedPattern.pattern.isConcrete())) {
            val pair = PairOfTypes(referredType, (otherResolvedPattern as? XMLPattern)?.referredType)
            if (pair.hasNoNulls() && pair in typeStack) return Success()
            val concrete = dereferenceType(thisResolver)
            val otherConcrete = (otherResolvedPattern as? XMLPattern)?.dereferenceType(otherResolver) ?: otherResolvedPattern
            return concrete.encompasses(otherConcrete, thisResolver, otherResolver, if (pair.hasNoNulls()) typeStack + pair else typeStack)
        }


        return when (otherResolvedPattern) {
            is ExactValuePattern -> otherResolvedPattern.fitsWithin(
                listOf(this),
                otherResolver,
                thisResolver,
                typeStack
            )

            is XMLPattern -> nodeNamesShouldBeEqual(otherResolvedPattern).ifSuccess {
                if (pattern.anyTypeContent != null || otherResolvedPattern.pattern.anyTypeContent != null) {
                    return@ifSuccess when {
                        pattern.anyTypeContent != null && otherResolvedPattern.pattern.anyTypeContent != null &&
                            pattern.anyTypeContent.hasSameDeclarationsAs(otherResolvedPattern.pattern.anyTypeContent) ->
                            thisOccurrenceEncompassesTheOther(this, otherResolvedPattern)
                        else -> Failure("Cannot establish compatibility between different anyType content models")
                    }
                }
                attributesEncompass(otherResolvedPattern, thisResolver, otherResolver, typeStack)
            }.ifSuccess {
                thisOccurrenceEncompassesTheOther(this, otherResolvedPattern)
            }.ifSuccess {
                if ((pattern.nodes + otherResolvedPattern.pattern.nodes).any { it is XMLChildGenerationPattern && (it !is XMLPattern || it.pattern.occurrences != null) }) {
                    return@ifSuccess XMLSequencePattern(pattern.nodes).encompasses(
                        XMLSequencePattern(otherResolvedPattern.pattern.nodes), thisResolver, otherResolver, typeStack)
                }
                val others = otherResolvedPattern.pattern.nodes.map { resolvedHop(it, otherResolver) }
                val these = adapt(
                    adaptFromList(pattern.nodes.map { resolvedHop(it, thisResolver) }, thisResolver),
                    thisResolver
                )

                val adaptedOthers = adapt(others, otherResolver)

                val results =
                    these.runningFold(ConsumeResult<Pattern, Pattern>(adaptedOthers)) { consumeResult, thisOne ->
                        val unmatched = dropOneIfMatching(consumeResult.remainder) { otherOne ->
                            encompassResult(thisOne, otherOne, thisResolver, otherResolver, typeStack)
                        }

                        if (unmatched.size == consumeResult.remainder.size) {
                            val failure = encompassResult(
                                thisOne,
                                unmatched.first(),
                                thisResolver,
                                otherResolver,
                                typeStack
                            ) as Failure
                            ConsumeResult(failure, unmatched)
                        } else {
                            ConsumeResult(Success(), unmatched)
                        }
                    }

                val failureResult = results.find { it.result is Failure }?.result

                failureResult ?: provisionalFailure(results) ?: Success()
            }

            else -> patternMismatchResult(this, otherResolvedPattern, thisResolver.mismatchMessages)
        }.breadCrumb(this.pattern.name, locateForEncompassFailure(otherResolvedPattern, thisResolver, otherResolver))
    }

    private fun locateForEncompassFailure(otherResolvedPattern: Pattern, thisResolver: Resolver, otherResolver: Resolver): SourceLocation? {
        val otherPointer = (otherResolvedPattern as? XMLPattern)?.schemaPointer
        return otherResolver.locate(otherPointer) ?: thisResolver.locate(schemaPointer)
    }

    private fun attributesEncompass(
        otherResolvedPattern: XMLPattern,
        thisResolver: Resolver,
        otherResolver: Resolver,
        typeStack: TypeStack,
    ): Result {
        val thisAttributes =
            pattern.attributes.filterNot { isXMLPatternMetadataAttribute(it.key) }
        val otherAttributes = otherResolvedPattern.pattern.attributes.filterNot {
            isXMLPatternMetadataAttribute(it.key)
        }

        val declaredAttributeResult = mapEncompassesMap(
            thisAttributes.mapKeys { patternAttributeName(it.key) },
            otherAttributes.mapKeys { otherResolvedPattern.patternAttributeName(it.key) },
            thisResolver,
            otherResolver,
            typeStack,
            otherPropertyPointers = otherResolvedPattern.attributePointers.mapKeys { otherResolvedPattern.patternAttributeName(it.key) },
            thisPropertyPointers = this.attributePointers.mapKeys { patternAttributeName(it.key) }
        )

        val thisAttributeNames = thisAttributes.keys.map { withoutOptionality(patternAttributeName(it)) }.toSet()
        val extraAttributeFailures =
            otherAttributes.keys.filter { withoutOptionality(otherResolvedPattern.patternAttributeName(it)) !in thisAttributeNames }.mapNotNull { attributeName ->
                val namespaceUri = otherResolvedPattern.pattern.attributeNamespaceUri(attributeName)
                val rawName = withoutOptionality(attributeName)
                val otherPointer = otherResolvedPattern.attributePointers[attributeName] ?: otherResolvedPattern.attributePointers[rawName]
                when {
                    pattern.attributeWildcards.any { it.namespaceConstraint.allows(namespaceUri) } -> null
                    else -> Failure("XML attribute compatibility failed: attribute \"$attributeName\" is present in the other pattern, but this pattern does not declare it and has no anyAttribute wildcard that allows it.")
                        .breadCrumb(rawName, otherResolver.locate(otherPointer))
                }
            }

        val wildcardFailures = otherResolvedPattern.pattern.attributeWildcards.mapNotNull { otherWildcard ->
            when {
                pattern.attributeWildcards.any { it.encompasses(otherWildcard) } -> null
                else -> Failure("XML attribute compatibility failed: wildcard ${otherWildcard.namespaceConstraint.description} is present in the other pattern, but this pattern has no compatible anyAttribute wildcard.")
            }
        }

        return Result.fromResults(listOf(declaredAttributeResult) + extraAttributeFailures + wildcardFailures)
    }

    private fun provisionalFailure(results: List<ConsumeResult<Pattern, Pattern>>): Failure? {
        if (results.isEmpty() || results.last().remainder.isEmpty())
            return null

        val provisionalError = results.map { it.provisionalError?.result }.filterIsInstance<Failure>().firstOrNull()

        return provisionalError ?: genericProvisionalFailure(results)
    }

    private fun genericProvisionalFailure(results: List<ConsumeResult<Pattern, Pattern>>): Failure {
        val unmatched = results.last().remainder

        val nodeDescriptor = when (unmatched.size) {
            1 -> "Node"
            else -> "Nodes"
        }

        val names = unmatched.joinToString(", ") {
            when (it) {
                is XMLPattern -> it.pattern.name
                else -> it.typeName
            }
        }

        return Failure("$nodeDescriptor named $names were not matched")
    }

    private fun dropOneIfMatching(remainder: List<Pattern>, test: (Pattern) -> Result): List<Pattern> {
        if (remainder.isEmpty())
            return remainder

        val first = remainder.first()

        return when (test(first)) {
            is Success -> remainder.drop(1)
            is Failure -> remainder
        }
    }

    private fun encompassResult(
        thisOne: Pattern,
        otherOne: Pattern,
        thisResolver: Resolver,
        otherResolver: Resolver,
        typeStack: TypeStack
    ): Result {
        return try {
            val otherOneAdjustedForExactValue = when {
                otherOne is ExactValuePattern && otherOne.pattern is StringValue -> ExactValuePattern(
                    thisOne.parse(
                        otherOne.pattern.string,
                        thisResolver
                    )
                )

                else -> otherOne
            }

            thisOne.encompasses(otherOneAdjustedForExactValue, thisResolver, otherResolver, typeStack)
        } catch (e: Throwable) {
            Failure(e.message ?: e.javaClass.name)
        }

    }

    private fun getNodeOccurrence(): NodeOccurrence {
        return pattern.getNodeOccurrence()
    }

    private fun thisOccurrenceEncompassesTheOther(thisOne: XMLPattern, otherOne: XMLPattern): Result {
        if (thisOne.pattern.occurrences != null || otherOne.pattern.occurrences != null) {
            return if (thisOne.pattern.occurrenceRange().encompasses(otherOne.pattern.occurrenceRange())) Success()
            else Failure("XML occurrence range ${thisOne.pattern.occurrenceRange()} does not encompass ${otherOne.pattern.occurrenceRange()}")
        }
        val thisTypeOccurrence = thisOne.pattern.getAttributeValue(OCCURS_ATTRIBUTE_NAME)
        val otherTypeOccurrence = otherOne.pattern.getAttributeValue(OCCURS_ATTRIBUTE_NAME)

        return when (thisTypeOccurrence) {
            otherTypeOccurrence -> Success()
            else -> thisOne.getNodeOccurrence().encompasses(otherOne.getNodeOccurrence())
        }
    }

    private fun nodeNamesShouldBeEqual(otherResolvedPattern: XMLPattern) = when {
        pattern.name != otherResolvedPattern.pattern.name ->
            Failure("Expected a node named ${pattern.name}, but got ${otherResolvedPattern.pattern.name} instead.")

        pattern.requiredNamespaceUri != null && pattern.requiredNamespaceUri != otherResolvedPattern.pattern.requiredNamespaceUri ->
            namespaceMismatchFailure(pattern.requiredNamespaceUri, otherResolvedPattern.pattern.requiredNamespaceUri)

        else -> Success()
    }

    private fun adapt(types: List<Pattern>, resolver: Resolver): List<Pattern> {
        if (types.isEmpty())
            return listOf(EmptyStringPattern)

        return adaptFromList(types, resolver)
    }

    private fun adaptFromList(types: List<Pattern>, resolver: Resolver): List<Pattern> {
        val first = types.firstOrNull()

        if (first is ListPattern) {
            val typeName = first.pattern.pattern.toString().removeSurrounding("(", ")")
            val type = resolver.getPattern("($typeName)")
            if (type !is XMLPattern)
                throw ContractException("A list specification inside an XML definition must refer to an XML type. But $typeName is not an XML type.")

            val multipleOccursAttribute =
                mapOf(OCCURS_ATTRIBUTE_NAME to ExactValuePattern(StringValue(MULTIPLE_ATTRIBUTE_VALUE)))

            return listOf(
                type.copy(
                    pattern = type.pattern.copy(
                        attributes = type.pattern.attributes.plus(
                            multipleOccursAttribute
                        )
                    )
                )
            )
        }

        return types
    }

    val referredType: String?
        get() {
            return pattern.attributes[TYPE_ATTRIBUTE_NAME]?.let {
                it as ExactValuePattern
                it.pattern.toStringLiteral()
            }
        }

    override val typeName: String = "xml"

}

private fun XMLNode.xsiTypeName(): WSDLTypeName? {
    val value = attributeValueByNamespace(XML_SCHEMA_INSTANCE_NAMESPACE, "type")?.string?.trim() ?: return null
    val name = fullyQualifiedNameFromQName(value)
    return WSDLTypeName(name.namespace, name.localName, name.prefix.ifBlank { null })
}

private fun XMLNode.wsdlElementName(): WSDLTypeName =
    WSDLTypeName(elementNamespaceUriOrNull().orEmpty(), name)

private fun Pattern.findPatternForWSDLType(typeName: WSDLTypeName, resolver: Resolver): Pattern? {
    val typeKey = wsdlCompatibleTypeKeys()[typeName] ?: return null
    return resolver.patternForWSDLKey(typeKey)
}

internal fun Resolver.findPatternForWSDLType(typeName: WSDLTypeName): Pattern? {
    return newPatterns.values.firstOrNull { pattern ->
        pattern.wsdlTypeName() == typeName
    }
}

private fun Pattern.knowsWSDLType(typeName: WSDLTypeName): Boolean =
    wsdlKnownTypeKeys().containsKey(typeName)

private fun Pattern.concreteDerivedWSDLPatterns(resolver: Resolver): List<Pair<WSDLTypeName, Pattern>> {
    return wsdlConcreteSubtypeKeys().mapNotNull { (typeName, typeKey) ->
        if (typeName.namespace == XML_SCHEMA_NAMESPACE) return@mapNotNull null

        val pattern = resolver.patternForWSDLKey(typeKey) ?: return@mapNotNull null
        if (pattern.isAbstractWSDLType()) return@mapNotNull null

        typeName to pattern
    }
}

private fun containsWSDLTypeLookupMetadata(pattern: Pattern): Boolean =
    pattern.wsdlKnownTypeKeys().isNotEmpty() ||
            pattern.wsdlCompatibleTypeKeys().isNotEmpty() ||
            pattern.wsdlConcreteSubtypeKeys().isNotEmpty()

private fun xmlPatternAlternatives(pattern: Pattern): List<XMLPattern> {
    return when (pattern) {
        is XMLPattern -> listOf(pattern)
        is AnyPattern -> pattern.pattern.flatMap(::xmlPatternAlternatives)
        else -> emptyList()
    }
}

private fun Resolver.patternForWSDLKey(typeKey: String): Pattern? {
    val rawTypeKey = withoutPatternDelimiters(typeKey)
    return newPatterns[typeKey] ?: newPatterns[withPatternDelimiters(rawTypeKey)] ?: newPatterns[rawTypeKey]
}

private fun Pattern.wsdlKnownTypeKeys(): Map<WSDLTypeName, String> {
    return when (this) {
        is XMLPattern -> pattern.wsdlKnownTypeKeys
        is AnyPattern -> pattern.flatMap { it.wsdlKnownTypeKeys().entries }.associate { it.toPair() }
        else -> emptyMap()
    }
}

private fun Pattern.wsdlCompatibleTypeKeys(): Map<WSDLTypeName, String> {
    return when (this) {
        is XMLPattern -> pattern.wsdlCompatibleTypeKeys
        is AnyPattern -> pattern.flatMap { it.wsdlCompatibleTypeKeys().entries }.associate { it.toPair() }
        else -> emptyMap()
    }
}

private fun Pattern.wsdlConcreteSubtypeKeys(): Map<WSDLTypeName, String> {
    return when (this) {
        is XMLPattern -> pattern.wsdlConcreteSubtypeKeys
        is AnyPattern -> pattern.flatMap { it.wsdlConcreteSubtypeKeys().entries }.associate { it.toPair() }
        else -> emptyMap()
    }
}

private fun Pattern.wsdlSubstitutionGroupMembers(): Map<WSDLTypeName, WSDLSubstitutionGroupMember> {
    return when (this) {
        is XMLPattern -> pattern.wsdlSubstitutionGroupMembers
        is AnyPattern -> pattern.flatMap { it.wsdlSubstitutionGroupMembers().entries }.associate { it.toPair() }
        else -> emptyMap()
    }
}

private fun Pattern.wsdlTypeName(): WSDLTypeName? {
    return when (this) {
        is XMLPattern -> pattern.wsdlTypeName()
        is AnyPattern -> pattern.asSequence().mapNotNull { it.wsdlTypeName() }.firstOrNull()
        else -> null
    }
}

private fun Pattern.isAbstractWSDLType(): Boolean {
    return when (this) {
        is XMLPattern -> pattern.wsdlTypeIsAbstract
        is AnyPattern -> pattern.any { it.isAbstractWSDLType() }
        else -> false
    }
}

private fun Pattern.wsdlTypeSelectionMode(): WSDLTypeSelectionMode {
    return when (this) {
        is XMLPattern -> pattern.wsdlTypeSelectionMode
        is AnyPattern -> pattern.asSequence()
            .map { it.wsdlTypeSelectionMode() }
            .firstOrNull { it == WSDLTypeSelectionMode.CurrentTypeOnly }
            ?: WSDLTypeSelectionMode.Polymorphic

        else -> WSDLTypeSelectionMode.Polymorphic
    }
}

internal fun Pattern.isDerivedFrom(baseType: WSDLTypeName, resolver: Resolver): Boolean {
    return when (this) {
        is XMLPattern -> pattern.isDerivedFrom(baseType, resolver) ||
                referredType?.let { resolver.patternForWSDLKey(it)?.isDerivedFrom(baseType, resolver) } == true
        is AnyPattern -> pattern.any { it.isDerivedFrom(baseType, resolver) }
        else -> false
    }
}

internal fun Pattern.usesBlockedDerivationToReach(
    baseType: WSDLTypeName,
    blockedMethods: Set<WSDLTypeDerivationMethod>,
    resolver: Resolver
): Boolean {
    if (blockedMethods.isEmpty()) {
        return false
    }

    return when (this) {
        is XMLPattern -> pattern.usesBlockedDerivationToReach(baseType, blockedMethods, resolver) ||
                referredType?.let { resolver.patternForWSDLKey(it)?.usesBlockedDerivationToReach(baseType, blockedMethods, resolver) } == true
        is AnyPattern -> pattern.any { it.usesBlockedDerivationToReach(baseType, blockedMethods, resolver) }
        else -> false
    }
}

private fun Pattern.usesDerivationBlockedBySubstitutionHead(
    declaredType: WSDLTypeName,
    substitutionGroupMember: WSDLSubstitutionGroupMember,
    resolver: Resolver
): Boolean =
    usesBlockedDerivationToReach(declaredType, substitutionGroupMember.headBlockedDerivationMethods, resolver)

private fun XMLTypeData.isDerivedFrom(baseType: WSDLTypeName, resolver: Resolver): Boolean {
    val directBase = wsdlBaseTypeName?.let { baseName ->
        WSDLTypeName(wsdlBaseTypeNamespace.orEmpty(), baseName)
    } ?: return false

    if (directBase == baseType) {
        return true
    }

    val basePattern = resolver.findPatternForWSDLType(directBase) ?: return false
    return basePattern.isDerivedFrom(baseType, resolver)
}

private fun XMLTypeData.usesBlockedDerivationToReach(
    baseType: WSDLTypeName,
    blockedMethods: Set<WSDLTypeDerivationMethod>,
    resolver: Resolver
): Boolean {
    val directBase = wsdlBaseTypeName?.let { baseName ->
        WSDLTypeName(wsdlBaseTypeNamespace.orEmpty(), baseName)
    } ?: return false

    val directMethodIsBlocked = wsdlBaseTypeDerivationMethod in blockedMethods
    if (directBase == baseType) {
        return directMethodIsBlocked
    }

    val basePattern = resolver.findPatternForWSDLType(directBase) ?: return false
    if (!basePattern.isDerivedFrom(baseType, resolver)) {
        return false
    }

    return directMethodIsBlocked || basePattern.usesBlockedDerivationToReach(baseType, blockedMethods, resolver)
}

private fun <T> PLACEHOLDER_USE_GIT_BLAME_TO_FIND_RELEVANT_COMMIT(value: T, s: String): T {
    return value
}
