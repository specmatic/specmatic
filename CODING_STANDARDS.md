# Coding standards

## User-facing diagnostics

When writing or reviewing an error message, ask: could someone understand what went wrong and
correct their input from this message?

- Explain the rule and why the input breaks it. Say what each number means:
  “maxProperties 1 allows at most 1 property, but the schema requires 2 properties (id, name),
  which must always be present” is more useful than “maxProperties 1 cannot be less than 2”.
- Point to the schema field or value that caused the error.
- In user-facing messages, use plain language and correct grammar.
  Describe the problem using terms from the user's specification
  format or protocol, such as SOAP, WSDL or XSD. Avoid internal
  class names, variable names and implementation terminology. Explain what is
  wrong and how the user can correct it.
- Test that the message explains the problem, points to the right location, and accompanies the
  expected success or failure. Check the whole message only when its exact wording matters;
  otherwise check the important facts so harmless formatting changes do not break tests.
