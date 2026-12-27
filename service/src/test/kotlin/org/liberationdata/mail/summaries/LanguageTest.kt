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
        assertNull(Language.of(listOf("Здравейте, срещата е в петък у Марта. Господин Быков каза, че залата е свободна и че можем да влезем следобед, но първо трябва да му се обадим.")), "Bulgarian, with a Russian's name")
        assertEquals(Language.THAI, Language.of(listOf("ห้องประชุมว่างวันศุกร์ ใครจะโทรหาผู้ดูแล")))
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
    fun `one near to one here isn't named as it`() {
        val near = mapOf(
            "Galician" to "Ola a todos, chegou o orzamento do tellado e é máis caro do que pensabamos. A Marta di que a sala está libre o sábado. Eu levo as mesas e o Paulo leva as cadeiras. Quen fala co porteiro? Non sei se o veremos antes da festa.",
            "Catalan" to "La Marta diu que la sala és lliure el dissabte. Jo porto les taules i en Pere porta les cadires. Qui parla amb el porter? No sé si el veurem abans de la festa.",
            "Catalan, with more of the words Spanish has too" to "Hola a tots, ha arribat el pressupost de la teulada i és més car del que pensàvem. No sé si el podem pagar amb el que queda a la caixa de la comunitat. La Marta diu que el paleta pot venir el dilluns o el dimarts. Si us sembla bé, li dic que vingui el dimarts a la tarda.",
            "Danish" to "Det er en god idé. Vi kan tage en bil, og de andre kan tage toget. Er I med? Så er vi der før de lukker, en time eller to.",
            "Norwegian" to "Er det noen som kan hente nøkkelen i dag? Jeg er i Bergen til i morgen, og de stenger i ettermiddag. Vi må ha den før vi kan begynne i kjelleren.",
            "Swedish" to "Kan du hämta nyckeln i dag? Jag är i Malmö till i morgon, och de stänger i eftermiddag. Vi måste ha den i kväll om vi ska börja i källaren.",
            "Afrikaans" to "Dit is nie seker of die water in die huis werk nie. Ek was gister daar en die man van die winkel is nog besig. Is jy more in die dorp?",
            "Romanian" to "Am o întrebare: se poate muta întâlnirea de luni? Ana e la Cluj și nu ajunge la timp. De la gară până la noi e o oră, iar trenul de seară se oprește la Sibiu.",
            "Belarusian" to "Трэба адрамантаваць дах да восені, але яны вольныя толькі ў верасні. Хто можа патэлефанаваць і спытаць пра цану?",
            "Serbian" to "Треба да поправимо кров до јесени, али они су слободни тек у септембру. Ко може да их позове?",
            "Macedonian" to "Треба да го поправиме покривот до есен, но тие се слободни дури во септември. Кој може да им се јави?",
        )
        for ((name, text) in near) assertNull(Language.of(listOf(text)), name)
    }

    @Test
    fun `links, addresses and a table's letters are no words, nor other letters than the mail's`() {
        val links = (1..12).joinToString("\n") { "https://www.example.com/a/o/page-$it" }
        assertNull(Language.of(listOf("Three pages are broken:\n$links")))
        assertNull(Language.of(listOf("Please add these people:\n" + listOf("ana", "ben", "cleo", "dan", "eva", "finn").joinToString("\n") { "$it@example.com" })))
        assertNull(Language.of(listOf("Room | Seats\nA | 12\nA | 14\nB | 9\nA | 7\nA | 30")))
        assertEquals(Language.JAPANESE, Language.of(listOf("会場の写真はこちらです。$links")))
        assertEquals(Language.ENGLISH, Language.of(listOf("Can you look at the plan and tell me what you think of it? It is here, and I will send the rest: $links")))
    }

    @Test
    fun `Chinese that quotes some Japanese isn't Japanese`() {
        val chinese = "我们下个月去京都旅行，酒店已经预订了，三个晚上，两个房间。李明负责买火车票，王芳负责联系餐厅。大家请在周五之前确认护照号码。"
        assertEquals(Language.CHINESE, Language.of(listOf(chinese, "谢谢のり子")))
        assertNull(Language.of(listOf(chinese, "酒店回复：ご予約ありがとうございます。")))
    }

    @Test
    fun `an answer with many names in Latin letters is still in its language, and one all in other letters isn't`() {
        assertTrue(Language.JAPANESE.wrote("KubernetesクラスタをAWSからGoogle Cloudへ移行。"))
        assertTrue(Language.RUSSIAN.wrote("Kubernetes переносят в Google Cloud."))
        assertTrue(Language.RUSSIAN.wrote("План: https://docs.example.com/shared/plans/2027/summer"), "a link's letters are no language's")
        assertFalse(Language.JAPANESE.wrote("田中さん booked the library hall."))
        assertFalse(Language.ENGLISH.wrote("Павел спросит у Олега."))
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
