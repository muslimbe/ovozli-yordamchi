package uz.ovoz.yordamchi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uz.ovoz.yordamchi.tools.Contact
import uz.ovoz.yordamchi.tools.ContactMatcher
import uz.ovoz.yordamchi.tools.MatchKind

class ContactMatcherTest {

    private val contacts = listOf(
        Contact(1, "Алишер ака", "+998900000001"),
        Contact(2, "Ali", "+998900000002"),
        Contact(3, "Ali aka", "+998900000003"),
        Contact(4, "Shahzoda", "+998900000004"),
        Contact(5, "Xasan Toshkent", "+998900000005"),
        Contact(6, "Отабек", "+998900000006"),
        Contact(7, "Dilnoza opa", "+998900000007"),
    )

    private fun names(query: String) = ContactMatcher.find(query, contacts).map { it.contact.name }

    @Test
    fun `Latin query with a case suffix finds a Cyrillic contact`() {
        val matches = ContactMatcher.find("Alisher akaga", contacts)
        assertEquals("Алишер ака", matches.first().contact.name)
        assertTrue(matches.first().exact)
    }

    @Test
    fun `exact name ranks above a longer one and look-alikes are left out`() {
        assertEquals(listOf("Ali", "Ali aka"), names("Aliga"))
    }

    @Test
    fun `a look-alike is not offered beside the real match`() {
        val two = listOf(Contact(1, "Ali aka", "+998900000001"), Contact(2, "Vali", "+998900000002"))
        assertEquals(listOf("Ali aka"), ContactMatcher.find("Ali", two).map { it.contact.name })
        assertEquals(listOf("Vali"), ContactMatcher.find("Valiga", two).map { it.contact.name })
    }

    @Test
    fun `each match says whether it is the same name, a longer name or a look-alike`() {
        val two = listOf(Contact(1, "Ali aka", "+998900000001"), Contact(2, "Vali", "+998900000002"))
        fun kind(query: String) = ContactMatcher.find(query, two).single().kind

        assertEquals(MatchKind.EXACT, kind("Ali akaga"))
        assertEquals(MatchKind.PARTIAL, kind("Ali"))
        assertEquals(MatchKind.SIMILAR, kind("Valli"))
    }

    @Test
    fun `look-alikes are offered when the name itself is not found`() {
        assertEquals(listOf("Алишер ака"), names("Alish"))
    }

    @Test
    fun `a name that only looks like it has a suffix still matches`() {
        assertEquals("Shahzoda", names("Shahzoda").first())
        assertEquals("Shahzoda", names("Shahzodaga").first())
    }

    @Test
    fun `x and h spellings match`() {
        assertEquals("Xasan Toshkent", names("Hasan").first())
    }

    @Test
    fun `a small recognition error still matches but is not exact`() {
        val match = ContactMatcher.find("Otabekk", contacts).first()
        assertEquals("Отабек", match.contact.name)
        assertFalse(match.exact)
    }

    @Test
    fun `unknown name returns nothing`() {
        assertTrue(names("Bahodir").isEmpty())
        assertTrue(names("").isEmpty())
    }
}
