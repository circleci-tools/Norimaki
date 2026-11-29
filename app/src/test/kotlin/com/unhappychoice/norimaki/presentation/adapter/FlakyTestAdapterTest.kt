package com.unhappychoice.norimaki.presentation.adapter

import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import com.unhappychoice.norimaki.R
import com.unhappychoice.norimaki.infrastructure.flakytests.FlakyTestSummary
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FlakyTestAdapterTest {
    @Test
    fun displaysEachMatchingTestsFileAndCountAndHidesMissingFilesOnRebind() {
        val adapter = FlakyTestAdapter(
            listOf(
                FlakyTestSummary("testA", "ExampleTest", 7, "integration/example.kt"),
                FlakyTestSummary("testA", "ExampleTest", 5, "unit/example.kt"),
                FlakyTestSummary("testA", "ExampleTest", 4)
            )
        )
        val parent = FrameLayout(RuntimeEnvironment.getApplication())
        val holder = adapter.onCreateViewHolder(parent, 0)

        adapter.onBindViewHolder(holder, 0)
        assertRow(holder.itemView, "integration/example.kt", 7)
        adapter.onBindViewHolder(holder, 1)
        assertRow(holder.itemView, "unit/example.kt", 5)
        adapter.onBindViewHolder(holder, 2)
        assertRow(holder.itemView, null, 4)
    }

    private fun assertRow(row: View, file: String?, occurrences: Int) {
        val fileView = row.findViewById<TextView>(R.id.testFile)
        assertEquals(file.orEmpty(), fileView.text.toString())
        assertEquals(if (file == null) View.GONE else View.VISIBLE, fileView.visibility)
        assertEquals("testA", row.findViewById<TextView>(R.id.testName).text.toString())
        assertEquals("ExampleTest", row.findViewById<TextView>(R.id.testClass).text.toString())
        assertEquals(
            row.context.getString(R.string.flaky_tests_occurrences, occurrences),
            row.findViewById<TextView>(R.id.occurrences).text.toString()
        )
    }
}
