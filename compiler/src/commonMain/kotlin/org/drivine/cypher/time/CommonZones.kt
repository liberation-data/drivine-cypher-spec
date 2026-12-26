package org.drivine.cypher.time

/**
 * Time zones by name, as Neo4j reads them: the zones and rules of the IANA database Neo4j's JVM holds ([ZoneTables], generated
 * on that JVM by gen/TzData.java), read alike on every target, the JVM's too, so a zone's offset is Neo4j's whatever JVM, Node or
 * Python a library runs on (liberation-data/drivine-cypher-spec#255). It answers what `java.time.zone.ZoneRules` answers over
 * the same rules: a zone's offset at an instant, and the offsets a local moment may have in it, none in the hour a zone skips and
 * two in the hour it repeats.
 */
internal object CommonZones {

    /** The IANA database's release the tables are of. */
    const val VERSION: String = ZoneTables.VERSION

    private val zones: Map<String, Int> by lazy {
        ZoneTables.ZONES.split(' ').associate { entry -> entry.substringBefore('=') to entry.substringAfter('=').toInt(36) }
    }

    private val byLowerCase: Map<String, String> by lazy { zones.keys.associateBy { it.lowercase() } }

    /** Each line's rules, read once when first asked for: `lazy`, so threads that ask at once read the same. */
    private val parsed: Array<Lazy<Rules>> = Array(ZoneTables.RULES.size) { line -> lazy { Rules.of(ZoneTables.RULES[line]) } }

    /** Every zone's id, as the database writes it. */
    val ids: Set<String> get() = zones.keys

    /**
     * The id of the zone [name] names, as the database writes it, read in any case as Neo4j reads it (`europe/stockholm` is
     * `Europe/Stockholm`); a link is its own id (`US/Eastern`). Null where the database holds no such zone.
     */
    fun id(name: String): String? = if (name in zones) name else byLowerCase[name.lowercase()]

    /** The rules of the zone whose id is [id], as [id] gives it; null where there is none. */
    fun rules(id: String): Rules? {
        val line = zones[id] ?: return null
        return parsed[line].value
    }

    /** A change of a zone's offset: at the epoch second [at], from [before] to [after], each in seconds. */
    data class Change(val at: Long, val before: Int, val after: Int) {
        /** Whether the clocks go forward, so that a local moment of the hour skipped has no offset. */
        val gap: Boolean get() = after > before
    }

    /**
     * A change a zone makes each year after its last explicit one: in [month], on the day [dayOfMonth] (counted back from the
     * month's end where it is negative, -1 its last day) or the first [dayOfWeek] on or after it (on or before it where
     * [dayOfMonth] is negative; 0 for none), at [second] of the day (86400 for the day's end), read as [definition] gives:
     * `U` UTC, `W` the wall clock before the change, `S` the standard offset.
     */
    data class Yearly(
        val month: Int, val dayOfMonth: Int, val dayOfWeek: Int, val second: Int, val definition: Char,
        val standard: Int, val before: Int, val after: Int,
    ) {
        /** The change this rule makes in [year]. */
        fun change(year: Long): Change {
            var day = if (dayOfMonth < 0) {
                epochDay(year, month, CommonTime.lengthOfMonth(year.toInt(), month) + 1 + dayOfMonth)
            } else {
                epochDay(year, month, dayOfMonth)
            }
            if (dayOfWeek != 0) {
                val current = dayOfWeek(day)
                day += if (dayOfMonth < 0) -(current - dayOfWeek).mod(7) else (dayOfWeek - current).mod(7)
            }
            val local = day * 86400 + second
            val wall = when (definition) {
                'U' -> local + before
                'S' -> local + before - standard
                else -> local
            }
            return Change(wall - before, before, after)
        }
    }

    /**
     * A zone's rules: its offset before its first change, its changes in order, and the changes it makes each year after them.
     * As in `java.time`, the yearly rules are read only after an explicit change: a zone of none is at [initial] always.
     */
    class Rules(val initial: Int, val changes: List<Change>, val yearly: List<Yearly>) {

        /** The offset after the last explicit change, the yearly rules' years are found by. */
        private val lastOffset: Int = changes.lastOrNull()?.after ?: initial

        /**
         * The changes the yearly rules make in [year], in order. Worked out each time, not kept: a year is a few sums, and a
         * cache of every year a statement names would grow for the life of the process, and be written by threads at once.
         */
        fun changesOf(year: Long): List<Change> = yearly.map { it.change(year) }

        /** The year the local date of the epoch second [at], at the last explicit offset, is in. */
        private fun yearAt(at: Long): Long = yearOf((at + lastOffset).floorDiv(86400L))

        /** The offset, in seconds, the zone is at the epoch second [at]. */
        fun offsetAt(at: Long): Int {
            if (yearly.isNotEmpty() && changes.isNotEmpty() && at > changes.last().at) {
                val inYear = changesOf(yearAt(at))
                for (change in inYear) if (at < change.at) return change.before
                return inYear.last().after
            }
            val next = firstAfter(at)
            return if (next == 0) initial else changes[next - 1].after
        }

        /** The index of the first explicit change made after the epoch second [at], by binary search; their count where none is. */
        private fun firstAfter(at: Long): Int {
            var lo = 0
            var hi = changes.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (changes[mid].at <= at) lo = mid + 1 else hi = mid
            }
            return lo
        }

        /**
         * The changes that a local moment around [local], seconds since 1970-01-01T00:00 of the wall clock, may fall on or
         * between: each change within two days of it either way, explicit or of a year's rules.
         */
        private fun changesAround(local: Long): List<Change> {
            val from = local - 2 * 86400L - 18 * 3600L
            val to = local + 2 * 86400L + 18 * 3600L
            val explicit = buildList {
                var i = firstAfter(from - 1)
                while (i < changes.size && changes[i].at <= to) add(changes[i++])
            }
            if (yearly.isEmpty() || changes.isEmpty() || to <= changes.last().at) return explicit
            val first = yearAt(from)
            val last = yearAt(to)
            val made = (first..last).flatMap { changesOf(it) }.filter { it.at in from..to && it.at > changes.last().at }
            return explicit + made
        }

        /**
         * The offsets the local moment [local] (seconds since 1970-01-01T00:00 of the wall clock) may have in this zone, the
         * earlier first: one, or two in an hour the zone repeats, or none in an hour it skips ([gapAt]).
         */
        fun validOffsets(local: Long): List<Int> {
            val candidates = LinkedHashSet<Int>()
            candidates.add(offsetAt(local - 18 * 3600L))
            for (change in changesAround(local)) { candidates.add(change.before); candidates.add(change.after) }
            candidates.add(offsetAt(local + 18 * 3600L))
            return candidates.filter { offsetAt(local - it) == it }.sortedBy { local - it }
        }

        /** The change whose skipped hour the local moment [local] falls in; null where it falls in none. */
        fun gapAt(local: Long): Change? = changesAround(local).firstOrNull { it.gap && local >= it.at + it.before && local < it.at + it.after }

        companion object {
            /** The rules a line of [ZoneTables.RULES] holds: see gen/TzData.java. */
            fun of(line: String): Rules {
                val (initialText, changesText, yearlyText) = line.split(';')
                val initial = initialText.toInt(36)
                var at = 0L
                var before = initial
                val changes = if (changesText.isEmpty()) emptyList() else changesText.split(' ').mapIndexed { i, entry ->
                    val step = entry.substringBefore(':').toLong(36)
                    at = if (i == 0) step else at + step
                    val after = entry.substringAfter(':').toInt(36)
                    Change(at, before, after).also { before = after }
                }
                val yearly = if (yearlyText.isEmpty()) emptyList() else yearlyText.split(' ').map { entry ->
                    val f = entry.split(',')
                    Yearly(f[0].toInt(36), f[1].toInt(36), f[2].toInt(36), f[3].toInt(36), f[4][0], f[5].toInt(36), f[6].toInt(36), f[7].toInt(36))
                }
                return Rules(initial, changes, yearly)
            }
        }
    }

    // ----- The proleptic Gregorian calendar, as java.time counts it -----

    /** Days since 1970-01-01 of [year]-[month]-[day]. */
    fun epochDay(year: Long, month: Int, day: Int): Long {
        val y = if (month <= 2) year - 1 else year
        val era = y.floorDiv(400L)
        val yoe = y - era * 400
        val mp = (month + 9) % 12
        val doy = (153 * mp + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }

    /** The year the day [epochDay] days since 1970-01-01 is in. */
    fun yearOf(epochDay: Long): Long {
        val z = epochDay + 719468
        val era = z.floorDiv(146097L)
        val doe = z - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val month = if (mp < 10) mp + 3 else mp - 9
        return yoe + era * 400 + if (month <= 2) 1 else 0
    }

    /** The ISO day of the week of the day [epochDay] days since 1970-01-01: 1 for Monday to 7 for Sunday. */
    fun dayOfWeek(epochDay: Long): Int = (epochDay + 3).mod(7L).toInt() + 1
}
