package dev.waveflow.android

import android.animation.ValueAnimator
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.rememberLottieComposition

/** 仅在没有可播放条目时展示。网络恢复由应用监听，用户也可直接打开本机视频。 */
@Composable
internal fun OfflineLibrary(disconnected: Boolean, opening: Boolean, openLocal: () -> Unit, retry: () -> Unit) {
    val context = LocalContext.current
    val scene by rememberLottieComposition(LottieCompositionSpec.RawRes(R.raw.offline_signal))
    BoxWithConstraints(Modifier.fillMaxSize().testTag("offline-library"), contentAlignment = Alignment.Center) {
        val wide = maxWidth >= 540.dp && maxHeight < 400.dp
        val artWidth = if (wide) {
            minOf(320.dp, maxWidth * 0.42f, maxHeight * 1.28f)
        } else {
            minOf(318.dp, maxWidth * 0.85f, maxHeight * 0.68f)
        }
        val illustration = @Composable {
            LottieAnimation(
                composition = scene, modifier = Modifier.size(artWidth, artWidth * (416f / 600f)),
                isPlaying = ValueAnimator.areAnimatorsEnabled(), iterations = 3,
            )
        }
        val actions = @Composable {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(horizontal = 16.dp)) {
                val title = if (disconnected) { R.string.offline_title } else { R.string.home_unavailable }
                Text(stringResource(title), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 23.sp,
                    textAlign = TextAlign.Center, modifier = Modifier.padding(top = 12.dp, bottom = 20.dp))
                Button(onClick = if (disconnected) { openLocal } else { retry },
                    enabled = !opening, modifier = Modifier.height(50.dp).testTag("library-primary")) {
                    if (disconnected) {
                        Icon(painterResource(R.drawable.ic_play), null, Modifier.size(18.dp))
                    }
                    Text(stringResource(if (disconnected) { R.string.open_local } else { R.string.retry }),
                        Modifier.padding(horizontal = 8.dp), fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                }
                TextButton(onClick = {
                    if (!disconnected) {
                        openLocal()
                        return@TextButton
                    }
                    try {
                        context.startActivity(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))
                    } catch (_: ActivityNotFoundException) {
                        context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                    }
                }, enabled = !opening, modifier = Modifier.padding(top = 4.dp)) {
                    Text(stringResource(if (disconnected) { R.string.network_settings } else { R.string.open_local }), color = Muted)
                }
            }
        }
        if (wide) {
            Row(Modifier.verticalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                illustration()
                actions()
            }
        } else {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 26.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                illustration()
                actions()
            }
        }
    }
}
