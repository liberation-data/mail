package org.liberationdata.mail.summaries

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LanguageTest {
    @Test
    fun `a language is known by its letters, where they are its own`() {
        assertEquals(Language.JAPANESE, Language.of(listOf("会場は7月10日と7月17日のどちらかが空いています。", "OK, thanks")))
        assertEquals(Language.CHINESE, Language.of(listOf("地点还是老茶馆。大家方便吗？")))
        assertEquals(Language.KOREAN, Language.of(listOf("도서관 강당이 좋겠습니다.")))
        assertEquals(Language.GREEK, Language.of(listOf("Καλημέρα σε όλους")))
        assertNull(Language.of(listOf("Hello all, 田中さん will come", "")))
        assertEquals(Language.RUSSIAN, Language.of(listOf("Нужно починить крышу до осени, но они свободны только в сентябре.")))
        assertNull(Language.of(listOf("Потрібно полагодити дах до осені, але вони вільні лише у вересні.")), "Ukrainian")
        assertNull(Language.of(listOf("Трябва да поправим покрива до есента, но те са свободни само през септември.")), "Bulgarian")
        assertNull(Language.of(listOf("42 !")))
    }

    @Test
    fun `one in Latin letters is known by its commonest words, and one not here isn't named`() {
        assertEquals(Language.ENGLISH, Language.of(listOf("Shall we do the hut walk on 14 March? I can book it, and you can drive.")))
        assertEquals(Language.FRENCH, Language.of(listOf("Le barbecue est cassé, je peux en emprunter un à mon frère. Je m'occupe aussi du syndic, il me répond dimanche.")))
        assertEquals(Language.GERMAN, Language.of(listOf("Ich bin für Nord. Im Juni ist bei uns Umzug, da wäre das Treppenhaus ohnehin belegt.")))
        assertEquals(Language.SPANISH, Language.of(listOf("La cena es el viernes en casa de Marta. ¿Quién se ocupa de las mesas? No está claro que las del club nos sirvan.")))
        assertEquals(Language.ITALIAN, Language.of(listOf("La cena è venerdì, il cortile non è ancora prenotato. Chi porta le sedie? Ho due tavoli della nonna, ma sono piccoli per gli ospiti.")))
        assertEquals(Language.PORTUGUESE, Language.of(listOf("O jantar é na sexta, mas a sala ainda não está reservada. Eu levo as mesas; quem fala com o porteiro do prédio?")))
        assertEquals(Language.DUTCH, Language.of(listOf("Het eten is op vrijdag, maar de zaal is nog niet geboekt. Ik neem een tafel mee; wie belt met de beheerder?")))
        assertNull(Language.of(listOf("Middagen er på fredag, men vi har ikke fået svar fra udlejeren endnu. Jeg tager to borde med, og Lars spørger sin bror om grillen.")), "Danish")
        assertNull(Language.of(listOf("Kolacja jest w piątek, ale sala nie jest jeszcze zarezerwowana. Kto zadzwoni do dozorcy?")), "Polish")
        assertNull(Language.of(listOf("Vielen Dank!")), "too little to tell")
    }

    @Test
    fun `names in other letters don't make it another language`() {
        assertTrue(Language.JAPANESE.wrote("Ada Moreauさんが会場を予約しました。田中さんの返事を待っています。"))
        assertTrue(Language.CHINESE.wrote("读书会改到6月27日，李明周五前回复。"))
        assertFalse(Language.JAPANESE.wrote("展期定为7月17日，费用6万円。海报由田中负责。"))
        assertFalse(Language.KOREAN.wrote("The library hall is booked."))
        assertTrue(Language.RUSSIAN.wrote("Павел спросит у Олега."), "too short to have every letter")
        assertFalse(Language.RUSSIAN.wrote("The group decided to hire Олег to repair the roof."))
        assertTrue(Language.FRENCH.wrote("Repas des voisins : Marc emprunte un barbecue."))
        assertFalse(Language.FRENCH.wrote("The meal is now set for 4 July. You have two tables, and Marc will borrow a barbecue."))
        assertFalse(Language.FRENCH.wrote("展期定为7月17日，费用6万円。"))
    }
}
