package com.hinata.app

import android.net.Uri

sealed class ParsedCommand {
    object SafetyPaymentRefusal : ParsedCommand()
    data class GoodNightRoutine(
        val alarmHour: Int?,
        val alarmMinute: Int?,
        val sleepMinutes: Int,
        val raw: String
    ) : ParsedCommand()
    data class FocusModeRoutine(val timerSeconds: Int, val raw: String) : ParsedCommand()
    object MorningBriefRoutine : ParsedCommand()
    data class SetDefaultMorningAlarm(val hour: Int, val minute: Int) : ParsedCommand()
    data class SetUniversalSleepTimer(val minutes: Int) : ParsedCommand()
    object CancelUniversalSleepTimer : ParsedCommand()
    object ReadNotifications : ParsedCommand()
    data class ReplyNotification(val text: String) : ParsedCommand()
    data class ToggleFlashlight(val enable: Boolean) : ParsedCommand()
    object TakeScreenshot : ParsedCommand()
    data class AdjustVolume(val mode: String, val percent: Int = -1) : ParsedCommand()
    data class ToggleDnd(val enable: Boolean) : ParsedCommand()
    object OpenWifiPanel : ParsedCommand()
    object OpenBluetoothSettings : ParsedCommand()
    object CheckBatteryStatus : ParsedCommand()
    object TranslateOrSummarizeScreen : ParsedCommand()
    object OpenDocumentReader : ParsedCommand()
    data class ShareLastScreenshot(val targetWhatsApp: Boolean) : ParsedCommand()
    object ShareLocation : ParsedCommand()
    data class SwipeUpScroll(val gentle: Boolean = false) : ParsedCommand()
    data class SwipeDownScroll(val gentle: Boolean = false) : ParsedCommand()
    object PerformBack : ParsedCommand()
    object PerformHome : ParsedCommand()
    object PerformRecents : ParsedCommand()
    object ToggleMediaPlayPause : ParsedCommand()
    object DailyFinanceBrief : ParsedCommand()
    object RunSelfAudit : ParsedCommand()
    data class RecallMemory(val query: String) : ParsedCommand()
    data class DeleteMemory(val keyword: String, val deleteAll: Boolean) : ParsedCommand()
    data class SaveMemory(val fact: String) : ParsedCommand()
    object SaveDailyJournal : ParsedCommand()
    data class CheckWeatherAndMood(val wantsWeather: Boolean, val wantsMood: Boolean) : ParsedCommand()
    data class PlayMiniYouTube(val query: String) : ParsedCommand()
    object CloseMiniPlayer : ParsedCommand()
    data class PlayLocalMusic(val query: String, val sleepMinutes: Int, val lockScreenOnEnd: Boolean = false) : ParsedCommand()
    object StopLocalMusic : ParsedCommand()
    object NextLocalMusic : ParsedCommand()
    object PrevLocalMusic : ParsedCommand()
    object CheckLiveTime : ParsedCommand()
    object ReturnToHinataApp : ParsedCommand()
    data class ToggleWakeWord(val enable: Boolean) : ParsedCommand()
    data class CameraVisionScan(val question: String) : ParsedCommand()
    data class CopyNumber(val nameQuery: String) : ParsedCommand()
    data class CallContact(val rawDigits: String, val targetName: String) : ParsedCommand()
    object ListReminders : ParsedCommand()
    data class DeleteReminder(val keyword: String, val deleteAll: Boolean) : ParsedCommand()
    data class SetReminder(val raw: String) : ParsedCommand()
    data class CreateNote(val text: String) : ParsedCommand()
    object OpenNotesOnly : ParsedCommand()
    data class SearchPhotos(val query: String) : ParsedCommand()
    data class SetAlarm(val hour: Int, val minute: Int) : ParsedCommand()
    data class SetTimer(val seconds: Int) : ParsedCommand()
    data class GoogleSearch(val query: String) : ParsedCommand()
    data class YouTubeAction(val query: String) : ParsedCommand()
    data class ShopCart(val pkg: String, val label: String, val cartUrl: String) : ParsedCommand()
    data class ShopSearchOrOpen(val pkg: String, val label: String, val deepUrl: String, val query: String) : ParsedCommand()
    data class InAppSearch(val query: String) : ParsedCommand()
    data class OpenNamedApp(val displayName: String, val pkg: String) : ParsedCommand()
    object OpenSettings : ParsedCommand()
    data class OpenDynamicApp(val strippedName: String) : ParsedCommand()
    object NeedsAiRouter : ParsedCommand()
}

object CommandParser {

    private val GAME_PACKAGE_HINTS = listOf(
        "freefire", "garena", "pubg", "bgmi", "imobile", "activision", "codm",
        "supercell", "clash", "mobile.legends", "roblox", "minecraft",
        "ludo", "dream11", "teenpatti", "subwaysurf", "gameloft", "ea.gp"
    )

    fun isGamePackage(pkg: String): Boolean {
        val l = pkg.lowercase()
        if (l.isEmpty()) return false
        return GAME_PACKAGE_HINTS.any { l.contains(it) }
    }

    private data class ShopRule(
        val regex: Regex,
        val pkg: String,
        val label: String,
        val urlBuilder: (String) -> String
    )

    private val SHOP_RULES = listOf(
        ShopRule(
            Regex("(amazon|अमेजॉन|अमेज़ॉन|अमेजन|अमेज़न|अमेज़ॉन|अमज़ॉन|अमजॉन)", RegexOption.IGNORE_CASE),
            "in.amazon.mShop.android.shopping",
            "Amazon"
        ) { q -> "https://www.amazon.in/s?k=" + Uri.encode(q) },
        ShopRule(
            Regex("(flipkart|फ्लिपकार्ट|फ्लिपकार्ड)", RegexOption.IGNORE_CASE),
            "com.flipkart.android",
            "Flipkart"
        ) { q -> "https://www.flipkart.com/search?q=" + Uri.encode(q) },
        ShopRule(
            Regex("(myntra|मिंत्रा|मिंटरा|मंत्रा)", RegexOption.IGNORE_CASE),
            "com.myntra.android",
            "Myntra"
        ) { q -> "https://www.myntra.com/" + Uri.encode(q.replace(" ", "-")) },
        ShopRule(
            Regex("(meesho|मीशो)", RegexOption.IGNORE_CASE),
            "com.meesho.supply",
            "Meesho"
        ) { q -> "https://www.meesho.com/search?q=" + Uri.encode(q) },
        ShopRule(
            Regex("(play\\s*store|playstore|प्ले\\s*स्टोर)", RegexOption.IGNORE_CASE),
            "com.android.vending",
            "Play Store"
        ) { q -> "market://search?q=" + Uri.encode(q) },
        ShopRule(
            Regex("(google\\s*maps|maps|मैप्स)", RegexOption.IGNORE_CASE),
            "com.google.android.apps.maps",
            "Maps"
        ) { q -> "geo:0,0?q=" + Uri.encode(q) }
    )

    private val OPEN_HINTS = listOf(
        "spotify" to "com.spotify.music",
        "स्पॉटिफाई" to "com.spotify.music",
        "स्पाटिफाई" to "com.spotify.music",
        "whatsapp" to "com.whatsapp",
        "व्हाट्सएप" to "com.whatsapp",
        "वॉट्सएप" to "com.whatsapp",
        "instagram" to "com.instagram.android",
        "इंस्टाग्राम" to "com.instagram.android",
        "jiocinema" to "com.jio.media.ondemand",
        "jio cinema" to "com.jio.media.ondemand",
        "जियो सिनेमा" to "com.jio.media.ondemand",
        "hotstar" to "in.startv.hotstar",
        "हॉटस्टार" to "in.startv.hotstar",
        "netflix" to "com.netflix.mediaclient",
        "नेटफ्लिक्स" to "com.netflix.mediaclient",
        "chrome" to "com.android.chrome",
        "क्रोम" to "com.android.chrome",
        "telegram" to "org.telegram.messenger",
        "टेलीग्राम" to "org.telegram.messenger",
        "facebook" to "com.facebook.katana",
        "google pay" to "com.google.android.apps.nbu.paisa.user",
        "gpay" to "com.google.android.apps.nbu.paisa.user",
        "गूगल पे" to "com.google.android.apps.nbu.paisa.user",
        "phonepe" to "com.phonepe.app",
        "फोनपे" to "com.phonepe.app",
        "paytm" to "net.one97.paytm",
        "पेटीएम" to "net.one97.paytm"
    )

    // Hoisted Regex constants (zero per-call Regex allocations)
    private val WHITESPACE_RX = Regex("\\s+")
    private val NON_DIGITS_PLUS_RX = Regex("[^0-9+]")
    private val PROD_STRIP_EN_RX = Regex("(hinata|heena|mere\\s+liye|kya\\s+karo|tum|abhi|yahan\\s+se|yaha\\s+se|is\\s+page\\s+pe|is\\s+page\\s+par|yahan|amazon|flipkart|myntra|meesho|play\\s*store|playstore|maps|google\\s*maps|open|kholo|khol|jao|jakar|jaker|aur|pe|par|se|ka|ki|ke|ko|me|mein|koi|accha\\s+sa|acha\\s+sa|achha\\s+sa|good|best|product|search|dikhao|rakho|rakhiye|karke|karo|kar|do|please)", RegexOption.IGNORE_CASE)
    private val PROD_STRIP_HI_RX = Regex("(हीनता|हिनाता|मेरे\\s+लिए|तुम|अभी|यहाँ\\s+से|यहां\\s+से|इस\\s+पेज\\s+पे|इस\\s+पेज\\s+पर|यहाँ|यहां|अमेजन|कनाडा|इनाता|इनता|हिंटा|अमेजॉन|अमेज़ॉन|अमेज़न|अमेज़ॉन|फ्लिपकार्ट|फ्लिपकार्ड|मिंत्रा|मीशो|प्ले\\s*स्टोर|मैप्स|ओपन|खोलो|खोल|जाओ|जाकर|और|पे|पर|से|का|की|के|को|में|कोई|अच्छा\\s+सा|बढ़िया|प्रोडक्ट|सर्च|दिखाओ|रखो|रखिए|करके|करो|कर|दो)")
    private val PAYMENT_CMD_RX = Regex("(pay\\s+karo|paise\\s+bhejo|transfer\\s+karo|upi\\s+pin|send\\s+money|पैसे\\s+भेजो|पेमेंट\\s+करो|ट्रांसफर\\s+करो)", RegexOption.IGNORE_CASE)

    private val COMPOUND_CONN_RX = Regex("(\\baur\\b|\\band\\b|\\bphir\\b|\\bfir\\b|uske\\s+baad|saath\\s+mein|और|फिर|उसके\\s+बाद|साथ\\s+में)", RegexOption.IGNORE_CASE)
    private val COMPOUND_REMINDER_RX = Regex("(reminder|remind|yaad\\s*dila|रिमाइंडर|याद\\s*दिला)", RegexOption.IGNORE_CASE)
    private val COMPOUND_ALARM_RX = Regex("(alarm|timer|अलार्म|टाइमर)", RegexOption.IGNORE_CASE)
    private val COMPOUND_MEDIA_RX = Regex("(youtube|amazon|flipkart|myntra|meesho|spotify|whatsapp|instagram|song|gaana|यूट्यूब|अमेजॉन|फ्लिपकार्ट|व्हाट्सएप|सॉन्ग|गाना)", RegexOption.IGNORE_CASE)
    private val COMPOUND_CALL_RX = Regex("(call|dial|कॉल|डायल)", RegexOption.IGNORE_CASE)
    private val COMPOUND_NOTE_RX = Regex("(note|notes|notepad|journal|नोट|नोट्स|नोटपैड)", RegexOption.IGNORE_CASE)
    private val COMPOUND_MEM_RX = Regex("(yaad\\s+rakhna|memory|मेमोरी|याद\\s+रखना)", RegexOption.IGNORE_CASE)
    private val COMPOUND_WEATHER_RX = Regex("(mausam|weather|mood|मौसम|मूड)", RegexOption.IGNORE_CASE)

    private val CAMERA_VISION_RX = Regex("(camera\\s*se\\s*dekho|camera\\s*open|camera\\s*on|smart\\s*lens|google\\s*lens|object\\s*scan|scan\\s*karo|ye\\s*kya\\s*hai|yeh\\s*kya\\s*hai|dekho\\s*ye\\s*kya\\s*hai|dekho\\s*yeh\\s*kya\\s*hai|samne\\s*kya\\s*hai|iska\\s*(color|colour|rang|brand|expiry)|expiry\\s*date|kaun\\s*sa\\s*(language|brand|bhasha)|ye\\s*kaun\\s*sa\\s*language|yeh\\s*kaun\\s*sa\\s*language|iske\\s*baare\\s*mein\\s*batao|read\\s*this|color\\s*batao|colour\\s*batao|qr\\s*check|कैमरा\\s*से\\s*देखो|कैमरा\\s*ओपन|कैमरा\\s*खोलो|ये\\s*क्या\\s*है|यह\\s*क्या\\s*है|देखो\\s*ये\\s*क्या\\s*है|देखो\\s*यह\\s*क्या\\s*है|सामने\\s*क्या\\s*है|इसका\\s*(कलर|ब्रांड|एक्सपायरी)|एक्सपायरी\\s*डेट|कौन\\s*सा\\s*(लैंग्वेज|ब्रांड|भाषा)|इसके\\s*बारे\\s*में\\s*बताओ|कलर\\s*बताओ|रंग\\s*बताओ|ऑब्जेक्ट\\s*बताओ)", RegexOption.IGNORE_CASE)
    private val CANCEL_SLEEP_TIMER_RX = Regex("((sleep|media|स्लीप|गाना)\\s*timer\\s*(cancel|band|stop|hat[ao]|remove|off|कैंसल|बंद|हटा)|(cancel|hat[ao]|remove)\\s*(sleep\\s*timer|timer|टाइमर)|timer\\s*(hat[ao]|cancel|कैंसल|हटा))", RegexOption.IGNORE_CASE)
    private val UNIVERSAL_SLEEP_CUE_RX = Regex("(sleep\\s*timer|स्लीप\\s*टाइमर|screen\\s*lock|स्क्रीन\\s*लॉक|sab\\s*band|सब\\s*बंद|(?:platform|प्लेटफॉर्म|spotify|स्पॉटिफाई|youtube|यूट्यूब|युट्यूब|chrome|क्रोम|instagram|इंस्टाग्राम|jiosaavn|saavn|mx\\s*player).*(?:timer|टाइमर|sleep|स्लीप|band|बंद|lock|लॉक)|(?:timer|टाइमर|sleep|स्लीप|band|बंद|lock|लॉक).*(?:platform|प्लेटफॉर्म|spotify|स्पॉटिफाई|youtube|यूट्यूब|युट्यूब|chrome|क्रोम|instagram|इंस्टाग्राम|jiosaavn|saavn|mx\\s*player))", RegexOption.IGNORE_CASE)
    private val LOCAL_FILE_CUE_RX = Regex("(file|files|फाइल|फ़ाइल|local|लोकल|mono|मोनो|random|रैंडम|storage|स्टोरेज|offline|ऑफलाइन)", RegexOption.IGNORE_CASE)

    private val SCREEN_TRANSLATE_RX = Regex("(ise\\s*hindi\\s*(mein|me)\\s*samjhao|screen\\s*translate|is\\s*page\\s*ka\\s*(summary|matlab)|screen\\s*(ka\\s*)?summary|screen\\s*samjhao|hindi\\s*(mein|me)\\s*translate|screen\\s*padh(?:o|\\s*ke\\s*sunao)?|read\\s*(?:this\\s*)?screen|screen\\s*(?:par|pe)\\s*kya\\s*likha|इसे\\s*हिंदी\\s*में\\s*समझाओ|स्क्रीन\\s*ट्रांसलेट|इस\\s*पेज\\s*का\\s*समरी|स्क्रीन\\s*समझाओ|स्क्रीन\\s*पढ़ो|स्क्रीन\\s*पढ़\\s*के\\s*सुनाओ|स्क्रीन\\s*पर\\s*क्या\\s*लिखा)", RegexOption.IGNORE_CASE)
    private val NOTIF_READ_RX = Regex("((upar\\s*(wala|ka)|sabse\\s*upar|status\\s*bar|whatsapp|sms|telegram|naya|new|latest|kiska|koi|unread|ऊपर\\s*(वाला|का)|सबसे\\s*ऊपर|व्हाट्सएप|नया|किसका)\\s*(?:ka\\s*|ke\\s*|par\\s*|pe\\s*|का\\s*|के\\s*|पर\\s*)?(message|msg|notification|मैसेज|नोटिफिकेशन)|(message|msg|notification|मैसेज|नोटिफिकेशन)\\s*(padho|padh\\s*do|read|sunao|aaya|aaye|पढ़ो|पढ़\\s*के\\s*सुनाओ|सुनाओ|आया)|read\\s*notifications?)", RegexOption.IGNORE_CASE)
    private val NOTIF_READ_EXCLUDE_RX = Regex("(whatsapp\\s*(open|kholo)|व्हाट्सएप\\s*(ओपन|खोलो)|message\\s*(bhejo|likho|mein\\s*(bolo|likho|batao))|reply|रिप्लाई|जवाब|मैसेज\\s*(में|मे)\\s*(बोलो|लिखो|बताओ))", RegexOption.IGNORE_CASE)
    private val NOTIF_REPLY_RX = Regex("(?:reply(?:\\s+(?:karo|kar|do|de\\s*do|bhejo))?|jawab(?:\\s+(?:bhej\\s*do|bhejo|do|de\\s*do))?|message\\s*(?:reply|mein\\s*(?:bolo|likho|batao|bhejo))|रिप्लाई(?:\\s+(?:करो|कर|दो|दे\\s*दो|भेजो))?|जवाब(?:\\s+(?:भेज\\s*दो|दे\\s*दो|दो|भेजो))?|मैसेज\\s*(?:में|मे|पे|पर)\\s*(?:बोलो|लिखो|बताओ|भेजो))(?:\\s*(?:karo|kar|do|de|करो|कर|दो|कि|की|:|,|-))*(?:\\s*/\\s*(?:reply(?:\\s+(?:karo|do))?|रिप्लाई(?:\\s+(?:करो|दो))?)\\s*)?\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val NOTIF_REPLY_RECIPIENT_RX = Regex("(whatsapp|व्हाट्सएप)\\s+\\S+\\s+ko\\s+message", RegexOption.IGNORE_CASE)
    private val REPLY_FILLER_ONLY_RX = Regex("^(karo|kar|do|bhejo|bhej\\s*do|करो|कर|दो|भेजो|कि|की)$", RegexOption.IGNORE_CASE)
    private val DOC_READER_RX = Regex("(pdf\\s*(padho|read|sunao|kholo)|document\\s*(padho|read|sunao)|notes\\s*(padho|read|sunao)|पीडीएफ\\s*(पढ़ो|सुनाओ)|डॉक्यूमेंट\\s*(पढ़ो|सुनाओ)|नोट्स\\s*(पढ़ो|सुनाओ))", RegexOption.IGNORE_CASE)
    private val SHARE_SCREENSHOT_RX = Regex("((aakhiri|last|recent|आखिरी)\\s*screenshot.*(share|bhejo|send|शेयर|भेजो)|screenshot\\s*(whatsapp\\s*par\\s*|par\\s*)?(share|शेयर)\\s*(karo|kar|do)?)", RegexOption.IGNORE_CASE)
    private val SHARE_LOCATION_RX = Regex("((meri\\s*|my\\s*|अपनी\\s*)?location\\s*(share|bhejo|send|शेयर|भेजो)|लोकेशन\\s*(शेयर|भेजो))", RegexOption.IGNORE_CASE)
    private val FLASHLIGHT_RX = Regex("(flashlight|flash\\s*light|torch|फ्लैशलाइट|फ्लैश\\s*लाइट|टॉर्च)", RegexOption.IGNORE_CASE)
    private val FLASH_ON_RX = Regex("(on|chalu|start|jala|जला|चालू|ऑन)", RegexOption.IGNORE_CASE)
    private val SCREENSHOT_RX = Regex("(screenshot|screen\\s*shot|स्क्रीनशॉट)", RegexOption.IGNORE_CASE)
    private val VOLUME_WORD_RX = Regex("(volume|awaz|आवाज|वॉल्यूम|\\bmute\\b|म्यूट)", RegexOption.IGNORE_CASE)
    private val VOLUME_PCT_RX = Regex("(\\d{1,3})\\s*(%|percent|प्रतिशत)", RegexOption.IGNORE_CASE)
    private val VOLUME_FULL_RX = Regex("(full|max|100|फुल)", RegexOption.IGNORE_CASE)
    private val VOLUME_MUTE_RX = Regex("(mute|zero|silent|म्यूट|बंद)", RegexOption.IGNORE_CASE)
    private val VOLUME_DOWN_RX = Regex("(kam|low|down|ghatao|slow|कम|धीमा)", RegexOption.IGNORE_CASE)
    private val VOLUME_UP_RX = Regex("(badhao|zyada|up|high|tej|बढ़ाओ|तेज|ज्यादा)", RegexOption.IGNORE_CASE)
    private val DND_RX = Regex("(dnd|do\\s*not\\s*disturb|silent\\s*mode|डीएनडी|साइलेंट\\s*मोड)", RegexOption.IGNORE_CASE)
    private val WIFI_PANEL_RX = Regex("(wifi|wi-fi|internet|वाईफाई|वाई-फाई|इंटरनेट)\\s*(panel|settings?|kholo|open|खोलो)", RegexOption.IGNORE_CASE)
    private val BT_SETTINGS_RX = Regex("(bluetooth|ब्लूटूथ)\\s+(settings?|panel|kholo|open|chalu|on|off|खोलो|चालू|ऑन|ऑफ)", RegexOption.IGNORE_CASE)
    private val BATTERY_STATUS_RX = Regex("(battery\\s*(kitni|status|percentage|check|batao)|phone\\s*status|device\\s*status|storage\\s*(kitna|bacha|batao|check)|बैटरी\\s*(कितनी|बताओ|स्टेटस)|फोन\\s*स्टेटस|स्टोरेज\\s*(कितना|बचा|बताओ))", RegexOption.IGNORE_CASE)
    private val CLOSE_MINI_TARGET_RX = Regex("(mini\\s*player|chhot[ae]\\s*window|mini\\s*window|छोट[ाे]\\s*विंडो|मिनी\\s*(प्लेयर|विंडो))", RegexOption.IGNORE_CASE)
    private val CLOSE_MINI_VERB_RX = Regex("(band\\s*karo|band\\s*kar|close|stop|hatao|बंद\\s*करो|बंद\\s*कर|हटाओ)", RegexOption.IGNORE_CASE)

    private val RETURN_HOME_RX = Regex(
        "(apne\\s*app\\s*(mein|me|pe|par)?\\s*wapas|apne\\s*home\\s*page|home\\s*page\\s*se\\s*bahar|bahar\\s*nikal\\s*ke\\s*apne\\s*app|wapas\\s*(hinata|हिनाता|हीनता|apne\\s*app|home\\s*page)|back\\s*to\\s*hinata|return\\s*to\\s*hinata|hinata\\s*(app\\s*)?(mein|me|pe|par)?\\s*wapas|is\\s*(app|page|home\\s*page)\\s*se\\s*bahar|(?:wapas|वापस|लौट).*?(?:hinata|हिनाता|हीनता|apne\\s*app|अपने\\s*ऐप)|(?:hinata|हिनाता|हीनता|apne\\s*app|अपने\\s*ऐप).*?(?:wapas|वापस|लौट)|अपने\\s*ऐप\\s*(में|पर)?\\s*वापस|अपने\\s*होम\\s*पेज|होम\\s*पेज\\s*से\\s*बाहर|बाहर\\s*निकल\\s*के\\s*अपने\\s*ऐप|वापस\\s*आ\\s*जाओ|हिनाता\\s*ऐप\\s*में\\s*वापस|हिनाता\\s*वापस)",
        RegexOption.IGNORE_CASE
    )
    private val THODA_SWIPE_RX = Regex("(thoda(\\s+sa)?|slight(ly)?|little|halka|थोड़ा(\\s+सा)?|हल्का)", RegexOption.IGNORE_CASE)
    private val SWIPE_DOWN_RX = Regex("(niche\\s*(karo|kar|do)|neeche\\s*(karo|kar|do)|thoda\\s*(sa\\s*)?(niche|neeche)|screen\\s*(thoda\\s*(sa\\s*)?)?(niche|neeche)|pichli\\s*reel|previous\\s*reel|prev\\s*reel|scroll\\s*down|swipe\\s*down|upar\\s*se\\s*niche|पिछली\\s*रील|ऊपर\\s*से\\s*नीचे|नीचे\\s*(करो|कर|दो)|थोड़ा\\s*(सा\\s*)?नीचे|स्क्रॉल\\s*डाउन)", RegexOption.IGNORE_CASE)
    private val SWIPE_UP_RX = Regex("(upar\\s*(karo|kar|do)|thoda\\s*(sa\\s*)?upar|screen\\s*(thoda\\s*(sa\\s*)?)?upar|niche\\s*ka\\s*dikhao|neeche\\s*ka\\s*dikhao|agli\\s*reel|next\\s*reel|scroll\\s*up|swipe\\s*up|upar\\s*scroll|niche\\s*se\\s*upar|neeche\\s*se\\s*upar|reel\\s*scroll|अगली\\s*रील|नीचे\\s*से\\s*ऊपर|नीचे\\s*का\\s*दिखाओ|रील\\s*स्क्रॉल(\\s*करो)?|ऊपर\\s*स्क्रॉल|ऊपर\\s*(करो|कर|दो)|थोड़ा\\s*(सा\\s*)?ऊपर|\\bscroll(\\s*karo|\\s*kar|\\s*do)?\\b|स्क्रॉल(\\s*अप|\\s*करो)?)", RegexOption.IGNORE_CASE)
    private val PERFORM_BACK_RX = Regex("(\\bback\\s*(karo|kar|jao|aao)\\b|\\bgo\\s*back\\b|\\bpichh?e\\s*(jao|ja|hato|karo)\\b|पीछे\\s*(जाओ|जा|करो)|वापस\\s*जाओ|बैक\\s*(करो|जाओ|कर))", RegexOption.IGNORE_CASE)
    private val PERFORM_HOME_RX = Regex("(\\bhome\\s*page\\s*(?:pe|par|me|mein)?\\s*(?:aao|jao|chalo)?\\b|\\bhome\\s*(jao|screen|pe\\s*jao|par\\s*jao)\\b|\\bgo\\s*(?:to\\s*)?home\\b|bahar\\s*nik[al]*o|direct\\s*bahar\\s*nik[al]*o|\\bcut\\s*(karo|kar|do)\\b|\\bapp\\s*(band|close)\\s*(karo|kar|do)\\b|होम\\s*पेज(?:\\s*(?:पे|पर|में)?\\s*(?:आओ|जाओ))?|होम\\s*(जाओ|पे\\s*जाओ|स्क्रीन)|बाहर\\s*निकलो|डायरेक्ट\\s*बाहर\\s*निकल\\s*जाओ|कट\\s*(करो|कर|दो)|ऐप\\s*(बंद|क्लोज)\\s*(करो|कर|दो))", RegexOption.IGNORE_CASE)
    private val PERFORM_CLOSE_APP_STANDALONE_RX = Regex("^(?:hinata\\s*,?\\s*|हिनाता\\s+|हीनता\\s+)?(?:close\\s*(?:karo|kar|do|this|app|करो)?|band\\s*(?:karo|kar|do)|बंद\\s*(?:करो|कर|दो)|क्लोज\\s*(?:करो)?)$", RegexOption.IGNORE_CASE)
    private val PERFORM_RECENTS_RX = Regex("(recent\\s*apps?|recents?\\s*(dikhao|kholo|open|karo|show)|रीसेंट\\s*ऐप्स?|रीसेंट\\s*(दिखाओ|खोलो|करो)|हाली\\s*ऐप्स)", RegexOption.IGNORE_CASE)
    private val MEDIA_PLAY_PAUSE_RX = Regex("(\\bpause\\s*(karo|kar|do)?\\b|\\bresume\\s*(karo|kar|do)?\\b|video\\s*(pause|rok|roko|resume)|वीडियो\\s*(रोको|पॉज़|पॉज)|पॉज़\\s*करो|पॉज\\s*करो|रिज्यूम\\s*करो)", RegexOption.IGNORE_CASE)

    private val DAILY_JOURNAL_1_RX = Regex("(aaj\\s+ke\\s+din|mere\\s+din\\s+ko|daily\\s+journal|aaj\\s+ka\\s+din|आज\\s+के\\s+दिन|आज\\s+का\\s+दिन)", RegexOption.IGNORE_CASE)
    private val DAILY_JOURNAL_2_RX = Regex("(note|likh|save|journal|नोट|लिख|सेव)", RegexOption.IGNORE_CASE)
    private val WEATHER_RX = Regex("(mausam|weather|temperature|barish|मौसम|तापमान|बारिश)", RegexOption.IGNORE_CASE)
    private val MOOD_RX = Regex("(mera\\s+mood|mood\\s+kaisa|kaisa\\s+mood|मेरा\\s+मूड|मूड\\s+कैसा|कैसा\\s+मूड)", RegexOption.IGNORE_CASE)

    private val MEM_WORD_RX = Regex("(memory|memories|मेमोरी)", RegexOption.IGNORE_CASE)
    private val MEM_DEL_VERB_RX = Regex("(hata\\s*do|hatao|delete|remove|clear|saaf\\s*karo|bhool\\s*jao|हटा\\s*दो|डिलीट|साफ\\s*करो|भूल\\s*जाओ)", RegexOption.IGNORE_CASE)
    private val ALL_WORD_RX = Regex("(saari|saare|sab|sabhi|all|सारी|सारे|सभी|सब)", RegexOption.IGNORE_CASE)
    private val MEM_DEL_STRIP_EN_RX = Regex("(hinata|heena|meri|mere|mera|memory|memories|se|mein|me|wala|wali|hata\\s*do|hatao|delete|remove|clear|saaf\\s*karo|bhool\\s*jao|karo|do|please)", RegexOption.IGNORE_CASE)
    private val MEM_DEL_STRIP_HI_RX = Regex("(हीनता|हिनाता|मेरी|मेरे|मेरा|मेमोरी|से|में|वाला|वाली|हटा\\s*दो|डिलीट|साफ\\s*करो|भूल\\s*जाओ|करो|दो)")
    private val MEM_RECALL_RX = Regex("(kya\\s+yaad\\s+hai|yaad\\s+hai\\s+kya|memories|मेरी\\s+मेमोरी|क्या\\s+याद\\s+है)", RegexOption.IGNORE_CASE)
    private val MEM_SEARCH_VERB_RX = Regex("(search|dhoondho|dhundho|batao|dikhao|check|सर्च|ढूंढो|बताओ|दिखाओ)", RegexOption.IGNORE_CASE)
    private val MEM_RECALL_STRIP_EN_RX = Regex("(hinata|heena|mere\\s+baare\\s+mein|mere\\s+bare\\s+me|kya\\s+yaad\\s+hai|yaad\\s+hai\\s+kya|meri|mere|memory|memories|mein|me|se|ke\\s+baare|search|dhoondho|dhundho|batao|dikhao|check|please)", RegexOption.IGNORE_CASE)
    private val MEM_RECALL_STRIP_HI_RX = Regex("(हीनता|हिनाता|मेरे\\s+बारे\\s+में|क्या\\s+याद\\s+है|मेरी|मेमोरी|में|से|सर्च|ढूंढो|बताओ|दिखाओ)")
    private val MEM_SAVE_RX = Regex("(yaad\\s+rakhna|note\\s+rakhna|याद\\s+रखना)", RegexOption.IGNORE_CASE)
    private val REMINDER_TIME_GUARD_RX = Regex("(reminder|baje|kal|parso|monday|tuesday|wednesday|thursday|friday|saturday|sunday|मिनट|घंटे|बजे)", RegexOption.IGNORE_CASE)
    private val MEM_SAVE_STRIP_EN_RX = Regex("(hinata|heena|yaad\\s+rakhna|yaad\\s+rakh|ki|note\\s+rakhna)", RegexOption.IGNORE_CASE)
    private val MEM_SAVE_STRIP_HI_RX = Regex("(हीनता|हिनाता|याद\\s+रखना|कि)")

    private val NUM_WORD_RX = Regex("(number|no\\.?|नंबर|फ़ोन\\s*नंबर)", RegexOption.IGNORE_CASE)
    private val NUM_COPY_VERB_RX = Regex("(copy|batao|bata|nikalo|dikhao|कॉपी|बताओ|निकालो|दिखाओ)", RegexOption.IGNORE_CASE)
    private val NUM_COPY_STRIP_EN_RX = Regex("(hinata|heena|mere|mera|ka|ki|ke|iska|uska|is\\s+contact|phone|dialer|se|mein|number|no\\.?|copy|karo|kar|do|batao|bata|nikalo|dikhao|please)", RegexOption.IGNORE_CASE)
    private val NUM_COPY_STRIP_HI_RX = Regex("(हीनता|हिनाता|मेरा|मेरे|का|की|के|इसका|उसका|फोन|डायलर|से|में|नंबर|कॉपी|करो|कर|दो|बताओ|निकालो|दिखाओ)")

    private val CALL_WORD_RX = Regex("(call|phone|dial|कॉल|फोन|फ़ोन|डायल)", RegexOption.IGNORE_CASE)
    private val CALL_VERB_RX = Regex("(karo|lagao|laga|kar|milo|milao|करो|लगाओ|लगा|मिलाओ)", RegexOption.IGNORE_CASE)
    private val CALL_EXCLUDE_RX = Regex("(reminder|रिमाइंडर|note|नोट)", RegexOption.IGNORE_CASE)
    private val CALL_STRIP_EN_RX = Regex("(hinata|heena|ko|pe|par|call|phone|dial|karo|lagao|laga|kar|do|milo|milao|please)", RegexOption.IGNORE_CASE)
    private val CALL_STRIP_HI_RX = Regex("(हीनता|हिनाता|को|पे|पर|कॉल|फोन|फ़ोन|डायल|करो|लगाओ|लगा|दो|मिलाओ)")

    private val LIST_REMINDERS_RX = Regex("(reminders?\\s*(dikhao|batao|list|show|kya\\s+hain)|kaun\\s*kaun\\s*se\\s*reminder|aaj\\s+ke\\s+reminder|रिमाइंडर\\s*(दिखाओ|बताओ|लिस्ट))", RegexOption.IGNORE_CASE)
    private val REMINDER_WORD_RX = Regex("(reminder|रिमाइंडर)", RegexOption.IGNORE_CASE)
    private val REMINDER_DEL_VERB_RX = Regex("(hata\\s*do|delete|remove|cancel|band\\s*karo|saaf\\s*karo|हटा\\s*दो|डिलीट|बंद\\s*करो|कैंसल)", RegexOption.IGNORE_CASE)
    private val REMINDER_DEL_STRIP_EN_RX = Regex("(hinata|mere|mera|wala|wali|reminder|reminders|hata\\s*do|delete|remove|cancel|band\\s*karo|karo|do|please)", RegexOption.IGNORE_CASE)
    private val REMINDER_DEL_STRIP_HI_RX = Regex("(हीनता|हिनाता|मेरा|मेरे|वाला|वाली|रिमाइंडर|हटा\\s*दो|डिलीट|कैंसल|बंद\\s*करो|करो|दो)")
    private val SET_REMINDER_RX = Regex("(reminder|remind|yaad\\s*dila|yaad\\s*dilana|yaad\\s*rakh|रिमाइंडर|याद\\s*दिला)", RegexOption.IGNORE_CASE)

    private val NOTE_WORD_RX = Regex("(note\\s*pad|note|notes|notepad|नोट\\s*पैड|नोट|नोट्स|नोटपैड)", RegexOption.IGNORE_CASE)
    private val NOTE_WRITE_VERB_RX = Regex("(likho|likh|save|type|write|banao|add|लिखो|लिख|सेव|टाइप|बनाओ)", RegexOption.IGNORE_CASE)
    private val NOTE_PREFIX_STRIP_RX = Regex("^.*?(?:likho|likh\\s+do|likh\\s+kar|type\\s+karke|write|save\\s+karo|mein\\s+likho|लिखो|लिख\\s+दो|टाइप\\s+करके|सेव\\s+करो)\\s*", RegexOption.IGNORE_CASE)
    private val NOTE_SUFFIX_STRIP_RX = Regex("(save\\s+karo|save\\s+kar\\s+do|सेव\\s+करो|सेव\\s+कर\\s+दो)$", RegexOption.IGNORE_CASE)
    private val NOTE_OPEN_WORD_RX = Regex("(note\\s*pad|note|notes|notepad|keep|नोट\\s*पैड|नोट|नोट्स|नोटपैड|नोटबुक|कीप)", RegexOption.IGNORE_CASE)
    private val OPEN_VERB_SIMPLE_RX = Regex("(open|kholo|khol|ओपन|खोलो|खोल|chalu|चालू)", RegexOption.IGNORE_CASE)

    private val PHOTOS_WORD_RX = Regex("(gallery|photos|photo|pic|tasveer|गैलरी|फोटो|फ़ोटो|तस्वीर)", RegexOption.IGNORE_CASE)
    private val PHOTOS_VERB_RX = Regex("(dhundho|dhoondo|search|dikhao|find|wala|wali|ढूंढो|सर्च|दिखाओ|वाला|वाली)", RegexOption.IGNORE_CASE)
    private val PHOTOS_STRIP_EN_RX = Regex("(hinata|heena|mere\\s+liye|tum|gallery|photos|photo|pic|tasveer|mein|me|jao|jakar|aur|aisa|waisa|wala|wali|dhundho|dhoondo|search|dikhao|find|karo|do|please|agar|nahi|hai|to|batao)", RegexOption.IGNORE_CASE)
    private val PHOTOS_STRIP_HI_RX = Regex("(हीनता|हिनाता|मेरे\\s+लिए|गैलरी|फोटो|फ़ोटो|तस्वीर|में|जाओ|जाकर|और|ऐसा|वैसा|वाला|वाली|ढूंढो|सर्च|दिखाओ|करो|दो|अगर|नहीं|है|तो|बताओ)")

    private val TIME_HM_RX = Regex("(\\d{1,2})(?:[:.](\\d{2}))?")
    private val INT_RX = Regex("(\\d+)")
    private val PM_RX = Regex("(pm|shaam|sham|raat|dopahar|शाम|रात|दोपहर)", RegexOption.IGNORE_CASE)
    private val AM_RX = Regex("(am|subah|सुबह|सवेरे)", RegexOption.IGNORE_CASE)
    private val HOUR_UNIT_RX = Regex("(hour|ghante|घंटे|घंटा)", RegexOption.IGNORE_CASE)
    private val SEC_UNIT_RX = Regex("(sec|second|सेकंड)", RegexOption.IGNORE_CASE)
    private val MUSIC_WORD_FOR_TIMER_RX = Regex("(gaana|gana|song|songs|music|गाना|गाने|गीत|सॉन्ग|म्यूजिक|म्यूज़िक)", RegexOption.IGNORE_CASE)

    private val GOOGLE_WORD_RX = Regex("(google|गूगल)", RegexOption.IGNORE_CASE)
    private val GOOGLE_EXCLUDE_APPS_RX = Regex("(youtube|यूट्यूब|युट्यूब|युटुब|यूटुब|spotify|स्पॉटिफाई|jiocinema|hotstar|amazon|अमेजॉन|अमेज़ॉन|अमेजन|अमेज़न|flipkart|फ्लिपकार्ट|फ्लिपकार्ड|myntra|मिंत्रा|meesho|मीशो|maps|मैप्स|play\\s*store|प्ले\\s*स्टोर)", RegexOption.IGNORE_CASE)
    private val GOOGLE_STRIP_RX = Regex("(hinata|हिनाता|हीनता|google|गूगल|pe|par|पर|mein|में|search|सर्च|karo|करो|kar|do|दो|please)", RegexOption.IGNORE_CASE)

    private val WAKE_WORD_RX = Regex("(wake\\s*word|hands\\s*free|auto\\s*listen|बिना\\s*टैप|ऑटो\\s*सुन)", RegexOption.IGNORE_CASE)
    private val SELF_AUDIT_RX = Regex("(apna\\s*(?:system|khud)\\s*(?:scan|check|audit)|khud\\s*ko\\s*scan|\\b(?:self|system)\\s*audit\\b|full\\s*audit|apni\\s*khamiy?an?\\s*batao|diagnostic\\s*report|system\\s*khami|अपना\\s*सिस्टम\\s*(?:स्कैन|ऑडिट)|अपनी\\s*खामियां\\s*बताओ|सिस्टम\\s*ऑडिट)", RegexOption.IGNORE_CASE)
    private val FINANCE_BRIEF_RX = Regex("((aaj\\s*ki|aaj\\s*ka|today'?s?|daily|morning|latest)?\\s*(finance|market|stock\\s*market|share\\s*market|business|economy|nifty|sensex)\\s*(news|brief|briefing|update|updates|samachar|headline|headlines|batao|sunao)|(finance|market|business)\\s*news\\s*(batao|sunao|padho|dikhao|do)|आज\\s*(?:की|का)?\\s*(?:फाइनेंस|मार्केट|शेयर\\s*बाजार|बिजनेस)\\s*(?:न्यूज|न्यूज़|खबर|खबरें|ब्रीफ|समाचार))", RegexOption.IGNORE_CASE)
    private val TURN_OFF_RX = Regex("(off|band|stop|disable|बंद|ऑफ)", RegexOption.IGNORE_CASE)

    private val STOP_MUSIC_RX = Regex("((music|song|songs|gaana|gana|audio|म्यूजिक|म्यूज़िक|गाना|गाने|गीत|सॉन्ग|सॉंग)(?:\\s+(?:ko|ka|abhi|zara|please|को|का|अभी|जरा))*\\s*(band(?:\\s*kar(?:\\s*do)?)?|stop|off|pause|rok|roko|बंद(?:\\s*कर(?:\\s*दो)?)?|रोक|रोको|पॉज़|पॉज|ऑफ)|(stop|pause|band(?:\\s*kar(?:\\s*do)?)?|rok|roko|पॉज़\\s*करो|पॉज\\s*करो|बंद\\s*कर(?:\\s*दो)?|रोको)\\s*(music|song|songs|gaana|gana|audio|म्यूजिक|म्यूज़िक|गाना|गाने|गीत|सॉन्ग|सॉंग))", RegexOption.IGNORE_CASE)
    private val GENERIC_STOP_PAUSE_RX = Regex("^(?:hinata\\s*,?\\s*|हिनाता\\s+|हीनता\\s+)?(?:band\\s*kar\\s*do|band\\s*karo|stop|pause\\s*karo|पॉज\\s*करो|पॉज़\\s*करो|बंद\\s*कर\\s*दो|बंद\\s*करो)$", RegexOption.IGNORE_CASE)
    private val NEXT_SONG_RX = Regex("((dusra|doosra|agla|next|change|badlo|badal|naya|another|दूसरा|अगला|नेक्स्ट|नया)\\s*(?:wala\\s*|वाला\\s*)?(music|song|songs|gaana|gana|track|म्यूजिक|म्यूज़िक|गाना|गाने|सॉन्ग|सॉंग)|(music|song|songs|gaana|gana|track|म्यूजिक|म्यूज़िक|गाना|गाने|सॉन्ग|सॉंग)(?:\\s+(?:ko|को))?\\s*(change(?:\\s*kar(?:\\s*do|\\s*o)?)?|badlo|badal\\s*do|next|aage|चेंज(?:\\s*करो)?|बदलो|बदल\\s*दो))", RegexOption.IGNORE_CASE)
    private val PREV_SONG_RX = Regex("((pichla|pichhla|previous|prev|पिछला)\\s*(?:wala\\s*|वाला\\s*)?(music|song|songs|gaana|gana|track|म्यूजिक|म्यूज़िक|गाना|गाने|सॉन्ग|सॉंग))", RegexOption.IGNORE_CASE)
    private val LIVE_TIME_RX = Regex("(^\\s*(?:time|samay|समय)\\s*\\??\\s*$|time\\s*batao|टाइम\\s*बताओ|kitna\\s*baj\\s*rah|kya\\s*time|time\\s*kya\\s*hua|samay\\s*kya|what\\s*time\\s*is\\s*it|current\\s*time|abhi\\s*kya\\s*time|कितना\\s*बज\\s*रहा|टाइम\\s*क्या\\s*हुआ|क्या\\s*टाइम|समय\\s*क्या\\s*हुआ)", RegexOption.IGNORE_CASE)
    private val SLEEP_MIN_RX = Regex("(\\d{1,3})\\s*(ghante|ghanta|hour|hours|hr|hrs|घंटे|घंटा|घन्टे|minute|minutes|min|mins|मिनट|मीनिट)", RegexOption.IGNORE_CASE)
    private val LOCAL_MUSIC_KEYWORD_RX = Regex("(gaana|gana|gaane|song|songs|music|audio|local\\s*music|local\\s*song|mono\\s*music|random\\s*song|random\\s*gaana|sleep\\s*timer|गाना|गाने|गीत|सॉन्ग|सॉंग|म्यूजिक|म्यूज़िक|ऑडियो|रैंडम|लोकल)", RegexOption.IGNORE_CASE)
    private val LOCAL_SIGNAL_RX = Regex("(file|files|फाइल|फ़ाइल|local|लोकल|mono|मोनो|random|रैंडम|phone\\s*mein|phone\\s*me|फोन\\s*में|फ़ोन\\s*में|storage|स्टोरेज|offline|ऑफलाइन|sleep\\s*timer|खुद\\s*बंद|so\\s*jau|सो\\s*जाऊं)", RegexOption.IGNORE_CASE)
    private val MUSIC_PLAY_VERB_RX = Regex("(lagao|laga|chalao|chala|bajao|baja|play|suno|sunao|लगाओ|लगा|चलाओ|चला|बजाओ|बजा|प्ले|सुनाओ|सुनो|start|करो|karo)", RegexOption.IGNORE_CASE)
    private val MINI_WINDOW_RX = Regex("(chhote\\s*window|chhota\\s*window|mini\\s*window|mini\\s*player|floating|small\\s*window|छोटे\\s*विंडो|छोटा\\s*विंडो|मिनी\\s*विंडो)", RegexOption.IGNORE_CASE)
    private val YT_WORD_RX = Regex("(youtube|youtub|utube|यूट्यूब|युट्यूब|युटुब|यूटुब|यू\\s*ट्यूब)", RegexOption.IGNORE_CASE)
    private val SPOTIFY_WORD_RX = Regex("(spotify|स्पॉटिफाई|स्पाटिफाई)", RegexOption.IGNORE_CASE)
    private val ONE_HOUR_RX = Regex("(ek\\s*ghante|ek\\s*ghanta|one\\s*hour|एक\\s*घंटे|एक\\s*घंटा)", RegexOption.IGNORE_CASE)
    private val HALF_HOUR_RX = Regex("(aadha\\s*ghanta|half\\s*hour|आधा\\s*घंटा)", RegexOption.IGNORE_CASE)
    private val EXPLICIT_SLEEP_LOCK_RX = Regex("(sleep\\s*timer|sleep\\s*time|sleep\\s*mode|screen\\s*lock|screen\\s*band|phone\\s*lock|phone\\s*band|so\\s*raha(\\s*hoon|\\s*hu|\\s*hun)?|so\\s*rahi(\\s*hoon|\\s*hu|\\s*hun)?|sone\\s*ja\\s*raha|sone\\s*ja\\s*rahi|good\\s*night|स्लीप\\s*टाइम|स्लीप\\s*टाइमर|स्लीप\\s*मोड|स्क्रीन\\s*लॉक|स्क्रीन\\s*बंद|फोन\\s*लॉक|फोन\\s*बंद|सो\\s*रहा|सोने\\s*जा\\s*रहा|गुड\\s*नाइट)", RegexOption.IGNORE_CASE)
    private val LOCAL_MUSIC_STRIP_EN_RX = Regex("(hinata|heena|mere|liye|for|ek|koi|bhi|random|local|mono|music|song|songs|gaana|gana|gaane|audio|file|files|storage|phone|offline|mein|me|se|ka|ki|ke|ko|pe|par|jo|jakar|jaakar|jake|jaake|lagao|laga|chalao|chala|bajao|baja|play|suno|sunao|start|please|sleep|mode|timer|time|baje|uske|baad|khud|band|ho|jaye|jaaye|kar|karo|do|de|aur|so|jaunga|jaungi|jaao|so\\s*jau|ghante|ghanta|hour|hours|hr|hrs|min|mins|minute|minutes)", RegexOption.IGNORE_CASE)
    private val LOCAL_MUSIC_STRIP_HI_RX = Regex("(हिनाता|हीनता|मेरे|लिए|एक|कोई|भी|रैंडम|लोकल|मोनो|म्यूजिक|म्यूज़िक|ऑडियो|गाना|गाने|गीत|सॉन्ग|सॉंग|फाइल|फ़ाइल|स्टोरेज|फोन|फ़ोन|ऑफलाइन|में|से|का|की|के|को|पे|पर|जो|जाकर|जाके|लगाओ|लगा|चलाओ|चला|बजाओ|बजा|प्ले|चालू|जरा|अभी|दें|देना|यार|चलो|सुनाओ|सुनो|स्लीप|टाइमर|टाइम|मोड|बजे|उसके|बाद|खुद|बंद|हो|जाए|जाएँ|कर|करो|दो|दे|और|सो|जाऊं|जाऊंगा|जाऊंगी|आधा|घंटा|घंटे|घन्टे|मिनट|मीनिट)")

    fun isExplicitSleepLockRequest(raw: String): Boolean = EXPLICIT_SLEEP_LOCK_RX.containsMatchIn(raw)

    private val MINI_MEDIA_WORD_RX = Regex("(song|gaana|music|play|video|सॉन्ग|गाना|प्ले|वीडियो)", RegexOption.IGNORE_CASE)
    private val YT_STRIP_EN_RX = Regex("(hinata|heena|youtube|youtub|utube|open|kholo|khol|on|karo|kar|karke|pe|par|se|ka|ki|ke|ko|me|mein|play|chalao|chala|bajao|gaana|gana|song|video|videos|please|search|dikhao|chhote\\s*window|chhota\\s*window|mini\\s*window|mini\\s*player|floating|small\\s*window|mere\\s+liye|ek|type)", RegexOption.IGNORE_CASE)
    private val YT_STRIP_HI_RX = Regex("(हीनता|हिनाता|यूट्यूब|युट्यूब|युटुब|यूटुब|यू\\s*ट्यूब|ओपन|खोलो|खोल|ऑन|करके|करो|कर|पे|पर|में|को|का|की|के|से|वीडियो|विडियो|गाना|गीत|सॉन्ग|प्ले|चलाओ|चला|बजाओ|सर्च|दिखाओ|दो|छोटे\\s*विंडो|छोटा\\s*विंडो|मेरे\\s+लिए|एक)")

    private val CART_RX = Regex("(cart|add\\s*to\\s*cart|bucket|bag|कार्ट|ऐड\\s*टू\\s*कार्ट|एडमिट\\s*कार्ड|एक्टिव\\s*कार्ड|कार्ड)", RegexOption.IGNORE_CASE)
    private val INAPP_SEARCH_RX = Regex("(search|सर्च|dikhao|दिखाओ|dhundho|ढूंढो|dhoondo|find|karke\\s+rakho|करके\\s+रखो|रखो)", RegexOption.IGNORE_CASE)
    private val INAPP_HERE_RX = Regex("(yahan\\s+se|yaha\\s+se|is\\s+page|यहाँ\\s+से|यहां\\s+से|इस\\s+पेज|isi\\s+app|इसी\\s+ऐप)", RegexOption.IGNORE_CASE)
    private val DYNAMIC_OPEN_RX = Regex("(open|kholo|khol|खोलो|खोल|ओपन(\\s*करो)?|play|प्ले|chalao|chala|चलाओ|bajao|बजाओ|on\\s*karo|chalu\\s*karo|चालू\\s*करो|चला)", RegexOption.IGNORE_CASE)
    private val DYNAMIC_STRIP_RX = Regex("(hinata|heena|hi\\s*nata|he\\s*nata|mere\\s+liye|please|open|kholo|khol|on\\s*karo|chalu\\s*karo|chalao|chala|karo|kar|do|app|apps|ko|pe|par|me|mein|ऐप|ऐप्स|एप|एप्स|वाला|वाली|ओपन|खोलो|खोल|चलाओ|चालू|करो|दो|मेरे|लिए)", RegexOption.IGNORE_CASE)
    private val NON_APP_SENTENCE_RX = Regex("(access|permission|notif|message|reply|jawab|padho|bolo|batao|bhejo|kar\\s*diya|diya\\s*hai|diye\\s*hain|kiya\\s*hai|ho\\s*gaya|abhi|aur|lekin|phir|fir|agar|already|because|kaise|kya|why|how|एक्सेस|परमिशन|मैसेज|रिप्लाई|जवाब|पढ़ो|बोलो|बताओ|भेजो|कर\\s*दिया|दिया\\s*है|दिए\\s*हैं|किया\\s*है|हो\\s*गया|अभी|और|लेकिन|फिर|अगर|कैसे|क्या)", RegexOption.IGNORE_CASE)

    private fun isShortDirectAppLaunch(rawLower: String, candidate: String): Boolean {
        val noWake = rawLower.replace(Regex("^(hinata|heena|hi\\s*nata|he\\s*nata|हिनाता|हीनता)[,\\s]*"), "").trim()
        val rawWords = noWake.split(WHITESPACE_RX).filter { it.isNotBlank() }
        if (rawWords.isEmpty() || rawWords.size > 6) return false
        if (NON_APP_SENTENCE_RX.containsMatchIn(noWake)) return false
        val cleanCand = candidate.trim()
        if (cleanCand.length < 2 || cleanCand.any { it == ',' || it == ';' || it == '?' || it == '!' }) return false
        val candWords = cleanCand.split(WHITESPACE_RX).filter { it.isNotBlank() }
        return candWords.size in 1..3
    }

    private fun normalizeHindiDigits(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '०' -> sb.append('0')
                '१' -> sb.append('1')
                '२' -> sb.append('2')
                '३' -> sb.append('3')
                '४' -> sb.append('4')
                '५' -> sb.append('5')
                '६' -> sb.append('6')
                '७' -> sb.append('7')
                '८' -> sb.append('8')
                '९' -> sb.append('9')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun extractProductQuery(src: String): String {
        return src
            .replace(PROD_STRIP_EN_RX, " ")
            .replace(PROD_STRIP_HI_RX, " ")
            .replace(WHITESPACE_RX, " ").trim()
    }

    fun isPaymentCommand(text: String): Boolean {
        return PAYMENT_CMD_RX.containsMatchIn(text.lowercase())
    }

    fun isCompoundMultiStep(text: String): Boolean {
        val l = text.lowercase()
        if (!COMPOUND_CONN_RX.containsMatchIn(l)) return false
        var domains = 0
        if (COMPOUND_REMINDER_RX.containsMatchIn(l)) domains++
        if (COMPOUND_ALARM_RX.containsMatchIn(l)) domains++
        if (COMPOUND_MEDIA_RX.containsMatchIn(l)) domains++
        if (COMPOUND_CALL_RX.containsMatchIn(l)) domains++
        if (COMPOUND_NOTE_RX.containsMatchIn(l)) domains++
        if (COMPOUND_MEM_RX.containsMatchIn(l)) domains++
        if (COMPOUND_WEATHER_RX.containsMatchIn(l)) domains++
        return domains >= 2
    }

    private fun extractExplicitSleepMinutes(l: String): Int {
        val m = SLEEP_MIN_RX.find(l)
        if (m != null) {
            val num = m.groupValues[1].toIntOrNull() ?: 0
            val unit = m.groupValues[2].lowercase()
            val mins = if (unit.contains("ghant") || unit.contains("hour") || unit == "hr" || unit == "hrs" || unit.contains("घंट") || unit.contains("घन्टे")) {
                num * 60
            } else {
                num
            }
            return mins.coerceIn(0, 240)
        }
        if (ONE_HOUR_RX.containsMatchIn(l)) return 60
        if (HALF_HOUR_RX.containsMatchIn(l)) return 30
        return 0
    }

    fun parse(raw: String, hasApiKey: Boolean = false, inGame: Boolean = false): ParsedCommand {
        val normalizedRaw = normalizeHindiDigits(raw)
        val l = normalizedRaw.lowercase().trim()

        // Hard Safety Rule FIRST
        if (isPaymentCommand(l)) {
            return ParsedCommand.SafetyPaymentRefusal
        }

        // Fast Local Routine Engine (Good Night / Focus Mode / Default Morning Alarm — zero network latency)
        HinataRoutines.parseRoutineCommand(normalizedRaw)?.let { return it }

        // Route compound multi-step commands directly to Gemini Multi-Step Agent Planner when API key exists
        if (hasApiKey && isCompoundMultiStep(l)) {
            return ParsedCommand.NeedsAiRouter
        }

        // Smart Notification Reply (checked before Sleep Timer so reply text like "10 minute mein video band" never triggers a timer)
        val replyMatch = if (!NOTIF_REPLY_RECIPIENT_RX.containsMatchIn(l)) NOTIF_REPLY_RX.find(normalizedRaw) else null
        if (replyMatch != null) {
            val txt = replyMatch.groupValues[1].trim(' ', ',', '.', ':', '-', '/')
            if (txt.isNotEmpty() && !REPLY_FILLER_ONLY_RX.matches(txt)) {
                return ParsedCommand.ReplyNotification(txt)
            }
        }

        // Universal Media Sleep Timer Cancel & Set (checked BEFORE YouTube/Spotify/Clock timer; strictly requires explicit duration)
        if (CANCEL_SLEEP_TIMER_RX.containsMatchIn(l)) {
            return ParsedCommand.CancelUniversalSleepTimer
        }
        val explicitSleepMins = extractExplicitSleepMinutes(l)
        if (explicitSleepMins in 1..240 && UNIVERSAL_SLEEP_CUE_RX.containsMatchIn(l) && !LOCAL_FILE_CUE_RX.containsMatchIn(l)) {
            return ParsedCommand.SetUniversalSleepTimer(explicitSleepMins)
        }

        // Camera Vision: identify object, color, language, text, and use ("camera se dekho", "yeh kya hai", "iska color kya hai")
        if (CAMERA_VISION_RX.containsMatchIn(l)) {
            return ParsedCommand.CameraVisionScan(raw)
        }

        // One-Tap Screen Translator & 3-Line Summarizer
        if (SCREEN_TRANSLATE_RX.containsMatchIn(l)) {
            return ParsedCommand.TranslateOrSummarizeScreen
        }

        if (NOTIF_READ_RX.containsMatchIn(l) && !NOTIF_READ_EXCLUDE_RX.containsMatchIn(l)) {
            return ParsedCommand.ReadNotifications
        }

        // PDF & Notes Audio Reader
        if (DOC_READER_RX.containsMatchIn(l)) {
            return ParsedCommand.OpenDocumentReader
        }

        // Quick Share: Last Screenshot & Location
        if (SHARE_SCREENSHOT_RX.containsMatchIn(l)) {
            val toWa = l.contains("whatsapp") || l.contains("व्हाट्सएप") || l.contains("वॉट्सएप")
            return ParsedCommand.ShareLastScreenshot(targetWhatsApp = toWa)
        }
        if (SHARE_LOCATION_RX.containsMatchIn(l)) {
            return ParsedCommand.ShareLocation
        }

        // Hardware & System Controls (Flashlight, Screenshot, Volume, DND, WiFi/Bluetooth)
        if (FLASHLIGHT_RX.containsMatchIn(l)) {
            val turnOff = TURN_OFF_RX.containsMatchIn(l) && !FLASH_ON_RX.containsMatchIn(l)
            return ParsedCommand.ToggleFlashlight(!turnOff)
        }
        if (SCREENSHOT_RX.containsMatchIn(l)) {
            return ParsedCommand.TakeScreenshot
        }
        if (DND_RX.containsMatchIn(l)) {
            val turnOff = TURN_OFF_RX.containsMatchIn(l)
            return ParsedCommand.ToggleDnd(!turnOff)
        }
        if (VOLUME_WORD_RX.containsMatchIn(l)) {
            val pctMatch = VOLUME_PCT_RX.find(l)
            when {
                pctMatch != null -> {
                    val pct = (pctMatch.groupValues[1].toIntOrNull() ?: 50).coerceIn(0, 100)
                    return ParsedCommand.AdjustVolume("percent", pct)
                }
                VOLUME_MUTE_RX.containsMatchIn(l) -> return ParsedCommand.AdjustVolume("mute")
                VOLUME_FULL_RX.containsMatchIn(l) -> return ParsedCommand.AdjustVolume("full")
                VOLUME_DOWN_RX.containsMatchIn(l) -> return ParsedCommand.AdjustVolume("down")
                VOLUME_UP_RX.containsMatchIn(l) -> return ParsedCommand.AdjustVolume("up")
            }
        }
        if (WIFI_PANEL_RX.containsMatchIn(l)) {
            return ParsedCommand.OpenWifiPanel
        }
        if (BT_SETTINGS_RX.containsMatchIn(l)) {
            return ParsedCommand.OpenBluetoothSettings
        }
        if (BATTERY_STATUS_RX.containsMatchIn(l)) {
            return ParsedCommand.CheckBatteryStatus
        }

        // Return to Hinata Home App from any other app
        if (RETURN_HOME_RX.containsMatchIn(l)) {
            return ParsedCommand.ReturnToHinataApp
        }

        // Read-Only System Self-Audit
        if (SELF_AUDIT_RX.containsMatchIn(l)) {
            return ParsedCommand.RunSelfAudit
        }

        // Daily Finance Brief / Live Market & Business Headlines
        if (FINANCE_BRIEF_RX.containsMatchIn(l)) {
            return ParsedCommand.DailyFinanceBrief
        }

        // Hands-Free Reel / Shorts / App Gestures & Navigation (checked before generic Back/Home/Search)
        val isGentleSwipe = THODA_SWIPE_RX.containsMatchIn(l)
        if (SWIPE_DOWN_RX.containsMatchIn(l)) {
            return ParsedCommand.SwipeDownScroll(gentle = isGentleSwipe)
        }
        if (SWIPE_UP_RX.containsMatchIn(l)) {
            return ParsedCommand.SwipeUpScroll(gentle = isGentleSwipe)
        }
        if (PERFORM_BACK_RX.containsMatchIn(l)) {
            return ParsedCommand.PerformBack
        }
        if (PERFORM_RECENTS_RX.containsMatchIn(l)) {
            return ParsedCommand.PerformRecents
        }
        if (PERFORM_HOME_RX.containsMatchIn(l) || (!HinataMusicPlayer.isPlaying() && PERFORM_CLOSE_APP_STANDALONE_RX.containsMatchIn(l))) {
            return ParsedCommand.PerformHome
        }

        // Close mini player ("mini player band karo", "chhota window close karo")
        if (CLOSE_MINI_TARGET_RX.containsMatchIn(l) && CLOSE_MINI_VERB_RX.containsMatchIn(l)) {
            return ParsedCommand.CloseMiniPlayer
        }

        // Daily Journal Note ("aaj ke din ko note kar lo", "mere aaj ke din ka note")
        if (DAILY_JOURNAL_1_RX.containsMatchIn(l) && DAILY_JOURNAL_2_RX.containsMatchIn(l)) {
            return ParsedCommand.SaveDailyJournal
        }

        // Weather & Mood companion ("aaj mausam kaisa hai", "mera mood kaisa hai")
        val wantsWeather = WEATHER_RX.containsMatchIn(l)
        val wantsMood = MOOD_RX.containsMatchIn(l)
        if (wantsWeather || wantsMood) {
            return ParsedCommand.CheckWeatherAndMood(wantsWeather = wantsWeather, wantsMood = wantsMood)
        }

        // Delete Memory
        if (MEM_WORD_RX.containsMatchIn(l) && MEM_DEL_VERB_RX.containsMatchIn(l)) {
            val all = ALL_WORD_RX.containsMatchIn(l)
            val kw = raw
                .replace(MEM_DEL_STRIP_EN_RX, " ")
                .replace(MEM_DEL_STRIP_HI_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            return ParsedCommand.DeleteMemory(kw, all)
        }

        // Recall / Search Memory
        val wantsRecall = MEM_RECALL_RX.containsMatchIn(l) ||
            (MEM_WORD_RX.containsMatchIn(l) && MEM_SEARCH_VERB_RX.containsMatchIn(l))
        if (wantsRecall) {
            val q = raw
                .replace(MEM_RECALL_STRIP_EN_RX, " ")
                .replace(MEM_RECALL_STRIP_HI_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            return ParsedCommand.RecallMemory(q)
        }

        // Save Memory
        if (MEM_SAVE_RX.containsMatchIn(l) && !REMINDER_TIME_GUARD_RX.containsMatchIn(l)) {
            val fact = raw
                .replace(MEM_SAVE_STRIP_EN_RX, " ")
                .replace(MEM_SAVE_STRIP_HI_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            if (fact.length >= 4) {
                return ParsedCommand.SaveMemory(fact)
            }
        }

        // Phone Dialer: Copy Number & Call Contact
        if (NUM_WORD_RX.containsMatchIn(l) && NUM_COPY_VERB_RX.containsMatchIn(l)) {
            val nameQ = raw
                .replace(NUM_COPY_STRIP_EN_RX, " ")
                .replace(NUM_COPY_STRIP_HI_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            return ParsedCommand.CopyNumber(nameQ)
        }

        if (CALL_WORD_RX.containsMatchIn(l) && CALL_VERB_RX.containsMatchIn(l) && !CALL_EXCLUDE_RX.containsMatchIn(l)) {
            val rawDigits = normalizedRaw.replace(NON_DIGITS_PLUS_RX, "")
            val targetName = raw
                .replace(CALL_STRIP_EN_RX, " ")
                .replace(CALL_STRIP_HI_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            return ParsedCommand.CallContact(rawDigits, targetName)
        }

        // Voice Reminder List & Delete
        if (LIST_REMINDERS_RX.containsMatchIn(l)) {
            return ParsedCommand.ListReminders
        }

        if (REMINDER_WORD_RX.containsMatchIn(l) && REMINDER_DEL_VERB_RX.containsMatchIn(l)) {
            val all = ALL_WORD_RX.containsMatchIn(l)
            val kw = raw
                .replace(REMINDER_DEL_STRIP_EN_RX, " ")
                .replace(REMINDER_DEL_STRIP_HI_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            return ParsedCommand.DeleteReminder(kw, all)
        }

        // Built-in Hinata Reminder System
        if (SET_REMINDER_RX.containsMatchIn(l)) {
            return ParsedCommand.SetReminder(normalizedRaw)
        }

        // Notes App Open + Auto-Type / Pre-fill Text
        if (NOTE_WORD_RX.containsMatchIn(l) && NOTE_WRITE_VERB_RX.containsMatchIn(l)) {
            val noteText = raw
                .replace(NOTE_PREFIX_STRIP_RX, "")
                .replace(NOTE_SUFFIX_STRIP_RX, "")
                .trim(' ', ':', ',', '-')
            if (noteText.isNotEmpty()) {
                return ParsedCommand.CreateNote(noteText)
            }
        }

        // Just open Notes app ("नोट एप ओपन", "note app kholo")
        if (NOTE_OPEN_WORD_RX.containsMatchIn(l) && OPEN_VERB_SIMPLE_RX.containsMatchIn(l)) {
            return ParsedCommand.OpenNotesOnly
        }

        // Gallery / Google Photos Smart Visual Search
        if (PHOTOS_WORD_RX.containsMatchIn(l) && PHOTOS_VERB_RX.containsMatchIn(l)) {
            val pq = raw
                .replace(PHOTOS_STRIP_EN_RX, " ")
                .replace(PHOTOS_STRIP_HI_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            return ParsedCommand.SearchPhotos(pq.ifEmpty { "recent" })
        }

        // Alarm
        if (l.contains("alarm") || l.contains("अलार्म")) {
            val tm = TIME_HM_RX.find(normalizedRaw)
            if (tm != null) {
                var h = tm.groupValues[1].toIntOrNull() ?: 7
                val m = tm.groupValues[2].toIntOrNull() ?: 0
                val isPm = PM_RX.containsMatchIn(l)
                val isAm = AM_RX.containsMatchIn(l)
                if (isPm && h < 12) h += 12
                if (isAm && h == 12) h = 0
                return ParsedCommand.SetAlarm(h.coerceIn(0, 23), m.coerceIn(0, 59))
            }
        }

        // Timer (skip if user asked for music sleep timer)
        val hasMusicWordForTimer = MUSIC_WORD_FOR_TIMER_RX.containsMatchIn(l)
        if ((l.contains("timer") || l.contains("टाइमर")) && !hasMusicWordForTimer) {
            val tm = INT_RX.find(normalizedRaw)
            if (tm != null) {
                val v = tm.groupValues[1].toIntOrNull() ?: 1
                val secs = when {
                    HOUR_UNIT_RX.containsMatchIn(l) -> v * 3600
                    SEC_UNIT_RX.containsMatchIn(l) -> v
                    else -> v * 60
                }
                return ParsedCommand.SetTimer(secs.coerceAtLeast(1))
            }
        }

        // Google Search (only when Google is explicitly requested!)
        if (GOOGLE_WORD_RX.containsMatchIn(l) && !GOOGLE_EXCLUDE_APPS_RX.containsMatchIn(l)) {
            val q = raw
                .replace(GOOGLE_STRIP_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            if (q.isNotEmpty()) {
                return ParsedCommand.GoogleSearch(q)
            }
        }

        // Hands-Free Wake Word Toggle
        if (WAKE_WORD_RX.containsMatchIn(l)) {
            val turnOff = TURN_OFF_RX.containsMatchIn(l)
            return ParsedCommand.ToggleWakeWord(!turnOff)
        }

        // Instant Offline Live Clock Check
        if (LIVE_TIME_RX.containsMatchIn(l) &&
            !l.contains("alarm") && !l.contains("अलार्म") &&
            !l.contains("timer") && !l.contains("टाइमर") &&
            !l.contains("sleep") && !l.contains("स्लीप")
        ) {
            return ParsedCommand.CheckLiveTime
        }

        // Local Music + Sleep Timer (auto random song if unnamed, locks screen on timer/playlist end)
        val sleepMatch = SLEEP_MIN_RX.find(l)
        val hasPlayVerb = MUSIC_PLAY_VERB_RX.containsMatchIn(l)
        val hasLocalSignal = LOCAL_SIGNAL_RX.containsMatchIn(l)
        val isStopMusic = (STOP_MUSIC_RX.containsMatchIn(l) ||
            (HinataMusicPlayer.isPlaying() && GENERIC_STOP_PAUSE_RX.containsMatchIn(l))) &&
            !(hasPlayVerb && (sleepMatch != null || hasLocalSignal))
        if (isStopMusic) {
            return ParsedCommand.StopLocalMusic
        }

        val explicitNoYt = !YT_WORD_RX.containsMatchIn(l)
        val explicitNoSpotify = !SPOTIFY_WORD_RX.containsMatchIn(l)
        val wantsMiniWindow = MINI_WINDOW_RX.containsMatchIn(l)

        if (explicitNoYt && explicitNoSpotify && !wantsMiniWindow) {
            if (PREV_SONG_RX.containsMatchIn(l)) {
                return ParsedCommand.PrevLocalMusic
            }
            if (NEXT_SONG_RX.containsMatchIn(l)) {
                return ParsedCommand.NextLocalMusic
            }
        }

        // Media Play/Pause (checked after StopLocalMusic so "music band karo" stops local music, while "pause karo" / "वीडियो रोको" toggles play/pause)
        if (MEDIA_PLAY_PAUSE_RX.containsMatchIn(l)) {
            return ParsedCommand.ToggleMediaPlayPause
        }

        val wantsMusicKeyword = LOCAL_MUSIC_KEYWORD_RX.containsMatchIn(l)
        val hasWordDuration = ONE_HOUR_RX.containsMatchIn(l) || HALF_HOUR_RX.containsMatchIn(l)
        if (explicitNoYt && explicitNoSpotify && !wantsMiniWindow && wantsMusicKeyword &&
            (sleepMatch != null || hasPlayVerb || hasLocalSignal || hasWordDuration)
        ) {
            var sleepMins = 0
            if (sleepMatch != null) {
                val num = sleepMatch.groupValues[1].toIntOrNull() ?: 0
                val unit = sleepMatch.groupValues[2].lowercase()
                sleepMins = if (unit.contains("ghant") || unit.contains("hour") || unit == "hr" || unit == "hrs" || unit.contains("घंट") || unit.contains("घन्टे")) {
                    num * 60
                } else {
                    num
                }
            } else if (ONE_HOUR_RX.containsMatchIn(l)) {
                sleepMins = 60
            } else if (HALF_HOUR_RX.containsMatchIn(l)) {
                sleepMins = 30
            }
            val cleanedQ = normalizedRaw
                .replace(SLEEP_MIN_RX, " ")
                .replace(LOCAL_MUSIC_STRIP_EN_RX, " ")
                .replace(LOCAL_MUSIC_STRIP_HI_RX, " ")
                .replace(WHITESPACE_RX, " ").trim(' ', ',', '.', '?', '!', '-', '"', '\'')
            val wantsSleepLock = EXPLICIT_SLEEP_LOCK_RX.containsMatchIn(l)
            return ParsedCommand.PlayLocalMusic(cleanedQ, sleepMins.coerceIn(0, 240), lockScreenOnEnd = wantsSleepLock)
        }

        // YouTube (Game-Safe Mini Player if inGame OR user asks for mini/small window!)
        if (YT_WORD_RX.containsMatchIn(l) || (wantsMiniWindow && MINI_MEDIA_WORD_RX.containsMatchIn(l))) {
            val q = raw
                .replace(YT_STRIP_EN_RX, " ")
                .replace(YT_STRIP_HI_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            if (inGame || wantsMiniWindow) {
                return ParsedCommand.PlayMiniYouTube(q.ifEmpty { "hindi love song" })
            }
            return ParsedCommand.YouTubeAction(q)
        }

        // Direct Shopping / App Product Search & Cart
        val wantsCart = CART_RX.containsMatchIn(l)
        val namedShop = SHOP_RULES.firstOrNull { it.regex.containsMatchIn(l) }
        if (namedShop != null) {
            if (wantsCart) {
                val cartUrl = when (namedShop.pkg) {
                    "in.amazon.mShop.android.shopping" -> "https://www.amazon.in/gp/cart/view.html"
                    "com.flipkart.android" -> "https://www.flipkart.com/viewcart"
                    "com.myntra.android" -> "https://www.myntra.com/checkout/cart"
                    else -> ""
                }
                return ParsedCommand.ShopCart(namedShop.pkg, namedShop.label, cartUrl)
            }
            val q = extractProductQuery(raw)
            val deepUrl = if (q.length >= 2) namedShop.urlBuilder(q) else ""
            return ParsedCommand.ShopSearchOrOpen(namedShop.pkg, namedShop.label, deepUrl, q)
        }

        // In-page search inside currently open app
        val hasSearchIntent = INAPP_SEARCH_RX.containsMatchIn(l)
        val hasHereIntent = INAPP_HERE_RX.containsMatchIn(l)
        if (hasHereIntent || (hasSearchIntent && !GOOGLE_WORD_RX.containsMatchIn(l))) {
            val q = extractProductQuery(raw)
            if (q.length >= 2) {
                return ParsedCommand.InAppSearch(q)
            }
        }

        // Open named popular apps (short direct commands only; never open blocked payment apps)
        val hit = OPEN_HINTS.firstOrNull { l.contains(it.first) }
        if (hit != null && isShortDirectAppLaunch(l, hit.first)) {
            if (AppLauncher.isPaymentOrBankingPackage(hit.second) || AppLauncher.isPaymentOrBankingPackage(hit.first)) {
                return ParsedCommand.SafetyPaymentRefusal
            }
            return ParsedCommand.OpenNamedApp(hit.first, hit.second)
        }

        // Open Settings or dynamic installed app (short direct commands only, never hijack long sentences)
        if (DYNAMIC_OPEN_RX.containsMatchIn(l)) {
            val strippedName = raw
                .replace(DYNAMIC_STRIP_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            if ((l.contains("setting") || l.contains("सेटिंग")) && isShortDirectAppLaunch(l, "settings")) {
                return ParsedCommand.OpenSettings
            }
            if (isShortDirectAppLaunch(l.lowercase(), strippedName.lowercase())) {
                if (AppLauncher.isPaymentOrBankingPackage(strippedName)) {
                    return ParsedCommand.SafetyPaymentRefusal
                }
                return ParsedCommand.OpenDynamicApp(strippedName)
            }
        }

        return ParsedCommand.NeedsAiRouter
    }
}
