package com.unhappychoice.norimaki.presentation.presenter

import com.unhappychoice.norimaki.domain.model.BuildActionRef
import com.unhappychoice.norimaki.domain.model.BuildId
import com.unhappychoice.norimaki.infrastructure.output.OUTPUT_LIMIT_MESSAGE
import com.unhappychoice.norimaki.infrastructure.output.RawOutputChunk
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.reactivex.Observable
import io.reactivex.schedulers.TestScheduler
import io.reactivex.subjects.PublishSubject
import java.util.concurrent.TimeUnit

class BuildStepOutputTest : DescribeSpec({
    val buildId = BuildId("github", "owner", "repo", 42)
    val firstAction = BuildActionRef(buildId, 0, 5)
    val secondAction = BuildActionRef(buildId, 1, 5)

    describe("pollActionOutputs()") {
        it("loads both actions while running and appends each final line once") {
            val scheduler = TestScheduler()
            val finished = PublishSubject.create<ActionSnapshot>()
            val logs = mapOf(
                firstAction to listOf("one\n", "one more\n", "one done\n"),
                secondAction to listOf("action two\n", "two more\n", "two done\n")
            )
            val available = logs.mapValues { (_, lines) -> lines.first() }.toMutableMap()
            val observer = pollActionOutputs(logs.keys.associateWith { false }, finished, { action, offset ->
                Observable.just(RawOutputChunk(available.getValue(action).toByteArray().drop(offset.toInt()).toByteArray()))
            }, scheduler).map { it.text }.test()

            observer.assertValues("one\n", "action two\n").assertNotComplete()
            logs.forEach { (action, lines) -> available[action] = lines.take(2).joinToString("") }
            scheduler.advanceTimeBy(1, TimeUnit.SECONDS)
            observer.assertValues("one\n", "action two\n", "one more\n", "two more\n")

            logs.forEach { (action, lines) -> available[action] = lines.joinToString("") }
            finished.onNext(ActionSnapshot(emptyMap(), finished = true))
            scheduler.advanceTimeBy(10, TimeUnit.SECONDS)

            observer.assertResult("one\n", "action two\n", "one more\n", "two more\n", "one done\n", "two done\n")
        }

        it("discovers new actions after all known actions are capped and never reads capped actions again") {
            val scheduler = TestScheduler()
            val finished = PublishSubject.create<ActionSnapshot>()
            val requests = mutableListOf<Pair<BuildActionRef, Long>>()
            val observer = pollActionOutputs(mapOf(firstAction to false), finished, { action, offset ->
                requests += action to offset
                val chunk = when {
                    action == firstAction -> RawOutputChunk("prefix".toByteArray(), limitReached = true)
                    offset == 0L -> RawOutputChunk("other".toByteArray())
                    else -> RawOutputChunk(byteArrayOf())
                }
                Observable.just(chunk)
            }, scheduler, fetchFinalOutput = { action, offset ->
                requests += action to offset
                Observable.just(RawOutputChunk(" done".toByteArray()))
            }).map { it.text }.test()

            observer.assertValues("prefix" + OUTPUT_LIMIT_MESSAGE).assertNotComplete()
            finished.onNext(ActionSnapshot(mapOf(firstAction to false, secondAction to false), finished = false))
            scheduler.advanceTimeBy(2, TimeUnit.SECONDS)
            finished.onNext(ActionSnapshot(emptyMap(), finished = true))

            observer.assertResult("prefix" + OUTPUT_LIMIT_MESSAGE, "other", " done")
            requests shouldBe listOf(firstAction to 0L, secondAction to 0L, secondAction to 5L, secondAction to 5L)
        }

        it("skips a caught-up action after resuming and drains it from the saved offset") {
            val scheduler = TestScheduler()
            val snapshots = PublishSubject.create<ActionSnapshot>()
            val progress = RawOutputProgress()
            val liveOffsets = mutableListOf<Long>()
            val finalOffsets = mutableListOf<Long>()
            val logs = pollActionOutputs(
                mapOf(firstAction to true),
                snapshots,
                { _, offset ->
                    liveOffsets += offset
                    Observable.empty()
                },
                scheduler,
                progress = progress,
                fetchFinalOutput = { _, offset ->
                    finalOffsets += offset
                    val log = if (offset == 0L) "first" else " last"
                    Observable.just(RawOutputChunk(log.toByteArray()))
                }
            )

            val active = logs.map { it.text }.test()
            scheduler.triggerActions()
            active.assertValue("first")
            active.dispose()

            val resumed = logs.map { it.text }.test()
            scheduler.advanceTimeBy(2, TimeUnit.SECONDS)
            resumed.assertNoValues()
            snapshots.onNext(ActionSnapshot(emptyMap(), finished = true))

            resumed.assertResult(" last")
            liveOffsets shouldBe emptyList()
            finalOffsets shouldBe listOf(0L, 5L)
        }

        it("flushes a capped final read once and still drains the next action") {
            val finished = PublishSubject.create<ActionSnapshot>()
            val bytes = "é".toByteArray()
            val observer = pollActionOutputs(
                mapOf(firstAction to false, secondAction to false),
                finished,
                { _, _ -> Observable.just(RawOutputChunk(byteArrayOf())) },
                TestScheduler(),
                fetchFinalOutput = { action, _ ->
                    val chunk = if (action == firstAction) {
                        RawOutputChunk(bytes.copyOf(1), limitReached = true)
                    } else {
                        RawOutputChunk("last line".toByteArray())
                    }
                    Observable.just(chunk)
                }
            ).map { it.text }.test()

            finished.onNext(ActionSnapshot(emptyMap(), finished = true))

            observer.assertResult("\uFFFD" + OUTPUT_LIMIT_MESSAGE, "last line")
        }

        it("keeps split UTF-8 sequences separate and completes them during the final drain") {
            val finished = PublishSubject.create<ActionSnapshot>()
            val first = "é".toByteArray()
            val second = "あ".toByteArray()
            val prefixes = mapOf(firstAction to first.take(1), secondAction to second.take(2))
            val logs = mapOf(firstAction to first, secondAction to second)
            val finalOffsets = mutableListOf<Pair<BuildActionRef, Long>>()

            val observer = pollActionOutputs(logs.keys.associateWith { false }, finished, { action, _ ->
                Observable.just(RawOutputChunk(prefixes.getValue(action).toByteArray()))
            }, TestScheduler(), fetchFinalOutput = { action, offset ->
                finalOffsets += action to offset
                Observable.just(RawOutputChunk(logs.getValue(action).drop(offset.toInt()).toByteArray()))
            }).map { it.text }.test()

            observer.assertNoValues().assertNotComplete()
            finished.onNext(ActionSnapshot(emptyMap(), finished = true))

            observer.assertResult("é", "あ")
            finalOffsets shouldBe listOf(firstAction to 1L, secondAction to 2L)
        }

        it("keeps split hyperlink controls local to an action through the final drain") {
            val scheduler = TestScheduler()
            val finished = PublishSubject.create<ActionSnapshot>()
            val chunks = mapOf(
                firstAction to listOf("before \u001B]8;id=", "hidden;https://example.test\u001B", "\\Report\u001B]8;;\u0007"),
                secondAction to listOf("other output\n", "still running\n", "done\n")
            ).mapValues { (_, parts) -> parts.map { it.toByteArray() } }
            var poll = 0
            val observer = pollActionOutputs(chunks.keys.associateWith { false }, finished, { action, _ ->
                Observable.just(RawOutputChunk(chunks.getValue(action)[poll]))
            }, scheduler, fetchFinalOutput = { action, offset ->
                val parts = chunks.getValue(action)
                offset shouldBe parts.take(2).sumOf { it.size.toLong() }
                Observable.just(RawOutputChunk(parts.last()))
            }).map { it.text }.test()

            observer.assertValues("before ", "other output\n").assertNotComplete()
            poll++
            scheduler.advanceTimeBy(1, TimeUnit.SECONDS)
            observer.assertValues("before ", "other output\n", "still running\n").assertNotComplete()

            finished.onNext(ActionSnapshot(emptyMap(), finished = true))
            observer.assertResult("before ", "other output\n", "still running\n", "Report", "done\n")
        }

        it("drains from the latest offset when completion arrives during a read") {
            val finished = PublishSubject.create<ActionSnapshot>()
            val names = mapOf(firstAction to "first", secondAction to "second")
            val requestedOffsets = mutableListOf<Pair<BuildActionRef, Long>>()
            val finalOffsets = mutableListOf<Pair<BuildActionRef, Long>>()
            val observer = pollActionOutputs(mapOf(firstAction to false, secondAction to false), finished, { action, offset ->
                Observable.fromCallable {
                    requestedOffsets += action to offset
                    if (action == firstAction && offset == 0L) finished.onNext(ActionSnapshot(emptyMap(), finished = true))
                    RawOutputChunk("${names.getValue(action)}\n".toByteArray())
                }
            }, TestScheduler(), fetchFinalOutput = { action, offset ->
                finalOffsets += action to offset
                Observable.just(RawOutputChunk("${names.getValue(action)} done\n".toByteArray()))
            }).map { it.text }.test()

            observer.assertResult("first\n", "second\n", "first done\n", "second done\n")
            requestedOffsets shouldBe listOf(firstAction to 0L, secondAction to 0L)
            finalOffsets shouldBe listOf(firstAction to 6L, secondAction to 7L)
        }

        it("starts the final read as soon as a slow batch settles") {
            val scheduler = TestScheduler()
            val finished = PublishSubject.create<ActionSnapshot>()
            val log = "abcdefghijklmnopqrstuvwxyz0123456789"
            val requestedOffsets = mutableListOf<Long>()
            val finalOffsets = mutableListOf<Long>()
            val observer = pollActionOutputs(mapOf(firstAction to false), finished, { _, offset ->
                requestedOffsets += offset
                Observable.timer(2_500, TimeUnit.MILLISECONDS, scheduler)
                    .map { RawOutputChunk(log.substring(offset.toInt(), offset.toInt() + 1).toByteArray()) }
            }, scheduler, fetchFinalOutput = { _, offset ->
                finalOffsets += offset
                Observable.just(RawOutputChunk(log.substring(offset.toInt()).toByteArray()))
            }).map { it.text }.test()

            scheduler.advanceTimeTo(61, TimeUnit.SECONDS)
            finished.onNext(ActionSnapshot(emptyMap(), finished = true))
            observer.assertNotComplete()
            finalOffsets shouldBe emptyList()

            scheduler.advanceTimeTo(62_500, TimeUnit.MILLISECONDS)
            observer.assertComplete().assertNoErrors()
            requestedOffsets shouldBe (0L..20L).toList()
            finalOffsets shouldBe listOf(21L)
            observer.values().joinToString("") shouldBe log
        }
    }
})
