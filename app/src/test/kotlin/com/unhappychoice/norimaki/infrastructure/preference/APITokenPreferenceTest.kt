package com.unhappychoice.norimaki.infrastructure.preference

import android.content.SharedPreferences
import com.github.unhappychoice.circleci.CircleCIAPIClientV1_1
import com.github.unhappychoice.circleci.v1.response.User
import com.unhappychoice.norimaki.domain.service.SessionService
import com.unhappychoice.norimaki.domain.service.TokenSaveException
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.reactivex.Single
import io.reactivex.subjects.SingleSubject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.security.UnrecoverableKeyException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class APITokenPreferenceTest {
    @Test
    fun defaultsToAnEmptyTokenWhenNothingIsStored() {
        val preference = APITokenPreference(RuntimeEnvironment.getApplication())

        assertEquals("", preference.token)
    }

    @Test
    fun storesCiphertextOnSignInAndRestoresItInANewSession() {
        val preferences = fakeSharedPreferences()
        val key = generateAesKey()
        val session = sessionUsing(APITokenPreference(preferences) { key })

        session.replace("a-dummy-token").test().assertComplete().assertValue { it.token == "a-dummy-token" }

        assertNotEquals("a-dummy-token", preferences.getString(TOKEN_KEY, null))
        val freshSession = sessionUsing(APITokenPreference(preferences) { key })
        freshSession.restore().test().assertComplete().assertValue { it.token == "a-dummy-token" }
    }

    @Test
    fun removesTheLegacyPlaintextTokenFromDiskDuringSessionRestore() {
        val application = RuntimeEnvironment.getApplication()
        val preferences = application.getSharedPreferences(API_TOKEN_PREFERENCE_NAME, 0)
        val legacyToken = "legacy-dummy-token"
        assertTrue(preferences.edit().putString(TOKEN_KEY, legacyToken).commit())
        val preferenceFile = File(application.dataDir, "shared_prefs/$API_TOKEN_PREFERENCE_NAME.xml")
        val session = sessionUsing(APITokenPreference(preferences) { error("No encryption key needed") })

        session.restore().test().assertFailureAndMessage(IllegalArgumentException::class.java, "Enter an API token")

        assertFalse(session.hasVerifiedSession)
        assertFalse(preferences.contains(TOKEN_KEY))
        assertFalse(preferenceFile.readText().contains(legacyToken))
    }

    @Test
    fun retriesLegacyPlaintextRemovalAfterAFailedCommit() {
        val legacyToken = "legacy-dummy-token"
        var inMemoryToken: String? = legacyToken
        var onDiskToken: String? = legacyToken
        val preferences = mockk<SharedPreferences>()
        val removal = mockk<SharedPreferences.Editor>()
        val rollback = mockk<SharedPreferences.Editor>()
        every { preferences.getString(TOKEN_KEY, null) } answers { inMemoryToken }
        every { preferences.edit() } returnsMany listOf(removal, rollback, removal)
        every { removal.remove(TOKEN_KEY) } returns removal
        every { removal.commit() } answers {
            inMemoryToken = null
            false
        } andThenAnswer {
            inMemoryToken = null
            onDiskToken = null
            true
        }
        every { rollback.putString(TOKEN_KEY, legacyToken) } returns rollback
        every { rollback.commit() } answers {
            inMemoryToken = legacyToken
            false
        }
        val session = sessionUsing(APITokenPreference(preferences) { error("No encryption key needed") })

        session.restore().test().assertFailureAndMessage(IllegalArgumentException::class.java, "Enter an API token")
        assertEquals(legacyToken, onDiskToken)

        val freshSession = sessionUsing(APITokenPreference(preferences) { error("No encryption key needed") })
        freshSession.restore().test().assertFailureAndMessage(IllegalArgumentException::class.java, "Enter an API token")
        assertEquals(null, onDiskToken)
    }

    @Test
    fun preservesEncryptedTokenWhenTheKeyIsUnavailableDuringRestore() {
        val preferences = fakeSharedPreferences()
        val key = generateAesKey()
        val preference = APITokenPreference(preferences) { key }.apply { token = "saved-token" }
        val unavailable = sessionUsing(APITokenPreference(preferences) { throw UnrecoverableKeyException() })

        unavailable.restore().test().assertFailureAndMessage(IllegalArgumentException::class.java, "Enter an API token")
        sessionUsing(preference).restore().test().assertComplete().assertValue { it.token == "saved-token" }
    }

    @Test
    fun reportsKeyLookupFailureAfterVerificationAndPreservesPreferences() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences(API_TOKEN_PREFERENCE_NAME, 0)
        val key = generateAesKey()
        APITokenPreference(preferences) { key }.token = "previous-token"
        val previous = preferences.all
        val failure = UnrecoverableKeyException("Key lookup failed")
        val verification = SingleSubject.create<User>()

        withAndroidKeyStore({ throw failure }) {
            val session = sessionUsing(APITokenPreference(context), verification)
            val signIn = session.replace("unsaved-token").test()
            signIn.assertNotTerminated()

            verification.onSuccess(mockk())

            signIn.assertError { it is TokenSaveException && it.cause === failure }.assertNoValues()
            assertFalse(session.hasVerifiedSession)
            assertEquals(previous, preferences.all)
        }
    }

    @Test
    fun restoresThePreviousSessionAfterATokenWriteFails() {
        val key = generateAesKey()
        val original = fakeSharedPreferences()
        APITokenPreference(original) { key }.token = "previous-token"
        var storedToken = original.getString(TOKEN_KEY, null)
        val preferences = mockk<SharedPreferences>()
        val editor = mockk<SharedPreferences.Editor>()
        val pendingToken = slot<String>()
        every { preferences.getString(TOKEN_KEY, null) } answers { storedToken }
        every { preferences.edit() } returns editor
        every { editor.putString(TOKEN_KEY, capture(pendingToken)) } returns editor
        every { editor.commit() } answers {
            storedToken = pendingToken.captured
            false
        }
        val session = sessionUsing(APITokenPreference(preferences) { key })

        session.replace("unsaved-token").test().assertError { it is TokenSaveException && it.cause is IOException }

        session.restore().test().assertComplete().assertValue { it.token == "previous-token" }
    }

    @Test
    fun restoresAnEncryptedReplacementFromDiskWithAFreshSession() {
        val application = RuntimeEnvironment.getApplication()
        val preferences = application.getSharedPreferences("original-token-store", 0)
        val key = generateAesKey()
        val preference = APITokenPreference(preferences) { key }.apply { token = "saved-token" }
        val session = sessionUsing(preference)
        assertEquals("saved-token", session.restore().blockingGet().token)

        assertEquals("replacement-token", session.replace("replacement-token").blockingGet().token)
        assertNotEquals("replacement-token", preferences.getString(TOKEN_KEY, null))

        val directory = File(application.dataDir, "shared_prefs")
        File(directory, "original-token-store.xml").copyTo(File(directory, "restarted-token-store.xml"))
        val reloaded = application.getSharedPreferences("restarted-token-store", 0)
        val restarted = sessionUsing(APITokenPreference(reloaded) { key })
        assertEquals("replacement-token", restarted.restore().blockingGet().token)
    }

    private fun sessionUsing(
        preference: APITokenPreference,
        verification: Single<User> = Single.just(mockk())
    ) = SessionService(
        readToken = { preference.token },
        writeToken = { preference.token = it },
        createClient = { mockk<CircleCIAPIClientV1_1>() },
        verify = { verification }
    )

    private fun fakeSharedPreferences() =
        RuntimeEnvironment.getApplication().getSharedPreferences("test_${System.nanoTime()}", 0)
}
