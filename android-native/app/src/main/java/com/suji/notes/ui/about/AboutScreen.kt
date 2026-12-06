package com.suji.notes.ui.about

import androidx.compose.foundation.MarqueeAnimationMode
import androidx.compose.foundation.MarqueeSpacing
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suji.notes.BuildConfig
import com.suji.notes.R
import com.suji.notes.core.sujiString
import com.suji.notes.ui.design.PaperBackgroundLayer
import com.suji.notes.ui.design.SujiIconSlot
import com.suji.notes.ui.design.SujiPill
import com.suji.notes.ui.design.SujiTopBar
import com.suji.notes.ui.home.sujiTightTextStyle
import com.suji.notes.ui.settings.AppUpdateCheckCard
import com.suji.notes.ui.settings.SettingsSystemHelper
import com.suji.notes.ui.theme.LocalSujiColors
import com.suji.notes.ui.theme.LocalSujiFontFamily
import com.suji.notes.ui.theme.SujiLogo
import com.suji.notes.ui.theme.SujiTokens
import kotlinx.coroutines.delay

private val ABOUT_FEATURE_PILLS = listOf(
    "纯本地无云", "宣纸肌理", "东方印签", "双列瀑布流", "局域网加密同步", "原位长图与批注"
)

private val ABOUT_STACK_PILLS = listOf(
    "Jetpack Compose", "Kotlin", "Rust suji-core", "ChaCha20", "Coil 3", "Haze", "JLaTeXMath"
)

private val ABOUT_TIPS = listOf(
    "在瀑布流顶部深拉越界，或长按左上角「素记」图标，可快速开启指纹 / PIN 私密暗匣。",
    "在正文写下 #复盘 或 #交易/早盘，系统会自动归类为东方矿物色印签并跨端同步。",
    "点击笔记内任意图片可拖动右下角手柄等比例缩放，再点进入高清缩放灯箱。",
    "在设置中可自由切换 6 套东方纸色（含壁纸莫奈取色）与 3 档宣纸肌理质感，并联动悬浮球。",
    "编辑正文键入 / 可唤起高频斜杠快捷命令，并按个人使用频次自动置顶。"
)

/**
 * 素记 v4 正式关于页（东方牌记品牌卡 + 应用内检查更新 + QQ 群 1093040272 一键复制 + 开源仓库链接 + 极简技术栈与上游致谢 + 底部小技巧）。
 */
@Composable
fun AboutScreen(
    onToast: (String) -> Unit,
    onBack: () -> Unit
) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    var tipIndex by remember { mutableIntStateOf(0) }

    Box(modifier = Modifier.fillMaxSize()) {
        PaperBackgroundLayer()
        Column(modifier = Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            SujiTopBar(
                left = {
                    SujiIconSlot(Icons.AutoMirrored.Rounded.ArrowBack, sujiString(R.string.tr_common_back), onClick = onBack)
                    Text(
                        text = sujiString(R.string.tr_about_title),
                        style = sujiTightTextStyle(fontFamily, 15.sp, 20.sp, colors.ink, FontWeight.SemiBold),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                right = {
                    SujiIconSlot(Icons.Rounded.Close, sujiString(R.string.tr_about_close_title), onClick = onBack)
                }
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = SujiTokens.PageHorizontalPadding, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AboutBrandCard()
                AppUpdateCheckCard(onToast = onToast)
                AboutCommunityAndLinksCard(onToast = onToast)
                AboutTechAndContributorsCard(onToast = onToast)
                Text(
                    text = "Copyright © 2026 Suji (素记) · MIT License",
                    fontSize = 10.5.sp,
                    color = colors.inkGhost,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                )
                Spacer(Modifier.height(4.dp))
            }

            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            AboutBottomTipsBar(tipIndex = tipIndex, onNextTip = { tipIndex = (tipIndex + 1) % ABOUT_TIPS.size })
        }
    }
}

@Composable
private fun AboutBottomTipsBar(tipIndex: Int, onNextTip: () -> Unit) {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.paperWarm.copy(alpha = 0.45f))
            .clickable(onClick = onNextTip)
            .padding(horizontal = SujiTokens.PageHorizontalPadding, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = sujiString(R.string.tr_about_tip_prefix),
            style = sujiTightTextStyle(fontFamily, 10.5.sp, 14.sp, colors.accent, FontWeight.Medium),
            maxLines = 1,
            softWrap = false
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
                .drawWithCache {
                    val edgePx = 10.dp.toPx()
                    val maskBrush = if (size.width > edgePx * 2.5f) {
                        val f = (edgePx / size.width).coerceIn(0.01f, 0.15f)
                        Brush.horizontalGradient(0f to Color.Transparent, f to Color.Black, (1f - f) to Color.Black, 1f to Color.Transparent)
                    } else null
                    onDrawWithContent {
                        drawContent()
                        if (maskBrush != null) drawRect(brush = maskBrush, blendMode = BlendMode.DstIn)
                    }
                },
            contentAlignment = Alignment.CenterStart
        ) {
            key(tipIndex) {
                Text(
                    text = ABOUT_TIPS[tipIndex],
                    style = sujiTightTextStyle(fontFamily, 10.5.sp, 14.sp, colors.inkFaint),
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .basicMarquee(Int.MAX_VALUE, MarqueeAnimationMode.Immediately, 1200, 800, MarqueeSpacing(44.dp), 34.dp)
                        .padding(horizontal = 4.dp)
                )
            }
        }
        Text("${tipIndex + 1}/${ABOUT_TIPS.size}", style = sujiTightTextStyle(FontFamily.Monospace, 9.5.sp, 12.sp, colors.inkGhost), maxLines = 1, softWrap = false)
    }
}

@Composable
private fun AboutBrandCard() {
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val shape = RoundedCornerShape(16.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.cardSurface)
            .border(0.7.dp, colors.paperDeep.copy(alpha = 0.60f), shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SujiLogo(size = 46.dp)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Text(
                        text = sujiString(R.string.tr_about_product_name),
                        fontFamily = FontFamily.Serif,
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.ink
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(colors.accentMist)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "v${BuildConfig.VERSION_NAME}",
                            style = sujiTightTextStyle(FontFamily.Monospace, 10.sp, 12.sp, colors.accent, FontWeight.SemiBold)
                        )
                    }
                }
                Text(
                    text = "Suji · ${sujiString(R.string.tr_about_summary)} · ${sujiString(R.string.tr_about_mobile_platform)}",
                    fontSize = 11.sp,
                    color = colors.inkFaint
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(colors.paperWarm)
                    .border(0.6.dp, colors.paperDeep.copy(alpha = 0.65f), RoundedCornerShape(50))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                contentAlignment = Alignment.Center
            ) {
                Text("MIT", style = sujiTightTextStyle(FontFamily.Monospace, 9.5.sp, 11.sp, colors.inkGhost), maxLines = 1, softWrap = false)
            }
        }

        Text(
            text = sujiString(R.string.tr_about_description),
            fontSize = 12.sp,
            lineHeight = 18.5.sp,
            color = colors.inkSoft
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ABOUT_FEATURE_PILLS.forEach { feat ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(colors.paper.copy(alpha = 0.85f))
                        .border(0.6.dp, colors.paperDeep.copy(alpha = 0.55f), RoundedCornerShape(50))
                        .padding(horizontal = 8.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = feat,
                        style = sujiTightTextStyle(fontFamily, 10.sp, 13.sp, colors.inkFaint)
                    )
                }
            }
        }
    }
}

@Composable
private fun AboutCommunityAndLinksCard(onToast: (String) -> Unit) {
    val context = LocalContext.current
    val colors = LocalSujiColors.current
    val fontFamily = LocalSujiFontFamily.current
    val shape = RoundedCornerShape(16.dp)
    var groupCopied by remember { mutableStateOf(false) }

    LaunchedEffect(groupCopied) {
        if (groupCopied) {
            delay(1800L)
            groupCopied = false
        }
    }

    val copiedToast = sujiString(R.string.tr_about_community_copied_toast, SettingsSystemHelper.QQ_COMMUNITY_GROUP_ID)
    val links = listOf(
        Triple(sujiString(R.string.tr_about_github), SettingsSystemHelper.GITHUB_REPO, SettingsSystemHelper.GITHUB_REPO_URL),
        Triple(sujiString(R.string.tr_about_releases), "Releases · 双端安装包", SettingsSystemHelper.GITHUB_RELEASES_URL),
        Triple(sujiString(R.string.tr_about_feedback), "GitHub Issues", SettingsSystemHelper.GITHUB_ISSUES_URL),
        Triple(sujiString(R.string.tr_about_license), "MIT License", SettingsSystemHelper.GITHUB_LICENSE_URL)
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.cardSurface)
            .border(0.7.dp, colors.paperDeep.copy(alpha = 0.55f), shape)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    if (SettingsSystemHelper.copyToClipboard(context, "Suji QQ Group", SettingsSystemHelper.QQ_COMMUNITY_GROUP_ID)) {
                        groupCopied = true
                        onToast(copiedToast)
                    } else {
                        onToast("交流群号：${SettingsSystemHelper.QQ_COMMUNITY_GROUP_ID}")
                    }
                }
                .padding(horizontal = 14.dp, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = sujiString(R.string.tr_about_community_group),
                        style = sujiTightTextStyle(fontFamily, 12.5.sp, 16.sp, colors.ink, FontWeight.Medium)
                    )
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(colors.accentMist)
                            .padding(horizontal = 5.dp, vertical = 2.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text("QQ 群", style = sujiTightTextStyle(fontFamily, 9.5.sp, 11.sp, colors.accent, FontWeight.Medium), maxLines = 1, softWrap = false)
                    }
                }
                Text(
                    text = SettingsSystemHelper.QQ_COMMUNITY_GROUP_ID,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.5.sp,
                    color = colors.inkFaint
                )
            }
            SujiPill(
                text = if (groupCopied) sujiString(R.string.tr_about_community_copied) else sujiString(R.string.tr_about_community_copy),
                height = 27.dp,
                tinted = groupCopied
            )
        }

        links.forEach { (title, sub, url) ->
            HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { SettingsSystemHelper.openExternalUrl(context, url, onToast) }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(title, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = colors.inkSoft)
                    Text(sub, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = colors.inkGhost, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, tint = colors.inkGhost, modifier = Modifier.size(15.dp))
            }
        }
    }
}

@Composable
private fun AboutTechAndContributorsCard(onToast: (String) -> Unit) {
    val context = LocalContext.current
    val colors = LocalSujiColors.current
    val shape = RoundedCornerShape(16.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.cardSurface)
            .border(0.7.dp, colors.paperDeep.copy(alpha = 0.55f), shape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(sujiString(R.string.tr_about_tech_stack), fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = colors.inkSoft)
            Text("100% Local-First", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = colors.inkGhost)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ABOUT_STACK_PILLS.forEach { tech ->
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(colors.paper.copy(alpha = 0.85f))
                        .border(0.6.dp, colors.paperDeep.copy(alpha = 0.50f), RoundedCornerShape(7.dp))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(tech, style = sujiTightTextStyle(FontFamily.Monospace, 10.sp, 12.sp, colors.inkFaint), maxLines = 1, softWrap = false)
                }
            }
        }

        HorizontalDivider(color = colors.paperDeep.copy(alpha = 0.35f), thickness = 0.6.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable {
                    SettingsSystemHelper.openExternalUrl(context, SettingsSystemHelper.UPSTREAM_REPO_URL, onToast)
                }
                .padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = sujiString(R.string.tr_about_contributors),
                    fontSize = 11.5.sp,
                    color = colors.inkSoft
                )
                Text(
                    text = "基于 Achilng/floral-notepaper 演进 · MIT",
                    fontSize = 10.sp,
                    color = colors.inkGhost,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, tint = colors.accent, modifier = Modifier.size(14.dp))
        }
    }
}
