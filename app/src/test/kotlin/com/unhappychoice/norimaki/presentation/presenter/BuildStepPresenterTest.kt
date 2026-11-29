package com.unhappychoice.norimaki.presentation.presenter

import com.github.unhappychoice.circleci.CircleCIAPIClientV1_1
import com.unhappychoice.norimaki.MainActivity
import com.github.unhappychoice.circleci.v1.response.Build
import com.github.unhappychoice.circleci.v1.response.BuildAction
import com.github.unhappychoice.circleci.v1.response.BuildStep
import com.unhappychoice.norimaki.domain.model.BuildActionRef
import com.unhappychoice.norimaki.domain.model.BuildId
import com.unhappychoice.norimaki.domain.model.BuildStepId
import com.unhappychoice.norimaki.domain.service.SessionService
import com.unhappychoice.norimaki.infrastructure.output.BuildOutputClient
import com.unhappychoice.norimaki.infrastructure.output.DEFAULT_OUTPUT_BYTE_LIMIT
import com.unhappychoice.norimaki.infrastructure.output.OUTPUT_LIMIT_MESSAGE
import com.unhappychoice.norimaki.infrastructure.output.RawOutputChunk
import com.unhappychoice.norimaki.presentation.log.LogActionId
import com.unhappychoice.norimaki.presentation.log.LogChunkFormatter
import com.unhappychoice.norimaki.presentation.log.LogMatch
import com.unhappychoice.norimaki.presentation.view.BuildStepView
import com.unhappychoice.norimaki.presentation.view.LogMatchIndex
import hu.akarnokd.rxjava3.bridge.RxJavaBridge.toV3Scheduler
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.reactivex.Observable
import io.reactivex.plugins.RxJavaPlugins
import io.reactivex.rxjava3.android.plugins.RxAndroidPlugins
import io.reactivex.schedulers.Schedulers
import io.reactivex.schedulers.TestScheduler
import io.reactivex.subjects.PublishSubject
import org.kodein.di.DI
import org.kodein.di.bind
import org.kodein.di.singleton
import java.io.IOException
import java.util.Date
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import mortar.MortarScope
import io.reactivex.rxjava3.schedulers.Schedulers as RxJava3Schedulers

class BuildStepPresenterTest : DescribeSpec({
    fun action(number: Int, end: Date?, actionIndex: Int = 0): BuildAction = mockk {
        every { index } returns actionIndex
        every { step } returns number
        every { endTime } returns end
    }

    fun build(lifecycleStatus: String, buildSteps: List<BuildStep>): Build = mockk {
        every { lifecycle } returns lifecycleStatus
        every { steps } returns buildSteps
    }

    describe("completedActionLogs()") {
        it("should keep earlier output, show a missing output notice, and continue") {
            completedActionLogs(listOf("first", "second", "third")) { url ->
                when (url) {
                    "second" -> Observable.error(IOException("HTTP 503"))
                    else -> Observable.just(url)
                }
            }.map { it.text }.test().assertResult("first", "\n[Some output could not be loaded.]\n", "third")
        }

        it("should preserve action order when all downloads succeed") {
            completedActionLogs(listOf("first", "second")) { Observable.just(it) }
                .map { it.text }.test().assertResult("first", "second")
        }

        it("preserves the action index when resuming on the delivery scheduler") {
            val processing = TestScheduler()
            val delivery = TestScheduler()
            val observer = completedActionLogs(
                listOf("first", "second"),
                completedActions = 1,
                processing = processing,
                delivery = delivery
            ) { Observable.just(it) }.test()

            processing.triggerActions()
            observer.assertNoValues()
            delivery.triggerActions()
            observer.assertResult(ActionLogChunk(LogActionId.Completed(1), "second"))
        }

        it("should strip split hyperlink controls independently for each action") {
            completedActionLogs(listOf("first", "second")) { url ->
                if (url == "first") {
                    Observable.just("before \u001B", "]8;id=hidden;https://example.test\u001B", "\\Report\u001B]8;;")
                } else {
                    Observable.just("other output")
                }
            }.map { it.text }.test().assertResult("before ", "Report", "other output")
        }

        it("should continue when creating a download throws") {
            completedActionLogs(listOf("invalid", "valid")) { url ->
                if (url == "invalid") throw IllegalArgumentException("Invalid URL")
                Observable.just(url)
            }.map { it.text }.test().assertResult("\n[Some output could not be loaded.]\n", "valid")
        }
    }

    describe("BuildStepPresenter running output") {
        val scenarios = listOf(
            "selected step", "build", "build with the selected step missing",
            "final download failure", "failure without output", "split hyperlink"
        )
        scenarios.forEach { scenario ->
            it("updates log search when polling ends with $scenario") {
                val scheduler = TestScheduler()
                val runningStep = BuildStep("Run tests", listOf(action(5, null)))
                val first = BuildStep("Run tests", listOf(action(2, Date())))
                val running = build("running", listOf(first, runningStep))
                val finishedStep = BuildStep("Run tests", listOf(action(5, Date())))
                val runningSnapshot = if (scenario == "build with the selected step missing") {
                    build("running", listOf(first))
                } else {
                    running
                }
                val finished = when (scenario) {
                    "build" -> build("finished", listOf(first, runningStep))
                    "build with the selected step missing" -> build("finished", listOf(first))
                    else -> build("running", listOf(first, finishedStep))
                }
                val finalDownloadFails = scenario.contains("failure")
                val hasOutput = scenario != "failure without output"
                val liveChunks = when (scenario) {
                    "split hyperlink" -> listOf(
                        "before \u001B", "]0;hidden ", "title\u0007\u001B]8;id=hidden", ";https://example.test", "\u001B"
                    )
                    "failure without output" -> emptyList()
                    else -> (0..9).map(Int::toString)
                }.map { it.toByteArray() }
                val chunksByOffset = liveChunks.runningFold(0L) { offset, chunk -> offset + chunk.size }
                    .zip(liveChunks).toMap()
                val finalOffset = liveChunks.sumOf { it.size.toLong() }
                val finalChunk = if (scenario == "split hyperlink") {
                    "\\Report\u001B]8;;\u0007"
                } else {
                    "done"
                }
                val api = mockk<CircleCIAPIClientV1_1> {
                    every { getBuild("github", "owner", "repo", 42) } returnsMany
                        listOf(Observable.just(running), Observable.just(runningSnapshot), Observable.just(finished))
                }
                val actionRef = BuildActionRef(BuildId("github", "owner", "repo", 42), 0, 5)
                val output = mockk<BuildOutputClient> {
                    every { fetchRawOutput(actionRef, any()) } answers {
                        Observable.just(RawOutputChunk(chunksByOffset[secondArg<Long>()] ?: byteArrayOf()))
                    }
                    every { fetchFinalRawOutput(actionRef, finalOffset, any()) } returns if (finalDownloadFails) {
                        Observable.error(IOException("HTTP 503"))
                    } else {
                        Observable.just(RawOutputChunk(finalChunk.toByteArray()))
                    }
                }
                val presenter = BuildStepPresenter { output }.apply {
                    di = DI {
                        bind<BuildId>() with singleton { BuildId("github", "owner", "repo", 42) }
                        bind<BuildStepId>() with singleton { BuildStepId(5) }
                        bind<MainActivity>() with singleton {
                            mockk<MainActivity>().also { PollingLifecycle(it).start() }
                        }
                        bind<SessionService>() with singleton { testSession(api) }
                    }
                }
                val view = mockk<BuildStepView>(relaxUnitFun = true)
                var scope: MortarScope? = null

                try {
                    RxJavaPlugins.setComputationSchedulerHandler { scheduler }
                    RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
                    RxAndroidPlugins.setInitMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
                    RxAndroidPlugins.setMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }

                    scope = presenter.attachToTestScope(view)

                    scheduler.advanceTimeTo(4, SECONDS)
                    verify(exactly = 1) { api.getBuild("github", "owner", "repo", 42) }

                    scheduler.advanceTimeTo(5, SECONDS)
                    verify(exactly = 2) { api.getBuild("github", "owner", "repo", 42) }
                    verify(exactly = 0) { output.fetchFinalRawOutput(any(), any(), any()) }

                    scheduler.advanceTimeTo(9, SECONDS)
                    verify(exactly = 1) { view.showStep(runningStep) }
                    val retainedLog = when (scenario) {
                        "split hyperlink" -> "before "
                        "failure without output" -> ""
                        else -> "0123456789"
                    }
                    presenter.logLines().joinToString("\n") shouldBe retainedLog
                    presenter.logSearchAvailable.value shouldBe false
                    presenter.logLoadFailed.value shouldBe false

                    scheduler.advanceTimeTo(10, SECONDS)
                    verify(exactly = 3) { api.getBuild("github", "owner", "repo", 42) }
                    verify(exactly = 1) { output.fetchFinalRawOutput(actionRef, finalOffset, any()) }
                    presenter.logLoadFailed.value shouldBe finalDownloadFails
                    val expectedFinalLog = when {
                        finalDownloadFails -> retainedLog
                        scenario == "split hyperlink" -> "before Report"
                        else -> retainedLog + "done"
                    }
                    presenter.logLines().joinToString("\n") shouldBe expectedFinalLog
                    presenter.logSearchAvailable.value shouldBe hasOutput
                } finally {
                    scope?.destroy()
                    RxAndroidPlugins.reset()
                    RxJavaPlugins.reset()
                }
            }
        }
    }

    listOf("initial load", "a later snapshot").forEach { completion ->
        it("catches up an action completed at $completion and only revisits it at step completion") {
            val scheduler = TestScheduler()
            val initiallyCompleted = completion == "initial load"
            val running = action(5, null, 1)
            val completed = action(5, Date())
            val catchUpOffset = if (initiallyCompleted) 0L else 5L
            val initialStep = BuildStep("Run tests", listOf(if (initiallyCompleted) completed else action(5, null), running))
            val updatedStep = BuildStep("Run tests", listOf(completed, running))
            val finishedStep = BuildStep("Run tests", listOf(completed, action(5, Date(), 1)))
            val api = mockk<CircleCIAPIClientV1_1> {
                every { getBuild("github", "owner", "repo", 42) } returnsMany listOf(
                    Observable.just(build("running", listOf(updatedStep))),
                    Observable.just(build("finished", listOf(finishedStep)))
                )
            }
            val firstAction = BuildActionRef(BuildId("github", "owner", "repo", 42), 0, 5)
            val runningAction = BuildActionRef(BuildId("github", "owner", "repo", 42), 1, 5)
            val output = mockk<BuildOutputClient> {
                every { fetchRawOutput(firstAction, any()) } answers {
                    Observable.just(RawOutputChunk("start".drop(secondArg<Long>().toInt()).toByteArray()))
                }
                every { fetchRawOutput(runningAction, any()) } returns Observable.just(RawOutputChunk("x".toByteArray()))
                every { fetchFinalRawOutput(firstAction, catchUpOffset, any()) } returns
                    Observable.just(RawOutputChunk("start done".drop(catchUpOffset.toInt()).toByteArray()))
                every { fetchFinalRawOutput(firstAction, 10L, any()) } returns
                    Observable.just(RawOutputChunk(" late".toByteArray()))
                every { fetchFinalRawOutput(runningAction, any(), any()) } returns
                    Observable.just(RawOutputChunk("y".toByteArray()))
            }
            val presenter = BuildStepPresenter(outputProcessingScheduler = Schedulers::trampoline) { output }.apply {
                di = DI {
                    bind<BuildId>() with singleton { BuildId("github", "owner", "repo", 42) }
                    bind<BuildStepId>() with singleton { BuildStepId(5) }
                }
            }

            val previousScheduler = RxJavaPlugins.getComputationSchedulerHandler()
            RxJavaPlugins.setComputationSchedulerHandler { scheduler }
            try {
                val observer = presenter.runningOutput(build("running", listOf(initialStep)), initialStep, api, output)
                    .map { it.text }.test()
                try {
                    scheduler.advanceTimeTo(6, SECONDS)
                    val firstRequests = if (initiallyCompleted) 0 else 5
                    verify(exactly = firstRequests) { output.fetchRawOutput(firstAction, any()) }
                    verify(exactly = 1) { output.fetchFinalRawOutput(firstAction, catchUpOffset, any()) }
                    observer.values().filterNot { it == "x" }.joinToString("") shouldBe "start done"

                    scheduler.advanceTimeTo(9, SECONDS)
                    observer.assertNotComplete().assertNoErrors()
                    verify(exactly = firstRequests) { output.fetchRawOutput(firstAction, any()) }
                    verify(exactly = 1) { output.fetchFinalRawOutput(firstAction, any(), any()) }
                    verify(exactly = 10) { output.fetchRawOutput(runningAction, any()) }

                    scheduler.advanceTimeTo(10, SECONDS)
                    observer.assertComplete().assertNoErrors()
                    verify(exactly = 1) { output.fetchFinalRawOutput(firstAction, 10L, any()) }
                    observer.values().filterNot { it == "x" || it == "y" }.joinToString("") shouldBe "start done late"
                    observer.values().last() shouldBe "y"
                } finally {
                    observer.dispose()
                }
            } finally {
                RxJavaPlugins.setComputationSchedulerHandler(previousScheduler)
            }
        }
    }

    it("shows actions discovered during live polling and in the terminal snapshot without duplicates") {
        val scheduler = TestScheduler()
        val initialStep = BuildStep("Run tests", listOf(action(5, null)))
        val expandedStep = BuildStep("Run tests", listOf(action(5, null), action(5, null, 1)))
        val finishedStep = BuildStep("Run tests", (0..2).map { action(5, Date(), it) })
        val initial = build("running", listOf(initialStep))
        val expanded = build("running", listOf(expandedStep))
        val finished = build("running", listOf(finishedStep))
        val api = mockk<CircleCIAPIClientV1_1> {
            every { getBuild("github", "owner", "repo", 42) } returnsMany listOf(
                Observable.just(initial), Observable.just(expanded), Observable.just(finished)
            )
        }
        val actionRefs = (0..2).map { BuildActionRef(BuildId("github", "owner", "repo", 42), it, 5) }
        val output = mockk<BuildOutputClient> {
            every { fetchRawOutput(actionRefs[0], any()) } answers {
                Observable.just(RawOutputChunk("first".toByteArray().drop(secondArg<Long>().toInt()).toByteArray()))
            }
            every { fetchRawOutput(actionRefs[1], any()) } answers {
                Observable.just(RawOutputChunk(" second".toByteArray().drop(secondArg<Long>().toInt()).toByteArray()))
            }
            every { fetchFinalRawOutput(actionRefs[0], 5L, any()) } returns Observable.just(RawOutputChunk(" done".toByteArray()))
            every { fetchFinalRawOutput(actionRefs[1], 7L, any()) } returns Observable.empty()
            every { fetchFinalRawOutput(actionRefs[2], 0L, any()) } returns Observable.just(RawOutputChunk(" third".toByteArray()))
        }
        val presenter = BuildStepPresenter { output }.apply {
            di = DI {
                bind<BuildId>() with singleton { BuildId("github", "owner", "repo", 42) }
                bind<BuildStepId>() with singleton { BuildStepId(5) }
                bind<MainActivity>() with singleton {
                    mockk<MainActivity>().also { PollingLifecycle(it).start() }
                }
                bind<SessionService>() with singleton { testSession(api) }
            }
        }
        val view = mockk<BuildStepView>(relaxUnitFun = true)
        var scope: MortarScope? = null
        try {
            RxJavaPlugins.setComputationSchedulerHandler { scheduler }
            RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
            RxAndroidPlugins.setInitMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
            RxAndroidPlugins.setMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
            scope = presenter.attachToTestScope(view)

            scheduler.triggerActions()
            presenter.logLines() shouldBe listOf("first")
            scheduler.advanceTimeTo(6, SECONDS)
            presenter.logLines() shouldBe listOf("first", " second")
            scheduler.advanceTimeTo(10, SECONDS)
            presenter.logLines() shouldBe listOf("first done", " second", " third")
            presenter.logSearchAvailable.value shouldBe true
            presenter.logLoadFailed.value shouldBe false
            verify(exactly = 1) { view.showStep(initialStep) }
            verify(exactly = 3) { api.getBuild("github", "owner", "repo", 42) }
        } finally {
            scope?.destroy()
            RxAndroidPlugins.reset()
            RxJavaPlugins.reset()
        }
    }

    it("scans completed output on a worker and replays the shared limit notice on restart") {
        val display = TestScheduler()
        val processing = TestScheduler()
        val worker = Executors.newSingleThreadExecutor()
        val formatting = TestScheduler()
        val largeText = "x".repeat(900_000)
        val first = "first$largeText"
        val second = "b".repeat(900 * 1024)
        val expected = listOf(first) + (second.take(DEFAULT_OUTPUT_BYTE_LIMIT - first.length) +
            STEP_OUTPUT_LIMIT_MESSAGE).split('\n')
        val chunks = PublishSubject.create<String>()
        val firstUrl = "https://circleci.com/first"
        val finalUrl = "https://circleci.com/final"
        val firstAction = action(5, Date()).apply {
            every { outputUrl } returns firstUrl
        }
        val finishedAction = action(5, Date(), actionIndex = 1).apply {
            every { outputUrl } returns finalUrl
        }
        val skippedAction = action(5, Date(), actionIndex = 2).apply {
            every { outputUrl } returns "https://circleci.com/skipped"
        }
        val finishedStep = BuildStep("Run tests", listOf(firstAction, finishedAction, skippedAction))
        val finishedBuild = build("finished", listOf(finishedStep))
        val api = mockk<CircleCIAPIClientV1_1> {
            every { getBuild("github", "owner", "repo", 42) } returns Observable.just(finishedBuild)
        }
        val output = mockk<BuildOutputClient> {
            every { fetchOutput(firstUrl) } returns Observable.just("first\u001B[2K$largeText")
            every { fetchOutput(finalUrl) } returns chunks
        }
        val activity = mockk<MainActivity>()
        val lifecycle = PollingLifecycle(activity).apply { start() }
        val presenter = BuildStepPresenter({ formatting }, outputProcessingScheduler = { processing }) { output }.apply {
            di = DI {
                bind<BuildId>() with singleton { BuildId("github", "owner", "repo", 42) }
                bind<BuildStepId>() with singleton { BuildStepId(5) }
                bind<MainActivity>() with singleton { activity }
                bind<SessionService>() with singleton { testSession(api) }
            }
        }
        val view = mockk<BuildStepView>(relaxUnitFun = true)
        var scope: MortarScope? = null

        try {
            RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
            RxAndroidPlugins.setInitMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
            RxAndroidPlugins.setMainThreadSchedulerHandler { toV3Scheduler(display) }

            scope = presenter.attachToTestScope(view)
            display.triggerActions()
            formatting.triggerActions()
            presenter.logLines() shouldBe emptyList()

            worker.submit { processing.triggerActions() }.get(5, SECONDS)
            display.triggerActions()
            formatting.triggerActions()
            presenter.logLines() shouldBe emptyList()
            display.triggerActions()
            presenter.logLines() shouldBe listOf(first)

            lifecycle.stop()
            lifecycle.start()
            display.triggerActions()
            formatting.triggerActions()
            display.triggerActions()
            presenter.logLines() shouldBe listOf(first)

            chunks.onNext(second)
            chunks.onComplete()
            worker.submit { processing.triggerActions() }.get(5, SECONDS)
            display.triggerActions()
            lifecycle.stop()
            formatting.triggerActions()
            presenter.logLines() shouldBe listOf(first)
            presenter.logSearchAvailable.value shouldBe false

            lifecycle.start()
            presenter.logSearchAvailable.value shouldBe false
            formatting.triggerActions()
            display.triggerActions()
            presenter.logLines() shouldBe expected
            presenter.logSearchAvailable.value shouldBe true

            lifecycle.stop()
            lifecycle.start()
            formatting.triggerActions()
            display.triggerActions()
            presenter.logLines() shouldBe expected
            presenter.logSearchAvailable.value shouldBe true
            verify(exactly = 2) { api.getBuild("github", "owner", "repo", 42) }
            verify(exactly = 1) { output.fetchOutput(firstUrl) }
            verify(exactly = 2) { output.fetchOutput(finalUrl) }
            verify(exactly = 0) { output.fetchOutput("https://circleci.com/skipped") }
            verify(exactly = 0) { output.fetchRawOutput(any(), any()) }
            verify(exactly = 0) { output.fetchFinalRawOutput(any(), any(), any()) }
        } finally {
            worker.shutdownNow()
            scope?.destroy()
            RxAndroidPlugins.reset()
            RxJavaPlugins.reset()
        }
    }

    listOf(false, true).forEach { outputFails ->
        val description = if (outputFails) {
            "reports a completed action download failure in the log"
        } else {
            "keeps a completed action's plain output at the default color after a colored action"
        }
        it(description) {
            val expectedUrl = "https://circleci.com/output"
            val finishedAction = action(5, Date()).apply {
                every { outputUrl } returns expectedUrl
            }
            val secondUrl = "https://circleci.com/second-output"
            val secondAction = action(5, Date(), 1).apply {
                every { outputUrl } returns secondUrl
            }
            val actions = if (outputFails) listOf(finishedAction) else listOf(finishedAction, secondAction)
            val finishedStep = BuildStep("Run tests", actions)
            val finishedBuild = build("finished", listOf(finishedStep))
            val api = mockk<CircleCIAPIClientV1_1> {
                every { getBuild("github", "owner", "repo", 42) } returns Observable.just(finishedBuild)
            }
            val output = mockk<BuildOutputClient> {
                every { fetchOutput(expectedUrl) } returns if (outputFails) {
                    Observable.error(IllegalStateException("Output load failed"))
                } else {
                    Observable.just("\u001B[31merror\n")
                }
                every { fetchOutput(secondUrl) } returns Observable.just("ok\n")
            }
            val presenter = BuildStepPresenter { output }.apply {
                di = DI {
                    bind<BuildId>() with singleton { BuildId("github", "owner", "repo", 42) }
                    bind<BuildStepId>() with singleton { BuildStepId(5) }
                    bind<MainActivity>() with singleton {
                        mockk<MainActivity>().also { PollingLifecycle(it).start() }
                    }
                    bind<SessionService>() with singleton { testSession(api) }
                }
            }
            val view = mockk<BuildStepView>(relaxUnitFun = true)
            var scope: MortarScope? = null

            try {
                RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
                RxJavaPlugins.setComputationSchedulerHandler { Schedulers.trampoline() }
                RxAndroidPlugins.setInitMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
                RxAndroidPlugins.setMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }

                scope = presenter.attachToTestScope(view)

                verify(exactly = 1) { view.showStep(finishedStep) }
                presenter.logLoadFailed.value shouldBe false
                if (outputFails) {
                    presenter.logLines() shouldBe listOf("", "[Some output could not be loaded.]", "")
                } else {
                    presenter.logLines() shouldBe listOf("error", "ok", "")
                    presenter.log[0].single().color shouldBe 0xFFF00000.toInt()
                    presenter.log[1].single().color shouldBe null
                }
                presenter.logSearchAvailable.value shouldBe true
                verify(exactly = 1) { output.fetchOutput(expectedUrl) }
            } finally {
                scope?.destroy()
                RxAndroidPlugins.reset()
                RxJavaPlugins.reset()
            }
        }
    }

    listOf(false, true).forEach { outputFails ->
        it("preserves earlier live output when the final read fails: $outputFails") {
            val scheduler = TestScheduler()
            val runningStep = BuildStep("Run tests", listOf(action(5, null)))
            val finishedStep = BuildStep("Run tests", listOf(action(5, Date())))
            val runningBuild = build("running", listOf(runningStep))
            val finishedBuild = build("finished", listOf(finishedStep))
            val api = mockk<CircleCIAPIClientV1_1> {
                every { getBuild("github", "owner", "repo", 42) } returnsMany
                    listOf(Observable.just(runningBuild), Observable.just(finishedBuild))
            }
            val actionRef = BuildActionRef(BuildId("github", "owner", "repo", 42), 0, 5)
            val output = mockk<BuildOutputClient> {
                every { fetchRawOutput(actionRef, 0L) } returns Observable.just(RawOutputChunk("first".toByteArray()))
                every { fetchRawOutput(actionRef, 5L) } returns Observable.just(RawOutputChunk(byteArrayOf()))
                every { fetchFinalRawOutput(actionRef, 5L, any()) } returns if (outputFails) {
                    Observable.error(IOException("Final output unavailable"))
                } else {
                    Observable.just(RawOutputChunk(" last\u001B]8;;https://example.test".toByteArray(), limitReached = true))
                }
            }
            val presenter = BuildStepPresenter { output }.apply {
                di = DI {
                    bind<BuildId>() with singleton { BuildId("github", "owner", "repo", 42) }
                    bind<BuildStepId>() with singleton { BuildStepId(5) }
                    bind<MainActivity>() with singleton {
                        mockk<MainActivity>().also { PollingLifecycle(it).start() }
                    }
                    bind<SessionService>() with singleton { testSession(api) }
                }
            }
            val view = mockk<BuildStepView>(relaxUnitFun = true)
            var scope: MortarScope? = null

            try {
                RxJavaPlugins.setComputationSchedulerHandler { scheduler }
                RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
                RxAndroidPlugins.setInitMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
                RxAndroidPlugins.setMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }

                scope = presenter.attachToTestScope(view)
                verify(exactly = 1) { view.showStep(runningStep) }
                scheduler.triggerActions()
                verify(exactly = 1) { output.fetchRawOutput(actionRef, 0L) }
                presenter.logLines() shouldBe listOf("first")
                scheduler.advanceTimeTo(4_999, MILLISECONDS)
                verify(exactly = 1) { api.getBuild("github", "owner", "repo", 42) }
                verify(exactly = 0) { output.fetchFinalRawOutput(any(), any(), any()) }

                scheduler.advanceTimeTo(5, SECONDS)
                verify(exactly = 2) { api.getBuild("github", "owner", "repo", 42) }

                verify(exactly = 1) { output.fetchFinalRawOutput(actionRef, 5L, any()) }
                presenter.logLoadFailed.value shouldBe outputFails
                val expected = if (outputFails) "first" else "first last" + OUTPUT_LIMIT_MESSAGE
                presenter.logLines() shouldBe expected.split('\n')
                presenter.logSearchAvailable.value shouldBe true
            } finally {
                scope?.destroy()
                RxAndroidPlugins.reset()
                RxJavaPlugins.reset()
            }
        }
    }

    it("decodes large live output on a worker and resumes at the display-committed offsets") {
        val scheduler = TestScheduler()
        val display = TestScheduler()
        val processing = TestScheduler()
        val worker = Executors.newSingleThreadExecutor()
        val formatting = TestScheduler()
        val largeText = "x".repeat(900_000)
        val activity = mockk<MainActivity>()
        val lifecycle = PollingLifecycle(activity).apply { start() }
        val runningStep = BuildStep("Run tests", listOf(action(5, null)))
        val finishedStep = BuildStep("Run tests", listOf(action(5, Date())))
        val running = build("running", listOf(runningStep))
        val finished = build("finished", listOf(finishedStep))
        var current = running
        val api = mockk<CircleCIAPIClientV1_1> {
            every { getBuild("github", "owner", "repo", 42) } answers { Observable.just(current) }
        }
        val actionRef = BuildActionRef(BuildId("github", "owner", "repo", 42), 0, 5)
        val multibyte = "é".toByteArray()
        val beforeStop = "\u001B[32mfirst$largeText".toByteArray() + multibyte[0]
        val afterStart = byteArrayOf(multibyte[1]) + "\u001B]8;;https://example.test\u001B".toByteArray()
        val finalOffset = beforeStop.size.toLong() + afterStart.size
        val output = mockk<BuildOutputClient> {
            every { fetchRawOutput(actionRef, 0L) } returns Observable.just(RawOutputChunk(beforeStop))
            every { fetchRawOutput(actionRef, beforeStop.size.toLong()) } returns Observable.just(RawOutputChunk(afterStart))
            every { fetchRawOutput(actionRef, finalOffset) } returns Observable.just(RawOutputChunk(byteArrayOf()))
            every { fetchFinalRawOutput(actionRef, finalOffset, any()) } returns
                Observable.just(RawOutputChunk("\\ next\u001B]8;;\u0007 done".toByteArray()))
        }
        val presenter = BuildStepPresenter({ formatting }, LogChunkFormatter::format, { processing }) { output }.apply {
            di = DI {
                bind<BuildId>() with singleton { BuildId("github", "owner", "repo", 42) }
                bind<BuildStepId>() with singleton { BuildStepId(5) }
                bind<MainActivity>() with singleton { activity }
                bind<SessionService>() with singleton { testSession(api) }
            }
        }
        val view = mockk<BuildStepView>(relaxUnitFun = true)
        var scope: MortarScope? = null
        try {
            RxJavaPlugins.setComputationSchedulerHandler { scheduler }
            RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
            RxAndroidPlugins.setInitMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
            RxAndroidPlugins.setMainThreadSchedulerHandler { toV3Scheduler(display) }
            fun drainOutput() {
                display.triggerActions()
                worker.submit { processing.triggerActions() }.get(5, SECONDS)
                display.triggerActions()
            }

            scope = presenter.attachToTestScope(view)
            display.triggerActions()
            formatting.triggerActions()
            presenter.logLines() shouldBe emptyList()

            // Cancel after decoding, before display can commit the cursor.
            worker.submit { processing.triggerActions() }.get(5, SECONDS)
            lifecycle.stop()
            display.triggerActions()
            lifecycle.start()
            drainOutput()
            presenter.logLines() shouldBe emptyList()

            presenter.logSearchAvailable.value shouldBe false
            lifecycle.stop()
            scheduler.advanceTimeBy(30, SECONDS)
            verify(exactly = 2) { api.getBuild("github", "owner", "repo", 42) }
            verify(exactly = 2) { output.fetchRawOutput(actionRef, 0L) }

            formatting.triggerActions()
            presenter.logLines() shouldBe emptyList()

            lifecycle.start()
            drainOutput()
            verify(exactly = 1) { output.fetchRawOutput(actionRef, beforeStop.size.toLong()) }
            formatting.triggerActions()
            presenter.logLines() shouldBe emptyList()
            display.triggerActions()
            presenter.logLines() shouldBe listOf("first${largeText}é")
            verify(exactly = 3) { api.getBuild("github", "owner", "repo", 42) }
            scheduler.advanceTimeBy(1, SECONDS)
            drainOutput()
            verify(exactly = 4) { output.fetchRawOutput(any(), any()) }
            repeat(4) {
                scheduler.advanceTimeBy(1, SECONDS)
                drainOutput()
            }
            verify(exactly = 4) { api.getBuild("github", "owner", "repo", 42) }

            lifecycle.stop()
            current = finished
            scheduler.advanceTimeBy(30, SECONDS)
            verify(exactly = 4) { api.getBuild("github", "owner", "repo", 42) }
            verify(exactly = 8) { output.fetchRawOutput(any(), any()) }
            verify(exactly = 0) { output.fetchFinalRawOutput(any(), any(), any()) }

            lifecycle.start()
            drainOutput()
            verify(exactly = 1) { view.showStep(finishedStep) }
            verify(exactly = 1) { output.fetchFinalRawOutput(actionRef, finalOffset, any()) }
            formatting.triggerActions()
            display.triggerActions()
            presenter.logLines() shouldBe listOf("first${largeText}é next done")
            presenter.log[0].map { it.color }.distinct() shouldBe listOf(0xFF00F000.toInt())
            presenter.logSearchAvailable.value shouldBe true
            scheduler.advanceTimeBy(30, SECONDS)
            verify(exactly = 5) { api.getBuild("github", "owner", "repo", 42) }
            verify(exactly = 8) { output.fetchRawOutput(any(), any()) }
        } finally {
            worker.shutdownNow()
            scope?.destroy()
            RxAndroidPlugins.reset()
            RxJavaPlugins.reset()
        }
    }

    it("preserves the shared live budget across foregrounding and stops at the step limit") {
        val scheduler = TestScheduler()
        val activity = mockk<MainActivity>()
        val lifecycle = PollingLifecycle(activity).apply { start() }
        val step = BuildStep("Run tests", (0..2).map { action(5, null, it) })
        val running = build("running", listOf(step))
        val api = mockk<CircleCIAPIClientV1_1> {
            every { getBuild("github", "owner", "repo", 42) } returns Observable.just(running)
        }
        val first = "a".repeat(900 * 1024)
        val roomForSecond = DEFAULT_OUTPUT_BYTE_LIMIT - first.length
        val second = "b".repeat(roomForSecond - 1)
        val secondBytes = (second + "é" + "c".repeat(700 * 1024)).toByteArray()
        val actionRefs = (0..2).map { BuildActionRef(BuildId("github", "owner", "repo", 42), it, 5) }
        val output = mockk<BuildOutputClient> {
            every { fetchRawOutput(actionRefs[0], 0L) } returns Observable.just(RawOutputChunk(first.toByteArray()))
            every { fetchRawOutput(actionRefs[0], first.length.toLong()) } returns Observable.empty()
            every { fetchRawOutput(actionRefs[1], 0L) } returnsMany listOf(
                Observable.never(),
                Observable.just(RawOutputChunk(secondBytes))
            )
        }
        val presenter = BuildStepPresenter { output }.apply {
            di = DI {
                bind<BuildId>() with singleton { BuildId("github", "owner", "repo", 42) }
                bind<BuildStepId>() with singleton { BuildStepId(5) }
                bind<MainActivity>() with singleton { activity }
                bind<SessionService>() with singleton { testSession(api) }
            }
        }
        val view = mockk<BuildStepView>(relaxUnitFun = true)
        var scope: MortarScope? = null
        try {
            RxJavaPlugins.setComputationSchedulerHandler { scheduler }
            RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
            RxAndroidPlugins.setInitMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
            RxAndroidPlugins.setMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
            scope = presenter.attachToTestScope(view)
            scheduler.triggerActions()
            presenter.logLines() shouldBe listOf(first)

            lifecycle.stop()
            lifecycle.start()
            scheduler.triggerActions()
            val expected = listOf(first) + (second + STEP_OUTPUT_LIMIT_MESSAGE).split('\n')
            presenter.logLines() shouldBe expected
            presenter.logSearchAvailable.value shouldBe true

            lifecycle.stop()
            lifecycle.start()
            scheduler.advanceTimeBy(30, SECONDS)
            presenter.logLines() shouldBe expected
            verify(exactly = 1) { output.fetchRawOutput(actionRefs[0], first.length.toLong()) }
            verify(exactly = 2) { output.fetchRawOutput(actionRefs[1], 0L) }
            verify(exactly = 0) { output.fetchRawOutput(actionRefs[2], any()) }
        } finally {
            scope?.destroy()
            RxAndroidPlugins.reset()
            RxJavaPlugins.reset()
        }
    }

    it("keeps interleaved live lines searchable when replaying pending chunks") {
        val scheduler = TestScheduler()
        val formatting = TestScheduler()
        val activity = mockk<MainActivity>()
        val lifecycle = PollingLifecycle(activity).apply { start() }
        val runningStep = BuildStep("Run tests", listOf(action(5, null), action(5, null, 1)))
        val running = build("running", listOf(runningStep))
        val finishedStep = BuildStep("Run tests", listOf(action(5, Date()), action(5, Date(), 1)))
        val finished = build("finished", listOf(finishedStep))
        val api = mockk<CircleCIAPIClientV1_1> {
            every { getBuild("github", "owner", "repo", 42) } returnsMany
                listOf(Observable.just(running), Observable.just(finished))
        }
        val output = mockk<BuildOutputClient> {
            every { fetchFinalRawOutput(any(), any(), any()) } returns Observable.empty()
            listOf("\u001B[31mbuild " to "failed\n", "\u001B[32mready\n" to "")
                .forEachIndexed { index, (first, next) ->
                    val actionRef = BuildActionRef(BuildId("github", "owner", "repo", 42), index, 5)
                    every { fetchRawOutput(actionRef, any()) } answers {
                        val chunk = when (secondArg<Long>()) {
                            0L -> first
                            first.length.toLong() -> next
                            else -> ""
                        }
                        Observable.just(RawOutputChunk(chunk.toByteArray()))
                    }
                }
        }
        val presenter = BuildStepPresenter({ formatting }) { output }.apply {
            di = DI {
                bind<BuildId>() with singleton { BuildId("github", "owner", "repo", 42) }
                bind<BuildStepId>() with singleton { BuildStepId(5) }
                bind<MainActivity>() with singleton { activity }
                bind<SessionService>() with singleton { testSession(api) }
            }
        }
        var scope: MortarScope? = null
        try {
            RxJavaPlugins.setComputationSchedulerHandler { scheduler }
            RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
            RxAndroidPlugins.setInitMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
            RxAndroidPlugins.setMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
            scope = presenter.attachToTestScope(mockk<BuildStepView>(relaxUnitFun = true))
            formatting.triggerActions()
            presenter.logLines() shouldBe listOf("build ", "ready", "")

            scheduler.advanceTimeBy(1, SECONDS)
            verify(exactly = 4) { output.fetchRawOutput(any(), any()) }
            lifecycle.stop()
            formatting.triggerActions()
            presenter.logLines() shouldBe listOf("build ", "ready", "")

            lifecycle.start()
            formatting.triggerActions()
            presenter.logLines() shouldBe listOf("build failed", "ready", "")
            presenter.logSearchAvailable.value shouldBe true
            presenter.log[0].map { it.color } shouldBe listOf(0xFFF00000.toInt(), 0xFFF00000.toInt())
            presenter.log[1].single().color shouldBe 0xFF00F000.toInt()
            val snapshot = presenter.log.snapshot()
            listOf("build failed", "ready").forEachIndexed { line, query ->
                val matches = LogMatchIndex.find(snapshot, query).blockingFirst()
                matches.size shouldBe 1
                matches[0] shouldBe LogMatch(line, 0, query.length)
            }
        } finally {
            scope?.destroy()
            RxAndroidPlugins.reset()
            RxJavaPlugins.reset()
        }
    }

    it("loads the selected step and its logs when the user retries after HTTP 503") {
        val scheduler = TestScheduler()
        val selectedUrl = "https://circleci.com/selected-output"
        val selectedAction = action(5, Date()).apply {
            every { outputUrl } returns selectedUrl
        }
        val otherStep = BuildStep("Run tests", listOf(action(2, Date())))
        val selectedStep = BuildStep("Run tests", listOf(selectedAction))
        val finishedBuild = build("finished", listOf(otherStep, selectedStep))
        val api = mockk<CircleCIAPIClientV1_1> {
            every { getBuild("github", "owner", "repo", 42) } returnsMany
                listOf(Observable.error(IOException("HTTP 503")), Observable.just(finishedBuild))
        }
        val output = mockk<BuildOutputClient> {
            every { fetchOutput(selectedUrl) } returns Observable.just("Selected step output")
        }
        val presenter = BuildStepPresenter { output }.apply {
            di = DI {
                bind<BuildId>() with singleton { BuildId("github", "owner", "repo", 42) }
                bind<BuildStepId>() with singleton { BuildStepId(5) }
                bind<MainActivity>() with singleton {
                    mockk<MainActivity>().also { PollingLifecycle(it).start() }
                }
                bind<SessionService>() with singleton { testSession(api) }
            }
        }
        val failures = presenter.logLoadFailed.asObservable().distinctUntilChanged().test()
        val view = mockk<BuildStepView>(relaxUnitFun = true)
        var scope: MortarScope? = null

        try {
            RxJavaPlugins.setComputationSchedulerHandler { scheduler }
            RxJavaPlugins.setIoSchedulerHandler { Schedulers.trampoline() }
            RxAndroidPlugins.setInitMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }
            RxAndroidPlugins.setMainThreadSchedulerHandler { RxJava3Schedulers.trampoline() }

            scope = presenter.attachToTestScope(view)

            failures.assertValues(false, true)
            verify(exactly = 0) { view.showStep(any()) }
            scheduler.advanceTimeBy(BuildPresenter.BUILD_POLLING_SECONDS * 3, SECONDS)
            verify(exactly = 1) { api.getBuild("github", "owner", "repo", 42) }
            presenter.canRetryStepLoad.value shouldBe true

            presenter.retryStepLoad()
            presenter.retryStepLoad()

            verify(exactly = 2) { api.getBuild("github", "owner", "repo", 42) }
            verify(exactly = 1) { view.showStep(selectedStep) }
            failures.assertValues(false, true, false)
            presenter.canRetryStepLoad.value shouldBe false
            scheduler.triggerActions()
            presenter.logLines() shouldBe listOf("Selected step output")
            presenter.logSearchAvailable.value shouldBe true
        } finally {
            scope?.destroy()
            failures.dispose()
            RxAndroidPlugins.reset()
            RxJavaPlugins.reset()
        }
    }
})

private fun BuildStepPresenter.logLines(): List<String> =
    (0 until log.lineCount).map { line -> log[line].joinToString("") { it.text } }
