package com.majidkabir.stromplus.core

import java.time.Instant
import kotlin.math.max
import kotlin.math.min

/**
 * Charges from a slow charger: a normal socket or a small box at 1.4–3.7 kW. They are too small for the usual
 * search (a big, short step), so they are found by their own shape: a long, steady step of about the charger's
 * power above the house's always-on level, often across midnight.
 */
object SlowCharges {
    /** Shortest charge counted: 2 hours. */
    const val MIN_QUARTERS = 8
    /** Smallest charge counted, in kWh from the wall. */
    const val MIN_KWH = 3.0
    /** Charger power (kW) below which the car's charges are looked for this way. */
    const val SLOW_KW = 6.0

    /** Charges of about `kW` between two instants, priced per 15 minutes. */
    fun find(data: EnergyData, from: Instant, to: Instant, kW: Double): List<ChargeSession> {
        val (slots, extra) = extraOverBase(data, from, to)
        val n = slots.size
        val q = kW / 4 // kWh in a quarter at full power
        val on = 0.6 * q
        val edge = 0.4 * q
        val out = mutableListOf<ChargeSession>()
        var i = 0
        while (i < n) {
            if (!(extra[i] >= on)) {
                i++
                continue
            }
            var j = i
            // One quiet quarter inside a charge is allowed (the car pausing, or a meter reading on the edge).
            while (j + 1 < n && (extra[j + 1] >= on || (j + 2 < n && extra[j + 2] >= on && !extra[j + 1].isNaN()))) j++
            // A charge rarely starts or stops on a quarter: half-full quarters on each side belong to it.
            val a = if (i > 0 && extra[i - 1] >= edge) i - 1 else i
            val b = if (j + 1 < n && extra[j + 1] >= edge) j + 1 else j
            val inner = (i..j).map { extra[it] }
            val steady = inner.count { it >= on && it <= 1.6 * q } >= 0.7 * inner.size
            val median = inner.sorted()[inner.size / 2]
            val profile = (a..b).map { k -> extra[k].let { if (it.isNaN()) 0.0 else min(max(0.0, it), 1.1 * q) } }
            val kWh = profile.sum()
            val prices = (a..b).map { data.price(slots[it]) }
            if (j - i + 1 >= MIN_QUARTERS && kWh >= MIN_KWH && steady && median <= 1.6 * q && prices.all { it != null }) {
                val first = slots[a]
                val cost = profile.zip(prices) { k, p -> k * p!! }.sum()
                val (bestStart, bestCost) = bestStart(data, first, profile, cost)
                out += ChargeSession(first, slots[b] + 1, kWh, cost, bestStart, bestCost)
            }
            i = max(j, b) + 1
        }
        return out
    }

    /** kWh above the day's always-on level for every quarter in [from, to); NaN where the day or the quarter is unknown. */
    private fun extraOverBase(data: EnergyData, from: Instant, to: Instant): Pair<List<Slot>, DoubleArray> {
        val slots = mutableListOf<Slot>()
        val extra = mutableListOf<Double>()
        var day = Time.startOfDay(from)
        while (day.isBefore(to)) {
            val next = Time.addDays(1, day)
            val daySlots = Time.slots(day, next).toList()
            val use = daySlots.map { data.usage[it] }
            val known = use.filterNotNull().sorted()
            val base = if (known.size >= daySlots.size - 8) known[known.size / 5] else null
            for ((k, s) in daySlots.withIndex()) {
                slots += s
                val u = use[k]
                extra += if (base != null && u != null) u - base else Double.NaN
            }
            day = next
        }
        return slots to extra.toDoubleArray()
    }

    /** The same charge at the cheapest start within 12 hours either side, as for other runs. */
    private fun bestStart(data: EnergyData, first: Slot, profile: List<Double>, cost: Double): Pair<Slot, Double> {
        var bestStart = first
        var bestCost = cost
        for (shift in -48..48) {
            if (shift == 0) continue
            var c = 0.0
            var ok = true
            for ((k, kwh) in profile.withIndex()) {
                val p = data.price(first + shift + k)
                if (p == null) {
                    ok = false
                    break
                }
                c += kwh * p
            }
            if (ok && c < bestCost - 0.005) {
                bestCost = c
                bestStart = first + shift
            }
        }
        return bestStart to bestCost
    }
}

/** What the same charges would have cost with a faster home charger. */
data class ChargerUpgrade(
    /** What the car charges at now. */
    val nowKW: Double,
    /** The most the car itself takes on AC, when the model is known. */
    val carLimitKW: Double?,
    val charges: Int,
    /** Days of meter data the charges come from. */
    val days: Int,
    /** What the charges cost. */
    val cost: Double,
    val options: List<Option>,
) {
    /** A charger of `kW`; the car takes `effectiveKW` of it. `cost` is what the same charges would have cost. */
    data class Option(val kW: Double, val effectiveKW: Double, val cost: Double) {
        val limited: Boolean get() = effectiveKW < kW - 0.05
    }

    fun saving(o: Option): Double = max(0.0, cost - o.cost)
    fun perYear(o: Option): Double = if (days > 0) saving(o) * 365 / days else 0.0

    companion object {
        val SIZES = listOf(11.0, 22.0)

        /**
         * Each charge's kWh put in its cheapest quarters at the faster charger's power, within the hours it charged
         * (the car was surely plugged in then). Charging losses and the charger's own price are left out.
         */
        fun of(data: EnergyData, car: Car, stats: CarStats): ChargerUpgrade? {
            if (stats.sessions.isEmpty() || stats.days <= 0) return null
            val limit = EVModel.catalog.firstOrNull { it.make == car.make && it.model == car.model }?.acKW
            val options = SIZES.map { kW ->
                val eff = min(kW, limit ?: kW)
                Option(kW, eff, stats.sessions.sumOf { cheapest(data, it, eff) ?: it.cost })
            }.filter { it.effectiveKW > car.chargeKW + 0.5 }.distinctBy { it.effectiveKW } // 22 kW on an 11 kW car is the 11 kW answer
            if (options.isEmpty()) return null
            return ChargerUpgrade(car.chargeKW, limit, stats.sessions.size, stats.days, stats.cost, options)
        }

        /** The charge's kWh at `kW` in the cheapest quarters of the time it charged; null if a price is missing. */
        fun cheapest(data: EnergyData, s: ChargeSession, kW: Double): Double? {
            val prices = (s.start until s.end).map { data.price(it) ?: return null }.sorted()
            val cap = kW / 4
            var left = s.kWh
            var cost = 0.0
            for (p in prices) {
                if (left <= 0) break
                val k = min(cap, left)
                cost += k * p
                left -= k
            }
            return if (left > 1e-9) null else cost
        }
    }
}
