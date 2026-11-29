package com.nuvio.tv.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

private class MovieReleaseClock {
    var lastWake by mutableStateOf(Instant.now())
    val wakeups = mutableStateMapOf<Any, Instant>()
}

private val LocalMovieReleaseClock = staticCompositionLocalOf { MovieReleaseClock() }

@Composable
internal fun MovieReleaseClockProvider(content: @Composable () -> Unit) {
    val clock = remember { MovieReleaseClock() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, clock) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            clock.lastWake = Instant.now()
            snapshotFlow { clock.wakeups.values.minOrNull() }.collectLatest { next ->
                if (next != null) {
                    while (true) {
                        val remaining = Duration.between(Instant.now(), next)
                        if (remaining.isNegative || remaining.isZero) break
                        delay(remaining.toMillis().coerceAtLeast(1))
                    }
                    clock.lastWake = Instant.now()
                }
            }
        }
    }
    CompositionLocalProvider(LocalMovieReleaseClock provides clock, content = content)
}

/** Movie phases change at a confirmed screening deadline or at UTC midnight. */
@Composable
internal fun currentMovieReleaseBoundary(deadlines: List<Instant>): Instant {
    val clock = LocalMovieReleaseClock.current
    val now = remember(clock.lastWake, deadlines) { Instant.now() }
    val (boundary, next) = remember(now, deadlines) { movieReleaseBoundaries(now, deadlines) }
    DisposableEffect(clock, next) {
        val registration = Any()
        clock.wakeups[registration] = next
        onDispose { clock.wakeups.remove(registration) }
    }
    return boundary
}

internal fun movieReleaseBoundaries(now: Instant, deadlines: List<Instant>): Pair<Instant, Instant> {
    val day = now.atOffset(ZoneOffset.UTC).toLocalDate()
    var boundary = day.atStartOfDay().toInstant(ZoneOffset.UTC)
    var next = day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)
    for (deadline in deadlines) {
        if (deadline <= now) boundary = maxOf(boundary, deadline)
        else next = minOf(next, deadline)
    }
    return boundary to next
}
