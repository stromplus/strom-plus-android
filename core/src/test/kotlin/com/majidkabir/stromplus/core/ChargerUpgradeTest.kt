package com.majidkabir.stromplus.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * A house that charges its car from a normal socket every night (2.3 kW, 20:00 to about 06:00), runs a dishwasher
 * (2 kW for 1.5 h) every evening and a heater that switches on and off in the afternoon.
 * The same numbers are checked by the iOS app (tools/charger-check), so both apps agree.
 */
class ChargerUpgradeTest {
    companion object {
        val from: Instant = Instant.parse("2026-11-30T23:00:00Z") // 1 Dec, 00:00 in Copenhagen
        const val DAYS = 14

        /** Spot price in DKK/MWh: cheap from 01 to 05, dear from 17 to 20. */
        fun spot(hour: Int, day: Int): Double = when (hour) {
            in 1..4 -> 200.0 + 10 * day
            in 17..19 -> 1800.0 - 15 * day
            else -> 700.0 + 5 * hour
        }

        fun data(chargeKW: Double = 2.3): EnergyData {
            val usage = HashMap<Slot, Double>()
            val spot = HashMap<Slot, Double>()
            val first = Time.slot(from)
            val end = Time.slot(Time.addDays(DAYS, from))
            for (s in first until end) {
                val day = (s - first) / 96
                val q = (s - first) % 96 // no clock change in December
                val hour = q / 4
                var u = 0.1 // 400 W always on
                if (hour in 7..8 || hour in 17..21) u += 0.15
                // The car: plugged in at 20:00, needs about 23 kWh, so done a little after 06:00.
                val sinceStart = if (q >= 80) q - 80 else q + 16
                val chargeQuarters = 41 + day % 3 // 10 h 15 min ± a quarter
                if (day >= 1 || q >= 80) {
                    if (sinceStart < chargeQuarters && !(day == DAYS - 1 && q >= 80)) u += chargeKW / 4
                    else if (sinceStart == chargeQuarters) u += chargeKW / 8 // stops mid-quarter
                }
                // Dishwasher at 21:00 for 1.5 h.
                if (q in 84..89) u += 0.5
                // A heater cycling 15 min on, 15 min off between 13 and 16.
                if (hour in 13..15 && q % 2 == 0) u += 0.5
                usage[s] = u
                spot[s] = spot(hour, day)
            }
            return EnergyData(usage, spot, PriceSetup(supplierOrePerKWh = 5.0))
        }

        val car = Car.from(EVModel.catalog[0], homeChargerKW = 2.3) // Tesla Model Y Long Range, takes at most 11 kW
    }

    @Test
    fun slowChargesFoundAcrossMidnight() {
        val d = data()
        val to = Time.addDays(DAYS, from)
        val found = SlowCharges.find(d, from, to, 2.3)
        // 13 whole nights (the first night ends on 14 Dec at 06:00; the last evening has no charge).
        assertEquals(13, found.size)
        for (s in found) {
            assertEquals(20, Time.hourOfDay(s.start))
            assertTrue("charge ${s.kWh}", s.kWh in 22.0..26.5)
            assertTrue(s.end - s.start in 41..44)
        }
        // The dishwasher during the charge is the house's, not the car's: capped at the charger's power.
        assertTrue(found.all { it.kWh < 2.3 / 4 * 1.1 * (it.end - it.start) + 1e-9 })
    }

    @Test
    fun theUsualSearchMissesThem() {
        val d = data()
        val to = Time.addDays(DAYS, from)
        assertTrue(CarAnalysis.chargeSessions(d, from, to).isEmpty())
        assertEquals(13, CarAnalysis.chargeSessions(d, from, to, slowKW = 2.3).size)
    }

    @Test
    fun noChargesWithoutACar() {
        val d = data(chargeKW = 0.0)
        assertTrue(SlowCharges.find(d, from, Time.addDays(DAYS, from), 2.3).isEmpty())
    }

    @Test
    fun upgradeSavesByUsingTheCheapHours() {
        val d = data()
        val now = Time.addDays(DAYS, from)
        val stats = CarAnalysis.stats(d, car, DAYS, { car.id }, now)
        assertEquals(13, stats.sessions.size)
        assertEquals(DAYS, stats.days)
        val up = ChargerUpgrade.of(d, car, stats)
        assertNotNull(up)
        up!!
        // The car takes at most 11 kW, so a 22 kW charger adds nothing and is left out.
        assertEquals(listOf(11.0), up.options.map { it.kW })
        val o = up.options[0]
        assertTrue(o.cost < up.cost)
        // Each night's 23 kWh fit in the 4 cheap hours (01–05) at 11 kW.
        for (s in stats.sessions) {
            val c = ChargerUpgrade.cheapest(d, s, 11.0)!!
            assertTrue(c < s.cost)
        }
        assertEquals(up.saving(o) * 365 / DAYS, up.perYear(o), 1e-9)
    }

    @Test
    fun cheapestFillsTheCheapestQuartersFirst() {
        val d = data()
        val s = SlowCharges.find(d, from, Time.addDays(DAYS, from), 2.3)[0]
        val c = ChargerUpgrade.cheapest(d, s, 11.0)!!
        val prices = (s.start until s.end).map { d.price(it)!! }.sorted()
        var left = s.kWh
        var want = 0.0
        for (p in prices) {
            val k = minOf(2.75, left)
            want += k * p
            left -= k
            if (left <= 0) break
        }
        assertEquals(want, c, 1e-9)
    }

    @Test
    fun noUpgradeForAFastCharger() {
        val d = data()
        val fast = car.copy(chargeKW = 11.0)
        val stats = CarAnalysis.stats(d, fast, DAYS, { fast.id }, Time.addDays(DAYS, from))
        assertNull(ChargerUpgrade.of(d, fast, stats))
    }

    @Test
    fun customCarGetsBothSizes() {
        val d = data()
        val custom = car.copy(make = "Other", model = "Car")
        val stats = CarAnalysis.stats(d, custom, DAYS, { custom.id }, Time.addDays(DAYS, from))
        val up = ChargerUpgrade.of(d, custom, stats)!!
        assertEquals(listOf(11.0, 22.0), up.options.map { it.kW })
        assertNull(up.carLimitKW)
        assertFalse(up.options[0].limited)
        assertTrue(up.saving(up.options[1]) >= up.saving(up.options[0]) - 1e-9)
    }

    @Test
    fun insightsCountThemAsCarCharging() {
        val d = data()
        val now = Time.addDays(DAYS, from)
        val plain = Analysis.insights(d, DAYS, now)
        assertTrue(plain.events.none { it.kind == LoadEvent.Kind.CAR })
        val withCar = Analysis.insights(d, DAYS, now, slowChargeKW = 2.3)
        assertTrue(withCar.events.count { it.kind == LoadEvent.Kind.CAR } >= 13)
        // The heater's short on/off steps are not a car.
        assertTrue(withCar.events.filter { Time.hourOfDay(it.start) in 13..15 }.none { it.kind == LoadEvent.Kind.CAR })
    }

    /** The numbers the iOS app's check prints for the same house (tools/charger-check/golden.txt). */
    @Test
    fun golden() {
        val text = render()
        java.io.File("build/charger-golden.txt").writeText(text) // CI shows it, to copy into the iOS app's check
        val file = java.io.File("../tools/charger-check/golden.txt")
        if (file.exists()) assertEquals(file.readText(), text)
    }

    private fun render(): String = buildString {
        val d = data()
        val to = Time.addDays(DAYS, from)
        for (s in SlowCharges.find(d, from, to, 2.3)) {
            appendLine("%d %d %.4f %.4f %d %.4f".format(java.util.Locale.ROOT, s.start, s.end, s.kWh, s.cost, s.bestStart, s.bestCost))
        }
        val stats = CarAnalysis.stats(d, car, DAYS, { car.id }, to)
        val up = ChargerUpgrade.of(d, car.copy(make = "Other"), stats)!!
        appendLine("%d %d %.4f".format(java.util.Locale.ROOT, up.charges, up.days, up.cost))
        for (o in up.options) appendLine("%.1f %.1f %.4f %.4f".format(java.util.Locale.ROOT, o.kW, o.effectiveKW, o.cost, up.perYear(o)))
    }
}
