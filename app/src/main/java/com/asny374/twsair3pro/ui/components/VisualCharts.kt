package com.asny374.twsair3pro.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.asny374.twsair3pro.data.UsageTracker

/**
 * 270° 圆环电量仪表盘（支持平滑动画、充电状态标识、低电量变红、缓存态标注）。
 */
@Composable
fun BatteryArcGauge(
    label: String,
    subLabel: String?,
    percent: Int,
    charging: Boolean,
    dimmed: Boolean = false,
    animate: Boolean = true,
    size: Dp = 94.dp,
    modifier: Modifier = Modifier
) {
    val valid = percent in 0..100
    val targetSweep = if (valid) (percent / 100f) * 270f else 0f
    val sweep by animateFloatAsState(
        targetValue = targetSweep,
        animationSpec = if (animate) tween(650, easing = FastOutSlowInEasing) else tween(0),
        label = "arc-$label"
    )
    val isLow = valid && percent <= 20 && !charging
    val activeColor = when {
        isLow -> MaterialTheme.colorScheme.error
        dimmed -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.primary
    }
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.size(size),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokeW = 8.dp.toPx()
                val pad = strokeW / 2f + 2.dp.toPx()
                val arcSize = Size(this.size.width - pad * 2, this.size.height - pad * 2)
                val topLeft = Offset(pad, pad)
                // 背景轨道
                drawArc(
                    color = trackColor,
                    startAngle = 135f,
                    sweepAngle = 270f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = strokeW, cap = StrokeCap.Round)
                )
                // 进度弧
                if (sweep > 0.5f) {
                    drawArc(
                        color = activeColor,
                        startAngle = 135f,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = strokeW, cap = StrokeCap.Round)
                    )
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = if (valid) "$percent%" else "--",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (isLow) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                )
                if (charging) {
                    Text(
                        text = "⚡充电中",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                } else if (!subLabel.isNullOrEmpty()) {
                    Text(
                        text = subLabel,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

/**
 * 动态连接脉冲圆点。
 */
@Composable
fun StatusPulseDot(
    color: Color,
    pulsing: Boolean,
    modifier: Modifier = Modifier
) {
    val infinite = rememberInfiniteTransition(label = "pulse")
    val alpha by infinite.animateFloat(
        initialValue = if (pulsing) 0.25f else 0.9f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "pulseAlpha"
    )
    Box(
        modifier = modifier
            .size(10.dp)
            .clip(CircleShape)
            .background(color.copy(alpha = if (pulsing) alpha else 1f))
    )
}

/**
 * 降噪时长占比环形图（Donut Chart）。
 */
@Composable
fun AncDonutChart(
    ancMs: LongArray,
    modifier: Modifier = Modifier
) {
    val total = ancMs.sum()
    if (total <= 0L) {
        Text(
            text = "还没有降噪模式时长记录，连接使用后会自动绘制占比图。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.padding(vertical = 8.dp)
        )
        return
    }
    val colors = listOf(
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.outline,
        MaterialTheme.colorScheme.tertiary
    )
    val labels = listOf("降噪", "关闭", "通透")
    val fractions = List(3) { ancMs[it].toFloat() / total.toFloat() }

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        Box(
            modifier = Modifier.size(116.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val strokeW = 14.dp.toPx()
                val pad = strokeW / 2f + 2.dp.toPx()
                val arcSize = Size(size.width - pad * 2, size.height - pad * 2)
                val topLeft = Offset(pad, pad)
                var startAngle = -90f
                for (i in 0..2) {
                    val sweep = fractions[i] * 360f
                    if (sweep > 1f) {
                        drawArc(
                            color = colors[i],
                            startAngle = startAngle,
                            sweepAngle = (sweep - 2f).coerceAtLeast(1f),
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = strokeW, cap = StrokeCap.Butt)
                        )
                    }
                    startAngle += sweep
                }
            }
            Column(
                modifier = Modifier.padding(horizontal = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "总计",
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = UsageTracker.fmtDur(total),
                    fontSize = 11.sp,
                    lineHeight = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 2
                )
            }
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            for (i in 0..2) {
                val pct = (ancMs[i] * 100 / total).toInt()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(colors[i])
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = labels[i],
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "$pct% · ${UsageTracker.fmtDur(ancMs[i])}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/**
 * 充电盒近 7 天电量趋势折线图（带渐变面积填充）。
 */
@Composable
fun CaseBatteryLineChart(
    samples: List<LongArray>,
    modifier: Modifier = Modifier
) {
    val weekFrom = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
    val pts = samples.filter { it[0] >= weekFrom }.takeLast(40)
    if (pts.size < 2) {
        Text(
            text = if (pts.isEmpty()) "近 7 天还没有充电盒电量采样（耳机在盒内开盖时可读取）。"
            else "近 7 天仅采集到 1 个盒电量点（${pts[0][1]}%），至少 2 个点后绘制趋势折线。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = modifier.padding(vertical = 6.dp)
        )
        return
    }

    val lineColor = MaterialTheme.colorScheme.primary
    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val fillStart = lineColor.copy(alpha = 0.28f)
    val fillEnd = Color.Transparent

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp)
                .padding(horizontal = 4.dp, vertical = 6.dp)
        ) {
            val w = size.width
            val h = size.height
            // 0% / 50% / 100% 参考横线
            for (level in listOf(0f, 0.5f, 1f)) {
                val y = h * (1f - level)
                drawLine(
                    color = gridColor,
                    start = Offset(0f, y),
                    end = Offset(w, y),
                    strokeWidth = 1.dp.toPx()
                )
            }
            val minT = pts.first()[0]
            val spanT = (pts.last()[0] - minT).coerceAtLeast(1L).toFloat()
            val coords = pts.mapIndexed { idx, p ->
                val x = if (spanT <= 1f) w * idx / (pts.size - 1) else w * ((p[0] - minT) / spanT)
                val y = h * (1f - (p[1].coerceIn(0, 100) / 100f))
                Offset(x, y)
            }
            val linePath = Path().apply {
                moveTo(coords.first().x, coords.first().y)
                for (i in 1 until coords.size) lineTo(coords[i].x, coords[i].y)
            }
            val fillPath = Path().apply {
                addPath(linePath)
                lineTo(coords.last().x, h)
                lineTo(coords.first().x, h)
                close()
            }
            drawPath(
                path = fillPath,
                brush = Brush.verticalGradient(listOf(fillStart, fillEnd))
            )
            drawPath(
                path = linePath,
                color = lineColor,
                style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round)
            )
            coords.forEach { pt ->
                drawCircle(color = lineColor, radius = 3.2.dp.toPx(), center = pt)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = UsageTracker.fmtTime(pts.first()[0]),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "最新 ${pts.last()[1]}%",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = UsageTracker.fmtTime(pts.last()[0]),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 24 小时使用热力柱状图（直观展示各时段活跃度、常用高峰与当前小时）。
 */
@Composable
fun HourlyHeatmapChart(
    connCounts: IntArray,
    caseCounts: IntArray,
    peakHours: BooleanArray,
    currentHour: Int,
    modifier: Modifier = Modifier
) {
    val totals = IntArray(24) { h -> connCounts[h] + caseCounts[h] }
    val maxVal = totals.maxOrNull()?.coerceAtLeast(1) ?: 1
    val peakColor = MaterialTheme.colorScheme.primary
    val normalColor = MaterialTheme.colorScheme.secondaryContainer
    val emptyColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val nowColor = MaterialTheme.colorScheme.tertiary

    Column(modifier = modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp)
                .padding(top = 6.dp)
        ) {
            val barGap = 3.dp.toPx()
            val barW = ((size.width - barGap * 23) / 24f).coerceAtLeast(2f)
            val maxBarH = size.height - 10.dp.toPx()
            for (h in 0 until 24) {
                val x = h * (barW + barGap)
                val v = totals[h]
                val ratio = v.toFloat() / maxVal.toFloat()
                val bh = if (v == 0) 4.dp.toPx() else (ratio * maxBarH).coerceAtLeast(8.dp.toPx())
                val color = when {
                    v == 0 && !peakHours[h] -> emptyColor
                    peakHours[h] -> peakColor
                    else -> normalColor
                }
                drawRoundRect(
                    color = color,
                    topLeft = Offset(x, maxBarH - bh),
                    size = Size(barW, bh),
                    cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx())
                )
                if (h == currentHour) {
                    drawCircle(
                        color = nowColor,
                        radius = 3.dp.toPx(),
                        center = Offset(x + barW / 2f, size.height - 3.dp.toPx())
                    )
                }
            }
        }
        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            for (h in listOf("0时", "6时", "12时", "18时", "23时")) {
                Text(
                    text = h,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LegendItem(color = peakColor, label = "常用高峰")
            LegendItem(color = normalColor, label = "普通记录")
            LegendItem(color = nowColor, label = "当前时段", round = true)
        }
    }
}

@Composable
private fun LegendItem(color: Color, label: String, round: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(if (round) CircleShape else androidx.compose.foundation.shape.RoundedCornerShape(2.dp))
                .background(color)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
