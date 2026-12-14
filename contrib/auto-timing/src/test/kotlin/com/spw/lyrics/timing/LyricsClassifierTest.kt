package com.spw.lyrics.timing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LyricsClassifierTest {
    @Test
    fun `classifies empty and blank as NO_LYRICS`() {
        assertEquals(LyricsCategory.NO_LYRICS, LyricsClassifier.classify(null).category)
        assertEquals(LyricsCategory.NO_LYRICS, LyricsClassifier.classify("   \n\t ").category)
        assertEquals(LyricsCategory.NO_LYRICS, LyricsClassifier.classify("[ti:Test]\n[ar:Artist]").category)
    }

    @Test
    fun `classifies instrumental keywords and empty-singing timed lyrics as INSTRUMENTAL`() {
        assertEquals(LyricsCategory.INSTRUMENTAL, LyricsClassifier.classify("[00:00.00]纯音乐，请欣赏").category)
        assertEquals(LyricsCategory.INSTRUMENTAL, LyricsClassifier.classify("Instrumental").category)
        assertEquals(
            LyricsCategory.INSTRUMENTAL,
            LyricsClassifier.classify("[ti:BGM]\n[00:01.00]作词：无\n[00:05.00]此歌曲为没有填词的纯音乐").category
        )
    }

    @Test
    fun `classifies plain multiline text as UNSYNCED_TEXT`() {
        val plain = """
            作词：测试
            第一句没有时间轴的歌词
            第二句没有时间轴的歌词
            第三句没有时间轴的歌词
        """.trimIndent()
        assertEquals(LyricsCategory.UNSYNCED_TEXT, LyricsClassifier.classify(plain).category)
    }

    @Test
    fun `classifies line synced lyrics with translations without diluting into word synced`() {
        val lrc = """
            [ti:Sample]
            [ar:Singer]
            [00:10.00]作词：Author
            [00:12.00][01:12.00]夜空に光る星
            [00:12.00]夜空中闪耀的星星
            [00:12.00]yozora ni hikaru hoshi
            [00:16.50]君の声を探して
            [00:16.50]寻找着你的声音
        """.trimIndent()
        val result = LyricsClassifier.classify(lrc)
        assertEquals(LyricsCategory.LINE_SYNCED, result.category)
        assertEquals(3, result.singingGroupCount)
        assertEquals(0, result.wordSyncedGroupCount)
    }

    @Test
    fun `classifies word synced SPL and enhanced LRC with 60 percent threshold`() {
        val spl = """
            [00:01.000]你<00:01.300>好<00:01.600>世<00:01.900>界<00:02.400>
            [00:01.000]Hello world
            [00:03.000]我<00:03.400>爱<00:03.800>音<00:04.100>乐<00:04.600>
            [00:03.000]I love music
            [00:05.000]普通逐行句
        """.trimIndent()
        val res = LyricsClassifier.classify(spl)
        // 3 个时间戳组中 2 组是逐字（66.7% >= 60%），同时间戳翻译行不稀释分母
        assertEquals(LyricsCategory.WORD_SYNCED, res.category)
        assertEquals(3, res.singingGroupCount)
        assertEquals(2, res.wordSyncedGroupCount)

        val bracketLrc = "[00:01.00]Hel[00:01.30]lo [00:01.60]world[00:02.00]"
        assertEquals(LyricsCategory.WORD_SYNCED, LyricsClassifier.classify(bracketLrc).category)
    }

    @Test
    fun `classifies TTML word timed and line timed documents`() {
        val wordTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml">
              <body><div>
                <p begin="00:01.000" end="00:03.000"><span begin="00:01.000" end="00:02.000">Hi</span><span begin="00:02.000" end="00:03.000">there</span></p>
              </div></body>
            </tt>
        """.trimIndent()
        val cls = LyricsClassifier.classify(wordTtml)
        assertTrue(cls.isTtml)
        assertEquals(LyricsCategory.WORD_SYNCED, cls.category)

        val lineTtml = """
            <tt xmlns="http://www.w3.org/ns/ttml">
              <body><div>
                <p begin="00:01.000" end="00:03.000">Plain line</p>
              </div></body>
            </tt>
        """.trimIndent()
        assertEquals(LyricsCategory.LINE_SYNCED, LyricsClassifier.classify(lineTtml).category)
    }

    @Test
    fun `parses line synced into IR preserving headers, translations, romanizations, and metadata`() {
        val raw = """
            [ti:Song Title]
            [ar:Artist Name]
            [offset:100]
            [00:01.00]作词：Someone
            [00:05.00]君と見た空
            [00:05.00]kimi to mita sora
            [00:05.00]与你同望的天空
            [00:10.00]
        """.trimIndent()

        val doc = LyricsClassifier.parseLineSyncedToIr(raw)
        assertEquals("Song Title", doc.headers["ti"])
        assertEquals("Artist Name", doc.headers["ar"])
        assertEquals("100", doc.headers["offset"])
        assertEquals(2, doc.lines.size)

        assertTrue(doc.lines[0].isMetadataLine)
        assertFalse(doc.lines[1].isMetadataLine)
        assertEquals(5_000L, doc.lines[1].startMs)
        assertEquals(10_000L, doc.lines[1].endMs)
        assertEquals(listOf("与你同望的天空"), doc.lines[1].translations)
        assertEquals(listOf("kimi to mita sora"), doc.lines[1].romanizations)
    }

    @Test
    fun `parses TTML input into IR preserving metadata, translations, and romanizations`() {
        val ttml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <tt xmlns="http://www.w3.org/ns/ttml" xmlns:ttm="http://www.w3.org/ns/ttml#metadata" xmlns:amll="http://www.example.com/ns/amll" xml:space="preserve">
              <head><metadata>
                <ttm:title>Airplane</ttm:title>
                <ttm:agent type="person"><ttm:name>JJ</ttm:name></ttm:agent>
                <amll:meta key="album" value="Album X" />
              </metadata></head>
              <body><div>
                <p begin="00:12.340" end="00:15.600"><span begin="00:12.340" end="00:13.500">你</span><span begin="00:13.500" end="00:15.600">好</span><span ttm:role="x-translation">Hello</span><span ttm:role="x-roman">ni hao</span></p>
              </div></body>
            </tt>
        """.trimIndent()

        val doc = LyricsClassifier.parseLineSyncedToIr(ttml)
        assertEquals("Airplane", doc.headers["ti"])
        assertEquals("JJ", doc.headers["ar"])
        assertEquals("Album X", doc.headers["al"])
        assertEquals(1, doc.lines.size)
        assertEquals(12_340L, doc.lines[0].startMs)
        assertEquals(15_600L, doc.lines[0].endMs)
        assertEquals("你好", doc.lines[0].plainText)
        assertEquals(listOf("Hello"), doc.lines[0].translations)
        assertEquals(listOf("ni hao"), doc.lines[0].romanizations)
    }

    @Test
    fun `detects colon-gated credit lines without misclassifying singing lyrics`() {
        assertTrue(LyricsClassifier.isMetadataLine("配唱制作 : 许环良"))
        assertTrue(LyricsClassifier.isMetadataLine("吉他 : Jamie Wilson"))
        assertTrue(LyricsClassifier.isMetadataLine("OP : JFJ Productions Corp."))
        assertTrue(LyricsClassifier.isMetadataLine("录音室：Blue Moon Studio"))
        assertFalse(LyricsClassifier.isMetadataLine("吉他声在夜里轻轻响起"))
        assertFalse(LyricsClassifier.isMetadataLine("钢琴弹奏着我们的故事"))
    }
}
