package com.velvet.feature.account

import android.util.Base64
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import coil3.compose.AsyncImage
import com.velvet.core.data.AccountRepository
import com.velvet.core.stremio.StremioAccountException
import java.io.IOException
import com.velvet.ui.GlassButton
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import com.velvet.ui.VText
import com.velvet.ui.VelvetColors
import com.velvet.ui.VelvetFonts
import com.velvet.ui.Zone
import com.velvet.ui.ZoneFocus
import com.velvet.ui.focusedState
import com.velvet.ui.px
import com.velvet.ui.zoneItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val ACTIONS = "actions"
private const val QR_POLL_MS = 3_000L

/** First run: link the TV with a phone by QR code, or type email and password. */
class SignInState(
    private val account: AccountRepository,
    private val nav: AccountNavigator,
    private val scope: CoroutineScope,
) : KeyTarget {
    /** The pairing code to show, or null while it is being requested. */
    var code by mutableStateOf<String?>(null)
        private set
    var linkHost by mutableStateOf("link.stremio.com")
        private set

    /** The QR picture: PNG bytes or an image address. */
    var qr by mutableStateOf<Any?>(null)
        private set
    var status by mutableStateOf("Getting a code…")
        private set
    var busy by mutableStateOf(false)
        private set
    private var pollJob: Job? = null

    val focus = ZoneFocus(
        listOf(Zone(ACTIONS, count = { 2 }, onAct = { if (it == 0) typeCredentials() else startQr() })),
        start = ACTIONS,
    )

    init {
        startQr()
    }

    private fun startQr() {
        pollJob?.cancel()
        code = null
        qr = null
        status = "Getting a code…"
        pollJob = scope.launch {
            val link = runCatching { account.startStremioQrLogin() }.getOrNull()
            if (link == null) {
                status = "Could not reach Stremio. Check the network, then choose New code."
                return@launch
            }
            code = link.code
            linkHost = linkHost(link.link)
            qr = qrModel(link.qrCodeUrl)
            status = "Waiting for you to approve on your phone"
            while (true) {
                delay(QR_POLL_MS)
                val failure = try {
                    if (account.pollStremioQrLogin(link.code)) return@launch nav.signedIn()
                    null
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    qrPollFailure(e)
                }
                // Not approved yet, or the network dropped: the code is still good, keep asking.
                if (failure == null || failure == QrPollFailure.KeepAsking) continue
                status = if (failure == QrPollFailure.CodeRejected) "This code is no longer valid. Choose New code." else "Something went wrong. Choose New code."
                code = null
                qr = null
                return@launch
            }
        }
    }

    private fun typeCredentials() {
        nav.openTextEntry(
            TextEntrySpec("Stremio email", "The email address of your Stremio account", kind = TextEntrySpec.Kind.Email) { email ->
                nav.openTextEntry(
                    TextEntrySpec("Stremio password", "For $email", kind = TextEntrySpec.Kind.Password) { password ->
                        signIn(email, password)
                    },
                )
            },
        )
    }

    private fun signIn(email: String, password: String) {
        if (busy) return
        busy = true
        status = "Signing in…"
        scope.launch {
            val ok = runCatching { account.signInStremioWithPassword(email, password) }.isSuccess
            busy = false
            if (ok) {
                pollJob?.cancel()
                nav.signedIn()
            } else {
                status = "Sign-in failed. Check the email and password, or use the code."
                nav.message("Sign-in failed")
            }
        }
    }

    override fun onRemoteKey(key: RemoteKey): Boolean = if (key == RemoteKey.Back) false else focus.handle(key)
}

/** Stremio sends the QR picture as a `data:` URI; anything else is an address. */
internal fun qrModel(raw: String): Any? = when {
    raw.isBlank() -> null
    raw.startsWith("data:") -> runCatching { Base64.decode(raw.substringAfter("base64,", ""), Base64.DEFAULT) }.getOrNull()?.takeIf { it.isNotEmpty() }
    else -> raw
}

@Composable
fun SignInScreen(state: SignInState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        VText("Velvet", 40, Modifier.padding(start = 80.px, top = 66.px), weight = 600, family = VelvetFonts.FrauncesWordmark, letterSpacingEm = -0.02f)
        Column(Modifier.padding(start = 80.px, top = 250.px).width(980.px)) {
            VText("Sign in with Stremio", 76, weight = 700, letterSpacingEm = -0.02f, maxLines = 1)
            VText(
                "Velvet uses your Stremio account for addons, library and Continue Watching.", 28,
                Modifier.padding(top = 18.px), color = VelvetColors.white(0.82f), lineHeight = 1.4f, maxLines = 2,
            )
            VText("1. Scan the code, or open ${state.linkHost} on your phone", 28, Modifier.padding(top = 44.px), weight = 600, maxLines = 1)
            Row(Modifier.padding(top = 14.px), verticalAlignment = Alignment.CenterVertically) {
                VText("2. Enter this code: ", 28, weight = 600, maxLines = 1)
                VText(state.code ?: "····", 44, weight = 700, letterSpacingEm = 0.12f, maxLines = 1, tabularNumbers = true)
            }
            VText(state.status, 24, Modifier.padding(top = 26.px), color = VelvetColors.Dim, maxLines = 2, lineHeight = 1.4f)
            Row(Modifier.padding(top = 44.px), horizontalArrangement = Arrangement.spacedBy(16.px)) {
                val email by state.focus.focusedState(ACTIONS, 0)
                val again by state.focus.focusedState(ACTIONS, 1)
                GlassButton(email, Modifier.zoneItem(state.focus, ACTIONS, 0, "Use email and password")) { ink ->
                    VText("Use email and password", 26, weight = 600, color = ink, maxLines = 1)
                }
                GlassButton(again, Modifier.zoneItem(state.focus, ACTIONS, 1, "New code")) { ink -> VText("New code", 26, weight = 600, color = ink, maxLines = 1) }
            }
        }
        // The code sits on white so a phone camera reads it.
        Box(
            Modifier.align(Alignment.CenterEnd).padding(end = 160.px).size(460.px).clip(RoundedCornerShape(34.px)).drawBehind { drawRect(Color.White) },
            contentAlignment = Alignment.Center,
        ) {
            val qr = state.qr
            if (qr != null) AsyncImage(model = qr, contentDescription = null, modifier = Modifier.size(400.px))
        }
    }
}

/** Why asking whether a sign-in code was approved failed, as far as the screen cares. */
enum class QrPollFailure { KeepAsking, CodeRejected, Unexpected }

/**
 * The account client reports every failure as one exception type, itself an
 * I/O exception, so the type alone says nothing. A dropped or slow network is
 * the "network_error" code, or a plain I/O failure: the sign-in code is still
 * good. Any other answer from the service means the code expired or was
 * refused. Anything else is a fault of ours and must not crash the screen.
 */
fun qrPollFailure(e: Exception): QrPollFailure = when {
    e is StremioAccountException -> if (e.errorCode == "network_error") QrPollFailure.KeepAsking else QrPollFailure.CodeRejected
    e is IOException -> QrPollFailure.KeepAsking
    else -> QrPollFailure.Unexpected
}
