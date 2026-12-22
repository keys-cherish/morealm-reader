package com.morealm.app.ui.navigation

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 悬浮胶囊底部导航 —— 磨砂玻璃（2026-10-30 重设计，原型 temp/proto/home-nav-proto.html）。
 *
 * # 视觉
 *   - **玻璃**：半透明底 + 上沿 1px 高光渐变边 + 软阴影。Compose 无跨 API 的背景模糊，
 *     透明度取「封面色块隐约可见、文字不可读」的区间，质感靠高光边与颗粒感的明暗层次。
 *   - **选中态无辉光**：图标线描→实心、文字提亮、胶囊内一块极浅圆角衬底在 tab 间滑动。
 *
 * # 交互
 *   - 按压 spring 回弹；长按 [onTabLongClick]；衬底滑动的 state 读取下沉到 offset lambda，
 *     动画期间不触发重组。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun PillNavigationBar(
    tabs: List<BottomTab>,
    selectedIndex: Int,
    onTabClick: (Int) -> Unit,
    onTabLongClick: (Int) -> Unit = {},
    modifier: Modifier = Modifier,
    tabExtras: @Composable BoxScope.(tabIndex: Int) -> Unit = {},
) {
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.45f
    val onSurface = MaterialTheme.colorScheme.onSurface
    val selectedColor = onSurface
    val unselected = onSurface.copy(alpha = if (isDark) 0.42f else 0.45f)
    val pillShape = RoundedCornerShape(100.dp)
    val pillHeight = 58.dp
    val glassBg = if (isDark) Color(0xFF1C1C24).copy(alpha = 0.78f) else Color.White.copy(alpha = 0.82f)
    val edgeTop = Color.White.copy(alpha = if (isDark) 0.16f else 0.9f)
    val edgeBottom = Color.White.copy(alpha = if (isDark) 0.03f else 0.35f)
    val indicatorColor = if (isDark) Color.White.copy(alpha = 0.08f) else Color.Black.copy(alpha = 0.05f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            // 避让系统导航栏（三键 / 手势条），各主 tab 内容底 padding 同步让位
            .navigationBarsPadding()
            .padding(start = 20.dp, end = 20.dp, bottom = 8.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(pillHeight),
        ) {
            val tabWidth = maxWidth / tabs.size.coerceAtLeast(1)

            // ── 玻璃底：阴影 → 半透明底 → 上亮下暗的高光边 ──
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .shadow(elevation = 10.dp, shape = pillShape, clip = false,
                        ambientColor = Color.Black.copy(alpha = 0.25f), spotColor = Color.Black.copy(alpha = 0.25f))
                    .background(glassBg, pillShape)
                    .drawWithCache {
                        val edge = Brush.verticalGradient(listOf(edgeTop, edgeBottom))
                        val r = size.height / 2f
                        onDrawBehind {
                            drawRoundRect(
                                brush = edge,
                                topLeft = Offset(0.5f, 0.5f),
                                size = size.copy(width = size.width - 1f, height = size.height - 1f),
                                cornerRadius = CornerRadius(r, r),
                                style = Stroke(width = 1.dp.toPx()),
                            )
                        }
                    },
            )

            // ── 选中衬底：随选中 tab 平滑滑动 ──
            val indicatorInset = 6.dp
            val indicatorWidth = tabWidth - indicatorInset * 2
            val indicatorX = animateDpAsState(
                targetValue = tabWidth * selectedIndex + indicatorInset,
                animationSpec = spring(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow),
                label = "nav_indicator_x",
            )
            Box(
                modifier = Modifier
                    .offset { IntOffset(indicatorX.value.roundToPx(), indicatorInset.roundToPx()) }
                    .width(indicatorWidth)
                    .height(pillHeight - indicatorInset * 2)
                    .background(indicatorColor, pillShape),
            )

            Row(
                modifier = Modifier.fillMaxSize(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                tabs.forEachIndexed { index, tab ->
                    val selected = index == selectedIndex
                    val color by animateColorAsState(
                        targetValue = if (selected) selectedColor else unselected,
                        animationSpec = tween(180),
                        label = "nav_color_$index",
                    )
                    val interactionSource = remember { MutableInteractionSource() }
                    val isPressed by interactionSource.collectIsPressedAsState()
                    val scale = animateFloatAsState(
                        targetValue = if (isPressed) 0.92f else 1.0f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessMediumLow,
                        ),
                        label = "nav_scale_$index",
                    )
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(pillHeight),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    val s = scale.value
                                    scaleX = s
                                    scaleY = s
                                }
                                .combinedClickable(
                                    interactionSource = interactionSource,
                                    indication = null,
                                    onClick = { onTabClick(index) },
                                    onLongClick = { onTabLongClick(index) },
                                ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Icon(
                                imageVector = NavIcons.forTab(tab, selected),
                                contentDescription = tab.label,
                                tint = color,
                                modifier = Modifier.size(22.dp),
                            )
                            Text(
                                text = tab.label,
                                color = color,
                                fontSize = 10.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                letterSpacing = 0.6.sp,
                                lineHeight = 12.sp,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                        tabExtras(index)
                    }
                }
            }
        }
    }
}
