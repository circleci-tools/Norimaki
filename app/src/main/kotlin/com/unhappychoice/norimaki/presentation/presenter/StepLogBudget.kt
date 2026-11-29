package com.unhappychoice.norimaki.presentation.presenter

import com.unhappychoice.norimaki.extension.Utf8StreamDecoder
import com.unhappychoice.norimaki.infrastructure.output.DEFAULT_OUTPUT_BYTE_LIMIT

internal class StepLogBudget(private var remaining: Int = DEFAULT_OUTPUT_BYTE_LIMIT) {
    val exhausted get() = remaining == 0

    fun accept(output: String): String {
        val bytes = output.toByteArray(Charsets.UTF_8)
        val accepted = if (bytes.size <= remaining) output else {
            Utf8StreamDecoder().decode(bytes.copyOf(remaining))
        }
        remaining = (remaining - bytes.size).coerceAtLeast(0)
        return if (exhausted) accepted + STEP_OUTPUT_LIMIT_MESSAGE else accepted
    }
}

internal const val STEP_OUTPUT_LIMIT_MESSAGE = "\n[Step output limit reached.]\n"
