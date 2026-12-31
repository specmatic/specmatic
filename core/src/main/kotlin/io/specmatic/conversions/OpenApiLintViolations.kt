package io.specmatic.conversions

import io.specmatic.core.RuleViolation
import io.specmatic.core.IssueSeverity

enum class OpenApiLintViolations(
    override val id: String,
    override val title: String,
    override val summary: String? = null,
    override val severity: IssueSeverity = IssueSeverity.ERROR
): RuleViolation {
    /* -------- Length constraints -------- */
    INVALID_MIN_LENGTH(
        id = "OAS0001",
        title = "Invalid min length",
        summary = "Minimum length must be a positive integer"
    ),

    INVALID_MAX_LENGTH(
        id = "OAS0002",
        title = "Invalid max length",
        summary = "Maximum length must be greater than or equal to minimum length"
    ),

    LENGTH_EXCEEDS_LIMIT(
        id = "OAS0003",
        title = "Excessive length",
        summary = "Length should not exceed recommended maximum of 4MB"
    ),

    PATTERN_LENGTH_INCOMPATIBLE(
        id = "OAS0004",
        title = "Pattern length conflict",
        summary = "Pattern must be able to generate values matching the minimum and maximum length"
    ),

    INVALID_REGEX_FORMAT(
        id = "OAS0008",
        title = "Invalid regex format",
        summary = "Pattern must be a valid regular expression supported by Specmatic"
    ),

    /* -------- Numeric constraints -------- */
    INVALID_NUMERIC_BOUNDS(
        id = "OAS0005",
        title = "Invalid numeric bounds",
        summary = "Maximum must be greater than or equal to minimum"
    ),

    /* -------- Object constraints -------- */
    INVALID_MIN_PROPERTIES(
        id = "OAS0006",
        title = "Invalid min properties",
        summary = "Minimum property count must be non-negative and achievable with the permitted properties"
    ),

    INVALID_MAX_PROPERTIES(
        id = "OAS0007",
        title = "Invalid max properties",
        summary = "Maximum property count must be non-negative and accommodate the minimum and required properties"
    ),

    /* -------- Parameters -------- */
    INVALID_PARAMETER_DEFINITION(
        id = "OAS0010",
        title = "Invalid parameter definition",
        summary = "Parameters must define required properties such as 'name', 'schema', etc."
    ),

    PATH_PARAMETER_MISSING(
        id = "OAS0011",
        title = "Missing path parameter",
        summary = "All path template segments must be defined as parameters"
    ),

    REQUIRED_QUERY_OBJECT_CONFLICT(
        id = "OAS0012",
        title = "Required query object conflict",
        summary = "A required form-exploded object query parameter must have at least one required schema property to make a concrete query parameter mandatory",
        severity = IssueSeverity.WARNING
    ),

    QUERY_PARAMETER_TYPE_COLLISION(
        id = "OAS0013",
        title = "Query parameter type collision",
        summary = "Query parameters that serialize to the same wire key should have compatible schemas",
        severity = IssueSeverity.WARNING
    ),

    INVALID_NESTED_QUERY_PARAMETER_EXAMPLE(
        id = "OAS0014",
        title = "Invalid nested query parameter example",
        summary = "Nested query parameter examples must use valid keys that match the parameter schema and inferred nested query syntax"
    ),

    UNSUPPORTED_NESTED_QUERY_PARAMETER_SCHEMA(
        id = "OAS0015",
        title = "Unsupported nested query parameter schema",
        summary = "Nested query parameter schemas must resolve to unambiguous object, array, or scalar shapes"
    ),

    /* -------- Security -------- */
    SECURITY_SCHEME_MISSING(
        id = "OAS0021",
        title = "Security scheme missing",
        summary = "Referenced security schemes must be defined and resolve-able"
    ),

    /* -------- Media type & responses -------- */
    MEDIA_TYPE_OVERRIDDEN(
        id = "OAS0030",
        title = "Media type overridden",
        summary = "Media types should not be overridden by Content-Type parameters"
    ),

    INVALID_OPERATION_STATUS(
        id = "OAS0031",
        title = "Invalid response status",
        summary = "Response status must be a valid integer or literal default"
    ),

    UNDECLARED_REQUEST_VARIANT_RESPONSE_REQUIRES_EXTERNAL_EXAMPLE(
        id = "OAS0032",
        title = "Undeclared request variant response requires external example",
        summary = "OpenAPI 405 and 415 response definitions do not create generated tests or inline mock data; provide external examples to use these undeclared request variant responses",
        severity = IssueSeverity.WARNING
    ),

    METHOD_NOT_ALLOWED_RESPONSE_HAS_NO_DISALLOWED_METHOD(
        id = "OAS0033",
        title = "Method Not Allowed response has no disallowed method",
        summary = "405 response may never occur as all HTTP methods have been declared in the spec",
        severity = IssueSeverity.WARNING
    ),

    /* -------- Schema & references -------- */
    UNRESOLVED_REFERENCE(
        id = "OAS0041",
        title = "Unresolved reference",
        summary = "References must resolve to a valid reusable component"
    ),

    REF_HAS_SIBLINGS(
        id = "OAS0042",
        title = "Invalid \$ref usage",
        summary = "A \$ref should not define sibling properties as per OAS 3.0 standards"
    ),

    INVALID_ADDITIONAL_PROPERTIES_USAGE(
        id = "OAS0044",
        title = "Invalid additionalProperties usage",
        summary = "additionalProperties should only be used within object schemas"
    ),

    SCHEMA_UNCLEAR(
        id = "OAS0043",
        title = "Unclear schema",
        summary = "The intent of this schema is unclear or may not be supported. Consider reaching out if this is an issue"
    ),

    CONFLICTING_DISCRIMINATOR_MAPPING(
        id = "OAS0045",
        title = "Conflicting discriminator mapping",
        summary = "A discriminator mapping conflicts with the discriminator value of its referenced schema"
    ),

    ENUM_NULLABILITY_COERCION(
        id = "OAS0046",
        title = "Enum nullability mismatch",
        summary = "Nullable enums must include null in their values, and non-nullable enums must not"
    ),

    ENUM_VALUE_SCHEMA_MISMATCH(
        id = "OAS0047",
        title = "Enum value schema mismatch",
        summary = "Enum values must match the declared enum schema"
    ),

    OAS30_ENUM_NULL_COERCION(
        id = "OAS0048",
        title = "OpenAPI 3.0 enum null coercion",
        summary = "In OpenAPI 3.0.x, invalid or mixed-type enum values are coerced to null by the parser before validation, so a genuine null cannot be distinguished from a coerced value; reported separately to avoid mislabeling a genuine null as a type mismatch (OAS0047) or duplicating a nullability error (OAS0046)"
    ),

    MISSING_DISCRIMINATOR_PROPERTY(
        id = "OAS0049",
        title = "Missing discriminator property",
        summary = "A schema targeted by a discriminator mapping must define the discriminator property"
    ),

    MISSING_SCHEMA(
        id = "OAS0050",
        title = "Missing schema definition",
        summary = "A required schema definition is missing (for a media type, response header, or array item)"
    ),

    /* -------- Others -------- */
    UNSUPPORTED_FEATURE(
        id = "OAS9999",
        title = "Unsupported feature",
        summary = "This feature is currently not yet supported, consider reaching out if you would like us to prioritise the support"
    ),
}
