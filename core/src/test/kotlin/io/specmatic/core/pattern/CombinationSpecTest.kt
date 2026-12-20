package io.specmatic.core.pattern

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class CombinationSpecTest {

  @Test
  fun `error when maxCombinations less than 1`() {
    assertThatThrownBy{ CombinationSpec<Int>(mapOf(), 0) }.hasMessageContaining("must be > 0")
    assertThatThrownBy{ CombinationSpec<Int>(mapOf(), -1) }.hasMessageContaining("must be > 0")
  }

  @Test
  fun `empty sequence when no candidate sets supplied`() {
    val combinationSpec = CombinationSpec<Long>(mapOf(), 50)
    assertThat(
      combinationSpec.toSelectedCombinations(combinationSpec.keyToCandidates, 50)
        .map { it.value }.asIterable()
    ).isEmpty()
  }

  @Test
  fun `combination omitted when candidate set empty`() {
    val spec = CombinationSpec.from(mapOf("k1" to emptySequence(), "k2" to sequenceOf(21, 22)), 50)
    assertThat(
      spec.toSelectedCombinations(spec.keyToCandidates, 50)
        .map { it.value }.asIterable()
    ).containsExactly(mapOf("k2" to 21), mapOf("k2" to 22))
  }

  @Test
  fun `produces all combos and orders and prioritized first`() {
    val spec = CombinationSpec.from(
      mapOf(
        "k1" to sequenceOf(12L, 14L),
        "k2" to sequenceOf(25L, 22L, 28L, 27L),
        "k3" to sequenceOf(39L, 33L, 31L),
      ),
      50,
    )
    assertThat(
      spec.toSelectedCombinations(spec.keyToCandidates, 50)
        .map { it.value }.asIterable()
    ).containsExactly(
      // Prioritized first
      mapOf("k1" to 12, "k2" to 25, "k3" to 39),
      mapOf("k1" to 14, "k2" to 22, "k3" to 33),
      mapOf("k1" to 12, "k2" to 28, "k3" to 31),
      mapOf("k1" to 14, "k2" to 27, "k3" to 39),

      // Remaining combos
//      mapOf("k1" to 12, "k2" to 25, "k3" to 39), // Already included in prioritized list
      mapOf("k1" to 12, "k2" to 25, "k3" to 33),
      mapOf("k1" to 12, "k2" to 25, "k3" to 31),
      mapOf("k1" to 12, "k2" to 22, "k3" to 39),
      mapOf("k1" to 12, "k2" to 22, "k3" to 33),
      mapOf("k1" to 12, "k2" to 22, "k3" to 31),
      mapOf("k1" to 12, "k2" to 28, "k3" to 39),
      mapOf("k1" to 12, "k2" to 28, "k3" to 33),
//      mapOf("k1" to 12, "k2" to 28, "k3" to 31), // Already included in prioritized list
      mapOf("k1" to 12, "k2" to 27, "k3" to 39),
      mapOf("k1" to 12, "k2" to 27, "k3" to 33),
      mapOf("k1" to 12, "k2" to 27, "k3" to 31),
      mapOf("k1" to 14, "k2" to 25, "k3" to 39),
      mapOf("k1" to 14, "k2" to 25, "k3" to 33),
      mapOf("k1" to 14, "k2" to 25, "k3" to 31),
      mapOf("k1" to 14, "k2" to 22, "k3" to 39),
//      mapOf("k1" to 14, "k2" to 22, "k3" to 33), // Already included in prioritized list
      mapOf("k1" to 14, "k2" to 22, "k3" to 31),
      mapOf("k1" to 14, "k2" to 28, "k3" to 39),
      mapOf("k1" to 14, "k2" to 28, "k3" to 33),
      mapOf("k1" to 14, "k2" to 28, "k3" to 31),
//      mapOf("k1" to 14, "k2" to 27, "k3" to 39), // Already included in prioritized list
      mapOf("k1" to 14, "k2" to 27, "k3" to 33),
      mapOf("k1" to 14, "k2" to 27, "k3" to 31),
    )
  }

  @Test
  fun `restricts combos when count too high and orders with prioritized first`() {
    val spec = CombinationSpec.from(
      mapOf(
        "k1" to sequenceOf(12, 14),
        "k2" to sequenceOf(25, 22, 28, 27),
        "k3" to sequenceOf(39, 33, 31),
      ),
      23,
    )
    assertThat(
      spec.toSelectedCombinations(spec.keyToCandidates, 23)
        .map { it.value }.asIterable()
    ).containsExactly(
      // Prioritized first
      mapOf("k1" to 12, "k2" to 25, "k3" to 39),
      mapOf("k1" to 14, "k2" to 22, "k3" to 33),
      mapOf("k1" to 12, "k2" to 28, "k3" to 31),
      mapOf("k1" to 14, "k2" to 27, "k3" to 39),

      // Remaining combos
//      mapOf("k1" to 12, "k2" to 25, "k3" to 39),
      mapOf("k1" to 12, "k2" to 25, "k3" to 33),
      mapOf("k1" to 12, "k2" to 25, "k3" to 31),
      mapOf("k1" to 12, "k2" to 22, "k3" to 39),
      mapOf("k1" to 12, "k2" to 22, "k3" to 33),
      mapOf("k1" to 12, "k2" to 22, "k3" to 31),
      mapOf("k1" to 12, "k2" to 28, "k3" to 39),
      mapOf("k1" to 12, "k2" to 28, "k3" to 33),
//      mapOf("k1" to 12, "k2" to 28, "k3" to 31), // Already included in prioritized list
      mapOf("k1" to 12, "k2" to 27, "k3" to 39),
      mapOf("k1" to 12, "k2" to 27, "k3" to 33),
      mapOf("k1" to 12, "k2" to 27, "k3" to 31),
      mapOf("k1" to 14, "k2" to 25, "k3" to 39),
      mapOf("k1" to 14, "k2" to 25, "k3" to 33),
      mapOf("k1" to 14, "k2" to 25, "k3" to 31),
      mapOf("k1" to 14, "k2" to 22, "k3" to 39),
//      mapOf("k1" to 14, "k2" to 22, "k3" to 33), // Already included in prioritized list
      mapOf("k1" to 14, "k2" to 22, "k3" to 31),
      mapOf("k1" to 14, "k2" to 28, "k3" to 39),
      mapOf("k1" to 14, "k2" to 28, "k3" to 33),
      mapOf("k1" to 14, "k2" to 28, "k3" to 31),
//      mapOf("k1" to 14, "k2" to 27, "k3" to 39), // Already included in prioritized list
      mapOf("k1" to 14, "k2" to 27, "k3" to 33),
//      mapOf("k1" to 14, "k2" to 27, "k3" to 31), // Omitted to not exceed maxCombinations count
    )
  }

  @Test
  fun `restricts combos even when prioritized count is too high`() {
    val spec = CombinationSpec.from(
      mapOf(
        "k1" to sequenceOf(12, 14),
        "k2" to sequenceOf(25, 22, 28, 27),
        "k3" to sequenceOf(39, 33, 31),
      ),
      3,
    )
    assertThat(
      spec.toSelectedCombinations(spec.keyToCandidates, 3)
        .map { it.value }.asIterable()
    ).withFailMessage(
      spec.toSelectedCombinations(spec.keyToCandidates, 3)
        .map { it.value }.toString()
    ).containsExactly(
      // Prioritized first
      mapOf("k1" to 12, "k2" to 25, "k3" to 39),
      mapOf("k1" to 14, "k2" to 22, "k3" to 33),
      mapOf("k1" to 12, "k2" to 28, "k3" to 31),
    )
  }

  @Test
  fun `only reads requested candidates and starts fresh for each traversal`() {
    var reads = 0
    val candidates = generateSequence(0) { it + 1 }.onEach { reads++ }
    val rows = CombinationSpec.from(mapOf("n" to candidates), 3).selectedCombinations

    assertThat(reads).isZero()
    assertThat(rows.first().value["n"]).isZero()
    assertThat(reads).isOne()
    assertThat(rows.map { it.value["n"] }.asIterable()).containsExactly(0, 1, 2)
    assertThat(reads).isEqualTo(4)
  }

  @Test
  fun `empty columns are ignored throughout the product`() {
    val rows = CombinationSpec.from(
      mapOf("a" to sequenceOf(1, 2), "empty" to emptySequence(), "b" to sequenceOf(3, 4)), 10
    ).selectedCombinations

    assertThat(rows.map { it.value }.asIterable()).containsExactly(
      mapOf("a" to 1, "b" to 3), mapOf("a" to 2, "b" to 4),
      mapOf("a" to 1, "b" to 4), mapOf("a" to 2, "b" to 3)
    )
  }

  @Test
  fun `repeated values still respect the limit`() {
    val rows = CombinationSpec.from(mapOf("n" to generateSequence(1) { 1 }), 3).selectedCombinations
    assertThat(rows.take(4).count()).isEqualTo(3)
  }

  @Test
  fun `wide products need neither recursion nor a representable product size`() {
    val columns = (1..10000).asSequence().associate { it.toString() to sequenceOf(0, 1) }
    val third = CombinationSpec.from(columns, 3).selectedCombinations.elementAt(2).value
    assertThat(third.size).isEqualTo(columns.size)
    assertThat(third["10000"]).isOne()
    assertThat(third.values.sum()).isOne()
  }
}
