package com.unhappychoice.norimaki.domain.model

import com.github.unhappychoice.circleci.v1.response.BuildAction
import com.github.unhappychoice.circleci.v1.response.BuildStep
import io.kotest.core.spec.style.DescribeSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk

class BuildStepIdTest : DescribeSpec({
    describe("BuildStepId") {
        it("finds a numbered step after its position changes") {
            val target = numberedStep("Run tests", 7)
            val other = numberedStep("Build", 8)
            val id = BuildStepId.from(target, 0)

            id.resolve(listOf(other, target)) shouldBe target
            id.resolve(listOf(other)) shouldBe null
        }

        it("uses the selected position to distinguish steps with the same number") {
            val first = numberedStep("Run tests", 7)
            val second = numberedStep("Run tests again", 7)

            BuildStepId.from(second, 1).resolve(listOf(first, second)) shouldBe second
        }

        it("uses the selected position for a step without a number") {
            val first = BuildStep("Run tests", emptyList())
            val second = BuildStep("Run tests", emptyList())
            val id = BuildStepId.from(second, 1)

            id.resolve(listOf(first, second)) shouldBeSameInstanceAs second
            id.resolve(listOf(first)) shouldBe null
        }

        it("uses the step name when a legacy step has neither a number nor a position") {
            val target = BuildStep("Run tests", emptyList())
            val other = BuildStep("Build", emptyList())
            val id = BuildStepId.from(target, -1)

            id.resolve(listOf(other, target)) shouldBe target
            id.resolve(listOf(other)) shouldBe null
        }
    }
})

private fun numberedStep(name: String, number: Int): BuildStep {
    val action = mockk<BuildAction> { every { step } returns number }
    return BuildStep(name, listOf(action))
}
