package app.koma.ui

import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class FormatDayTest {
    private val now = Instant.parse("2026-01-01T12:00:00Z")
    private val paris = ZoneId.of("Europe/Paris")

    private fun day(at: String, zone: ZoneId = ZoneId.of("UTC")) =
        formatDay(Instant.parse(at), now, zone, Locale.US)

    @Test
    fun `days next to today are named`() {
        assertEquals("Today", day("2026-01-01T00:00:00Z"))
        assertEquals("Yesterday", day("2025-12-31T23:59:59Z"))
        assertEquals("Tomorrow", day("2026-01-02T08:00:00Z"))
    }

    @Test
    fun `other days are medium dates`() {
        assertEquals("Dec 30, 2025", day("2025-12-30T12:00:00Z"))
    }

    @Test
    fun `a day up to a week ago is relative, an earlier one a medium date`() {
        val recent = { at: String ->
            formatRecentDay(Instant.parse(at), now, ZoneId.of("UTC"), Locale.US)
        }
        assertEquals("Today", recent("2026-01-02T08:00:00Z"))
        assertEquals("Today", recent("2026-01-01T00:00:00Z"))
        assertEquals("Yesterday", recent("2025-12-31T23:59:59Z"))
        assertEquals("7 days ago", recent("2025-12-25T00:00:00Z"))
        assertEquals("Dec 24, 2025", recent("2025-12-24T23:59:59Z"))
    }

    @Test
    fun `a time is minutes or hours ago within a day, else its recent day`() {
        val ago = { at: String -> formatAgo(Instant.parse(at), now, ZoneId.of("UTC"), Locale.US) }
        assertEquals("Just now", ago("2026-01-01T12:00:30Z"))
        assertEquals("Just now", ago("2026-01-01T11:59:01Z"))
        assertEquals("1 minute ago", ago("2026-01-01T11:59:00Z"))
        assertEquals("59 minutes ago", ago("2026-01-01T11:00:01Z"))
        assertEquals("1 hour ago", ago("2026-01-01T11:00:00Z"))
        assertEquals("23 hours ago", ago("2025-12-31T12:00:01Z"))
        assertEquals("Yesterday", ago("2025-12-31T12:00:00Z"))
        assertEquals("Dec 24, 2025", ago("2025-12-24T12:00:00Z"))
    }

    @Test
    fun `the day is the zone's`() {
        // 23:30 UTC on Dec 31 is already Jan 1 in Paris.
        assertEquals("Today", day("2025-12-31T23:30:00Z", paris))
    }

    @Test
    fun `the time is short, with a plain space before the day period`() {
        assertEquals(
            "9:05 PM",
            formatTime(Instant.parse("2026-01-01T21:05:00Z"), ZoneId.of("UTC"), Locale.US),
        )
        assertEquals(
            "21:05",
            formatTime(Instant.parse("2026-01-01T20:05:00Z"), paris, Locale.FRANCE),
        )
    }
}
