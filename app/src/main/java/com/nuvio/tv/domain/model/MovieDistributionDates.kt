package com.nuvio.tv.domain.model

import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeParseException

/** Earliest dated theatrical and digital/physical distribution in any country. */
data class MovieDistributionDates(
    val cinemaDate: String?,
    val homeDate: String?,
    // A scheduled date must be observed again after release to confirm home availability.
    val plannedHomeDate: String? = null,
    // Earlier app versions stored scheduled and observed releases together in homeDate.
    val confirmedHomeDate: String? = null
) {
    fun merge(other: MovieDistributionDates?, today: LocalDate = LocalDate.now(ZoneOffset.UTC)): MovieDistributionDates {
        if (other == null) return this
        return MovieDistributionDates(
            earliest(cinemaDate, other.cinemaDate),
            earliest(homeDate, other.homeDate),
            listOfNotNull(plannedHomeDate, other.plannedHomeDate).filter { it > today.toString() }.minOrNull(),
            earliest(confirmedHomeDate, other.confirmedHomeDate)
        )
    }

    companion object {
        fun fromTypedDates(
            rows: Sequence<Pair<Int?, String?>>,
            today: LocalDate = LocalDate.now(ZoneOffset.UTC)
        ): MovieDistributionDates? {
            val asOf = today.toString()
            var plannedHome: String? = null
            var cinema: String? = null
            var home: String? = null
            for ((type, raw) in rows) {
                if (type == null || type !in 2..5 || raw == null) continue
                val date = try {
                    if ('T' in raw) OffsetDateTime.parse(raw).toLocalDate() else LocalDate.parse(raw)
                } catch (_: DateTimeParseException) {
                    continue
                }.toString()
                when (type) {
                    2, 3 -> cinema = earliest(cinema, date)
                    4, 5 -> if (date <= asOf) home = earliest(home, date) else plannedHome = earliest(plannedHome, date)
                }
            }
            return if (cinema == null && home == null && plannedHome == null) null
            else MovieDistributionDates(cinema, home, plannedHome, confirmedHomeDate = home)
        }

        private fun earliest(first: String?, second: String?): String? = when {
            first == null -> second
            second == null -> first
            else -> minOf(first, second)
        }
    }
}
