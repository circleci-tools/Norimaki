package com.unhappychoice.norimaki.presentation.presenter

import com.github.unhappychoice.circleci.CircleCIAPIClientV1_1
import com.github.unhappychoice.circleci.v1.response.Build
import com.github.unhappychoice.circleci.v1.response.BuildStep
import com.unhappychoice.norimaki.domain.model.BuildActionRef
import com.unhappychoice.norimaki.domain.model.BuildId
import com.unhappychoice.norimaki.domain.model.BuildStepId
import com.unhappychoice.norimaki.domain.model.isFinished
import com.unhappychoice.norimaki.extension.AnsiEscapeStream
import com.unhappychoice.norimaki.extension.Utf8StreamDecoder
import com.unhappychoice.norimaki.extension.Variable
import com.unhappychoice.norimaki.extension.androidMainScheduler
import com.unhappychoice.norimaki.extension.polling
import com.unhappychoice.norimaki.extension.subscribeOnIoObserveOnUI
import com.unhappychoice.norimaki.infrastructure.output.BuildOutputClient
import com.unhappychoice.norimaki.infrastructure.output.OUTPUT_LIMIT_MESSAGE
import com.unhappychoice.norimaki.infrastructure.output.RawOutputChunk
import com.unhappychoice.norimaki.presentation.log.BuildLog
import com.unhappychoice.norimaki.presentation.log.LogChunkFormatter
import com.unhappychoice.norimaki.presentation.log.LogSpan
import com.unhappychoice.norimaki.presentation.presenter.core.PresenterNeedsToken
import com.unhappychoice.norimaki.presentation.presenter.core.StartedPolling
import com.unhappychoice.norimaki.presentation.view.BuildStepView
import io.reactivex.Observable
import io.reactivex.Scheduler
import io.reactivex.disposables.Disposable
import io.reactivex.rxkotlin.subscribeBy
import io.reactivex.schedulers.Schedulers
import org.kodein.di.instance
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class BuildStepPresenter internal constructor(
    private val outputFormattingScheduler: () -> Scheduler = Schedulers::io,
    private val formatChunk: (LogChunkFormatter, String) -> List<List<LogSpan>> = LogChunkFormatter::format,
    private val outputProcessingScheduler: () -> Scheduler = Schedulers::io,
    private val createOutputClient: (String) -> BuildOutputClient
) : PresenterNeedsToken<BuildStepView>() {
    constructor() : this(createOutputClient = { BuildOutputClient(it) })

    private val buildId: BuildId by instance()
    private val stepId: BuildStepId by instance()

    internal val log = BuildLog()

    val logSearchAvailable = Variable(false)

    val logLoadFailed = Variable(false)

    val canRetryStepLoad = Variable(false)

    private var stepPolling: StartedPolling? = null

    fun retryStepLoad() {
        if (canRetryStepLoad.value) stepPolling?.refresh()
    }

    override fun onAuthenticated() {
        val verified = account ?: return
        val output = StepOutputProgress()
        val outputClient = createOutputClient(verified.token)
        logSearchAvailable.value = false
        log.clear()
        stepPolling = StartedPolling(shouldSkip = { output.renderComplete }) {
            loadStep(verified.client, outputClient, output)
        }.also { it.observe(activity.lifecycle, bag) }
    }

    private fun loadStep(
        client: CircleCIAPIClientV1_1,
        outputClient: BuildOutputClient,
        progress: StepOutputProgress
    ): Disposable {
        logLoadFailed.value = false
        canRetryStepLoad.value = false
        if (!progress.fetchComplete) logSearchAvailable.value = false
        val display = androidMainScheduler()
        val formatters = progress.committedFormatters.toMutableMap()
        val output = if (progress.fetchComplete) Observable.empty() else fetchStepOutput(client, outputClient, progress, display)
        // Fetch progress includes pending chunks. Replay those chunks if delivery is cancelled.
        return Observable.fromIterable(progress.pending.toList())
            .concatWith(output)
            .observeOn(outputFormattingScheduler(), true)
            .map { chunk ->
                val formatter = formatters[chunk.actionId]?.copy() ?: LogChunkFormatter()
                val lines = formatChunk(formatter, chunk.text)
                formatters[chunk.actionId] = formatter
                Triple(chunk.actionId, lines, formatter)
            }
            .observeOn(display, true)
            .subscribeBy(
                onNext = { (actionId, lines, nextFormatter) ->
                    progress.pending.removeFirst()
                    progress.committedFormatters[actionId] = nextFormatter
                    log.append(lines)
                },
                onComplete = {
                    progress.renderComplete = true
                    allowLogSearch()
                },
                onError = {
                    logLoadFailed.value = true
                    allowLogSearch()
                }
            )
    }

    private fun fetchStepOutput(
        client: CircleCIAPIClientV1_1,
        outputClient: BuildOutputClient,
        progress: StepOutputProgress,
        display: Scheduler
    ): Observable<ActionLogChunk> = pollBuildStep(stepId, previousStep = progress.step) { buildId.load(client) }
        .subscribeOnIoObserveOnUI()
        .doOnError { canRetryStepLoad.value = true }
        .concatMap { (build, step) ->
            view?.showStep(step)
            progress.step = step
            val output = if (!progress.raw.started && step.isFinished()) {
                completedOutput(step, outputClient, progress, display)
            } else {
                runningOutput(build, step, client, outputClient, progress.raw, display)
            }
            output
                .map { chunk -> chunk.copy(text = progress.budget.accept(chunk.text)) }
                .takeUntil { _: ActionLogChunk -> progress.budget.exhausted }
                .doOnComplete { progress.fetchComplete = true }
        }
        .doOnNext { progress.pending.addLast(it) }

    private fun completedOutput(
        step: BuildStep,
        outputClient: BuildOutputClient,
        progress: StepOutputProgress,
        display: Scheduler
    ): Observable<ActionLogChunk> =
        completedActionLogs(
            step.actions.mapNotNull { it.outputUrl },
            completedActions = progress.completedActions,
            onActionOutput = { progress.completedActions++ },
            processing = outputProcessingScheduler(),
            delivery = display
        ) { url ->
            Observable.defer { outputClient.fetchOutput(url) }.subscribeOn(Schedulers.io())
        }

    internal fun runningOutput(
        build: Build,
        buildStep: BuildStep,
        client: CircleCIAPIClientV1_1,
        outputClient: BuildOutputClient,
        progress: RawOutputProgress? = null,
        delivery: Scheduler = Schedulers.trampoline()
    ): Observable<ActionLogChunk> {
        val actions = buildId.actionCompletion(buildStep)
        val snapshots = if (build.isFinished() || buildStep.isFinished()) {
            Observable.just(ActionSnapshot(actions, finished = true))
        } else {
            actionSnapshots(client).observeOn(delivery)
        }
        return pollActionOutputs(
            actions,
            snapshots,
            outputClient::fetchRawOutput,
            progress = progress,
            delivery = delivery,
            processing = outputProcessingScheduler(),
            fetchFinalOutput = { action, offset -> outputClient.fetchFinalRawOutput(action, offset) }
        )
    }

    private fun actionSnapshots(client: CircleCIAPIClientV1_1): Observable<ActionSnapshot> =
        polling(BuildPresenter.BUILD_POLLING_SECONDS) {
            buildId.load(client)
        }.delaySubscription(BuildPresenter.BUILD_POLLING_SECONDS, TimeUnit.SECONDS).map { build ->
            val step = stepId.resolve(build.steps)
            ActionSnapshot(
                buildId.actionCompletion(step),
                build.isFinished() || step?.isFinished() == true
            )
        }

    private fun allowLogSearch() {
        logSearchAvailable.value = log.lineCount > 0
    }

    companion object {
        const val LOG_POLLING_SECONDS = 1L
    }
}

internal fun pollBuildStep(
    stepId: BuildStepId,
    scheduler: Scheduler = Schedulers.computation(),
    previousStep: BuildStep? = null,
    fetchBuild: () -> Observable<Build>
): Observable<Pair<Build, BuildStep>> =
    Observable.defer(fetchBuild)
        .concatWith(
            Observable.timer(BuildPresenter.BUILD_POLLING_SECONDS, TimeUnit.SECONDS, scheduler)
                .flatMap { polling(BuildPresenter.BUILD_POLLING_SECONDS, scheduler = scheduler, fetch = fetchBuild) }
        )
        .flatMap { build ->
            val step = stepId.resolve(build.steps)
            when {
                step != null -> Observable.just(build to step)
                build.isFinished() && previousStep != null -> Observable.just(build to previousStep)
                build.isFinished() -> Observable.error(NoSuchElementException("Build step was not found"))
                else -> Observable.empty()
            }
        }
        .take(1)

internal fun completedActionLogs(
    outputUrls: List<String>,
    completedActions: Int = 0,
    onActionOutput: () -> Unit = {},
    processing: Scheduler = Schedulers.trampoline(),
    delivery: Scheduler = Schedulers.trampoline(),
    fetchOutput: (String) -> Observable<String>
): Observable<ActionLogChunk> =
    Observable.fromIterable(outputUrls.withIndex().drop(completedActions)).concatMap { (index, url) ->
        val ansiStream = AnsiEscapeStream()
        Observable.defer { fetchOutput(url) }
            .observeOn(processing, true)
            .map(ansiStream::strip)
            .onErrorReturnItem("\n[Some output could not be loaded.]\n")
            .observeOn(delivery, true)
            .doOnNext { onActionOutput() }
            .filter { it.isNotEmpty() }
            .map { ActionLogChunk(LogActionId.Completed(index), it) }
    }

private fun BuildId.actionCompletion(step: BuildStep?): Map<BuildActionRef, Boolean> =
    step?.actions.orEmpty().associate { BuildActionRef(this, it.index, it.step) to (it.endTime != null) }

internal data class ActionSnapshot(val actionCompletion: Map<BuildActionRef, Boolean>, val finished: Boolean)

internal data class ActionLogChunk(val actionId: LogActionId, val text: String)

internal sealed interface LogActionId {
    data class Completed(val index: Int) : LogActionId
    data class Live(val action: BuildActionRef) : LogActionId
}

private class StepOutputProgress {
    val committedFormatters = mutableMapOf<LogActionId, LogChunkFormatter>()
    val pending = ArrayDeque<ActionLogChunk>()
    var step: BuildStep? = null
    var fetchComplete = false
    var renderComplete = false
    var completedActions = 0
    val raw = RawOutputProgress()
    val budget = StepLogBudget()
}

internal class RawOutputProgress {
    val actions = AtomicReference(emptyMap<BuildActionRef, Boolean>())
    val caughtUpActions = mutableSetOf<BuildActionRef>()
    val cursors = mutableMapOf<BuildActionRef, RawActionCursor>()
    val finishedActions = mutableSetOf<BuildActionRef>()
    val started get() = actions.get().isNotEmpty()

    fun rememberActions(completion: Map<BuildActionRef, Boolean>) {
        val known = actions.get()
        actions.set(known + completion.mapValues { (action, finished) -> finished || known[action] == true })
    }
}

internal fun pollActionOutputs(
    initialActionCompletion: Map<BuildActionRef, Boolean>,
    snapshots: Observable<ActionSnapshot>,
    fetchOutput: (BuildActionRef, Long) -> Observable<RawOutputChunk>,
    scheduler: Scheduler = Schedulers.computation(),
    progress: RawOutputProgress? = null,
    delivery: Scheduler = Schedulers.trampoline(),
    processing: Scheduler = Schedulers.trampoline(),
    fetchFinalOutput: (BuildActionRef, Long) -> Observable<RawOutputChunk> = fetchOutput
): Observable<ActionLogChunk> = Observable.defer {
    val state = progress ?: RawOutputProgress()
    state.rememberActions(initialActionCompletion)
    val finishedActions = state.finishedActions
    val reading = AtomicBoolean()
    val stepFinished = snapshots
        .doOnNext { snapshot -> state.rememberActions(snapshot.actionCompletion) }
        .filter { it.finished }
    polling(BuildStepPresenter.LOG_POLLING_SECONDS, scheduler = scheduler) { Observable.just(false).observeOn(delivery) }
        .filter { reading.compareAndSet(false, true) }
        .takeUntil(stepFinished)
        .concatWith(Observable.just(true))
        .concatMap { finishing ->
            val reads = state.actions.get().filterKeys { action ->
                action !in finishedActions && (finishing || action !in state.caughtUpActions)
            }.map { (action, finished) ->
                val read = Observable.defer {
                    val cursor = state.cursors[action] ?: RawActionCursor()
                    val fetch = if (finishing || finished) fetchFinalOutput else fetchOutput
                    readActionOutput(cursor, fetch(action, cursor.offset), finishing, processing)
                        .observeOn(delivery, true)
                        .map { chunk ->
                            // Commit parser state and offset alongside the text queued for display.
                            state.cursors[action] = chunk.cursor
                            if (chunk.finished) finishedActions.add(action)
                            chunk.text
                        }
                        .doOnComplete { if (!finishing && finished) state.caughtUpActions.add(action) }
                }
                val chunks = if (finishing) read else read.onErrorResumeNext(Observable.empty<String>())
                chunks.filter { it.isNotEmpty() }.map { ActionLogChunk(LogActionId.Live(action), it) }
            }
            val batch = Observable.concatDelayError(reads)
            if (finishing) batch else batch.doOnComplete { reading.set(false) }
        }
}

internal class RawActionCursor(
    val offset: Long = 0,
    val decoder: Utf8StreamDecoder = Utf8StreamDecoder(),
    val ansi: AnsiEscapeStream = AnsiEscapeStream()
)

private data class DecodedOutput(val text: String, val cursor: RawActionCursor, val finished: Boolean)

private fun readActionOutput(
    cursor: RawActionCursor,
    source: Observable<RawOutputChunk>,
    finishing: Boolean,
    processing: Scheduler
): Observable<DecodedOutput> {
    var offset = cursor.offset
    // A cancelled read can keep running briefly, so work on copies of the committed parsers.
    val decoder = cursor.decoder.copy()
    val ansi = cursor.ansi.copy()
    var capped = false
    val chunks = source.observeOn(processing, true).map { chunk ->
        offset += chunk.bytes.size
        val decoded = decoder.decode(chunk.bytes)
        capped = chunk.limitReached
        val text = if (capped) ansi.strip(decoded + decoder.finish()) + OUTPUT_LIMIT_MESSAGE else ansi.strip(decoded)
        DecodedOutput(text, RawActionCursor(offset, decoder.copy(), ansi.copy()), capped)
    }
    if (!finishing) return chunks
    return chunks.concatWith(Observable.defer {
        if (capped) Observable.empty() else Observable.fromCallable {
            val text = ansi.strip(decoder.finish())
            DecodedOutput(text, RawActionCursor(offset, decoder, ansi), finished = true)
        }
    })
}
