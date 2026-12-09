package com.velvet.feature.account

import com.velvet.ui.KeyTarget
import com.velvet.ui.Tab

/** A request for one line of typed text: an address, an email, a password. */
class TextEntrySpec(
    val title: String,
    val hint: String,
    val initial: String = "",
    val kind: Kind = Kind.Text,
    /** Called with the trimmed text when the viewer confirms. */
    val onDone: (String) -> Unit,
) {
    enum class Kind { Text, Email, Password, Url }
}

/** Where the account screens send the viewer. */
interface AccountNavigator {
    /** Removes that screen from the stack, wherever it sits by now. */
    fun close(screen: KeyTarget)
    fun openTab(tab: Tab)
    fun openTextEntry(spec: TextEntrySpec)
    fun openTraktConnect()
    fun openAddons()
    fun openAbout()
    fun openTraktLists()
    fun openTrackSettings()

    /** Something about the account changed (Trakt connected): pull its data again. */
    fun accountChanged()

    /** Signed in: leave the sign-in screen for Home and load the account. */
    fun signedIn()

    /**
     * Signs the account out of this TV and returns to sign-in once nothing of it
     * is left here. The app does all of it, in an order that survives being
     * interrupted; a screen only asks.
     */
    fun signOut()

    /** The streaming server address changed. */
    fun serverChanged()
    fun message(text: String)
}

/** Splits `https://host/path?code=ABCD` so the screen can show host and code apart. */
fun linkHost(link: String): String = link.substringAfter("://").substringBefore('/').substringBefore('?')
