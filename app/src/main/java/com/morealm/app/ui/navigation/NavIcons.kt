package com.morealm.app.ui.navigation

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

/**
 * 底部胶囊的自绘图标：24 网格、1.6 线宽、圆端点，每个扣一个「阅读」母题。
 * 未选中 = 线描；选中 = 主体填实（形状不变，只换实心，切换不跳位）。
 * 颜色由 Icon tint 决定，这里统一用黑色占位。
 */
internal object NavIcons {

    fun forTab(tab: BottomTab, selected: Boolean): ImageVector = when (tab) {
        BottomTab.Home -> if (selected) homeFilled else homeOutline
        BottomTab.Shelf -> if (selected) shelfFilled else shelfOutline
        BottomTab.Discover -> if (selected) discoverFilled else discoverOutline
        BottomTab.Profile -> if (selected) meFilled else meOutline
        else -> tab.icon
    }

    // 首页：屋檐 + 拱门
    private val homeOutline = icon(
        "home",
        stroke = listOf("M3 10.5 12 3.5l9 7", "M5.5 9v11h13V9", "M10 20v-4a2 2 0 0 1 4 0v4"),
    )
    private val homeFilled = icon(
        "home_f",
        fillEvenOdd = listOf(
            "M12 2.6 2.5 10a1 1 0 0 0 1.2 1.6l1-.8V20a1 1 0 0 0 1 1h12.6a1 1 0 0 0 1-1v-9.2l1 .8a1 1 0 0 0 1.2-1.6Z" +
                "M10 20.2v-4.2a2 2 0 0 1 4 0v4.2Z",
        ),
    )

    // 书架：高低错落的书脊，末本斜靠
    private val shelfOutline = icon(
        "shelf",
        stroke = listOf(
            "M5 5h3a1 1 0 0 1 1 1v14H4V6a1 1 0 0 1 1-1Z",
            "M10.5 8.5h3a1 1 0 0 1 1 1V20h-5V9.5a1 1 0 0 1 1-1Z",
            "M16 9.6l3.2-.9 3 11.1-3.2.9Z",
            "M4 9.5h5M9.5 12h5", "M2.5 20.5h19",
        ),
    )
    private val shelfFilled = icon(
        "shelf_f",
        fill = listOf("M5 5h3a1 1 0 0 1 1 1v14H4V6a1 1 0 0 1 1-1Z", "M10.5 8.5h3a1 1 0 0 1 1 1V20h-5V9.5a1 1 0 0 1 1-1Z"),
        stroke = listOf("M16 9.6l3.2-.9 3 11.1-3.2.9Z", "M2.5 20.5h19"),
    )

    // 发现：星盘
    private const val STAR = "M12 5.8l1.6 4.6 4.6 1.6-4.6 1.6L12 18.2l-1.6-4.6L5.8 12l4.6-1.6Z"
    private val discoverOutline = icon("discover", stroke = listOf("M12 3.5a8.5 8.5 0 1 1 0 17a8.5 8.5 0 1 1 0-17Z", STAR))
    private val discoverFilled = icon(
        "discover_f",
        fill = listOf(STAR),
        stroke = listOf("M12 3.5a8.5 8.5 0 1 1 0 17a8.5 8.5 0 1 1 0-17Z"),
    )

    // 我的：下摆是书签缺口的人像
    private const val HEAD = "M12 4.4a3.6 3.6 0 1 1 0 7.2a3.6 3.6 0 1 1 0-7.2Z"
    private const val BODY = "M5 21v-2.5A5.5 5.5 0 0 1 10.5 13h3a5.5 5.5 0 0 1 5.5 5.5V21l-3.5-2-3.5 2-3.5-2Z"
    private val meOutline = icon("me", stroke = listOf(HEAD, BODY))
    private val meFilled = icon("me_f", fill = listOf(HEAD, BODY))

    private fun icon(
        name: String,
        stroke: List<String> = emptyList(),
        fill: List<String> = emptyList(),
        fillEvenOdd: List<String> = emptyList(),
    ): ImageVector {
        val b = ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        val black = SolidColor(Color.Black)
        fill.forEach { b.addPath(PathParser().parsePathString(it).toNodes(), fill = black) }
        fillEvenOdd.forEach {
            b.addPath(PathParser().parsePathString(it).toNodes(), fill = black, pathFillType = PathFillType.EvenOdd)
        }
        stroke.forEach {
            b.addPath(
                PathParser().parsePathString(it).toNodes(),
                stroke = black,
                strokeLineWidth = 1.6f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
        return b.build()
    }
}
