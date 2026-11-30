package com.unhappychoice.norimaki.presentation.view

import android.view.LayoutInflater
import androidx.appcompat.view.ContextThemeWrapper
import androidx.recyclerview.widget.LinearLayoutManager
import com.unhappychoice.norimaki.R
import com.unhappychoice.norimaki.databinding.BuildStepViewBinding
import com.unhappychoice.norimaki.presentation.adapter.BuildLogAdapter
import com.unhappychoice.norimaki.presentation.log.BuildLog
import com.unhappychoice.norimaki.presentation.log.LogSpan
import io.reactivex.disposables.CompositeDisposable
import io.reactivex.schedulers.TestScheduler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit.MILLISECONDS

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BuildLogSearchTest {
    private val main = TestScheduler()
    private val computation = TestScheduler()
    private val bag = CompositeDisposable()
    private val log = BuildLog()
    private var snapshots = 0
    private var searches = 0
    private lateinit var binding: BuildStepViewBinding

    @Before
    fun openSearch() {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme)
        binding = BuildStepViewBinding.inflate(LayoutInflater.from(context))
        binding.logLines.layoutManager = LinearLayoutManager(context)
        val adapter = BuildLogAdapter(log)
        binding.logLines.adapter = adapter
        log.append(listOf(listOf(LogSpan("abcde abc", null))))
        BuildLogSearch(binding, ::recordSnapshot, adapter, main, computation).bind(bag)
        binding.logFind.performClick()
    }

    @After
    fun disposeSearch() {
        bag.dispose()
    }

    @Test
    fun capturesAndSearchesOnlyTheFinalQueryAfterFiveEdits() {
        (1..5).forEach { length ->
            binding.logQuery.setText("abcde".take(length))
            if (length < 5) main.advanceTimeBy(20, MILLISECONDS)
        }

        main.advanceTimeBy(149, MILLISECONDS)
        computation.triggerActions()
        assertEquals(0, snapshots)
        assertEquals(0, searches)

        main.advanceTimeBy(1, MILLISECONDS)
        assertEquals(1, snapshots)
        assertEquals(0, searches)

        log.append(listOf(listOf(LogSpan(" abcde", null))))
        computation.triggerActions()
        assertEquals(1, searches)
        main.triggerActions()
        val expected = binding.root.context.getString(R.string.build_log_match_count, 1, 1)
        assertEquals(expected, binding.logMatchCount.text.toString())
    }

    @Test
    fun closingSearchBeforeTheDelayCapturesNoSnapshot() {
        binding.logQuery.setText("abcde")
        main.advanceTimeBy(149, MILLISECONDS)
        binding.logCloseSearch.performClick()

        main.advanceTimeBy(1, MILLISECONDS)
        computation.triggerActions()
        assertEquals(0, snapshots)
        assertEquals(0, searches)
    }

    private fun recordSnapshot(): List<List<LogSpan>> {
        snapshots++
        val lines = log.snapshot()
        return object : List<List<LogSpan>> by lines {
            override fun iterator(): Iterator<List<LogSpan>> {
                searches++
                return lines.iterator()
            }
        }
    }
}
