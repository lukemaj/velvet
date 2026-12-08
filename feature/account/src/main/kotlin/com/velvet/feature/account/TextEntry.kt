package com.velvet.feature.account

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import com.velvet.ui.KeyTarget
import com.velvet.ui.RemoteKey
import com.velvet.ui.VText
import com.velvet.ui.VelvetColors
import com.velvet.ui.VelvetFonts
import com.velvet.ui.px
import com.velvet.ui.pxSp

/**
 * One line of typed text, entered with the TV's own keyboard. This is the one
 * screen where the system takes the remote: its keyboard brings voice typing
 * and phone pairing that a home-made one would not.
 */
class TextEntryState(val spec: TextEntrySpec, private val nav: AccountNavigator) : KeyTarget {
    var value by mutableStateOf(TextFieldValue(spec.initial, TextRange(spec.initial.length)))

    fun submit() {
        // A password or secret is taken exactly as typed: a space in it is part of it.
        val text = if (spec.kind == TextEntrySpec.Kind.Password) value.text else value.text.trim()
        if (text.isEmpty()) return
        nav.close(this)
        spec.onDone(text)
    }

    // Back leaves; every other key belongs to the text field and the keyboard.
    override fun onRemoteKey(key: RemoteKey): Boolean = false
}

@Composable
fun TextEntryScreen(state: TextEntryState, modifier: Modifier = Modifier) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val spec = state.spec
    Box(modifier.fillMaxSize().drawBehind { drawRect(Color.Black) }) {
        Column(Modifier.padding(start = 80.px, end = 80.px, top = 132.px)) {
            VText(spec.title, 36, weight = 700, maxLines = 1)
            VText(spec.hint, 26, Modifier.padding(top = 10.px), color = VelvetColors.Dim, maxLines = 2, lineHeight = 1.4f)
            BasicTextField(
                value = state.value,
                onValueChange = { state.value = it },
                modifier = Modifier.padding(top = 44.px).fillMaxWidth().focusRequester(focus),
                singleLine = true,
                textStyle = TextStyle(color = Color.White, fontSize = 56.pxSp, fontWeight = FontWeight.W700, fontFamily = VelvetFonts.Inter),
                cursorBrush = SolidColor(Color.White),
                visualTransformation = if (spec.kind == TextEntrySpec.Kind.Password) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = when (spec.kind) {
                        TextEntrySpec.Kind.Email -> KeyboardType.Email
                        TextEntrySpec.Kind.Password -> KeyboardType.Password
                        TextEntrySpec.Kind.Url -> KeyboardType.Uri
                        TextEntrySpec.Kind.Text -> KeyboardType.Ascii
                    },
                    imeAction = ImeAction.Done,
                ),
                keyboardActions = KeyboardActions(onDone = { state.submit() }),
            )
            Box(Modifier.padding(top = 14.px).fillMaxWidth().height(3.px).drawBehind { drawRect(VelvetColors.white(0.5f)) })
            VText("Press Done on the keyboard to confirm, Back to cancel", 24, Modifier.padding(top = 22.px), color = VelvetColors.Dim, maxLines = 1)
        }
    }
}
