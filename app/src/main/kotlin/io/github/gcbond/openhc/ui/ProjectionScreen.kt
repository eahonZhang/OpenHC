package io.github.gcbond.openhc.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.core.hisight.HiSightInput
import io.github.gcbond.openhc.platform.media.VideoDecoder
import io.github.gcbond.openhc.projection.ProjectionSurface
import io.github.gcbond.openhc.settings.AppSettings

/**
 * 全屏投屏页：手机画面铺满屏幕（藏起状态栏和导航栏），触摸交给 [onInput]。
 * 返回键回首页、连接保持（由调用方处理），首页可以再点「回到投屏画面」。
 *
 * [onStartFloating]：右上角「悬浮投屏」入口（悬浮窗服务自己检查权限并引导授权），null 表示不提供入口。
 *
 * 左侧 Dock 栏是 HiCar 手机画面自带的（OpenHC 改不了手机界面），所以由这里在画面上盖一个收起按钮：
 * 点一下把视频最左边那截裁掉、剩下的画面拉伸铺满，左边缘留一个展开按钮点回来（选择记在设置里）。
 */
@Composable
internal fun ProjectionScreen(
    state: ConnectionUiState,
    decoder: VideoDecoder?,
    touchResets: Int,
    onInput: (HiSightInput) -> Unit,
    onStartFloating: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val settings = remember(context) { AppSettings(context) }
    var dockHidden by remember { mutableStateOf(settings.hideDock) }
    fun setDockHidden(hidden: Boolean) {
        dockHidden = hidden
        settings.hideDock = hidden
    }
    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        ProjectionSurface(
            decoder = decoder,
            videoWidth = state.videoWidth,
            videoHeight = state.videoHeight,
            onInput = onInput,
            modifier = Modifier.fillMaxSize(),
            fullScreen = io.github.gcbond.openhc.connection.DisplayArea.activeFullScreen,
            touchResetKey = touchResets,
            hideDock = dockHidden,
        )
        if (dockHidden) {
            // 收起后在左边缘留一个小把手，点一下还原。
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .width(26.dp)
                    .height(64.dp)
                    .background(Color(0x77000000), RoundedCornerShape(topEnd = 14.dp, bottomEnd = 14.dp))
                    .clickable(onClickLabel = stringResource(R.string.projection_dock_expand)) { setDockHidden(false) },
                contentAlignment = Alignment.Center,
            ) {
                Text("›", color = Color.White, style = MaterialTheme.typography.titleLarge)
            }
        } else {
            // 盖在 HiCar 左侧 Dock 栏左上角的小按钮：收起 Dock 并拉伸画面。
            Box(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = 4.dp, top = 12.dp)
                    .size(30.dp)
                    .background(Color(0x66000000), RoundedCornerShape(50))
                    .clickable(onClickLabel = stringResource(R.string.projection_dock_collapse)) { setDockHidden(true) },
                contentAlignment = Alignment.Center,
            ) {
                Text("‹", color = Color.White, style = MaterialTheme.typography.titleLarge)
            }
        }
        if (!state.firstFrame) {
            Text(stringResource(R.string.projection_waiting_frame), color = Color.White, modifier = Modifier.align(Alignment.Center))
        }
        state.decoderProblem?.let {
            Text(
                stringResource(R.string.projection_decoder_problem, it),
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(start = 76.dp, end = 112.dp, top = 12.dp)
                    .background(Color(0xAA000000))
                    .padding(8.dp),
            )
        }
        onStartFloating?.let { start ->
            Text(
                stringResource(R.string.floating_open),
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 12.dp, end = 12.dp)
                    .background(Color(0x88000000), RoundedCornerShape(50))
                    .clickable { start() }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
}

/**
 * 悬浮投屏中的占位页：画面在悬浮窗里（见 [io.github.gcbond.openhc.floating.FloatingProjectionService]），
 * 应用内不再显示第二份（同一个解码器的 Surface 谁后挂谁拿到，挂两份只会互相抢）。
 * 连接结束、悬浮窗关掉时由 [io.github.gcbond.openhc.MainActivity.AppRoot] 切回投屏页 / 首页。
 */
@Composable
internal fun FloatingProjectionScreen(onStop: () -> Unit) {
    Box(modifier = Modifier.fillMaxSize().background(Palette.Background), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.padding(horizontal = 32.dp),
        ) {
            Text(stringResource(R.string.floating_active_title), color = Palette.Text, style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(R.string.floating_active_hint),
                color = Palette.Text2,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Button(onClick = onStop) {
                Text(stringResource(R.string.floating_stop), color = Palette.OnAccent)
            }
        }
    }
}
