package io.github.ravivarmachaluvadi.reviewbuddy.changes

/**
 * A changed file as a row shows it: its [name], then a short [place] in grey, e.g. `ClusterMapper.xml` in
 * `dolphinscheduler-dao › mapper` for `dolphinscheduler-dao/src/main/resources/org/apache/dolphinscheduler/dao/mapper/`.
 * A full path that long pushed the tool window wide or was cut off; the full path stays in the tooltip and in "Copy as
 * Text".
 *
 * The place is the module (the folder just before `src`, if it has one) and the folder the file is in. A path without
 * `src` shows its first and last folder; a file at the root has no place.
 */
data class ShortPath(val name: String, val place: String) {

    /** `OrderService.java  order`, or just the name. */
    val text: String get() = if (place.isEmpty()) name else "$name  $place"

    companion object {
        fun of(path: String): ShortPath {
            val parts = path.split('/').filter(String::isNotEmpty)
            val name = parts.lastOrNull() ?: path
            val folders = parts.dropLast(1)
            if (folders.isEmpty()) return ShortPath(name, "")
            val src = folders.indexOf("src")
            val module = when {
                src > 0 -> folders[src - 1]
                src == 0 -> ""
                else -> folders.first()
            }
            val place = listOf(module, folders.last()).filter(String::isNotEmpty).distinct().joinToString(" › ")
            return ShortPath(name, place)
        }

        /**
         * Every path's short form, files with the same name and place told apart (phase 4g-3): #18919's English and
         * Chinese upgrade notes were both `incompatible.md  docs › upgrade`. Alike ones get the first folder where their
         * paths differ, in path order (`docs › en › upgrade`, `docs › zh › upgrade`), again until all differ; if single
         * folders can't do it (a folder name repeated), each shows every folder it is in. Other files keep [of].
         */
        fun all(paths: Collection<String>): Map<String, ShortPath> {
            val result = LinkedHashMap<String, ShortPath>()
            for ((short, alike) in paths.distinct().groupBy(::of)) {
                if (alike.size == 1) {
                    result[alike.single()] = short
                    continue
                }
                val places = alike.map(::Place)
                tellApart(places, 0)
                places.forEach { result[it.path] = ShortPath(short.name, it.text) }
            }
            return result
        }

        /** Adds the first folder at or after [from] where [places] differ, then goes on with those still alike. */
        private fun tellApart(places: List<Place>, from: Int) {
            if (places.size < 2) return
            for (index in from until places.maxOf { it.folders.size }) {
                if (places.map { it.folders.getOrNull(index) }.distinct().size == 1) continue
                places.forEach { if (index < it.folders.size) it.shown += index }
                places.groupBy { it.text }.values.forEach { tellApart(it, index + 1) }
                return
            }
            places.forEach { it.everyFolder = true }
        }

        /** One of the alike files: which of its folders the place shows, by position. */
        private class Place(val path: String) {
            val folders: List<String> = path.split('/').filter(String::isNotEmpty).dropLast(1)
            val shown: MutableSet<Int> = sortedSetOf<Int>().apply {
                val src = folders.indexOf("src")
                when {
                    src > 0 -> add(src - 1)
                    src < 0 && folders.isNotEmpty() -> add(0)
                }
                if (folders.isNotEmpty()) add(folders.size - 1)
            }
            var everyFolder = false
            val text: String get() = (if (everyFolder) folders else shown.map(folders::get)).joinToString(" › ")
        }

        /**
         * The build module a file is in: the folder just before `src`, e.g. `dolphinscheduler-task-api`. Null when the
         * path starts at `src` (a one-module repository) or has no `src` folder.
         */
        fun module(path: String): String? {
            val folders = path.split('/').filter(String::isNotEmpty).dropLast(1)
            val src = folders.indexOf("src")
            return if (src > 0) folders[src - 1] else null
        }
    }
}
