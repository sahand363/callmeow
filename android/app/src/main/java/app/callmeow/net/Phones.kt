package app.callmeow.net

import android.content.Context
import android.telephony.TelephonyManager
import java.util.Locale

/**
 * Phone numbers in full international form (+<country code><number>), so the server never
 * has to guess a country. The country code comes from the SIM, then the network, then the
 * phone's region (0.5.0); before this every number typed with a leading 0 got +98.
 */
object Phones {
    // ISO region -> calling code, from libphonenumber's metadata
    private const val TABLE =
        "AC247,AD376,AE971,AF93,AG1,AI1,AL355,AM374,AO244,AR54,AS1,AT43,AU61,AW297,AX358,AZ994,BA387,BB1," +
        "BD880,BE32,BF226,BG359,BH973,BI257,BJ229,BL590,BM1,BN673,BO591,BQ599,BR55,BS1,BT975,BW267,BY375," +
        "BZ501,CA1,CC61,CD243,CF236,CG242,CH41,CI225,CK682,CL56,CM237,CN86,CO57,CR506,CU53,CV238,CW599,CX61," +
        "CY357,CZ420,DE49,DJ253,DK45,DM1,DO1,DZ213,EC593,EE372,EG20,EH212,ER291,ES34,ET251,FI358,FJ679,FK500," +
        "FM691,FO298,FR33,GA241,GB44,GD1,GE995,GF594,GG44,GH233,GI350,GL299,GM220,GN224,GP590,GQ240,GR30," +
        "GT502,GU1,GW245,GY592,HK852,HN504,HR385,HT509,HU36,ID62,IE353,IL972,IM44,IN91,IO246,IQ964,IR98," +
        "IS354,IT39,JE44,JM1,JO962,JP81,KE254,KG996,KH855,KI686,KM269,KN1,KP850,KR82,KW965,KY1,KZ7,LA856," +
        "LB961,LC1,LI423,LK94,LR231,LS266,LT370,LU352,LV371,LY218,MA212,MC377,MD373,ME382,MF590,MG261,MH692," +
        "MK389,ML223,MM95,MN976,MO853,MP1,MQ596,MR222,MS1,MT356,MU230,MV960,MW265,MX52,MY60,MZ258,NA264," +
        "NC687,NE227,NF672,NG234,NI505,NL31,NO47,NP977,NR674,NU683,NZ64,OM968,PA507,PE51,PF689,PG675,PH63," +
        "PK92,PL48,PM508,PR1,PS970,PT351,PW680,PY595,QA974,RE262,RO40,RS381,RU7,RW250,SA966,SB677,SC248," +
        "SD249,SE46,SG65,SH290,SI386,SJ47,SK421,SL232,SM378,SN221,SO252,SR597,SS211,ST239,SV503,SX1,SY963," +
        "SZ268,TA290,TC1,TD235,TG228,TH66,TJ992,TK690,TL670,TM993,TN216,TO676,TR90,TT1,TV688,TW886,TZ255," +
        "UA380,UG256,US1,UY598,UZ998,VA39,VC1,VE58,VG1,VI1,VN84,VU678,WF681,WS685,XK383,YE967,YT262,ZA27," +
        "ZM260,ZW263,"

    val byRegion: Map<String, String> by lazy {
        TABLE.split(',').filter { it.length > 2 }.associate { it.take(2) to it.drop(2) }
    }

    /** Every calling code, longest first, to find the code at the start of a full number. */
    private val codes: List<String> by lazy { byRegion.values.toSet().sortedByDescending { it.length } }

    /** A short list for the picker: one region per code, the phone's own first. */
    fun choices(ctx: Context): List<Pair<String, String>> {
        val mine = guessRegion(ctx)
        return byRegion.entries
            .map { it.key to it.value }
            .sortedWith(compareBy({ it.first != mine }, { Locale("", it.first).displayCountry }))
    }

    fun regionName(region: String): String = Locale("", region).displayCountry.ifBlank { region }

    /** Flag emoji for a two-letter region. */
    fun flag(region: String): String =
        if (region.length != 2) "" else region.uppercase().map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")

    fun guessRegion(ctx: Context): String {
        val tm = ctx.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        val candidates = listOfNotNull(
            runCatching { tm?.simCountryIso }.getOrNull(),
            runCatching { tm?.networkCountryIso }.getOrNull(),
            Locale.getDefault().country,
        )
        return candidates.map { it.uppercase() }.firstOrNull { it in byRegion } ?: "US"
    }

    /** The calling code at the start of a full number (+98912... -> 98), or null. */
    fun codeOf(full: String): String? {
        val d = full.removePrefix("+")
        if (!full.startsWith("+")) return null
        return codes.firstOrNull { d.startsWith(it) }
    }

    /**
     * What the user typed, as +<code><number>:
     * "+1 312..." and "00 1 312..." keep their own code; "0912..." drops the trunk 0;
     * a number that already starts with the code and is long enough isn't given it twice.
     */
    fun full(input: String, code: String): String {
        val t = input.trim()
        val digits = t.filter { it.isDigit() }
        if (t.startsWith("+")) return "+$digits"
        if (digits.startsWith("00")) return "+" + digits.drop(2)
        if (code.isEmpty()) return digits
        var national = digits
        if (national.startsWith("0") && code != "39") national = national.trimStart('0')
        else if (national.startsWith(code) && digits.length >= 11 && digits.length - code.length >= 9) national = national.drop(code.length)
        return "+$code$national"
    }

    /** The code to use for numbers this user types later (adding friends): their own number's. */
    fun myCode(ctx: Context): String = codeOf(Prefs.myPhone) ?: byRegion[guessRegion(ctx)] ?: ""
}
