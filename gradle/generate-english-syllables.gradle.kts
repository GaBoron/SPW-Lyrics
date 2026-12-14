// From the repository root:
// ./gradlew -I gradle/generate-english-syllables.gradle.kts generateEnglishSyllables
// This is an explicit maintenance task; builds consume the checked-in offline dictionary.
import java.net.URI
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale
import java.util.zip.GZIPOutputStream

val cmuUrl =
    "https://raw.githubusercontent.com/cmusphinx/cmudict/74790861f652b15e4ac49015a90074ad62a27690/cmudict.dict"
val mobyUrl =
    "https://raw.githubusercontent.com/Hyneman/moby-project/672f6bdca054c42d375f065ffee87e8ceba0c242/moby/mhyph/mhyph.txt"
val wordPattern = Regex("[a-z]+")
val phoneSeparator = Regex("\\s+")
val suffixes = listOf("s", "es", "d", "ed", "ing", "ly")
val spokenDivisions = listOf("ba-na-na", "beau-ti-fully", "choco-late", "eve-ry", "rhy-thm", "to-ge-ther")

fun openSource(file: String?, url: String, charset: Charset) = if (file != null) {
    Files.newBufferedReader(Path.of(file), charset)
} else {
    URI(url).toURL().openConnection().apply {
        connectTimeout = 30_000
        readTimeout = 90_000
    }.getInputStream().bufferedReader(charset)
}

fun choose(candidates: Sequence<List<String>>, counts: Set<Int>): List<String>? =
    if (counts == setOf(1)) null
    else candidates.filter { it.size in counts }.distinct().take(2).toList().singleOrNull()

gradle.rootProject {
    val cmuFile = providers.gradleProperty("syllableCmudict")
    val mobyFile = providers.gradleProperty("syllableMoby")
    val dictionary = layout.projectDirectory.file("src/main/resources/syllables/en-us.txt.gz")
    tasks.register("generateEnglishSyllables") {
        group = "build setup"
        description = "Regenerate the English timing syllable dictionary from pinned sources"
        doLast {
            val pronunciations = linkedMapOf<String, MutableSet<Int>>()
            openSource(cmuFile.orNull, cmuUrl, Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    val word = line.substringBefore(' ').substringBefore('(')
                    if (wordPattern.matches(word)) {
                        // In ARPABET a stress digit marks a vowel nucleus, including unstressed ones.
                        val count = line.substringAfter(' ', "").substringBefore(" #")
                            .split(phoneSeparator).count { it.lastOrNull()?.isDigit() == true }
                        pronunciations.getOrPut(word) { linkedSetOf() }.add(count)
                    }
                }
            }

            val spellings = mutableMapOf<String, MutableSet<List<String>>>()
            openSource(mobyFile.orNull, mobyUrl, Charset.forName("x-MacRoman")).useLines { lines ->
                lines.forEach { line ->
                    val pieces = line.lowercase(Locale.ROOT).split('•')
                    if (pieces.size > 1 && pieces.all(wordPattern::matches)) {
                        spellings.getOrPut(pieces.joinToString("")) { mutableSetOf() }.add(pieces)
                    }
                }
            }

            val divisions = sortedMapOf<String, List<String>>()
            pronunciations.forEach { (word, counts) ->
                choose(spellings[word].orEmpty().asSequence(), counts)?.let { divisions[word] = it }
            }
            spokenDivisions.forEach { spelling ->
                val pieces = spelling.split('-')
                val word = pieces.joinToString("")
                check(pieces.size in pronunciations[word].orEmpty()) { "Pronunciation does not support ${spelling}" }
                divisions[word] = pieces
            }

            // Only reuse verified stem boundaries and still require the inflected pronunciation.
            val stems = divisions.toMutableMap()
            pronunciations.filterValues { it == setOf(1) }.keys.forEach { stems[it] = listOf(it) }
            pronunciations.forEach { (word, counts) ->
                if (word !in divisions && counts.all { it > 1 }) {
                    val variants = sequence {
                        for (suffix in suffixes) {
                            if (!word.endsWith(suffix)) continue
                            val stem = stems[word.dropLast(suffix.length)] ?: continue
                            yield(stem.dropLast(1) + (stem.last() + suffix))
                            yield(stem + suffix)
                        }
                    }
                    choose(variants, setOf(counts.first()))?.let { divisions[word] = it }
                }
            }

            val output = dictionary.asFile.toPath()
            Files.createDirectories(output.parent)
            val pending = Files.createTempFile(output.parent, output.fileName.toString(), ".pending")
            try {
                GZIPOutputStream(Files.newOutputStream(pending)).bufferedWriter(Charsets.US_ASCII).use { writer ->
                    divisions.values.forEach { writer.appendLine(it.joinToString("-")) }
                }
                Files.move(pending, output, REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(pending)
            }
            logger.lifecycle("${divisions.size} pronunciation-checked entries, ${Files.size(output)} bytes")
        }
    }
}
