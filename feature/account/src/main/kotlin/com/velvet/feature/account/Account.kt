package com.velvet.feature.account

import com.velvet.ui.KeyTarget
import com.velvet.ui.Tab

class TextEntrySpec(
    val title: String,
    val hint: String,
    val initial: String = "",
    val kind: Kind = Kind.Text,
    val onDone: (String) -> Unit,
) {
    enum class Kind { Text, Email, Password, Url }
}

interface AccountNavigator {
    fun close(screen: KeyTarget)
    fun openTab(tab: Tab)
    fun openTextEntry(spec: TextEntrySpec)
    fun openTraktConnect()
    fun openAddons()
    fun openAbout()
    fun openTraktLists()
    fun openTrackSettings()
    fun openLibraryCatalogs()
    fun accountChanged()
    fun signedIn()
    fun signOut()
    fun serverChanged()
    fun message(text: String)
}

fun linkHost(link: String): String = link.substringAfter("://").substringBefore('/').substringBefore('?')
