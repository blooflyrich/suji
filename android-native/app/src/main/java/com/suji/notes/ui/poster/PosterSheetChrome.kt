package com.suji.notes.ui.poster

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.MonetEngine
import com.suji.notes.ui.theme.PAPER_THEME_PRESETS

@Composable
internal fun PosterSheetHeader(
    bitmap: Bitmap?,
    customizeActive: Boolean,
    onToggleCustomize: () -> Unit,
    onClose: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    Row(
        modifier = Modifier.fillMaxWidth().height(50.dp).padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(sujiString(R.string.tr_poster_title), style = sujiTightTextStyle(fontFamily, 15.sp, 19.sp, colors.ink, FontWeight.Bold), maxLines = 1, softWrap = false)
        if (bitmap != null && !bitmap.isRecycled) {
            Text("${bitmap.width}×${bitmap.height}", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = colors.inkGhost, maxLines = 1, softWrap = false)
        }
        Spacer(Modifier.weight(1f))
        Row(
            modifier = Modifier
                .height(30.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (customizeActive) colors.accentMist else colors.paperWarm.copy(alpha = 0.7f))
                .border(0.75.dp, if (customizeActive) colors.accent.copy(alpha = 0.55f) else colors.paperDeep.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                .clickable(onClick = onToggleCustomize)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(Icons.Rounded.Tune, null, tint = if (customizeActive) colors.accent else colors.inkSoft, modifier = Modifier.size(13.dp))
            Text(
                text = sujiString(R.string.tr_poster_customize),
                style = sujiTightTextStyle(fontFamily, 11.5.sp, 14.sp, if (customizeActive) colors.accent else colors.inkSoft, if (customizeActive) FontWeight.SemiBold else FontWeight.Normal),
                maxLines = 1,
                softWrap = false
            )
        }
        Box(Modifier.size(30.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = onClose), Alignment.Center) {
            Icon(Icons.Rounded.Close, sujiString(R.string.tr_lightbox_close), tint = colors.inkFaint, modifier = Modifier.size(17.dp))
        }
    }
    Box(Modifier.fillMaxWidth().height(0.65.dp).background(colors.paperDeep.copy(alpha = 0.5f)))
}

/** 6 套东方纸色横向切换条（含实时莫奈双色珠），打开与切换时自动平滑将选中项滚入视野中心。 */
@Composable
internal fun PosterThemeStrip(
    selectedId: String,
    monetSeedHex: String,
    monetDark: Boolean,
    onSelect: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val listState = rememberLazyListState()

    LaunchedEffect(selectedId) {
        val idx = PAPER_THEME_PRESETS.indexOfFirst { it.id == selectedId }
        if (idx >= 0) listState.animateScrollToItem(index = idx, scrollOffset = -120)
    }

    Row(
        modifier = Modifier.fillMaxWidth().background(colors.paperWarm.copy(alpha = 0.48f)).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = sujiString(R.string.tr_poster_paper_theme),
            style = sujiTightTextStyle(fontFamily, 11.sp, 14.sp, colors.inkFaint),
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.padding(start = 14.dp, end = 8.dp)
        )
        LazyRow(
            state = listState,
            contentPadding = PaddingValues(end = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            itemsIndexed(PAPER_THEME_PRESETS, key = { _, p -> p.id }) { _, preset ->
                val selected = preset.id == selectedId
                val live = remember(preset.id, monetSeedHex, monetDark) {
                    PosterPaletteResolver.resolve(preset.id, monetSeedHex, monetDark)
                }
                Row(
                    modifier = Modifier
                        .height(28.dp)
                        .clip(RoundedCornerShape(50))
                        .background(if (selected) colors.accentMist else colors.paper)
                        .border(0.85.dp, if (selected) colors.accent else colors.paperDeep.copy(alpha = 0.7f), RoundedCornerShape(50))
                        .clickable { onSelect(preset.id) }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(Modifier.size(12.dp).clip(CircleShape).background(Color(live.paperArgb)).border(1.3.dp, Color(live.accentArgb), CircleShape))
                    Text(
                        text = preset.name,
                        style = sujiTightTextStyle(fontFamily, 11.5.sp, 14.sp, if (selected) colors.accent else colors.inkSoft, if (selected) FontWeight.SemiBold else FontWeight.Normal),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
    Box(Modifier.fillMaxWidth().height(0.65.dp).background(colors.paperDeep.copy(alpha = 0.42f)))
}

/** 选中「莫奈」纸色时滑出的轻盈调性条：一键切浅彩宣/暗墨韵、跟随系统色或点选 8 颗东方矿物色珠（仅影响当前海报）。 */
@Composable
internal fun PosterMonetQuickBar(
    activeSeedHex: String,
    isFollowingApp: Boolean,
    monetDark: Boolean,
    onToggleDark: (Boolean) -> Unit,
    onFollowApp: () -> Unit,
    onSelectPresetHex: (String) -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val pill = RoundedCornerShape(50)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.paperWarm.copy(alpha = 0.34f))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Row(
            modifier = Modifier.height(24.dp).clip(pill).background(colors.paper).border(0.7.dp, colors.paperDeep, pill),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf(false to sujiString(R.string.tr_poster_monet_day), true to sujiString(R.string.tr_poster_monet_night)).forEach { (dark, label) ->
                val sel = monetDark == dark
                Box(
                    modifier = Modifier.height(24.dp).clip(pill)
                        .background(if (sel) colors.accent else Color.Transparent)
                        .clickable { onToggleDark(dark) }.padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(label, style = sujiTightTextStyle(fontFamily, 10.5.sp, 13.sp, if (sel) colors.onAccent else colors.inkFaint, if (sel) FontWeight.SemiBold else FontWeight.Normal), maxLines = 1, softWrap = false)
                }
            }
        }
        Box(
            modifier = Modifier.height(24.dp).clip(pill)
                .background(if (isFollowingApp) colors.accentMist else colors.paper)
                .border(0.75.dp, if (isFollowingApp) colors.accent else colors.paperDeep, pill)
                .clickable(onClick = onFollowApp).padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(sujiString(R.string.tr_poster_monet_follow), style = sujiTightTextStyle(fontFamily, 10.5.sp, 13.sp, if (isFollowingApp) colors.accent else colors.inkFaint, if (isFollowingApp) FontWeight.SemiBold else FontWeight.Normal), maxLines = 1, softWrap = false)
        }
        for (preset in MonetEngine.DESIGNER_PRESETS) {
            val sel = !isFollowingApp && activeSeedHex.equals(preset.hex, ignoreCase = true)
            Box(
                modifier = Modifier.size(21.dp).clip(CircleShape)
                    .border(if (sel) 1.9.dp else 0.8.dp, if (sel) colors.ink else colors.paperDeep, CircleShape)
                    .padding(if (sel) 2.2.dp else 1.dp)
                    .clip(CircleShape)
                    .background(MonetEngine.hexToColor(preset.hex))
                    .clickable { onSelectPresetHex(preset.hex) }
            )
        }
    }
    Box(Modifier.fillMaxWidth().height(0.65.dp).background(colors.paperDeep.copy(alpha = 0.36f)))
}

@Composable
internal fun PosterPreviewViewport(bitmap: Bitmap?, rendering: Boolean, modifier: Modifier = Modifier) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    Box(
        modifier = modifier.background(colors.paperWarm.copy(alpha = if (colors.isDark) 0.55f else 0.72f)),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null && !bitmap.isRecycled) {
            val tiles = remember(bitmap) {
                if (bitmap.height <= 4096) {
                    listOf(bitmap to bitmap.asImageBitmap())
                } else {
                    val out = ArrayList<Pair<Bitmap, androidx.compose.ui.graphics.ImageBitmap>>()
                    var y = 0
                    while (y < bitmap.height) {
                        val h = (bitmap.height - y).coerceAtMost(2048)
                        val slice = Bitmap.createBitmap(bitmap, 0, y, bitmap.width, h)
                        out.add(slice to slice.asImageBitmap())
                        y += h
                    }
                    out
                }
            }
            DisposableEffect(bitmap) {
                onDispose {
                    if (tiles.size > 1) tiles.forEach { (b, _) -> if (b !== bitmap && !b.isRecycled) b.recycle() }
                }
            }
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(14.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .border(0.65.dp, colors.paperDeep.copy(alpha = 0.65f), RoundedCornerShape(10.dp))
                ) {
                    tiles.forEach { (tileBmp, img) ->
                        val tileAspect = (tileBmp.width.toFloat() / tileBmp.height.coerceAtLeast(1).toFloat()).coerceIn(0.04f, 8f)
                        Image(
                            bitmap = img,
                            contentDescription = sujiString(R.string.tr_poster_title),
                            contentScale = ContentScale.FillWidth,
                            modifier = Modifier.fillMaxWidth().aspectRatio(tileAspect)
                        )
                    }
                }
            }
        }
        if (rendering) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(colors.paper.copy(alpha = 0.90f))
                    .border(0.65.dp, colors.paperDeep, RoundedCornerShape(50))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(color = colors.accent, strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
                Text(sujiString(R.string.tr_poster_rendering), style = sujiTightTextStyle(fontFamily, 11.5.sp, 14.sp, colors.inkSoft))
            }
        }
    }
}

@Composable
internal fun PosterActionFooter(
    enabled: Boolean,
    saving: Boolean,
    sharing: Boolean,
    onSaveToGallery: () -> Unit,
    onShare: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    Box(Modifier.fillMaxWidth().height(0.65.dp).background(colors.paperDeep.copy(alpha = 0.55f)))
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .height(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (enabled) colors.accent else colors.accent.copy(alpha = 0.45f))
                .clickable(enabled = enabled && !saving, onClick = onSaveToGallery),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (saving) CircularProgressIndicator(color = colors.onAccent, strokeWidth = 2.dp, modifier = Modifier.size(15.dp))
            else Icon(Icons.Rounded.Download, null, tint = colors.onAccent, modifier = Modifier.size(16.dp))
            Text("  ${sujiString(R.string.tr_poster_save_to_gallery)}", style = sujiTightTextStyle(fontFamily, 13.sp, 16.sp, colors.onAccent, FontWeight.SemiBold), maxLines = 1, softWrap = false)
        }
        Row(
            modifier = Modifier
                .height(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(colors.paperWarm)
                .border(0.85.dp, colors.paperDeep, RoundedCornerShape(12.dp))
                .clickable(enabled = enabled && !sharing, onClick = onShare)
                .padding(horizontal = 18.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (sharing) CircularProgressIndicator(color = colors.accent, strokeWidth = 2.dp, modifier = Modifier.size(15.dp))
            else Icon(Icons.Rounded.Share, null, tint = colors.ink, modifier = Modifier.size(16.dp))
            Text("  ${sujiString(R.string.tr_poster_share)}", style = sujiTightTextStyle(fontFamily, 13.sp, 16.sp, colors.ink, FontWeight.Medium), maxLines = 1, softWrap = false)
        }
    }
}
