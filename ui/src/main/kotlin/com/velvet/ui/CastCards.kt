package com.velvet.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import com.velvet.feature.api.CastPerson

/** One credited person: photo (or initials when there is none), name, role and a guest-star mark. */
@Composable
fun CastCard(person: CastPerson, focused: Boolean, width: Int = 210, photoHeight: Int = 280, roleLines: Int = 2) {
    val p = focusProgress(focused)
    val corner = 18.px
    Column(Modifier.width(width.px)) {
        Box(
            Modifier.size(width.px, photoHeight.px)
                .focusHalo({ p.value }, corner, 4.px)
                .lift({ p.value }, 1.06f)
                .drawBehind { drawRoundRect(VelvetColors.Glass, cornerRadius = CornerRadius(corner.toPx())) },
            contentAlignment = Alignment.Center,
        ) {
            val photo = person.photo
            if (photo != null) {
                Art(photo, width, photoHeight, Modifier.fillMaxSize().clip(RoundedCornerShape(corner)), opaque = false)
            } else {
                VText(initials(person.name), 64 * width / 210, weight = 700, color = VelvetColors.white(0.7f), maxLines = 1)
            }
        }
        VText(person.name, 24, Modifier.padding(top = 16.px), weight = 700, maxLines = if (roleLines > 1) 2 else 1)
        person.character?.let { VText(it, 20, Modifier.padding(top = 4.px), color = VelvetColors.Dim, maxLines = roleLines) }
        if (person.guestStar) VText("Guest star", 18, Modifier.padding(top = 6.px), weight = 700, color = VelvetColors.Amber, letterSpacingEm = 0.03f, maxLines = 1)
    }
}

/** A cast name with no photo or role, when the metadata has only names. */
@Composable
fun CastNameCard(name: String, focused: Boolean, width: Int = 340) {
    val p = focusProgress(focused)
    val corner = 22.px
    Box(
        Modifier.size(width.px, 120.px)
            .focusHalo({ p.value }, corner, 4.px)
            .lift({ p.value }, 1.05f)
            .drawBehind { drawRoundRect(focusFill(VelvetColors.Glass, p.value), cornerRadius = CornerRadius(corner.toPx())) }
            .padding(horizontal = 26.px),
        contentAlignment = Alignment.CenterStart,
    ) {
        VText(name, 28f, weight = 700, color = { focusInk(p.value) }, maxLines = 2)
    }
}

fun initials(name: String): String =
    name.split(' ').filter { it.isNotBlank() }.let { parts -> listOfNotNull(parts.firstOrNull(), parts.drop(1).lastOrNull()) }
        .joinToString("") { it.take(1).uppercase() }
