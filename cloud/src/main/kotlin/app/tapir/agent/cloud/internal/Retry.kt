package app.tapir.agent.cloud.internal

import app.tapir.agent.cloud.CloudResult
import kotlinx.coroutines.delay
import kotlin.math.min
import kotlin.random.Random

/** Outcome of one attempt. */
internal sealed interface Attempt<out T> {
    class Success<out T>(val value: T) : Attempt<T>
    class Failed(val failure: Failure) : Attempt<Nothing>
}

/**
 * Retries transient failures: at most [maxAttempts] attempts, exponential backoff with jitter
 * (each delay is a random value in [50%, 100%] of `base * 2^(n-1)`, capped at [maxDelayMillis]),
 * or exactly the provider's retry-after when it gave one. A retry-after longer than
 * [maxRetryAfterMillis] is not waited for; the error is returned instead. Waiting is a
 * suspending delay, so cancellation stops it at once.
 */
internal class RetryPolicy(
    val maxAttempts: Int = 3,
    private val baseDelayMillis: Long = 500,
    private val maxDelayMillis: Long = 8_000,
    private val maxRetryAfterMillis: Long = 30_000,
    private val random: Random = Random.Default,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun <T> run(
        onRetry: (nextAttempt: Int, delayMillis: Long, failure: Failure) -> Unit,
        attempt: suspend (number: Int) -> Attempt<T>,
    ): CloudResult<T> {
        var number = 1
        while (true) {
            when (val outcome = attempt(number)) {
                is Attempt.Success -> return CloudResult.Ok(outcome.value)
                is Attempt.Failed -> {
                    val f = outcome.failure
                    if (!f.retryable || number >= maxAttempts) return CloudResult.Err(f.error)
                    val wait = delayFor(number, f.retryAfterMillis) ?: return CloudResult.Err(f.error)
                    onRetry(number + 1, wait, f)
                    sleep(wait)
                    number++
                }
            }
        }
    }

    /** The wait after failed attempt [number], or null if the provider asked for too long. */
    internal fun delayFor(number: Int, retryAfterMillis: Long?): Long? {
        if (retryAfterMillis != null) return retryAfterMillis.takeIf { it <= maxRetryAfterMillis }
        val exp = min(maxDelayMillis, baseDelayMillis shl (number - 1).coerceAtMost(20))
        return exp / 2 + (if (exp / 2 > 0) random.nextLong(exp / 2 + 1) else 0)
    }
}
