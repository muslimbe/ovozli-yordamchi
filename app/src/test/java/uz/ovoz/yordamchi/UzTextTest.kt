package uz.ovoz.yordamchi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uz.ovoz.yordamchi.text.UzText

class UzTextTest {

    @Test
    fun `key is the same for Cyrillic and Latin spellings`() {
        assertEquals("kodir aka", UzText.key("Қодир ака"))
        assertEquals("kodir aka", UzText.key("Qodir aka"))
        assertEquals("kodir aka", UzText.key("Kodir  Aka!"))
    }

    @Test
    fun `key drops apostrophes of every kind`() {
        assertEquals("oglim", UzText.key("O'g'lim"))
        assertEquals("oglim", UzText.key("Oʻgʻlim"))
        assertEquals("oglim", UzText.key("Ўғлим"))
    }

    @Test
    fun `key folds x and h`() {
        assertEquals(UzText.key("Hasan"), UzText.key("Xasan"))
        assertEquals(UzText.key("Hasan"), UzText.key("Ҳасан"))
        assertEquals(UzText.key("Hasan"), UzText.key("Хасан"))
    }

    @Test
    fun `case suffix is stripped only when a stem remains`() {
        assertEquals("alisher", UzText.stripCaseSuffix("alisherga"))
        assertEquals("otabek", UzText.stripCaseSuffix("otabekka"))
        assertEquals("dilnoza", UzText.stripCaseSuffix("dilnozaning"))
        assertNull(UzText.stripCaseSuffix("olga"))
        assertNull(UzText.stripCaseSuffix("alisher"))
    }

    @Test
    fun `Russian voice fallback uses Russian letters only`() {
        assertEquals("кунгирок", UzText.toCyrillicForRussianVoice("qo'ng'iroq"))
        assertEquals("яхши, эшитаман.", UzText.toCyrillicForRussianVoice("Yaxshi, eshitaman."))
    }
}
