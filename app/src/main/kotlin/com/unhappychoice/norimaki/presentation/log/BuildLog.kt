package com.unhappychoice.norimaki.presentation.log

import com.unhappychoice.norimaki.domain.model.BuildActionRef
import io.reactivex.Observable
import io.reactivex.Scheduler
import io.reactivex.disposables.Disposable
import io.reactivex.rxkotlin.subscribeBy
import io.reactivex.subjects.PublishSubject

internal data class LogUpdate(
    val changedLine: Int?,
    val insertStart: Int,
    val insertCount: Int,
    val removedCount: Int = 0,
    val filledTrailingLine: Int? = null
)

internal data class LogMatch(val line: Int, val start: Int, val end: Int)

internal class BuildLog {
    private val lines = mutableListOf<MutableList<LogSpan>>()
    private val unfinishedLines = mutableMapOf<LogActionId?, Int>()
    private var trailingBlank = false
    private val updates = PublishSubject.create<LogUpdate>()

    val changes = updates.hide()
    val lineCount: Int get() = lines.size

    operator fun get(index: Int): List<LogSpan> = lines[index]

    fun snapshot(): List<List<LogSpan>> {
        val mutableLines = unfinishedLines.values.toHashSet()
        if (trailingBlank) mutableLines.add(lines.lastIndex)
        return lines.mapIndexed { index, line -> if (index in mutableLines) line.toList() else line }
    }

    fun render(
        chunks: Observable<String>,
        displayScheduler: Scheduler,
        onError: (Throwable) -> Unit = { it.printStackTrace() },
        onComplete: () -> Unit = {},
        format: (String) -> List<List<LogSpan>> = LogChunkFormatter()::format
    ): Disposable =
        chunks.map(format)
            .observeOn(displayScheduler, true)
            .subscribeBy(onNext = { append(it) }, onError = onError, onComplete = onComplete)

    fun clear() {
        val removedCount = lineCount
        if (removedCount == 0) return
        lines.clear()
        unfinishedLines.clear()
        trailingBlank = false
        updates.onNext(LogUpdate(null, 0, 0, removedCount))
    }

    fun append(chunk: List<List<LogSpan>>, actionId: LogActionId? = null) {
        if (chunk.isEmpty() || chunk.size == 1 && chunk.first().isEmpty()) return

        val previousCount = lineCount
        val continuation = unfinishedLines[actionId]
        val firstLine = chunk.first()
        val changedLine = continuation?.takeIf { firstLine.isNotEmpty() }
        changedLine?.let { lines[it].addAll(firstLine) }

        val endsWithNewline = chunk.last().isEmpty()
        val start = if (continuation == null) 0 else 1
        val end = if (endsWithNewline) chunk.lastIndex else chunk.size
        val newLines = chunk.subList(start, end)
        val filledLine = appendNewLines(newLines)
        if (endsWithNewline) {
            unfinishedLines.remove(actionId)
            if (!trailingBlank && (newLines.isNotEmpty() || continuation == lines.lastIndex)) {
                lines.add(mutableListOf())
                trailingBlank = true
            }
        } else {
            unfinishedLines[actionId] = if (newLines.isEmpty()) checkNotNull(continuation) else lines.lastIndex
        }

        updates.onNext(
            LogUpdate(
                changedLine ?: filledLine,
                previousCount,
                lineCount - previousCount,
                filledTrailingLine = filledLine?.takeIf { changedLine != null }
            )
        )
    }

    private fun appendNewLines(newLines: List<List<LogSpan>>): Int? {
        if (newLines.isEmpty()) return null
        // The trailing empty row has no owner and can be filled by the next new line.
        val reused = lines.lastIndex.takeIf { trailingBlank }
        reused?.let { lines[it].addAll(newLines.first()) }
        newLines.asSequence().drop(if (reused == null) 0 else 1).forEach { lines.add(it.toMutableList()) }
        trailingBlank = false
        return reused?.takeIf { newLines.first().isNotEmpty() }
    }
}

internal sealed interface LogActionId {
    data class Completed(val index: Int) : LogActionId
    data class Live(val action: BuildActionRef) : LogActionId
}
