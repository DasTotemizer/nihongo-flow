package app.nihongoflow.core.scheduler

import app.nihongoflow.core.model.MemoryState
import app.nihongoflow.core.model.Rating
import kotlinx.datetime.Instant
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

class FsrsOptimizerTest {

    private val start = Instant.parse("2026-01-05T08:00:00Z")

    /** Parameters a made-up learner really has: different from the defaults, within bounds. */
    private val truth = listOf(
        0.5, 2.0, 5.0, 20.0, 6.0, 0.8, 1.5, 0.02, 1.8, 0.15, 1.3, 1.6,
        0.1, 0.35, 2.0, 0.35, 2.5, 0.6, 0.4, 0.2, 0.35,
    )

    /** Random but realistic answer times: learning steps the same day, then gaps of days. */
    private fun randomHistory(random: Random, length: Int): List<TrainingReview> {
        var at = start + random.nextInt(0, 30).days
        return List(length) { i ->
            if (i > 0) at += if (random.nextInt(4) == 0) random.nextInt(1, 600).minutes else (random.nextInt(1, 60).days + random.nextInt(0, 23).hours)
            TrainingReview(Rating.entries[random.nextInt(4)], at)
        }
    }

    @Test
    fun `the fitting model matches java-fsrs after every answer, with default and custom parameters`() {
        val random = Random(7)
        for (params in listOf(FsrsOptimizer.DEFAULT_PARAMETERS, truth)) {
            val library = FsrsScheduler(SchedulerConfig(parameters = params, enableFuzzing = false))
            repeat(200) {
                val history = randomHistory(random, random.nextInt(1, 15))
                val ours = FsrsOptimizer.memoryAfterEach(params, history)
                var state = MemoryState.new(history.first().at)
                history.forEachIndexed { i, r ->
                    state = library.review(state, r.rating, r.at)
                    val (s, d) = ours[i]
                    assertTrue(abs(s - state.stability!!) < 1e-9 * maxOf(1.0, s), "stability $s vs ${state.stability} at answer $i")
                    assertTrue(abs(d - state.difficulty!!) < 1e-9, "difficulty $d vs ${state.difficulty} at answer $i")
                }
            }
        }
    }

    @Test
    fun `the default parameters are java-fsrs's own`() {
        // The library's scheduler with no parameters set and ours with DEFAULT_PARAMETERS agree.
        val history = randomHistory(Random(3), 12)
        val library = FsrsScheduler(SchedulerConfig(enableFuzzing = false))
        var state = MemoryState.new(history.first().at)
        history.forEach { state = library.review(state, it.rating, it.at) }
        assertEquals(state.stability!!, FsrsOptimizer.memoryAfterEach(FsrsOptimizer.DEFAULT_PARAMETERS, history).last().first, 1e-9)
    }

    @Test
    fun `gradients are exact`() {
        val random = Random(11)
        val batch = List(40) { randomHistory(random, 8) }
        val w = truth.toDoubleArray()
        val exact = FsrsOptimizer.lossAndGradient(w, batch)
        for (i in w.indices) {
            val h = 1e-6
            val up = w.copyOf().also { it[i] += h }
            val down = w.copyOf().also { it[i] -= h }
            val numeric = (FsrsOptimizer.lossAndGradient(up, batch).loss - FsrsOptimizer.lossAndGradient(down, batch).loss) / (2 * h)
            assertTrue(abs(numeric - exact.grad[i]) < 1e-4 * maxOf(1.0, abs(numeric)), "parameter $i: numeric $numeric, exact ${exact.grad[i]}")
        }
    }

    /** A learner whose memory follows [truth]: each answer is remembered with the true model's odds. */
    private fun simulatedLearner(cards: Int, seed: Int): List<List<TrainingReview>> {
        val random = Random(seed)
        val real = FsrsScheduler(SchedulerConfig(parameters = truth, enableFuzzing = false))
        return List(cards) {
            var at = start + random.nextInt(0, 60).days
            var state = MemoryState.new(at)
            val out = mutableListOf<TrainingReview>()
            repeat(random.nextInt(3, 12)) { i ->
                val rating = if (i == 0) {
                    listOf(Rating.AGAIN, Rating.GOOD, Rating.GOOD, Rating.EASY)[random.nextInt(4)]
                } else {
                    val r = real.retrievability(state, at) ?: 1.0
                    if (random.nextDouble() < r) (if (random.nextInt(10) == 0) Rating.HARD else Rating.GOOD) else Rating.AGAIN
                }
                out += TrainingReview(rating, at)
                state = real.review(state, rating, at)
                // Come back at, before or well after the due date, as real learners do.
                val wait = (state.due - at) * (0.5 + random.nextDouble() * 2.5)
                at += maxOf(wait, 1.minutes)
            }
            out
        }
    }

    @Test
    fun `fitting a learner's history predicts their unseen cards better than the defaults`() {
        val history = simulatedLearner(cards = 1500, seed = 1)
        val result = FsrsOptimizer.optimise(history)
        assertTrue(result.improves, "fitted ${result.fitted} vs defaults ${result.current}")
        assertTrue(result.fitted.reviews > 500)
        assertTrue(ParameterSafeguards.problems(result.parameters).isEmpty())
        // And it gets close to how well the true parameters themselves predict those cards.
        val unseen = simulatedLearner(cards = 800, seed = 2)
        val truthLoss = FsrsOptimizer.evaluate(truth, unseen).logLoss
        val fittedLoss = FsrsOptimizer.evaluate(result.parameters, unseen).logLoss
        val defaultLoss = FsrsOptimizer.evaluate(FsrsOptimizer.DEFAULT_PARAMETERS, unseen).logLoss
        assertTrue(fittedLoss < defaultLoss, "fitted $fittedLoss, defaults $defaultLoss")
        assertTrue(fittedLoss - truthLoss < (defaultLoss - truthLoss) * 0.5, "fitted $fittedLoss, truth $truthLoss, defaults $defaultLoss")
    }

    @Test
    fun `too little history is refused rather than padded`() {
        val few = simulatedLearner(cards = 30, seed = 3)
        val e = assertFailsWith<FsrsOptimizer.NotEnoughHistory> { FsrsOptimizer.optimise(few) }
        assertEquals(few.sumOf { it.size }, e.reviews)
    }

    @Test
    fun `the same history always gives the same result`() {
        val history = simulatedLearner(cards = 200, seed = 4)
        assertEquals(FsrsOptimizer.optimise(history).parameters, FsrsOptimizer.optimise(history).parameters)
    }
}
