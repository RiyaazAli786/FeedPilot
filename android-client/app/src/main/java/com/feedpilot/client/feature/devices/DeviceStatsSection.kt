package com.feedpilot.client.feature.devices

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.feedpilot.client.data.remote.FeedStatsBucket
import com.feedpilot.client.data.remote.FeedStatsResponse
import com.feedpilot.client.data.remote.FeedStatsSeriesPoint
import java.util.Locale
import kotlin.math.max

private val SuccessGreen = Color(0xFF4CAF50)
private val FailedRed = Color(0xFFEF5350)
private val BridgeAmber = Color(0xFFFFA726)
private val PoolBlue = Color(0xFF42A5F5)

private enum class StatsRange(val label: String) {
    HOURLY("24H"),
    DAILY("7D")
}

private enum class StatsSourceFilter(val label: String) {
    ALL("All"),
    BRIDGE("Bridge"),
    POOL("Pool")
}

@Composable
internal fun RequestStatsContent(
    stats: FeedStatsResponse?,
    isLoading: Boolean,
    errorMessage: String?,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier
) {
    when {
        isLoading && stats == null -> {
            Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
        }
        errorMessage != null && stats == null -> {
            Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = errorMessage,
                        color = MaterialTheme.colorScheme.error,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(onClick = onRetry) { Text("Retry") }
                }
            }
        }
        stats == null -> {
            Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No statistics available yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        else -> {
            Column(
                modifier = modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OverallSummaryCard(stats.overall)

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SourceStatCard(
                        title = "Bridge",
                        bucket = stats.bridge,
                        accent = BridgeAmber,
                        modifier = Modifier.weight(1f)
                    )
                    SourceStatCard(
                        title = "Pool",
                        bucket = stats.pool,
                        accent = PoolBlue,
                        modifier = Modifier.weight(1f)
                    )
                }

                RequestTrendChartCard(stats = stats)

                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun OverallSummaryCard(overall: FeedStatsBucket) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "All Bridge & Pool Requests",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Text(
                        text = "Total: ${overall.total}",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                SuccessFailDonut(
                    successCount = overall.success,
                    failedCount = overall.failed,
                    successRate = overall.successRate,
                    modifier = Modifier.size(92.dp)
                )

                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MetricRow(
                        label = "Success",
                        count = overall.success,
                        percent = overall.successRate,
                        color = SuccessGreen
                    )
                    MetricRow(
                        label = "Failed",
                        count = overall.failed,
                        percent = overall.failRate,
                        color = FailedRed
                    )
                }
            }

            SuccessFailProgressBar(
                success = overall.success,
                failed = overall.failed
            )
        }
    }
}

@Composable
private fun SourceStatCard(
    title: String,
    bucket: FeedStatsBucket,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(accent)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = title,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                Text(
                    text = "${bucket.total}",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            MetricRow(
                label = "Success",
                count = bucket.success,
                percent = bucket.successRate,
                color = SuccessGreen
            )
            MetricRow(
                label = "Failed",
                count = bucket.failed,
                percent = bucket.failRate,
                color = FailedRed
            )

            SuccessFailProgressBar(
                success = bucket.success,
                failed = bucket.failed
            )
        }
    }
}

@Composable
private fun MetricRow(
    label: String,
    count: Int,
    percent: Double,
    color: Color
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(color)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            text = "$count (${formatPercent(percent)}%)",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = color
        )
    }
}

@Composable
private fun SuccessFailDonut(
    successCount: Int,
    failedCount: Int,
    successRate: Double,
    modifier: Modifier = Modifier
) {
    val total = successCount + failedCount
    val trackColor = MaterialTheme.colorScheme.surfaceContainerHighest

    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 10.dp.toPx()
            val diameter = size.minDimension - stroke
            val topLeft = Offset(stroke / 2f, stroke / 2f)
            val arcSize = Size(diameter, diameter)

            if (total <= 0) {
                drawArc(
                    color = trackColor,
                    startAngle = 0f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round)
                )
            } else {
                val successSweep = (successCount.toFloat() / total.toFloat()) * 360f
                val failedSweep = 360f - successSweep
                if (successSweep > 0f) {
                    drawArc(
                        color = SuccessGreen,
                        startAngle = -90f,
                        sweepAngle = successSweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = stroke, cap = StrokeCap.Butt)
                    )
                }
                if (failedSweep > 0f) {
                    drawArc(
                        color = FailedRed,
                        startAngle = -90f + successSweep,
                        sweepAngle = failedSweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcSize,
                        style = Stroke(width = stroke, cap = StrokeCap.Butt)
                    )
                }
            }
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                text = "${formatPercent(successRate)}%",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Success",
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SuccessFailProgressBar(success: Int, failed: Int) {
    val total = success + failed
    val successFraction = if (total > 0) success.toFloat() / total.toFloat() else 0f
    val track = MaterialTheme.colorScheme.surfaceContainerHighest

    Box(
        Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(if (total > 0) FailedRed else track)
    ) {
        if (successFraction > 0f) {
            Box(
                Modifier
                    .fillMaxWidth(successFraction)
                    .fillMaxHeight()
                    .background(SuccessGreen)
            )
        }
    }
}

@Composable
private fun RequestTrendChartCard(stats: FeedStatsResponse) {
    var range by rememberSaveable { mutableStateOf(StatsRange.HOURLY) }
    var sourceFilter by rememberSaveable { mutableStateOf(StatsSourceFilter.ALL) }

    val series = if (range == StatsRange.HOURLY) stats.hourly else stats.daily
    val chartData = remember(series, sourceFilter) {
        series.map { point ->
            val (s, f) = when (sourceFilter) {
                StatsSourceFilter.ALL -> point.totalSuccess to point.totalFailed
                StatsSourceFilter.BRIDGE -> point.bridgeSuccess to point.bridgeFailed
                StatsSourceFilter.POOL -> point.poolSuccess to point.poolFailed
            }
            Triple(point.label, s, f)
        }
    }

    val totalInWindow = chartData.sumOf { it.second + it.third }
    val successInWindow = chartData.sumOf { it.second }
    val failedInWindow = chartData.sumOf { it.third }
    val maxBar = max(1, chartData.maxOfOrNull { it.second + it.third } ?: 1)

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Request Graph",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    StatsRange.entries.forEach { option ->
                        FilterChip(
                            selected = range == option,
                            onClick = { range = option },
                            label = { Text(option.label, fontSize = 11.sp) }
                        )
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatsSourceFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = sourceFilter == filter,
                        onClick = { sourceFilter = filter },
                        label = { Text(filter.label, fontSize = 11.sp) }
                    )
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Window: $totalInWindow reqs ($successInWindow ok / $failedInWindow fail)",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    LegendDot("Success", SuccessGreen)
                    LegendDot("Failed", FailedRed)
                }
            }

            if (chartData.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(150.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "No graph data yet.",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(160.dp),
                    verticalAlignment = Alignment.Bottom
                ) {
                    Column(
                        Modifier
                            .fillMaxHeight()
                            .padding(end = 6.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                        horizontalAlignment = Alignment.End
                    ) {
                        Text("$maxBar", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("${maxBar / 2}", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text("0", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }

                    Canvas(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .padding(vertical = 4.dp)
                    ) {
                        val w = size.width
                        val h = size.height

                        // Horizontal gridlines (top, middle, bottom)
                        listOf(0f, 0.5f, 1f).forEach { ratio ->
                            val y = h * ratio
                            drawLine(
                                color = gridColor,
                                start = Offset(0f, y),
                                end = Offset(w, y),
                                strokeWidth = 1.dp.toPx()
                            )
                        }

                        val count = chartData.size.coerceAtLeast(1)
                        val slotW = w / count
                        val barW = (slotW * 0.62f).coerceIn(4.dp.toPx(), 24.dp.toPx())

                        chartData.forEachIndexed { idx, (_, success, failed) ->
                            val total = success + failed
                            if (total <= 0) return@forEachIndexed

                            val x = idx * slotW + (slotW - barW) / 2f
                            val totalH = (total.toFloat() / maxBar.toFloat()) * h
                            val successH = (success.toFloat() / total.toFloat()) * totalH
                            val failedH = totalH - successH

                            if (successH > 0f) {
                                drawRoundRect(
                                    color = SuccessGreen,
                                    topLeft = Offset(x, h - successH),
                                    size = Size(barW, successH),
                                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                                )
                            }
                            if (failedH > 0f) {
                                drawRoundRect(
                                    color = FailedRed,
                                    topLeft = Offset(x, h - totalH),
                                    size = Size(barW, failedH),
                                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                                )
                            }
                        }
                    }
                }

                // X-axis sparse labels (start, mid, end)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 24.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val firstLabel = chartData.first().first
                    val midLabel = chartData[chartData.size / 2].first
                    val lastLabel = chartData.last().first
                    Text(
                        firstLabel,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Clip
                    )
                    Text(
                        midLabel,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Clip
                    )
                    Text(
                        lastLabel,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Clip
                    )
                }
            }
        }
    }
}

@Composable
private fun LegendDot(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.width(4.dp))
        Text(label, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun formatPercent(value: Double): String {
    return if (value % 1.0 == 0.0) {
        value.toInt().toString()
    } else {
        String.format(Locale.US, "%.1f", value)
    }
}
