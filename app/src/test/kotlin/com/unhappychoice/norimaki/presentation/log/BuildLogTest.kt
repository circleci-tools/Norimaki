package com.unhappychoice.norimaki.presentation.log

import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.reactivex.Observable
import io.reactivex.schedulers.Schedulers
import io.reactivex.schedulers.TestScheduler
import io.reactivex.subjects.PublishSubject

class BuildLogTest : DescribeSpec({
    describe("BuildLog") {
        it("formats each incoming chunk once and keeps earlier lines accessible") {
            val source = PublishSubject.create<String>()
            val log = BuildLog()
            val updates = log.changes.test()
            val formatter = LogChunkFormatter()
            val formattedChunks = mutableListOf<String>()
            val subscription = log.render(source, Schedulers.trampoline()) {
                formattedChunks.add(it)
                formatter.format(it)
            }
            val chunks = List(1_000) { index -> "\u001B[32mline ${index.toString().padStart(4, '0')}\u001B[0m\n" }

            source.onNext(chunks.first())
            val firstLine = log[0]
            chunks.drop(1).forEach(source::onNext)

            formattedChunks shouldBe chunks
            log.lineCount shouldBe chunks.size + 1
            (log[0] === firstLine) shouldBe true
            (0 until chunks.size).map { log[it].single().text } shouldBe
                chunks.indices.map { "line ${it.toString().padStart(4, '0')}" }
            updates.values().first() shouldBe LogUpdate(null, 0, 2)
            updates.values().drop(1) shouldBe (1 until chunks.size).map { LogUpdate(it, it + 1, 1) }
            subscription.dispose()
        }

        it("updates an earlier partial line and the trailing row without mutating a search snapshot") {
            val log = BuildLog()
            val updates = log.changes.test()
            val first = LogActionId.Completed(0)
            val second = LogActionId.Completed(1)
            val formatter = LogChunkFormatter()
            log.append(formatter.format("first "), first)
            log.append(formatter.format("second\n"), second)
            val snapshot = log.snapshot()

            log.append(formatter.format("done\nnext"), first)

            snapshot.map { line -> line.joinToString("") { it.text } } shouldBe listOf("first ", "second", "")
            log.snapshot().map { line -> line.joinToString("") { it.text } } shouldBe
                listOf("first done", "second", "next")
            updates.values().last() shouldBe LogUpdate(0, 3, 0, filledTrailingLine = 2)
        }

        it("renders only new spans as chunks repeatedly extend the same line") {
            val source = PublishSubject.create<String>()
            val log = BuildLog()
            val cursor = LogLineCursor()
            val updates = log.changes.test()
            val subscription = log.render(source, Schedulers.trampoline())
            val red = 0xFFF00000.toInt()

            source.onNext("prefix ")
            cursor.takeNewSpans(log[0]) shouldBe listOf(LogSpan("prefix ", null))
            val additions = List(1_000) { LogSpan(it.toString(), red) }
            additions.chunked(2).forEach { pair ->
                pair.forEach { source.onNext("\u001B[31m${it.text}\u001B[0m") }
                cursor.takeNewSpans(log[0]) shouldBe pair
                cursor.takeNewSpans(log[0]) shouldBe emptyList()
            }

            log.lineCount shouldBe 1
            updates.values().drop(1) shouldBe List(additions.size) { LogUpdate(0, 1, 0) }
            LogLineCursor().takeNewSpans(log[0]) shouldBe listOf(LogSpan("prefix ", null)) + additions
            subscription.dispose()
        }

        it("renders queued output before reporting a terminal error on the display scheduler") {
            val source = PublishSubject.create<String>()
            val log = BuildLog()
            val displayScheduler = TestScheduler()
            val failure = IllegalStateException("Log fetch failed")
            val failures = mutableListOf<Pair<Throwable, String>>()
            val subscription = log.render(source, displayScheduler, onError = {
                failures.add(it to log[0].single().text)
            })

            source.onNext("last output")
            source.onError(failure)
            log.lineCount shouldBe 0
            failures shouldBe emptyList()

            displayScheduler.triggerActions()

            failures shouldBe listOf(failure to "last output")
            subscription.dispose()
        }

        it("ignores chunks containing only escapes and resets colors between runs") {
            val log = BuildLog()
            val updates = log.changes.test()

            log.render(Observable.just("\u001B[2K\u001B[31m"), Schedulers.trampoline())
            log.lineCount shouldBe 0
            updates.assertNoValues()

            log.render(Observable.just("\u001B[31mred\u001B[39m plain\u001B[31m"), Schedulers.trampoline())
            log[0] shouldBe listOf(LogSpan("red", 0xFFF00000.toInt()), LogSpan(" plain", null))

            log.clear()
            log.clear()
            log.lineCount shouldBe 0
            updates.assertValues(LogUpdate(null, 0, 1), LogUpdate(null, 0, 0, removedCount = 1))

            log.render(Observable.just("fresh"), Schedulers.trampoline())
            log[0] shouldBe listOf(LogSpan("fresh", null))
        }

        it("skips extended color arguments across chunks and applies subsequent foreground codes") {
            val formatter = LogChunkFormatter()
            val green = 0xFF00F000.toInt()

            formatter.format("\u001B[48;5;") shouldBe listOf(emptyList<LogSpan>())
            formatter.format("31mplain\u001B[38;2;0;31;39;32mgreen") shouldBe
                listOf(listOf(LogSpan("plain", null), LogSpan("green", green)))
            formatter.format("\u001B[58;5;0mstill green\u001B[48;2;31m also green") shouldBe
                listOf(listOf(LogSpan("still green", green), LogSpan(" also green", green)))
        }

        it("preserves the foreground when extended color parameters are missing or unrecognized") {
            val formatter = LogChunkFormatter()
            val red = 0xFFF00000.toInt()

            formatter.format("\u001B[31m\u001B[38mred\u001B[48;9m still red\u001B[m plain") shouldBe
                listOf(listOf(LogSpan("red", red), LogSpan(" still red", red), LogSpan(" plain", null)))
        }

        it("continues a partial line and ANSI sequence across chunks") {
            val source = PublishSubject.create<String>()
            val log = BuildLog()
            val subscription = log.render(source, Schedulers.trampoline())

            source.onNext("  <tag>\t\u001B[3")
            source.onNext("1mred\r")
            source.onNext("\n\ncontinued\u001B[0m plain\n")

            val red = 0xFFF00000.toInt()
            log.lineCount shouldBe 4
            log[0] shouldBe listOf(LogSpan("  <tag>\t", null), LogSpan("red", red))
            log[1] shouldBe emptyList()
            log[2] shouldBe listOf(LogSpan("continued", red), LogSpan(" plain", null))
            log[3] shouldBe emptyList()
            subscription.dispose()
        }
    }
})
