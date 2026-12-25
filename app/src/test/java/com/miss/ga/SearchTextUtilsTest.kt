package com.miss.ga

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.buildAnnotatedString
import com.miss.ga.data.util.SearchTextUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchTextUtilsTest {

    @Test
    fun normalizesPersianAndArabicLetters() {
        assertTrue(SearchTextUtils.containsNormalized("كارت بانكي شما", "کارت بانکی"))
        assertTrue(SearchTextUtils.containsNormalized("کارت بانکی شما", "كارت بانكي"))
        assertTrue(SearchTextUtils.containsNormalized("آماده ارسال است", "اماده"))
        assertTrue(SearchTextUtils.containsNormalized("ساعت و دقيقه", "دقیقه"))
        assertTrue(SearchTextUtils.containsNormalized("مؤسسه مالی", "موسسه"))
    }

    @Test
    fun normalizesDigitsAcrossScripts() {
        assertTrue(SearchTextUtils.containsNormalized("کد تایید: ۴۸۳۹۲۰", "483920"))
        assertTrue(SearchTextUtils.containsNormalized("Code: 483920", "۴۸۳۹۲۰"))
        assertTrue(SearchTextUtils.containsNormalized("رمز: ٤٨٣٩٢٠", "۴۸۳۹۲۰"))
        assertTrue(SearchTextUtils.containsNormalized("+989123456789", "۰۹۱۲۳۴۵۶۷۸۹".substring(1)))
    }

    @Test
    fun handlesZwnjAndWhitespaceEquivalence() {
        assertTrue(SearchTextUtils.containsNormalized("این پیام حذف می‌شود", "می شود"))
        assertTrue(SearchTextUtils.containsNormalized("این پیام حذف می شود", "می‌شود"))
        assertTrue(SearchTextUtils.containsNormalized("این پیام حذف می‌شود", "میشود"))
        assertTrue(SearchTextUtils.containsNormalized("این پیام حذف می\u200Dشود", "میشود"))
        // Persian space-separated query matches joined form even when text contains no ZWNJ
        assertTrue(SearchTextUtils.containsNormalized("این پیام حذف میشود", "می شود"))
        assertTrue(SearchTextUtils.containsNormalized("خوش‌آمدید", "خوش آمدید"))
        // Should not falsely collapse ordinary spaces between Latin words
        assertFalse(SearchTextUtils.containsNormalized("hello world", "helloworld"))
    }

    @Test
    fun stripsArabicDiacriticsAndTatweel() {
        assertTrue(SearchTextUtils.containsNormalized("سَـــلَامْ عَلَيْكُمْ", "سلام علیکم"))
        assertTrue(SearchTextUtils.containsNormalized("بِسْمِ اللهِ", "بسم الله"))
    }

    @Test
    fun findMatchSpansMapsAccurateOriginalIndices() {
        val text = "سَلام كد: ۴۸۳۹۲۰ و کد: 483920"
        val spans = SearchTextUtils.findMatchSpans(text, "483920")
        assertEquals(2, spans.size)
        assertEquals("۴۸۳۹۲۰", text.substring(spans[0].start, spans[0].end))
        assertEquals("483920", text.substring(spans[1].start, spans[1].end))
    }

    @Test
    fun findMatchSpansSafeAgainstTurkishCapitalI() {
        val text = "İSTANBUL trip confirmation code 1234"
        val spans = SearchTextUtils.findMatchSpans(text, "confirmation")
        assertEquals(1, spans.size)
        assertEquals("confirmation", text.substring(spans[0].start, spans[0].end))
    }

    @Test
    fun escapesSqlLikeWildcards() {
        assertEquals("50\\% off\\_now\\\\deal", SearchTextUtils.escapeLikePattern("50% off_now\\deal"))
    }

    @Test
    fun buildLikeVariantsProducesDeduplicatedCappedVariants() {
        val variants = SearchTextUtils.buildLikeVariants("کد ۴۸۳")
        assertTrue(variants.isNotEmpty())
        assertTrue(variants.size <= 12)
        assertTrue(variants.contains("کد ۴۸۳"))
        assertTrue(variants.any { it.contains("483") })
        assertTrue(variants.any { it.contains("٤٨٣") })
        assertTrue(variants.any { it.contains("كد") })
        assertEquals(variants.size, variants.distinct().size)
    }

    @Test
    fun buildLikeVariantsHandlesAlefMaddaDiacriticsWawHamzaAndZwnj() {
        val alefVariants = SearchTextUtils.buildLikeVariants("اماده")
        assertTrue("Expected Alef-Madda variant in $alefVariants", alefVariants.contains("آماده"))

        val maddaVariants = SearchTextUtils.buildLikeVariants("آماده")
        assertTrue("Expected plain Alef variant in $maddaVariants", maddaVariants.contains("اماده"))

        val diacriticVariants = SearchTextUtils.buildLikeVariants("سَـــلام")
        assertTrue("Expected stripped diacritics/tatweel variant in $diacriticVariants", diacriticVariants.contains("سلام"))

        val hamzaVariants = SearchTextUtils.buildLikeVariants("مؤسسه")
        assertTrue("Expected normalized waw variant in $hamzaVariants", hamzaVariants.contains("موسسه"))

        val zwnjVariants = SearchTextUtils.buildLikeVariants("کد می‌رود ۴۸۳")
        assertTrue("Expected space ZWNJ variant in $zwnjVariants", zwnjVariants.any { it.contains("می رود") })
        assertTrue("Expected joined ZWNJ variant in $zwnjVariants", zwnjVariants.any { it.contains("میرود") })
    }

    @Test
    fun toArabicIndicDigitsConvertsLatinAndPersian() {
        assertEquals("٤٨٣٩٢٠", SearchTextUtils.toArabicIndicDigits("483920"))
        assertEquals("٤٨٣٩٢٠", SearchTextUtils.toArabicIndicDigits("۴۸۳۹۲۰"))
    }

    @Test
    fun extractSnippetWindowCentersOnLateMatch() {
        val prefix = "This is a very long introductory banking message that talks about various terms and conditions before the important part. "
        val target = "Verification OTP 991122 "
        val suffix = "expires in two minutes. Do not share it with anyone."
        val body = prefix + target + suffix

        val snippet = SearchTextUtils.extractSnippetWindow(body, "991122", maxChars = 70, leadingContext = 20)
        assertTrue("Snippet should contain match: $snippet", snippet.contains("991122"))
        assertTrue("Snippet should start with ellipsis: $snippet", snippet.startsWith("…"))
        assertTrue("Snippet should end with ellipsis: $snippet", snippet.endsWith("…"))
    }

    @Test
    fun applySearchHighlightsPreservesExistingLinkAnnotations() {
        val url = "https://example.com/verify"
        val source = buildAnnotatedString {
            append("Open ")
            val start = length
            append(url)
            addLink(LinkAnnotation.Url(url), start, length)
            append(" for code 5544")
        }

        val highlighted = SearchTextUtils.applySearchHighlights(
            source = source,
            query = "5544",
            highlightBackground = Color.Yellow
        )
        assertEquals(source.text, highlighted.text)
        assertEquals(1, highlighted.getLinkAnnotations(0, highlighted.length).size)
        assertTrue(highlighted.spanStyles.any { it.item.background == Color.Yellow })
    }

    @Test
    fun recentSearchesDeduplicateNormalizeAndCap() {
        var list = emptyList<String>()
        list = SearchTextUtils.addRecentSearch(list, "a") // too short, ignored
        assertTrue(list.isEmpty())

        list = SearchTextUtils.addRecentSearch(list, "کارت")
        list = SearchTextUtils.addRecentSearch(list, "Bank")
        list = SearchTextUtils.addRecentSearch(list, "كارت") // equivalent Persian/Arabic -> moves to front
        assertEquals(listOf("كارت", "Bank"), list)

        for (i in 1..15) {
            list = SearchTextUtils.addRecentSearch(list, "term$i")
        }
        assertEquals(10, list.size)
        assertEquals("term15", list.first())
    }

    @Test
    fun recentSearchesSerializeRoundTrip() {
        val original = listOf("کد تایید", "09123456789", "invoice")
        val raw = SearchTextUtils.serializeRecentSearches(original)
        assertEquals(original, SearchTextUtils.deserializeRecentSearches(raw))
        assertEquals(emptyList<String>(), SearchTextUtils.deserializeRecentSearches(""))
        assertEquals(emptyList<String>(), SearchTextUtils.deserializeRecentSearches(null))
    }

    @Test
    fun buildHighlightedTextMatchesEmptyAndNormalQueries() {
        val empty = SearchTextUtils.buildHighlightedText("Hello", "", Color.Cyan)
        assertEquals(AnnotatedString("Hello"), empty)

        val matched = SearchTextUtils.buildHighlightedText("کد ۴۸۳۹", "4839", Color.Cyan)
        assertEquals(1, matched.spanStyles.size)
        assertEquals("۴۸۳۹", matched.text.substring(matched.spanStyles[0].start, matched.spanStyles[0].end))
    }

    @Test
    fun extractSnippetWindowHandlesNewlinesAndMatchAtVeryEnd() {
        val body = "\n\nIntro line\n\n\n   " + "filler word ".repeat(15) + "FINAL_TOKEN"
        val snippet = SearchTextUtils.extractSnippetWindow(body, "FINAL_TOKEN", maxChars = 60, leadingContext = 20)
        assertTrue(snippet.contains("FINAL_TOKEN"))
        assertTrue(snippet.startsWith("…"))
        assertFalse(snippet.contains("\n"))
        assertFalse(snippet.contains("  "))
    }

    @Test
    fun extractSnippetWindowCollapsesWhitespaceRuns() {
        val body = "Hello\n\n\n\t\t   World   from   Misga"
        val snippet = SearchTextUtils.extractSnippetWindow(body, "World", maxChars = 100)
        assertEquals("Hello World from Misga", snippet)
    }
}
