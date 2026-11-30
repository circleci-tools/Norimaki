package com.unhappychoice.norimaki.presentation.presenter

import com.unhappychoice.norimaki.domain.model.BuildId
import com.unhappychoice.norimaki.extension.androidMainScheduler
import com.unhappychoice.norimaki.infrastructure.testresults.TestResults
import com.unhappychoice.norimaki.infrastructure.testresults.TestResultsClient
import com.unhappychoice.norimaki.infrastructure.testresults.TestResultsCursor
import com.unhappychoice.norimaki.presentation.presenter.core.PresenterNeedsToken
import com.unhappychoice.norimaki.presentation.view.TestResultsView
import io.reactivex.rxkotlin.addTo
import io.reactivex.rxkotlin.subscribeBy
import org.kodein.di.factory
import org.kodein.di.instance

class TestResultsPresenter : PresenterNeedsToken<TestResultsView>() {
    private val buildId: BuildId by instance()
    private val createClient: (String) -> TestResultsClient by factory()
    private var nextCursor: TestResultsCursor? = null

    override fun onAuthenticated() = load()

    override fun onViewDropped() {
        nextCursor = null
    }

    internal fun load() {
        val verified = account ?: return
        val view = view ?: return
        bag.clear()
        if (nextCursor == null) view.clearResults()
        view.showLoading()
        createClient(verified.token).fetch(buildId, nextCursor)
            .observeOn(androidMainScheduler(), true)
            .takeUntil(sessionEnded(verified))
            .subscribeBy(
                onNext = { results ->
                    when (results) {
                        TestResults.Unavailable -> view.showUnavailable()
                        TestResults.Reported -> view.finishLoading()
                        TestResults.LimitReached -> {
                            nextCursor = null
                            view.showLimitReached()
                        }
                        is TestResults.FailurePage -> {
                            view.appendFailures(results.failures)
                            nextCursor = results.nextCursor
                        }
                    }
                },
                onError = { view.showLoadError() }
            )
            .addTo(bag)
    }
}
