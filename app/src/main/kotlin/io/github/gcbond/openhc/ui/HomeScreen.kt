package io.github.gcbond.openhc.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.gcbond.openhc.BuildConfig
import io.github.gcbond.openhc.IdentityLoader
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.settings.AutoConnectMode
import io.github.gcbond.openhc.settings.WirelessPreferences
import io.github.gcbond.openhc.wireless.AutoHold
import io.github.gcbond.openhc.wireless.PhoneLabel
import io.github.gcbond.openhc.wireless.WirelessPhase
import io.github.gcbond.openhc.wireless.WirelessUiState

/** 内容宽到这个值，二维码和说明左右排。 */
private val WIDE_CARD_MIN = 640.dp

/**
 * 首页：顶栏左边应用名、正中深浅色切换、右边「设置」；下面一张「连接手机」卡片，页脚是当前模式和版本。
 * 缺身份参数、或车机 WiFi 要车主自己打开时，卡片上面一条提示。
 *
 * 卡片空闲时写扫码连接（「开始连接」）；等扫码时是二维码和连接码；无线进行中显示无线状态。
 * 窄屏整页滚动。
 */
@Composable
internal fun HomeScreen(
    wireless: WirelessUiState,
    identity: IdentityLoader.Result,
    wirelessActions: WirelessActions,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val prefs = remember(context) { WirelessPreferences(context) }
    val identityLoaded = identity is IdentityLoader.Result.Loaded
    // 快捷切换改了无线方式要马上反映到界面上，所以用可观察状态兜一份（prefs 本身不是可观察的）；
    // 「车机自带热点」只能在设置页改，回到首页会重新组合，直接读就行。
    var wifiDirect by remember { mutableStateOf(prefs.wifiDirect) }
    val carHotspot = prefs.carHotspot
    val onModeSwitch: (Boolean) -> Unit = { wantDirect ->
        prefs.wifiDirect = wantDirect
        wifiDirect = wantDirect
    }
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Palette.Background)
            .systemBarsPadding(),
    ) {
        val compact = maxHeight < Dimens.CompactHeight
        val side = if (maxWidth >= Dimens.WIDE_PAGE_MIN) Dimens.PageSide else Dimens.PageSideNarrow
        val wide = maxWidth - side * 2 >= WIDE_CARD_MIN
        // 够高才让卡片撑满一屏（二维码按剩下的空间取大小）；竖屏小屏整页滚动。
        val fill = wide || maxHeight >= maxWidth
        val gap = if (compact) 12.dp else 20.dp
        CompositionLocalProvider(LocalCompact provides compact) {
            Column(
                Modifier
                    .fillMaxSize()
                    .then(if (fill) Modifier else Modifier.verticalScroll(rememberScrollState()))
                    .padding(horizontal = side),
            ) {
                HomeTopBar(onOpenSettings, Modifier.padding(top = if (compact) 10.dp else 18.dp))
                IdentityHomeNotice(identity, Modifier.padding(top = gap))
                WifiRestoreCard(Modifier.padding(top = gap))
                HomeBanners(wireless, wirelessActions, Modifier.padding(top = gap))
                ConnectCard(
                    wireless,
                    identityLoaded,
                    wirelessActions,
                    wifiDirect = wifiDirect,
                    carHotspot = carHotspot,
                    onModeSwitch = onModeSwitch,
                    lastPhone = prefs.lastPhone,
                    quickConnect = prefs.quickConnect,
                    fillHeight = fill,
                    wide = wide,
                    modifier = (if (fill) Modifier.weight(1f) else Modifier)
                        .fillMaxWidth()
                        .padding(top = gap, bottom = if (compact) 8.dp else 12.dp),
                )
                HomeFooter(prefs)
            }
        }
    }
}

/** 顶栏：左边「设置」（靠近驾驶位，和设置页的「返回」同一位置），正中深浅色切换，右边应用标记和名称。 */
@Composable
private fun HomeTopBar(onOpenSettings: () -> Unit, modifier: Modifier = Modifier) {
    TopBar(
        start = { TopBarButton(stringResource(R.string.action_settings), onOpenSettings, glyph = Glyphs.Gear) },
        end = {
            AppMark()
            PageTitle(stringResource(R.string.app_name))
        },
        modifier = modifier,
    )
}

/**
 * 首页的卡片：无线在进行就显示无线的状态（等扫码时是二维码），空闲就是扫码连接和「开始连接」。
 * 除了等扫码，都是居中排：大图标、状态、一两句说明、按钮；内容少时在卡片里上下居中，多了能滚动。
 */
@Composable
private fun ConnectCard(
    wireless: WirelessUiState,
    identityLoaded: Boolean,
    wirelessActions: WirelessActions,
    wifiDirect: Boolean,
    carHotspot: Boolean,
    onModeSwitch: (Boolean) -> Unit,
    lastPhone: String?,
    quickConnect: Boolean,
    fillHeight: Boolean,
    wide: Boolean,
    modifier: Modifier,
) {
    CardBox(modifier) {
        when {
            wireless.phase != WirelessPhase.IDLE -> {
                val qr = wireless.qrCode.takeIf { wireless.phase == WirelessPhase.WAITING_FOR_SCAN }
                if (qr != null) {
                    WirelessScanContent(wireless, qr, wirelessActions, fillHeight, wide)
                } else {
                    Hero(
                        fillHeight,
                        top = { StatusHead(Glyphs.Wifi, wirelessPhaseTitle(wireless), Palette.Text) },
                        body = { WirelessStatusBody(wireless) },
                        buttons = { WirelessActiveButtons(wireless, wirelessActions) },
                    )
                }
            }
            else -> Hero(
                fillHeight,
                top = {
                    Ways(
                        wifiDirect = wifiDirect,
                        // 「车机自带热点」是车主自己配的，别让一键切换把它顶掉。
                        showScanSwitch = !carHotspot,
                        onSwitchScan = { onModeSwitch(!wifiDirect) },
                    )
                },
                body = { IdleLines(wireless, wifiDirect, carHotspot, lastPhone, quickConnect) },
                buttons = { WirelessIdleButtons(wireless, identityLoaded, wirelessActions, quickConnect) },
                buttonsFirst = true,
            )
        }
    }
}

/**
 * 居中的一屏：[top]（大图标和状态，或扫码连接卡片），[body]（说明），[buttons]。[buttonsFirst] 时按钮紧跟在 [top] 下面、
 * 说明放最后（空闲时「开始连接」要显眼）。[fillHeight] 时在卡片里上下居中，内容多了能滚动。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.Hero(
    fillHeight: Boolean,
    top: @Composable ColumnScope.() -> Unit,
    body: @Composable ColumnScope.() -> Unit,
    buttons: @Composable () -> Unit,
    buttonsFirst: Boolean = false,
) {
    val compact = LocalCompact.current
    val gap = if (compact) 14.dp else 24.dp
    val buttonRow: @Composable () -> Unit = {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) { buttons() }
    }
    val content: @Composable ColumnScope.() -> Unit = {
        top()
        Spacer(Modifier.height(gap))
        CompositionLocalProvider(LocalCenteredText provides true) {
            if (buttonsFirst) {
                buttonRow()
                Spacer(Modifier.height(gap / 2))
                body()
            } else {
                body()
                Spacer(Modifier.height(gap))
                buttonRow()
            }
        }
    }
    if (fillHeight) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .heightIn(min = maxHeight),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                content = content,
            )
        }
    } else {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

/** 进行中的状态：大图标，下面状态（「等待扫码」「正在连接」「投屏中」……）。 */
@Composable
private fun StatusHead(glyph: ImageVector, title: String, titleColor: Color) {
    val compact = LocalCompact.current
    IconTile(glyph, large = true)
    Text(
        title,
        style = UiType.cardTitle(compact),
        color = titleColor,
        textAlign = TextAlign.Center,
        modifier = Modifier.padding(top = if (compact) 10.dp else 16.dp),
    )
}

/**
 * 空闲：扫码连接卡片。卡片右上角有个切换图标，点一下在「车机开热点」和「5 GHz 直连」之间换，只换标题；
 * 卡片里的说明两种模式共用一条，切换后卡片高度不会变，模式相关的提示放在卡片下方。
 */
@Composable
private fun Ways(
    wifiDirect: Boolean,
    showScanSwitch: Boolean,
    onSwitchScan: () -> Unit,
) {
    WayTile(
        glyph = Glyphs.Wifi,
        title = stringResource(if (wifiDirect) R.string.home_scan_title_direct else R.string.home_scan_title_hotspot),
        text = stringResource(R.string.home_scan_text),
        modifier = Modifier.widthIn(max = WAY_TILE_MAX).fillMaxWidth(),
        switch = if (showScanSwitch) {
            {
                ScanModeSwitch(
                    direct = wifiDirect,
                    onSwitch = onSwitchScan,
                )
            }
        } else {
            null
        },
    )
}

/** 空闲时扫码卡片最宽多少；下面按钮照这个宽度排，跟卡片对齐。 */
internal val WAY_TILE_MAX = 380.dp
internal val WAY_TILE_GAP = 20.dp

/**
 * 一种连法：上面大图标，下面名称和一句话，居中。[switch] 不为空时摆在卡片右上角
 * （扫码那张卡片用它切换热点 / 直连），点它不会触发卡片本身的其他行为。
 */
@Composable
private fun WayTile(
    glyph: ImageVector,
    title: String,
    text: String,
    modifier: Modifier,
    switch: (@Composable () -> Unit)? = null,
) {
    val compact = LocalCompact.current
    Box(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(Palette.SegmentBackground),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = if (compact) 16.dp else 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            IconTile(glyph, large = true)
            Text(
                title,
                style = UiType.cardTitle(compact).copy(fontSize = UiType.rowTitle(compact).fontSize * 1.15f),
                color = Palette.Text,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = if (compact) 10.dp else 14.dp),
            )
            Text(
                text,
                style = UiType.rowSummary(compact),
                color = Palette.Muted,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        if (switch != null) {
            Box(Modifier.align(Alignment.TopEnd).padding(if (compact) 8.dp else 10.dp)) { switch() }
        }
    }
}

/** 扫码卡片右上角的切换：一个圈起来的互换图标，点了在热点 / 直连之间换。 */
@Composable
private fun ScanModeSwitch(direct: Boolean, onSwitch: () -> Unit) {
    val compact = LocalCompact.current
    val label = stringResource(if (direct) R.string.home_scan_switch_to_hotspot else R.string.home_scan_switch_to_direct)
    Box(
        Modifier
            .size(if (compact) 40.dp else 44.dp)
            .clip(CircleShape)
            .background(Palette.Tint)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onSwitch)
            .semantics { contentDescription = label }
            .padding(if (compact) 9.dp else 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Glyphs.Swap, contentDescription = null, tint = Palette.Accent, modifier = Modifier.fillMaxSize())
    }
}

/**
 * 空闲时的小字：车机蓝牙和无线方式，自动连接的情况（只是说明的那些）。要处理的事在上方提示条里。
 * 扫码卡片有切换（热点 / 直连）时，在这里补一句这个模式适合谁：热点模式下用琥珀色提醒鸿蒙 2.0 的手机只能用直连。
 */
@Composable
private fun IdleLines(
    wireless: WirelessUiState,
    wifiDirect: Boolean,
    carHotspot: Boolean,
    lastPhone: String?,
    quickConnect: Boolean,
) {
    Line(stringResource(R.string.wireless_tagline) + " " + wirelessNetworkText(wireless, wifiDirect), Palette.Muted)
    // 「快速回连」只在设置里开了才显示，说明也只在这时写：拨的是哪台，连成功过一次以后才写得出名字。
    if (quickConnect) {
        val context = LocalContext.current
        Line(
            if (lastPhone != null) {
                stringResource(R.string.home_quick_connect_note, PhoneLabel.of(context, lastPhone))
            } else {
                stringResource(R.string.home_quick_connect_none)
            },
            Palette.Muted,
        )
    }
    if (!carHotspot) {
        Line(
            stringResource(if (wifiDirect) R.string.home_scan_direct_note else R.string.home_scan_hotspot_note),
            if (wifiDirect) Palette.Muted else Palette.Warn,
        )
    }
    WirelessIdleLines(wireless)
}

/**
 * 空闲时要车主注意的事，放在卡片上方的琥珀色提示条里：上次连接为什么结束、为什么开始不了、自动连接缺什么
 * （缺的能直接去处理时带一个按钮）。连接进行中这些写在卡片里。
 */
@Composable
private fun HomeBanners(
    wireless: WirelessUiState,
    actions: WirelessActions,
    modifier: Modifier,
) {
    if (wireless.phase != WirelessPhase.IDLE) return
    val wirelessNotice = wireless.notice?.let { wirelessNoticeText(it) }
    // 缺身份参数由上面的身份提示卡片说，不重复。
    val hold = wireless.autoHold?.takeIf { it.needsAction() && it != AutoHold.IDENTITY_MISSING }
    val holdText = hold?.let { wirelessAutoHoldText(it) }
    if (wirelessNotice == null && holdText == null) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        wirelessNotice?.let { WarnBanner(it) }
        if (hold != null && holdText != null) {
            val (label, onAction) = when (hold) {
                AutoHold.OVERLAY_MISSING, AutoHold.UI_NOT_SHOWN, AutoHold.BLUETOOTH_ADDRESS_MISSING ->
                    stringResource(R.string.home_banner_open_settings) to actions.onOpenSettings
                AutoHold.BLUETOOTH_OFF -> stringResource(R.string.wireless_action_enable_bt) to actions.onEnableBluetooth
                AutoHold.PERMISSIONS_MISSING -> stringResource(R.string.wireless_action_grant) to actions.onStart
                else -> null to null
            }
            WarnBanner(holdText, action = label, onAction = onAction)
        }
    }
}

/** 页脚：左边当前模式，右边版本。 */
@Composable
private fun HomeFooter(prefs: WirelessPreferences, modifier: Modifier = Modifier) {
    val style = UiType.footer(LocalCompact.current)
    Row(
        modifier
            .fillMaxWidth()
            .padding(bottom = if (LocalCompact.current) 8.dp else 14.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        Text(stringResource(R.string.home_mode, modeSummary(prefs)), style = style, color = Palette.Muted, modifier = Modifier.weight(1f))
        Text(stringResource(R.string.home_version, BuildConfig.VERSION_NAME), style = style, color = Palette.Muted)
    }
}

/** 当前模式一句话：「无线」，后面接自动连接手机的模式。首页页脚和设置页底部共用。 */
@Composable
internal fun modeSummary(prefs: WirelessPreferences): String {
    val parts = mutableListOf(stringResource(R.string.home_mode_wireless))
    when (prefs.autoConnectMode) {
        AutoConnectMode.CLIENT -> parts += stringResource(R.string.home_mode_auto_client)
        AutoConnectMode.BEACON -> parts += stringResource(R.string.home_mode_auto_beacon)
        AutoConnectMode.AUTO -> parts += stringResource(R.string.home_mode_auto_auto)
        AutoConnectMode.OFF -> Unit
    }
    return parts.joinToString(" · ")
}
