package app.nihongoflow.core.scheduler

import app.nihongoflow.core.model.Rating
import kotlinx.datetime.Instant
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/** One real answer from a card's history, in the order it happened. */
data class TrainingReview(val rating: Rating, val at: Instant)

/**
 * How well a set of parameters predicts real answers. Lower is better for both.
 *
 * @property logLoss mean binary cross-entropy of "remembered" against FSRS's predicted recall.
 * @property rmse root mean square gap between predicted recall and what actually happened.
 * @property reviews how many answers were scored (answers on a later day than the previous one).
 */
data class FitQuality(val logLoss: Double, val rmse: Double, val reviews: Int)

data class OptimisationResult(
    /** Parameters fitted to the history, always within [ParameterSafeguards]' bounds. */
    val parameters: List<Double>,
    /** The parameters in use before, scored on the cards held back from fitting. */
    val current: FitQuality,
    /** The fitted parameters, scored on the same held-back cards. */
    val fitted: FitQuality,
    /** Real answers used, in total. */
    val reviewsUsed: Int,
) {
    /** Whether the fitted parameters predict the held-back cards better than the current ones. */
    val improves: Boolean get() = fitted.logLoss < current.logLoss
}

/**
 * Fits the 21 FSRS-6 parameters to a learner's own review history, on the phone.
 *
 * java-fsrs can schedule with custom parameters but cannot fit them, so this file holds the
 * fitting. The memory model here is a line-for-line copy of java-fsrs 1.0.0's formulas
 * (`Scheduler.java`: initial stability and difficulty, short-term stability, recall and
 * forget stability, linear damping and mean reversion, whole-day elapsed time), and
 * `FsrsOptimizerTest` checks it gives the same stability and difficulty as the library after
 * every answer. Scheduling itself is still done only by java-fsrs.
 *
 * The method follows the reference optimiser (fsrs-rs): predict recall at each answer given
 * on a later day than the previous one, minimise binary cross-entropy with Adam (learning
 * rate 0.04, cosine decay, five passes, batches of about 512 answers) and clip every
 * parameter to its bounds after each step. Gradients are exact, by forward-mode automatic
 * differentiation. A fifth of the cards is held back and never used for fitting, so the
 * result can be compared honestly with the parameters already in use.
 *
 * Only real history goes in; nothing is padded or synthesised, and fewer than
 * [ParameterSafeguards.MIN_REVIEWS_FOR_OPTIMISATION] answers is refused.
 */
object FsrsOptimizer {

    /** java-fsrs 1.0.0's default FSRS-6 parameters. */
    val DEFAULT_PARAMETERS: List<Double> = listOf(
        0.2172, 1.1771, 3.2602, 16.1507, 7.0114, 0.57, 2.0966, 0.0069, 1.5261, 0.112, 1.0178, 1.849,
        0.1133, 0.3127, 2.2934, 0.2191, 3.0004, 0.7536, 0.3332, 0.1437, 0.2,
    )

    private const val N = ParameterSafeguards.PARAMETER_COUNT
    private const val STABILITY_MIN = 0.001
    private const val DAY_MILLIS = 86_400_000L
    private const val EPOCHS = 5
    private const val BATCH_REVIEWS = 512
    private const val LEARNING_RATE = 0.04

    class NotEnoughHistory(val reviews: Int) :
        IllegalArgumentException("Fitting needs at least ${ParameterSafeguards.MIN_REVIEWS_FOR_OPTIMISATION} real answers; there are $reviews.")

    /**
     * Fits parameters to [histories], one list per card (a card reset to new starts a new list).
     * [current] is what's in use now (null for the defaults) and is also where fitting starts.
     */
    fun optimise(
        histories: List<List<TrainingReview>>,
        current: List<Double>? = null,
        seed: Int = 42,
        onProgress: (Double) -> Unit = {},
    ): OptimisationResult {
        val start = current ?: DEFAULT_PARAMETERS
        ParameterSafeguards.requireValid(start)
        val sequences = histories.map { h -> h.sortedBy { it.at } }.filter { it.isNotEmpty() }
        val total = sequences.sumOf { it.size }
        if (!ParameterSafeguards.hasEnoughHistoryForOptimisation(total)) throw NotEnoughHistory(total)

        // Hold back every fifth card (in a fixed shuffled order) for the comparison.
        val order = sequences.indices.shuffled(Random(seed))
        val heldBack = order.filterIndexed { i, _ -> i % 5 == 0 }.map { sequences[it] }
        val train = order.filterIndexed { i, _ -> i % 5 != 0 }.map { sequences[it] }

        val random = Random(seed + 1)
        val batches = { train.shuffled(random).chunkedByReviews() }
        val steps = EPOCHS * batches().size.coerceAtLeast(1)
        val w = start.toDoubleArray()
        val m = DoubleArray(N)
        val v = DoubleArray(N)
        var t = 0
        repeat(EPOCHS) {
            for (batch in batches()) {
                val (_, grad, count) = lossAndGradient(w, batch)
                if (count == 0) continue
                t++
                val lr = LEARNING_RATE * 0.5 * (1 + cos(Math.PI * (t - 1) / steps))
                for (i in 0 until N) {
                    val g = grad[i] / count
                    m[i] = 0.9 * m[i] + 0.1 * g
                    v[i] = 0.999 * v[i] + 0.001 * g * g
                    val mHat = m[i] / (1 - Math.pow(0.9, t.toDouble()))
                    val vHat = v[i] / (1 - Math.pow(0.999, t.toDouble()))
                    w[i] -= lr * mHat / (sqrt(vHat) + 1e-8)
                    w[i] = w[i].coerceIn(ParameterSafeguards.LOWER_BOUNDS[i], ParameterSafeguards.UPPER_BOUNDS[i])
                }
                onProgress(t.toDouble() / steps)
            }
        }
        val fitted = w.toList()
        ParameterSafeguards.requireValid(fitted)
        return OptimisationResult(fitted, evaluate(start, heldBack), evaluate(fitted, heldBack), total)
    }

    /** Scores [parameters] on [histories] without changing anything. */
    fun evaluate(parameters: List<Double>, histories: List<List<TrainingReview>>): FitQuality {
        var loss = 0.0
        var squares = 0.0
        var count = 0
        for (h in histories) {
            replay(parameters.toDoubleArray(), h.sortedBy { it.at }) { r, remembered ->
                val p = r.coerceIn(1e-6, 1 - 1e-6)
                val y = if (remembered) 1.0 else 0.0
                loss -= y * ln(p) + (1 - y) * ln(1 - p)
                squares += (r - y) * (r - y)
                count++
            }
        }
        return if (count == 0) FitQuality(0.0, 0.0, 0) else FitQuality(loss / count, sqrt(squares / count), count)
    }

    /** Stability and difficulty after each answer, as java-fsrs computes them. For tests. */
    fun memoryAfterEach(parameters: List<Double>, history: List<TrainingReview>): List<Pair<Double, Double>> {
        val out = mutableListOf<Pair<Double, Double>>()
        replay(parameters.toDoubleArray(), history, onState = { s, d -> out += s to d }) { _, _ -> }
        return out
    }

    private fun List<List<TrainingReview>>.chunkedByReviews(): List<List<List<TrainingReview>>> {
        val out = mutableListOf<List<List<TrainingReview>>>()
        var current = mutableListOf<List<TrainingReview>>()
        var size = 0
        for (h in this) {
            current += h
            size += h.size
            if (size >= BATCH_REVIEWS) { out += current; current = mutableListOf(); size = 0 }
        }
        if (current.isNotEmpty()) out += current
        return out
    }

    private fun wholeDays(from: Instant, to: Instant): Int =
        floor((to.toEpochMilliseconds() - from.toEpochMilliseconds()).toDouble() / DAY_MILLIS).toInt()

    private fun grade(r: Rating) = when (r) { Rating.AGAIN -> 1; Rating.HARD -> 2; Rating.GOOD -> 3; Rating.EASY -> 4 }

    // ---- The model, with plain numbers (for scoring and the library check) ----

    private inline fun replay(
        w: DoubleArray,
        history: List<TrainingReview>,
        onState: (Double, Double) -> Unit = { _, _ -> },
        onScored: (Double, Boolean) -> Unit,
    ) {
        val decay = -w[20]
        val factor = Math.pow(0.9, 1.0 / decay) - 1
        var s = 0.0
        var d = 0.0
        var last: Instant? = null
        for (r in history) {
            val g = grade(r.rating)
            val previous = last
            if (previous == null) {
                s = max(w[g - 1], STABILITY_MIN)
                d = clampD(w[4] - exp(w[5] * (g - 1)) + 1)
            } else {
                val days = wholeDays(previous, r.at)
                if (days < 1) {
                    var inc = exp(w[17] * (g - 3 + w[18])) * Math.pow(s, -w[19])
                    if (g >= 3) inc = max(inc, 1.0)
                    s = max(s * inc, STABILITY_MIN)
                } else {
                    val rNow = Math.pow(1 + factor * max(0, days) / s, decay)
                    onScored(rNow, g > 1)
                    s = if (g == 1) {
                        min(
                            w[11] * Math.pow(d, -w[12]) * (Math.pow(s + 1, w[13]) - 1) * exp((1 - rNow) * w[14]),
                            s / exp(w[17] * w[18]),
                        )
                    } else {
                        val hard = if (g == 2) w[15] else 1.0
                        val easy = if (g == 4) w[16] else 1.0
                        s * (1 + exp(w[8]) * (11 - d) * Math.pow(s, -w[9]) * (exp((1 - rNow) * w[10]) - 1) * hard * easy)
                    }
                    s = max(s, STABILITY_MIN)
                }
                val easyD = clampD(w[4] - exp(w[5] * 3) + 1)
                val delta = -(w[6] * (g - 3))
                d = clampD(w[7] * easyD + (1 - w[7]) * (d + (10.0 - d) * delta / 9.0))
            }
            last = r.at
            onState(s, d)
        }
    }

    private fun clampD(d: Double) = d.coerceIn(1.0, 10.0)

    // ---- The same model with exact gradients (forward-mode dual numbers) ----

    private class Dual(val v: Double, val g: DoubleArray) {
        operator fun plus(o: Dual) = Dual(v + o.v, DoubleArray(N) { g[it] + o.g[it] })
        operator fun plus(c: Double) = Dual(v + c, g)
        operator fun minus(o: Dual) = Dual(v - o.v, DoubleArray(N) { g[it] - o.g[it] })
        operator fun minus(c: Double) = Dual(v - c, g)
        operator fun times(o: Dual) = Dual(v * o.v, DoubleArray(N) { g[it] * o.v + o.g[it] * v })
        operator fun times(c: Double) = Dual(v * c, DoubleArray(N) { g[it] * c })
        operator fun div(o: Dual) = Dual(v / o.v, DoubleArray(N) { (g[it] * o.v - o.g[it] * v) / (o.v * o.v) })
        operator fun unaryMinus() = Dual(-v, DoubleArray(N) { -g[it] })

        companion object {
            fun const(c: Double) = Dual(c, DoubleArray(N))
            fun exp(a: Dual): Dual { val e = kotlin.math.exp(a.v); return Dual(e, DoubleArray(N) { a.g[it] * e }) }
            fun ln(a: Dual) = Dual(kotlin.math.ln(a.v), DoubleArray(N) { a.g[it] / a.v })
            /** a^b for a > 0. */
            fun pow(a: Dual, b: Dual): Dual {
                val p = Math.pow(a.v, b.v)
                val lnA = kotlin.math.ln(a.v)
                return Dual(p, DoubleArray(N) { p * (b.g[it] * lnA + b.v * a.g[it] / a.v) })
            }
            fun max(a: Dual, b: Dual) = if (a.v >= b.v) a else b
            fun min(a: Dual, b: Dual) = if (a.v <= b.v) a else b
            fun clamp(a: Dual, lo: Double, hi: Double) = when {
                a.v < lo -> const(lo)
                a.v > hi -> const(hi)
                else -> a
            }
        }
    }

    internal class LossGrad(val loss: Double, val grad: DoubleArray, val count: Int) {
        operator fun component1() = loss
        operator fun component2() = grad
        operator fun component3() = count
    }

    internal fun lossAndGradient(params: DoubleArray, batch: List<List<TrainingReview>>): LossGrad {
        val w = Array(N) { i -> Dual(params[i], DoubleArray(N).also { it[i] = 1.0 }) }
        val decay = -w[20]
        val factor = Dual.exp(Dual.const(ln(0.9)) / decay) - 1.0
        val easyD = Dual.clamp(w[4] - Dual.exp(w[5] * 3.0) + 1.0, 1.0, 10.0)
        val shortForget = Dual.exp(w[17] * w[18])
        var loss = 0.0
        val grad = DoubleArray(N)
        var count = 0
        for (history in batch) {
            var s = Dual.const(0.0)
            var d = Dual.const(0.0)
            var last: Instant? = null
            for (r in history) {
                val g = grade(r.rating)
                val previous = last
                if (previous == null) {
                    s = Dual.max(w[g - 1], Dual.const(STABILITY_MIN))
                    d = Dual.clamp(w[4] - Dual.exp(w[5] * (g - 1).toDouble()) + 1.0, 1.0, 10.0)
                } else {
                    val days = wholeDays(previous, r.at)
                    if (days < 1) {
                        var inc = Dual.exp(w[17] * (w[18] + (g - 3).toDouble())) * Dual.pow(s, -w[19])
                        if (g >= 3) inc = Dual.max(inc, Dual.const(1.0))
                        s = Dual.max(s * inc, Dual.const(STABILITY_MIN))
                    } else {
                        val rNow = Dual.pow(factor * (days.toDouble()) / s + 1.0, decay)
                        val y = if (g > 1) 1.0 else 0.0
                        val p = Dual.clamp(rNow, 1e-6, 1 - 1e-6)
                        val term = if (y == 1.0) -Dual.ln(p) else -Dual.ln(Dual.const(1.0) - p)
                        loss += term.v
                        for (i in 0 until N) grad[i] += term.g[i]
                        count++
                        val oneMinusR = Dual.const(1.0) - rNow
                        s = if (g == 1) {
                            Dual.min(
                                w[11] * Dual.pow(d, -w[12]) * (Dual.pow(s + 1.0, w[13]) - 1.0) * Dual.exp(oneMinusR * w[14]),
                                s / shortForget,
                            )
                        } else {
                            var gain = Dual.exp(w[8]) * (Dual.const(11.0) - d) * Dual.pow(s, -w[9]) * (Dual.exp(oneMinusR * w[10]) - 1.0)
                            if (g == 2) gain = gain * w[15]
                            if (g == 4) gain = gain * w[16]
                            s * (gain + 1.0)
                        }
                        s = Dual.max(s, Dual.const(STABILITY_MIN))
                    }
                    val delta = -(w[6] * (g - 3).toDouble())
                    val damped = d + (Dual.const(10.0) - d) * delta * (1.0 / 9.0)
                    d = Dual.clamp(w[7] * easyD + (Dual.const(1.0) - w[7]) * damped, 1.0, 10.0)
                }
                last = r.at
            }
        }
        return LossGrad(loss, grad, count)
    }
}
