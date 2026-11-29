package com.unhappychoice.norimaki.domain.service

import com.github.unhappychoice.circleci.CircleCIAPIClientV1_1
import com.github.unhappychoice.circleci.v1.response.Build
import com.github.unhappychoice.circleci.v1.response.User
import com.gojuno.koptional.None
import com.gojuno.koptional.Optional
import com.gojuno.koptional.Some
import com.unhappychoice.norimaki.domain.model.BuildId
import io.reactivex.Observable
import io.reactivex.Scheduler
import io.reactivex.Single
import io.reactivex.schedulers.Schedulers
import io.reactivex.subjects.BehaviorSubject
import io.reactivex.subjects.CompletableSubject
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class VerifiedSession(
    val token: String,
    val user: User,
    val client: CircleCIAPIClientV1_1
) {
    internal fun startRebuild(buildId: BuildId, clearCache: Boolean, cancel: Observable<*>): Observable<Build>? {
        if (!pendingRebuilds.add(buildId)) return null
        val release: () -> Unit = { pendingRebuilds.remove(buildId) }
        if (clearCache) return client.rebuildWithoutCache(buildId, cancel = cancel, onFinished = release)

        return Observable.defer {
            client.retryBuild(buildId.vcsType, buildId.owner, buildId.repository, buildId.number)
        }
            .subscribeOn(Schedulers.io())
            .takeUntil(cancel)
            .doOnError { it.printStackTrace() }
            .doFinally(release)
    }

    internal fun startCancel(buildId: BuildId, cancel: Observable<*>): Observable<Build>? {
        if (!pendingCancels.add(buildId)) return null
        val release: () -> Unit = { pendingCancels.remove(buildId) }

        return Observable.defer {
            client.cancelBuild(buildId.vcsType, buildId.owner, buildId.repository, buildId.number)
        }
            .subscribeOn(Schedulers.io())
            .takeUntil(cancel)
            .doOnError { it.printStackTrace() }
            .doFinally(release)
    }

    internal fun workflowApprovals(workflowId: String): WorkflowApprovals =
        approvals.getOrPut(workflowId, ::WorkflowApprovals)

    internal fun releaseWorkflowApprovals(workflowId: String) {
        approvals.computeIfPresent(workflowId) { _, current -> current.takeUnless { it.isIdle() } }
    }

    internal val workflowApprovalCount: Int get() = approvals.size

    private val approvals = ConcurrentHashMap<String, WorkflowApprovals>()
    private val pendingRebuilds = Collections.newSetFromMap(ConcurrentHashMap<BuildId, Boolean>())
    private val pendingCancels = Collections.newSetFromMap(ConcurrentHashMap<BuildId, Boolean>())
}

class TokenSaveException(cause: Exception) : RuntimeException("Could not save the API token", cause)

class SessionService(
    private val readToken: () -> String,
    private val writeToken: (String) -> Unit,
    private val createClient: (String) -> CircleCIAPIClientV1_1,
    private val verify: (CircleCIAPIClientV1_1) -> Single<User>,
    private val ioScheduler: Scheduler = Schedulers.trampoline(),
    private val observerScheduler: Scheduler = Schedulers.trampoline(),
    private val persistenceScheduler: Scheduler = ioScheduler
) {
    private val active = BehaviorSubject.createDefault<Optional<VerifiedSession>>(None)
    private val lock = Any()
    // Register requests without waiting for a token write.
    private val publicationLock = Any()
    private val replacementRequests = AtomicInteger()
    private var attempt = 0
    private var pendingRestore: Single<VerifiedSession>? = null
    private var pendingSave: CompletableSubject? = null

    val changes: Observable<Optional<VerifiedSession>> = active.observeOn(observerScheduler)
    val hasVerifiedSession: Boolean get() = active.value?.toNullable() != null

    fun savedToken(): Single<String> = Single.fromCallable { readToken() }
        .subscribeOn(ioScheduler)
        .observeOn(observerScheduler)

    fun restore(): Single<VerifiedSession> = Single.defer {
        synchronized(lock) {
            active.value?.toNullable()?.let { Single.just(it) } ?: pendingRestore ?: startRestore()
        }
    }.subscribeOn(ioScheduler).observeOn(observerScheduler)

    fun replace(token: String): Single<VerifiedSession> = Single.defer {
        val (request, save) = synchronized(publicationLock) {
            replacementRequests.incrementAndGet() to pendingSave
        }
        val replacement = startReplacement(token, request, preserveSession = save != null).subscribeOn(ioScheduler)
        save?.andThen(replacement) ?: replacement
    }.observeOn(observerScheduler)

    private fun startReplacement(
        token: String,
        request: Int,
        preserveSession: Boolean
    ): Single<VerifiedSession> = Single.defer {
        synchronized(lock) {
            check(request == replacementRequests.get()) { "Authentication was superseded" }
            pendingRestore = null
            authenticate(token, ++attempt, request, persistToken = true, preserveSession = preserveSession)
        }
    }

    private fun startRestore(): Single<VerifiedSession> {
        val request = replacementRequests.get()
        val currentAttempt = ++attempt
        return Single.fromCallable { readToken() }
            .subscribeOn(ioScheduler)
            .flatMap { authenticate(it, currentAttempt, request, persistToken = false) }
            .doOnEvent { _, _ ->
                synchronized(lock) {
                    if (currentAttempt == attempt) pendingRestore = null
                }
            }
            .cache()
            .also { pendingRestore = it }
    }

    private fun authenticate(
        token: String,
        currentAttempt: Int,
        request: Int,
        persistToken: Boolean,
        preserveSession: Boolean = false
    ): Single<VerifiedSession> = Single.defer {
        synchronized(lock) {
            checkCurrentAuthentication(currentAttempt, request)
            if (!preserveSession) active.onNext(None)
        }
        require(token.isNotBlank()) { "Enter an API token" }
        val client = createClient(token)
        verify(client).observeOn(if (persistToken) persistenceScheduler else ioScheduler).map { user ->
            val session = VerifiedSession(token, user, client)
            synchronized(lock) {
                if (persistToken) {
                    saveAndPublish(session, currentAttempt, request)
                } else synchronized(publicationLock) {
                    checkCurrentAuthentication(currentAttempt, request)
                    active.onNext(Some(session))
                }
            }
            session
        }
    }

    private fun saveAndPublish(session: VerifiedSession, currentAttempt: Int, request: Int) {
        val save = synchronized(publicationLock) {
            checkCurrentAuthentication(currentAttempt, request)
            CompletableSubject.create().also { pendingSave = it }
        }
        try {
            // Once the write starts, publish its success before starting any waiting replacement.
            saveToken(session.token)
            active.onNext(Some(session))
        } finally {
            synchronized(publicationLock) { pendingSave = null }
            save.onComplete()
        }
    }

    private fun saveToken(token: String) {
        try {
            writeToken(token)
        } catch (e: Exception) {
            throw TokenSaveException(e)
        }
    }

    private fun checkCurrentAuthentication(currentAttempt: Int, request: Int) {
        check(currentAttempt == attempt && request == replacementRequests.get()) { "Authentication was superseded" }
    }
}
