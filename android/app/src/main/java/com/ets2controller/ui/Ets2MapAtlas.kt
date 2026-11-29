package com.ets2controller.ui

import kotlin.math.abs

data class Ets2CityCoord(
    val name: String,
    val x: Float,
    val z: Float
)

data class ScheduleDelta(
    val label: String,
    val minutes: Int,
    val isLate: Boolean,
    val isEarly: Boolean
)

private val WEEK_DAYS = arrayOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")

/** Formats ETS2 game.time (minutes since day 0 00:00) into ETS2-style "Sat 8:15". */
fun formatEts2GameClock(gameTimeMin: Int): String {
    if (gameTimeMin <= 0) return "\u2014"
    val dayIdx = (gameTimeMin / 1440).mod(7)
    val rem = gameTimeMin.mod(1440)
    val hour = rem / 60
    val min = rem % 60
    return "%s %d:%02d".format(WEEK_DAYS[dayIdx], hour, min)
}

/** Formats signed minute delta against planned arrival time. */
fun computeScheduleDelta(plannedMin: Int, compareMin: Int): ScheduleDelta? {
    if (plannedMin <= 0 || compareMin <= 0) return null
    val diff = compareMin - plannedMin
    return when {
        diff > 2 -> ScheduleDelta("+${diff} min", diff, isLate = true, isEarly = false)
        diff < -2 -> ScheduleDelta("${diff} min", diff, isLate = false, isEarly = true)
        else -> ScheduleDelta("on time", diff, isLate = false, isEarly = false)
    }
}

/**
 * Lightweight offline atlas of major ETS2 / DLC / Coach hub cities in ETS2 world coordinates (X East/West, Z North/South).
 */
object Ets2MapAtlas {
    val cities: List<Ets2CityCoord> = listOf(
        // UK & Ireland
        Ets2CityCoord("London", -39300f, -7000f),
        Ets2CityCoord("Dover", -33200f, -3800f),
        Ets2CityCoord("Birmingham", -44500f, -15500f),
        Ets2CityCoord("Manchester", -45000f, -22000f),
        Ets2CityCoord("Edinburgh", -45800f, -35000f),
        // Benelux & Northern France
        Ets2CityCoord("Calais", -30100f, -2800f),
        Ets2CityCoord("Lille", -26200f, 1200f),
        Ets2CityCoord("Brussels", -22500f, 200f),
        Ets2CityCoord("Antwerp", -22200f, -2900f),
        Ets2CityCoord("Rotterdam", -21400f, -6600f),
        Ets2CityCoord("Amsterdam", -20200f, -9700f),
        Ets2CityCoord("Luxembourg", -17300f, 7500f),
        Ets2CityCoord("Paris", -30400f, 11800f),
        Ets2CityCoord("Reims", -24100f, 9900f),
        Ets2CityCoord("Metz", -18300f, 11800f),
        Ets2CityCoord("Strasbourg", -13600f, 14800f),
        Ets2CityCoord("Lyon", -22200f, 29400f),
        Ets2CityCoord("Bordeaux", -42800f, 33600f),
        Ets2CityCoord("Marseille", -21600f, 44200f),
        Ets2CityCoord("Nantes", -43200f, 18900f),
        // Germany & Denmark
        Ets2CityCoord("Duisburg", -14400f, -4000f),
        Ets2CityCoord("Cologne", -14200f, -800f),
        Ets2CityCoord("Dusseldorf", -14900f, -2600f),
        Ets2CityCoord("Dortmund", -12500f, -4500f),
        Ets2CityCoord("Osnabruck", -10400f, -8200f),
        Ets2CityCoord("Bremen", -7600f, -13300f),
        Ets2CityCoord("Hamburg", -2500f, -15500f),
        Ets2CityCoord("Kiel", -1900f, -20300f),
        Ets2CityCoord("Hannover", -3800f, -7900f),
        Ets2CityCoord("Berlin", 12300f, -8900f),
        Ets2CityCoord("Magdeburg", 5400f, -6200f),
        Ets2CityCoord("Leipzig", 8000f, -2000f),
        Ets2CityCoord("Dresden", 13600f, -1000f),
        Ets2CityCoord("Kassel", -5600f, -2000f),
        Ets2CityCoord("Frankfurt", -9200f, 4600f),
        Ets2CityCoord("Mannheim", -10400f, 8900f),
        Ets2CityCoord("Stuttgart", -7700f, 12900f),
        Ets2CityCoord("Nurnberg", 1700f, 9400f),
        Ets2CityCoord("Munich", 5400f, 16500f),
        // Alpine & Italy
        Ets2CityCoord("Zurich", -9500f, 21100f),
        Ets2CityCoord("Bern", -13500f, 23200f),
        Ets2CityCoord("Geneva", -19100f, 27800f),
        Ets2CityCoord("Innsbruck", 4900f, 22400f),
        Ets2CityCoord("Salzburg", 11800f, 19800f),
        Ets2CityCoord("Vienna", 24500f, 14600f),
        Ets2CityCoord("Graz", 22400f, 23100f),
        Ets2CityCoord("Milan", -6200f, 32600f),
        Ets2CityCoord("Turin", -11700f, 34900f),
        Ets2CityCoord("Venice", 6300f, 32900f),
        Ets2CityCoord("Bologna", 1900f, 39600f),
        Ets2CityCoord("Rome", 7800f, 52600f),
        Ets2CityCoord("Naples", 15900f, 59400f),
        // Central & Eastern Europe
        Ets2CityCoord("Prague", 16700f, 5600f),
        Ets2CityCoord("Brno", 24500f, 9400f),
        Ets2CityCoord("Bratislava", 27900f, 14800f),
        Ets2CityCoord("Budapest", 36100f, 19200f),
        Ets2CityCoord("Debrecen", 41744f, 17306f),
        Ets2CityCoord("Szczecin", 16800f, -14800f),
        Ets2CityCoord("Poznan", 25200f, -10400f),
        Ets2CityCoord("Wroclaw", 24800f, -2600f),
        Ets2CityCoord("Warsaw", 38600f, -10500f),
        Ets2CityCoord("Gdansk", 31600f, -22500f),
        Ets2CityCoord("Krakow", 35800f, 1900f),
        // Scandinavia & Baltics
        Ets2CityCoord("Copenhagen", 9300f, -26500f),
        Ets2CityCoord("Malmo", 11700f, -27100f),
        Ets2CityCoord("Gothenburg", 8800f, -38400f),
        Ets2CityCoord("Oslo", 4500f, -49700f),
        Ets2CityCoord("Stockholm", 28500f, -46000f),
        Ets2CityCoord("Helsinki", 51600f, -51600f),
        Ets2CityCoord("Tallinn", 51600f, -45600f),
        Ets2CityCoord("Riga", 48800f, -33700f),
        Ets2CityCoord("Vilnius", 52200f, -20600f),
        // Iberia & Balkans / Greece
        Ets2CityCoord("Barcelona", -34900f, 53600f),
        Ets2CityCoord("Madrid", -53100f, 59100f),
        Ets2CityCoord("Lisbon", -73800f, 64600f),
        Ets2CityCoord("Zagreb", 24600f, 29400f),
        Ets2CityCoord("Belgrade", 39800f, 34400f),
        Ets2CityCoord("Bucharest", 56400f, 36600f),
        Ets2CityCoord("Sofia", 49500f, 44400f),
        Ets2CityCoord("Istanbul", 67200f, 51200f),
        Ets2CityCoord("Thessaloniki", 49600f, 55800f),
        Ets2CityCoord("Athens", 52800f, 68600f)
    )

    fun findByName(rawName: String?): Ets2CityCoord? {
        if (rawName.isNullOrBlank()) return null
        val q = rawName.trim().lowercase()
        cities.firstOrNull { it.name.lowercase() == q }?.let { return it }
        return cities.firstOrNull { q.contains(it.name.lowercase()) || it.name.lowercase().contains(q) }
    }

    fun nearestCity(x: Float, z: Float): Ets2CityCoord? {
        if (x == 0f && z == 0f) return null
        return cities.minByOrNull { abs(it.x - x) + abs(it.z - z) }
    }
}
