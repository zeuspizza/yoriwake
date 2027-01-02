package io.github.zeuspizza.yoriwake.gradle.facts

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(30)
class AskedTogetherTest {

    private val pool = Executors.newCachedThreadPool()
    private val asked = AskedTogether<String, Int>()

    @AfterEach
    fun end() {
        pool.shutdownNow()
    }

    /** Waits until [thread]s are parked on an answer: nothing else tells that they asked. */
    private fun untilWaiting(threads: List<Thread>) {
        while (threads.any { it.state != Thread.State.WAITING }) Thread.sleep(1)
    }

    @Test
    fun `those who ask while an answer is on its way share the next, never the one begun before`() {
        val begun = CountDownLatch(1)
        val end = CountDownLatch(1)
        val answers = AtomicInteger()
        val first: Future<Int> = pool.submit<Int> { asked.ask("tree") { begun.countDown(); end.await(); answers.incrementAndGet() } }
        begun.await()
        val waiting = java.util.Collections.synchronizedList(mutableListOf<Thread>())
        val later = List(5) { pool.submit<Int> { waiting += Thread.currentThread(); asked.ask("tree") { answers.incrementAndGet() } } }
        while (waiting.size < 5) Thread.sleep(1)
        untilWaiting(waiting.toList())
        assertEquals(10, asked.ask("another") { 10 }, "another question waits for none")
        end.countDown()

        assertEquals(1, first.get(10, TimeUnit.SECONDS))
        assertEquals(List(5) { 2 }, later.map { it.get(10, TimeUnit.SECONDS) })
        assertEquals(3, asked.ask("tree") { answers.incrementAndGet() }, "asked afresh once they are answered")
    }

    @Test
    fun `an answer that fails fails those who share it, and no later one`() {
        assertFailsWith<IllegalStateException> { asked.ask("tree") { error("no git") } }
        assertEquals(1, asked.ask("tree") { 1 })
    }
}
