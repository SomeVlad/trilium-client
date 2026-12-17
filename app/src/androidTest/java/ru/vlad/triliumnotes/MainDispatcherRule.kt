package ru.vlad.triliumnotes

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule : TestWatcher() {
    private val dispatcher = StandardTestDispatcher()
    private val scheduler get() = dispatcher.scheduler
    val currentTime get() = scheduler.currentTime

    override fun starting(description: Description) = Dispatchers.setMain(dispatcher)
    override fun finished(description: Description) = Dispatchers.resetMain()

    fun runCurrent() = scheduler.runCurrent()

    // IO and MockWebServer run in real time. Drain only ready tasks, never advance debounce timers.
    fun await(condition: () -> Boolean, timeoutSeconds: Int = 5, message: () -> String) {
        val deadline = TimeSource.Monotonic.markNow() + timeoutSeconds.seconds
        while (!condition()) {
            runCurrent()
            if (condition()) return
            if (deadline.hasPassedNow()) throw AssertionError(message())
            Thread.sleep(5)
        }
    }

    fun advanceBy(millis: Long) {
        scheduler.advanceTimeBy(millis)
        runCurrent()
    }
}
