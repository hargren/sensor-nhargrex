package com.nhargrex.sensor.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.nhargrex.sensor.data.HourSummary
import com.patrykandpatrick.vico.compose.cartesian.CartesianChartHost
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberBottom
import com.patrykandpatrick.vico.compose.cartesian.axis.rememberStart
import com.patrykandpatrick.vico.compose.cartesian.layer.rememberLineCartesianLayer
import com.patrykandpatrick.vico.compose.cartesian.rememberCartesianChart
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoScrollState
import com.patrykandpatrick.vico.compose.cartesian.rememberVicoZoomState
import com.patrykandpatrick.vico.core.cartesian.CartesianMeasuringContext
import com.patrykandpatrick.vico.core.cartesian.Zoom
import com.patrykandpatrick.vico.core.cartesian.axis.Axis
import com.patrykandpatrick.vico.core.cartesian.axis.HorizontalAxis
import com.patrykandpatrick.vico.core.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.core.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.core.cartesian.data.CartesianLayerRangeProvider
import com.patrykandpatrick.vico.core.cartesian.data.CartesianValueFormatter
import com.patrykandpatrick.vico.core.cartesian.data.lineSeries
import java.time.Instant
import java.time.ZoneId
import kotlin.math.ceil
import kotlin.math.floor

/**
 * One reading's hourly history: three lines per hour, max, average and min. [scale] multiplies the
 * values (100 turns a door's 0..1 "open" into % of the hour; 0.02953 turns hPa into inHg); [range] fixes the
 * y axis, or else it fits the data, rounded out to a multiple of [step].
 */
@Composable
fun HourlyChart(
    hours: List<HourSummary>,
    key: String,
    title: String,
    scale: Double = 1.0,
    range: ClosedFloatingPointRange<Double>? = null,
    step: Double = 1.0,
    modifier: Modifier = Modifier,
) {
    val points = remember(hours, key) { hours.mapNotNull { h -> h.stats[key]?.let { h.start to it } } }
    Column(modifier.fillMaxWidth()) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        if (points.size < 2) {
            Text(
                "Not enough history yet: summaries are written once an hour.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(vertical = 8.dp),
            )
            return@Column
        }

        val t0 = points.first().first.epochSecond
        val spanHours = (points.last().first.epochSecond - t0) / 3600
        val producer = remember { CartesianChartModelProducer() }
        LaunchedEffect(points, scale) {
            producer.runTransaction {
                val xs = points.map { (it.first.epochSecond - t0) / 3600.0 } // hours since the first
                lineSeries {
                    series(xs, points.map { it.second.max * scale })
                    series(xs, points.map { it.second.avg * scale })
                    series(xs, points.map { it.second.min * scale })
                }
            }
        }

        // y axis: the given range, or the data's own (rounded out), rather than starting at zero
        val yRange = range ?: run {
            val lo = points.minOf { it.second.min * scale }
            val hi = points.maxOf { it.second.max * scale }
            floor(lo / step - 1) * step..ceil(hi / step + 1) * step
        }
        val rangeProvider = remember(yRange) {
            CartesianLayerRangeProvider.fixed(minY = yRange.start, maxY = yRange.endInclusive)
        }

        // x axis: times of day for a day or so, dates beyond that
        val labelFormat = if (spanHours <= 36) TIME else DAY
        val spacing = when {
            spanHours <= 36 -> 6
            spanHours <= 8 * 24 -> 24
            else -> 7 * 24
        }
        val bottomFormatter = remember(t0, labelFormat) {
            object : CartesianValueFormatter {
                override fun format(
                    context: CartesianMeasuringContext,
                    value: Double,
                    verticalAxisPosition: Axis.Position.Vertical?,
                ): CharSequence = labelFormat.format(
                    Instant.ofEpochSecond(t0 + (value * 3600).toLong()).atZone(ZoneId.systemDefault())
                )
            }
        }
        val itemPlacer = remember(spacing) { HorizontalAxis.ItemPlacer.aligned(spacing = { spacing }) }

        CartesianChartHost(
            chart = rememberCartesianChart(
                rememberLineCartesianLayer(rangeProvider = rangeProvider),
                startAxis = VerticalAxis.rememberStart(),
                bottomAxis = HorizontalAxis.rememberBottom(valueFormatter = bottomFormatter, itemPlacer = itemPlacer),
            ),
            modelProducer = producer,
            scrollState = rememberVicoScrollState(scrollEnabled = false),
            zoomState = rememberVicoZoomState(zoomEnabled = false, initialZoom = Zoom.Content),
            modifier = Modifier.fillMaxWidth().height(200.dp),
        )
        Text(
            "Each hour's maximum, average and minimum",
            style = MaterialTheme.typography.labelSmall,
        )
    }
}
