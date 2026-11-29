package app.oto.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The bar under the top bar that says a newer Oto is out. Shown on every launch until the update
 * is installed; the close button hides it until the next one.
 */
@Composable
internal fun DesktopUpdateBanner() {
    val state by DesktopUpdates.state.collectAsState()
    val dismissed by DesktopUpdates.dismissed.collectAsState()
    if (state == DesktopUpdateState.None || dismissed) return
    val busy = state is DesktopUpdateState.Downloading || state is DesktopUpdateState.Installing

    val (title, detail) = when (val now = state) {
        is DesktopUpdateState.Available -> "Oto ${now.release.version} is available" to
            if (DesktopUpdates.canInstall) {
                "You're on ${DesktopUpdates.currentVersion}. Updating keeps your settings and library."
            } else {
                "You're on ${DesktopUpdates.currentVersion}. Download it from the release page."
            }
        is DesktopUpdateState.Downloading -> "Downloading Oto ${now.release.version}…" to
            "${(now.fraction * 100).toInt()}% · Oto will close and update when it's done."
        is DesktopUpdateState.Installing -> "Installing Oto ${now.release.version}…" to
            "Oto is closing so the installer can update it. It reopens afterwards."
        is DesktopUpdateState.Failed -> "Couldn't update to Oto ${now.release.version}" to
            "${now.reason.replaceFirstChar { it.uppercase() }}. Try again, or get it from the release page."
        DesktopUpdateState.None -> return
    }

    Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp)) {
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF1C1C1E))
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        detail,
                        color = Color.White.copy(alpha = 0.6f),
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(12.dp))
                if (!busy) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (state is DesktopUpdateState.Failed) {
                            BannerButton("Release page", primary = false, onClick = DesktopUpdates::openReleasePage)
                        }
                        BannerButton(
                            text = when {
                                state is DesktopUpdateState.Failed -> "Try again"
                                DesktopUpdates.canInstall -> "Update"
                                else -> "Download"
                            },
                            primary = true,
                            onClick = DesktopUpdates::update,
                        )
                        Box(
                            Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable { DesktopUpdates.dismissed.value = true },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "Hide until next launch",
                                tint = Color.White.copy(alpha = 0.7f),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }
            val downloading = state as? DesktopUpdateState.Downloading
            if (downloading != null) {
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(
                    progress = { downloading.fraction },
                    modifier = Modifier.fillMaxWidth().height(3.dp).clip(RoundedCornerShape(2.dp)),
                    color = Color.White,
                    trackColor = Color.White.copy(alpha = 0.15f),
                )
            }
        }
    }
}

@Composable
private fun BannerButton(text: String, primary: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (primary) Color.White else Color.White.copy(alpha = 0.1f))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (primary) Color.Black else Color.White,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
        )
    }
}
