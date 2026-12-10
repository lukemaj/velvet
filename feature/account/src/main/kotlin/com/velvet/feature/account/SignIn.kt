package com.velvet.feature.account

import android.util.Base64
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import coil3.compose.AsyncImage
import com.velvet.core.data.AccountRepository
import com.velvet.core.stremio.StremioAccountException
import com.velvet.ui.*
import kotlinx.coroutines.*
import java.io.IOException

private const val ACTIONS = "actions"
private const val QR_POLL_MS = 3_000L

class SignInState(
    private val account: AccountRepository,
    private val nav: AccountNavigator,
    private val scope: CoroutineScope,
) : KeyTarget {
    var code by mutableStateOf<String?>(null)
        private set
    var linkHost by mutableStateOf("link.stremio.com")
        private set
    var qr by mutableStateOf<Any?>(null)
        private set
    var status by mutableStateOf("Getting a code…")
        private set
    var busy by mutableStateOf(false)
        private set
    private var pollJob: Job? = null

    val focus = ZoneFocus(listOf(Zone(ACTIONS, count = { 2 }, onAct = { if (it == 0) typeCredentials() else startQr() })), start = ACTIONS)

    init { startQr() }

    private fun startQr() {
        pollJob?.cancel()
        code = null; qr = null; status = "Getting a code…"
        pollJob = scope.launch {
            val link = runCatching { account.startStremioQrLogin() }.getOrNull()
            if (link == null) { status = "Could not reach Stremio. Check the network, then choose New code."; return@launch }
            code = link.code; linkHost = linkHost(link.link); qr = qrModel(link.qrCodeUrl)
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
                if (failure == null || failure == QrPollFailure.KeepAsking) continue
                status = if (failure == QrPollFailure.CodeRejected) "This code is no longer valid. Choose New code." else "Something went wrong. Choose New code."
                code = null; qr = null
                return@launch
            }
        }
    }

    private fun typeCredentials() {
        nav.openTextEntry(
            TextEntrySpec("Stremio email", "The email address of your Stremio account", kind = TextEntrySpec.Kind.Email) { email ->
                nav.openTextEntry(TextEntrySpec("Stremio password", "For $email", kind = TextEntrySpec.Kind.Password) { password -> signIn(email, password) })
            },
        )
    }

    private fun signIn(email: String, password: String) {
        if (busy) return
        busy = true; status = "Signing in…"
        scope.launch {
            val ok = runCatching { account.signInStremioWithPassword(email, password) }.isSuccess
            busy = false
            if (ok) { pollJob?.cancel(); nav.signedIn() }
            else { status = "Sign-in failed. Check the email and password, or use the code."; nav.message("Sign-in failed") }
        }
    }

    override fun onRemoteKey(key: RemoteKey): Boolean = if (key == RemoteKey.Back) false else focus.handle(key)
}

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
            VText("Velvet uses your Stremio account for addons, library and Continue Watching.", 28, Modifier.padding(top = 18.px), color = VelvetColors.white(0.82f), lineHeight = 1.4f, maxLines = 2)
            VText("1. Scan the code, or open ${state.linkHost} on your phone", 28, Modifier.padding(top = 44.px), weight = 600, maxLines = 1)
            Row(Modifier.padding(top = 14.px), verticalAlignment = Alignment.CenterVertically) {
                VText("2. Enter this code: ", 28, weight = 600, maxLines = 1)
                VText(state.code ?: "····", 44, weight = 700, letterSpacingEm = 0.12f, maxLines = 1, tabularNumbers = true)
            }
            VText(state.status, 24, Modifier.padding(top = 26.px), color = VelvetColors.Dim, maxLines = 2, lineHeight = 1.4f)
            Row(Modifier.padding(top = 44.px), horizontalArrangement = Arrangement.spacedBy(16.px)) {
                val email by state.focus.focusedState(ACTIONS, 0)
                val again by state.focus.focusedState(ACTIONS, 1)
                GlassButton(email, Modifier.zoneItem(state.focus, ACTIONS, 0, "Use email and password")) { ink -> VText("Use email and password", 26, weight = 600, color = ink, maxLines = 1) }
                GlassButton(again, Modifier.zoneItem(state.focus, ACTIONS, 1, "New code")) { ink -> VText("New code", 26, weight = 600, color = ink, maxLines = 1) }
            }
        }
        Box(
            Modifier.align(Alignment.CenterEnd).padding(end = 160.px).size(460.px).clip(RoundedCornerShape(34.px)).drawBehind { drawRect(Color.White) },
            contentAlignment = Alignment.Center,
        ) {
            state.qr?.let { AsyncImage(model = it, contentDescription = null, modifier = Modifier.size(400.px)) }
        }
    }
}

enum class QrPollFailure { KeepAsking, CodeRejected, Unexpected }

fun qrPollFailure(e: Exception): QrPollFailure = when {
    e is StremioAccountException -> if (e.errorCode == "network_error") QrPollFailure.KeepAsking else QrPollFailure.CodeRejected
    e is IOException -> QrPollFailure.KeepAsking
    else -> QrPollFailure.Unexpected
}
