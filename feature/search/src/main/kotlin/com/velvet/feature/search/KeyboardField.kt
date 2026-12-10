package com.velvet.feature.search

import android.content.Context
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView

/**
 * The query field the TV's own keyboard types into, like the search bar of a Leanback app. It draws
 * nothing: [SearchScreen] draws the query in Velvet's look. Focus stays with [SearchState.focus];
 * this view only holds the keyboard's input connection while the keyboard is open.
 */
private class QueryEditText(context: Context) : EditText(context) {
    var onCompletion: (String) -> Unit = {}
    override fun onCommitCompletion(text: CompletionInfo?) {
        text?.text?.toString()?.let(onCompletion)
    }
}

@Composable
internal fun KeyboardField(state: SearchState, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val imm = remember { context.getSystemService(InputMethodManager::class.java) }
    val syncing = remember { booleanArrayOf(false) }
    val field = remember {
        QueryEditText(context).apply {
            alpha = 0f
            isSingleLine = true
            isFocusable = true
            isFocusableInTouchMode = true
            importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_COMPLETE
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) { if (!syncing[0]) state.typed(s?.toString().orEmpty()) }
            })
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_DONE) { state.keyboardSearch(); true } else false
            }
            onCompletion = { picked -> state.typed(picked) }
        }
    }
    val showCompletions: (List<String>) -> Unit = { titles ->
        if (field.hasFocus()) imm.displayCompletions(field, titles.mapIndexed { i, t -> CompletionInfo(i.toLong(), i, t) }.toTypedArray())
    }
    DisposableEffect(state) {
        // A reopened keyboard starts with an empty strip: offer the current titles again.
        state.openKeyboard = { field.requestFocus(); field.post { imm.showSoftInput(field, 0); showCompletions(state.suggestions) } }
        state.closeKeyboard = { imm.hideSoftInputFromWindow(field.windowToken, 0) }
        onDispose { state.openKeyboard = null; state.closeKeyboard = null; imm.hideSoftInputFromWindow(field.windowToken, 0) }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.query }.collect { q ->
            if (field.text.toString() != q) {
                syncing[0] = true
                field.setText(q); field.setSelection(q.length)
                syncing[0] = false
            }
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.suggestions }.collect(showCompletions)
    }
    AndroidView(factory = { field }, modifier = modifier)
}
