package io.specmatic.core.wsdl.parser.message

import io.specmatic.core.pattern.ContractException
import io.specmatic.core.pattern.Pattern
import io.specmatic.core.pattern.WSDLTypeDerivationMethod
import io.specmatic.core.value.XMLNode
import io.specmatic.core.wsdl.parser.WSDL
import io.specmatic.core.wsdl.parser.WSDLTypeInfo

class SimpleContentDerivation(private var simpleContentNode: XMLNode, var wsdl: WSDL) : ComplexTypeChild {
    override fun process(
        wsdlTypeInfos: List<WSDLTypeInfo>,
        existingTypes: Map<String, Pattern>,
        typeStack: Set<String>
    ): List<WSDLTypeInfo> {
        val derivation = simpleContentNode.findSimpleContentDerivation()
        val baseType = derivation.fullyQualifiedNameFromAttribute("base")

        val simpleTypeInfo = WSDLTypeInfo(
            members = listOf(simpleContentDerivationPattern(derivation, wsdl)),
            types = existingTypes,
            wsdlBaseTypeNamespace = baseType.namespace,
            wsdlBaseTypeName = baseType.localName,
            wsdlBaseTypeDerivationMethod = derivation.wsdlTypeDerivationMethod(),
        )

        return wsdlTypeInfos.map { it.plus(simpleTypeInfo) }
    }
}

private fun XMLNode.findSimpleContentDerivation(): XMLNode {
    return findFirstChildByName("extension")
        ?: findFirstChildByName("restriction")
        ?: throw ContractException("Node $realName does not have a child node named extension or restriction")
}

private fun simpleContentDerivationPattern(derivation: XMLNode, wsdl: WSDL) =
    when (derivation.name) {
        "extension" -> simpleTypePattern(derivation.baseAsTypeNode(), wsdl)
        "restriction" -> simpleTypePattern(derivation, wsdl, inline = true)
        else -> throw ContractException("Couldn't recognize simpleContent derivation node $derivation")
    }

private fun XMLNode.baseAsTypeNode(): XMLNode =
    copy(attributes = attributes.plus("type" to attributes.getValue("base")))

private fun XMLNode.wsdlTypeDerivationMethod(): WSDLTypeDerivationMethod? =
    when (name) {
        "extension" -> WSDLTypeDerivationMethod.Extension
        "restriction" -> WSDLTypeDerivationMethod.Restriction
        else -> null
    }
