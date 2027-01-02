package io.github.zeuspizza.yoriwake.gradle.facts

import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/**
 * One answer for the test tasks that ask the same at once, of a question whose answer may move while the build
 * runs, as what git finds changed. Each gets an answer begun after it asked, never an earlier one: as good as its
 * own, where a hundred modules would each start git again.
 */
internal class AskedTogether<K : Any, V> {

    private class Slot<V>(var running: FutureTask<V>? = null, var next: FutureTask<V>? = null)

    private val slots = HashMap<K, Slot<V>>()

    fun ask(key: K, answer: () -> V): V {
        val mine = FutureTask(answer)
        var before: FutureTask<V>? = null
        val joined = synchronized(slots) {
            val slot = slots.getOrPut(key, ::Slot)
            slot.next ?: run { slot.next = mine; before = slot.running; null }
        }
        if (joined != null) return joined.outcome()
        // Those who ask until then share this one, which has not begun.
        try {
            before?.get()
        } catch (_: ExecutionException) {
            // Those who asked for it are told.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        synchronized(slots) {
            slots.getValue(key).let { it.running = mine; it.next = null }
        }
        mine.run()
        synchronized(slots) {
            slots[key]?.let { slot ->
                if (slot.running === mine) slot.running = null
                if (slot.running == null && slot.next == null) slots.remove(key)
            }
        }
        return mine.outcome()
    }

    private fun FutureTask<V>.outcome(): V = try {
        get()
    } catch (failed: ExecutionException) {
        throw failed.cause ?: failed
    }
}
