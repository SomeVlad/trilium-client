package ru.vlad.triliumnotes.data

import ru.vlad.triliumnotes.R
import ru.vlad.triliumnotes.AppLanguage
import ru.vlad.triliumnotes.testApplication
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class LoadFailureMessageTest {
    private val context get() = testApplication
    @Test fun wrappedHttpFailureRetainsStatus() {
        val message = loadFailureMessage(context, IOException("hidden", ApiException(401)))
        assertTrue(message.contains("HTTP 401"))
        assertFalse(message.contains("hidden"))
    }

    @Test fun networkFailuresAreDistinguished() {
        assertTrue(loadFailureMessage(context, IOException(UnknownHostException("private-host"))).contains("DNS"))
        assertEquals(AppLanguage.get(context, R.string.msg_load_timeout),
            loadFailureMessage(context, IOException(SocketTimeoutException("private-url"))))
    }

    @Test fun unknownFailureDoesNotExposePrivateContent() {
        val message = loadFailureMessage(context, IOException("private-token", IllegalStateException("private-note")))
        assertEquals(AppLanguage.get(context, R.string.msg_load_failed, "IllegalStateException"), message)
        assertFalse(message.contains("private"))
    }

    @Test fun htmlChallengeGetsCaptchaHintWithoutResponseBody() {
        val message = loadFailureMessage(context,
            IOException("private response body", UnexpectedHtmlResponseException(200))
        )
        assertTrue(message.contains("CAPTCHA"))
        assertFalse(message.contains("private"))
    }
}
