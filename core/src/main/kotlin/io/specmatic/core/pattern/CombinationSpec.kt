package io.specmatic.core.pattern

/**
 * Streams priority rows first, then the remaining Cartesian product in key order.
 * Candidate sequences must be repeatable and stable so they can be restarted without
 * caching their contents. Each traversal keeps only one cursor per nonempty key.
 *
 * Equal values at distinct candidate positions remain distinct choices.
 *
 * https://softwareengineering.stackexchange.com/questions/228478/testing-all-combinations
 */
class CombinationSpec<ValueType>(
    keyToCandidatesOrig: Map<String, Sequence<ReturnValue<ValueType>>>,
    maxCombinations: Int
) {
    companion object {
        fun <ValueType> from(keyToCandidates: Map<String, Sequence<ValueType>>, maxCombinations: Int): CombinationSpec<ValueType> {
            return CombinationSpec(keyToCandidates.mapValues { it.value.map { HasValue(it) } }, maxCombinations)
        }
    }

    val keyToCandidates: Map<String, Sequence<ReturnValue<ValueType>>> = keyToCandidatesOrig

    init {
        if (maxCombinations < 1) throw IllegalArgumentException("maxCombinations must be > 0 and <= ${Int.MAX_VALUE}")
    }

    val selectedCombinations: Sequence<ReturnValue<Map<String, ValueType>>> = toSelectedCombinations(keyToCandidates, maxCombinations)

    fun <T> toSelectedCombinations(
        rawPatternCollection: Map<String, Sequence<ReturnValue<T>>>,
        maxCombinations: Int
    ): Sequence<ReturnValue<Map<String, T>>> = sequence {
        val columns = rawPatternCollection.entries.asSequence().mapNotNull { (key, candidates) ->
            val iterator = candidates.iterator()
            if (iterator.hasNext()) key to Column(candidates, iterator) else null
        }.toMap()
        val cursors = columns.values
        if (cursors.isEmpty()) return@sequence

        var priorityRow = 0
        while (true) {
            yield(columns.row())

            // Only columns still on their first pass can extend the priority phase.
            if (cursors.none { it.index == priorityRow && it.hasNext() }) break
            cursors.forEach { it.advanceOrRestart() }
            priorityRow++
        }

        if (cursors.count { it.size > 1 } < 2) return@sequence
        cursors.forEach { it.restart() }
        // The first product row was priority row zero. Carry from the right without
        // computing the product size, which can overflow even a Long.
        while (true) {
            val pivot = cursors.lastOrNull { it.index + 1 < it.size } ?: break
            pivot.advanceOrRestart()
            var afterPivot = false
            for (cursor in cursors) {
                if (afterPivot) cursor.restart()
                if (cursor === pivot) afterPivot = true
            }

            // In priority row r, each index is r modulo its column size. A longest
            // column never wraps in that phase, so the largest index recovers r.
            val priorityIndex = cursors.maxOf { it.index }
            if (cursors.all { it.index == priorityIndex % it.size }) continue
            yield(columns.row())
        }
    }.take(maxCombinations)

    private class Column<T>(private val candidates: Sequence<T>, private var iterator: Iterator<T>) {
        var value = iterator.next()
            private set
        var index = 0
            private set
        // The longest prefix seen is the exact size when the priority phase ends.
        var size = 1
            private set

        fun hasNext(): Boolean = iterator.hasNext()

        fun advanceOrRestart() {
            if (iterator.hasNext()) {
                value = iterator.next()
                index++
                size = maxOf(size, index + 1)
            } else {
                restart()
            }
        }

        fun restart() {
            if (size == 1) return
            iterator = candidates.iterator()
            value = iterator.next()
            index = 0
        }
    }

    private fun <T> Map<String, Column<ReturnValue<T>>>.row(): ReturnValue<Map<String, T>> {
        val row = linkedMapOf<String, T>()
        var result: ReturnValue<Map<String, T>> = HasValue(row)
        for ((key, column) in this) {
            result = result.combine(column.value) { _, value ->
                row[key] = value
                row
            }
        }
        return result
    }
}
