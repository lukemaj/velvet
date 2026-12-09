package com.velvet.feature.account

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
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
import kotlinx.coroutines.launch

private const val RETRY = "retry"

/**
 * Shown while the last account is not fully off this TV yet: it could not be
 * logged out, or its Trakt could not be disconnected. Nobody is let in until
 * that is done. The app keeps trying by itself; OK tries at once. There is
 * nowhere to go back to.
 */
class FinishingSignOutState(private val retry: suspend () -> Unit, private val scope: CoroutineScope) : KeyTarget {
    var trying by mutableStateOf(false)
        private set

    val focus = ZoneFocus(listOf(Zone(RETRY, count = { 1 }, onAct = { tryNow() })), start = RETRY)

    private fun tryNow() {
        if (trying) return
        trying = true
        scope.launch {
            retry()
            trying = false
        }
    }

    override fun onRemoteKey(key: RemoteKey): Boolean {
        if (key != RemoteKey.Back) focus.handle(key)
        return true
    }
}

@Composable
fun FinishingSignOutScreen(state: FinishingSignOutState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        VText("Velvet", 40, Modifier.padding(start = 80.px, top = 66.px), weight = 600, family = VelvetFonts.FrauncesWordmark, letterSpacingEm = -0.02f)
        Column(Modifier.padding(start = 80.px, top = 250.px).width(1100.px)) {
            VText("Finishing sign-out…", 76, weight = 700, letterSpacingEm = -0.02f, maxLines = 1)
            VText(
                "The last account is not fully signed out of this TV yet, so nobody can sign in. " +
                    "Velvet keeps trying. Check the network connection, then try again.",
                28, Modifier.padding(top = 18.px), color = VelvetColors.white(0.82f), lineHeight = 1.4f, maxLines = 3,
            )
            VText(if (state.trying) "Trying…" else "", 24, Modifier.padding(top = 26.px), color = VelvetColors.Dim, maxLines = 1)
            Box(Modifier.padding(top = 30.px)) {
                val focused by state.focus.focusedState(RETRY, 0)
                GlassButton(focused, Modifier.zoneItem(state.focus, RETRY, 0, "Try again")) { ink -> VText("Try again", 26, weight = 600, color = ink, maxLines = 1) }
            }
        }
    }
}
