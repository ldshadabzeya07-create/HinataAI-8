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
    object GmailSmartTriage : ParsedCommand()
    data class ReadNamedEmail(val query: String) : ParsedCommand()
    data class ReadSocialOrWebArticle(
        val summarize: Boolean,
        val zoneHint: String = "center",
        val topicHint: String = ""
    ) : ParsedCommand()
    data class CleanComposeReply(val rawMessage: String, val targetHint: String = "") : ParsedCommand()
    data class SetCompanionMode(val enableWarmCompanion: Boolean) : ParsedCommand()
    data class ClipboardVaultCommand(val action: String, val index: Int = 1) : ParsedCommand()
    object UndoLastAction : ParsedCommand()
    data class OfflineMathOrUnit(val expression: String) : ParsedCommand()
    data class JarvisProtocol(val protocol: String) : ParsedCommand()
    object JarvisStatusReport : ParsedCommand()
    object JarvisScreenScan : ParsedCommand()
    data class DeepLinkTeleport(val target: String, val arg: String = "") : ParsedCommand()
    data class ExamCoachCommand(
        val action: String,
        val subject: String = "",
        val detail: String = "",
        val hour: Int = -1,
        val minute: Int = -1
    ) : ParsedCommand()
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
    data class ToggleFloatingBubble(val enable: Boolean) : ParsedCommand()
    data class ClickVisibleScreenVideo(val raw: String) : ParsedCommand()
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
    object OpenNotifications : ParsedCommand()
    object OpenQuickSettings : ParsedCommand()
    data class YouTubeSeek(val forward: Boolean) : ParsedCommand()
    data class YouTubeNextPrev(val next: Boolean) : ParsedCommand()
    data class ClickByText(val label: String) : ParsedCommand()
    data class AutoScrollReels(val enable: Boolean) : ParsedCommand()
    data class FindAndReplaceText(val oldText: String, val newText: String) : ParsedCommand()
    object DeleteLastWord : ParsedCommand()
    data class CompoundCommands(val clauses: List<String>) : ParsedCommand()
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
    private val COMPOUND_SPLIT_RX = Regex("(?:\\s*,\\s*|\\s+(?:aur|phir|fir|uske\\s+baad|and|then|also|और|फिर|उसके\\s+बाद)\\s+)", RegexOption.IGNORE_CASE)
    private val NO_SPLIT_DICTATION_RX = Regex("(?:\\b(?:type|likho|likh\\s+do|write|paste|reply|jawab)\\b|search\\s+box|chat\\s+box|message\\s+box|लिखो|लिख\\s+दो|रिप्लाई|जवाब)", RegexOption.IGNORE_CASE)
    private val NO_SPLIT_MEMORY_RX = Regex("(?:yaad\\s+rakh(?:na|lo)|memory\\s+(?:mein|me)\\s+(?:save|daal)|save\\s+kar\\s*(?:lo|do)|note\\s+rakh|remember\\s+this|याद\\s+रख|मेमोरी\\s*(?:में|मे)\\s*सेव)", RegexOption.IGNORE_CASE)
    private val NO_SPLIT_REMINDER_RX = Regex("(?:reminder|remind|yaad\\s*dila|रिमाइंडर|याद\\s*दिला)", RegexOption.IGNORE_CASE)
    private val NO_SPLIT_FIND_REPLACE_RX = Regex("(?:ko\\s+hatak[ae]r|ki\\s+jagah|\\breplace\\b.*\\bwith\\b|हटाकर|की\\s+जगह)", RegexOption.IGNORE_CASE)
    private val LEADING_WAKE_STRIP_RX = Regex("^(?:(?:(?:lucy|लूसी|hinata|heena|jarvis|mary|ld|hey|ok|please|plz|हिनाता|हीनता|जार्विस)\\b)[\\s,:]+)+", RegexOption.IGNORE_CASE)

    fun matchesStrictWakePhrase(rawTranscript: String, wakeName: String = "Lucy"): Boolean {
        return HinataVoiceHelper.isStrictLucyWakeCandidate(rawTranscript, wakeName)
    }

    private val YT_SEEK_FWD_RX = Regex("(?:(?:10|das|ten)\\s*(?:sec|secs|second|seconds|सेकंड)\\s*(?:aage|forward|skip)|(?:aage|forward|fast\\s*forward)\\s*(?:10|das|ten)\\s*(?:sec|secs|second|seconds|सेकंड)?|aage\\s*badhao\\s*video|आगे\\s*(?:बढ़ाओ|स्किप))", RegexOption.IGNORE_CASE)
    private val YT_SEEK_BWD_RX = Regex("(?:(?:10|das|ten)\\s*(?:sec|secs|second|seconds|सेकंड)\\s*(?:peeche|piche|back|rewind)|(?:peeche|piche|rewind|back)\\s*(?:10|das|ten)\\s*(?:sec|secs|second|seconds|सेकंड)|\\brewind\\b.*video|10\\s*सेकंड\\s*पीछे)", RegexOption.IGNORE_CASE)
    private val YT_NEXT_VIDEO_RX = Regex("(?:next\\s+video|agla\\s+video|agli\\s+video|अगला\\s+वीडियो|नेक्स्ट\\s+वीडियो)", RegexOption.IGNORE_CASE)
    private val YT_PREV_VIDEO_RX = Regex("(?:prev(?:ious)?\\s+video|pichh?la\\s+video|pichh?li\\s+video|पिछला\\s+वीडियो)", RegexOption.IGNORE_CASE)
    private val AUTO_SCROLL_START_RX = Regex("(?:auto\\s*scroll\\s*(?:shuru|start|chalu|on)|ऑटो\\s*स्क्रॉल\\s*(?:शुरू|चालू|ऑन))", RegexOption.IGNORE_CASE)
    private val AUTO_SCROLL_STOP_RX = Regex("(?:auto\\s*scroll\\s*(?:band|stop|off|roko)|ऑटो\\s*स्क्रॉल\\s*(?:बंद|रोको|ऑफ))", RegexOption.IGNORE_CASE)
    private val OPEN_NOTIFS_RX = Regex("(?:notification(?:s|\\s*panel|\\s*shade)?\\s*(?:kholo|open|dikhao|neeche)|नोटिफिकेशन\\s*(?:पैनल\\s*)?(?:खोलो|दिखाओ))", RegexOption.IGNORE_CASE)
    private val OPEN_QUICK_SETTINGS_RX = Regex("(?:quick\\s*settings?|control\\s*(?:panel|center)|क्विक\\s*सेटिंग्स?|कंट्रोल\\s*पैनल)\\s*(?:kholo|open|dikhao|खोलो)?", RegexOption.IGNORE_CASE)
    private val CLICK_BY_TEXT_PAT_1 = Regex("^(?:(?:hinata|lucy|jarvis|ld|hey|please|जरा)\\s+)*(.+?)\\s+(?:pe|par|ko)\\s+(?:click|tap|dabao|प्रेस|क्लिक|टैप)(?:\\s+(?:karo|kar|do|करो|दो))?[.!?\\s]*$", RegexOption.IGNORE_CASE)
    private val CLICK_BY_TEXT_PAT_2 = Regex("^(?:(?:hinata|lucy|jarvis|ld|hey|please|जरा)\\s+)*(?:click|tap|press|क्लिक|टैप)\\s+(?:on\\s+)?(.+?)(?:\\s+(?:pe|par|button|बटन|करो))?[.!?\\s]*$", RegexOption.IGNORE_CASE)
    private val DELETE_LAST_WORD_RX = Regex("(?:pichh?la\\s+(?:shabd|word|lafz)\\s+(?:hatao|hatado|delete|mitao)|(?:last|aakhiri|akhiri)\\s+(?:word|shabd)\\s+(?:hatao|delete|remove)|delete\\s+last\\s+word|undo\\s+last\\s+word|पिछला\\s+शब्द\\s+(?:हटाओ|डिलीट)|आखिरी\\s+शब्द\\s+हटाओ)", RegexOption.IGNORE_CASE)
    private val FIND_REPLACE_PAT_1 = Regex("^(?:(?:hinata|lucy|jarvis|ld|hey|please)\\s+)*(.+?)\\s+(?:ko\\s+hata\\s*k[ae]r|hata\\s*k[ae]r|ki\\s+jagah(?:\\s+par)?)\\s+(.+?)(?:\\s+(?:likho|likh\\s+do|type\\s+karo|kar\\s+do|daal\\s+do|रखो|लिखो))?[.!?\\s]*$", RegexOption.IGNORE_CASE)
    private val FIND_REPLACE_PAT_2 = Regex("^(?:(?:hinata|lucy|jarvis|ld|hey|please)\\s+)*replace\\s+(.+?)\\s+with\\s+(.+?)[.!?\\s]*$", RegexOption.IGNORE_CASE)

    private val CAMERA_VISION_RX = Regex("(camera\\s*se\\s*dekho|camera\\s*open|camera\\s*on|smart\\s*lens|google\\s*lens|object\\s*scan|scan\\s*karo|ye\\s*kya\\s*hai|yeh\\s*kya\\s*hai|dekho\\s*ye\\s*kya\\s*hai|dekho\\s*yeh\\s*kya\\s*hai|samne\\s*kya\\s*hai|iska\\s*(color|colour|rang|brand|expiry)|expiry\\s*date|kaun\\s*sa\\s*(language|brand|bhasha)|ye\\s*kaun\\s*sa\\s*language|yeh\\s*kaun\\s*sa\\s*language|iske\\s*baare\\s*mein\\s*batao|read\\s*this|color\\s*batao|colour\\s*batao|qr\\s*check|कैमरा\\s*से\\s*देखो|कैमरा\\s*ओपन|कैमरा\\s*खोलो|ये\\s*क्या\\s*है|यह\\s*क्या\\s*है|देखो\\s*ये\\s*क्या\\s*है|देखो\\s*यह\\s*क्या\\s*है|सामने\\s*क्या\\s*है|इसका\\s*(कलर|ब्रांड|एक्सपायरी)|एक्सपायरी\\s*डेट|कौन\\s*सा\\s*(लैंग्वेज|ब्रांड|भाषा)|इसके\\s*बारे\\s*में\\s*बताओ|कलर\\s*बताओ|रंग\\s*बताओ|ऑब्जेक्ट\\s*बताओ)", RegexOption.IGNORE_CASE)
    private val CANCEL_SLEEP_TIMER_RX = Regex("((sleep|media|स्लीप|गाना)\\s*timer\\s*(cancel|band|stop|hat[ao]|remove|off|कैंसल|बंद|हटा)|(cancel|hat[ao]|remove)\\s*(sleep\\s*timer|timer|टाइमर)|timer\\s*(hat[ao]|cancel|कैंसल|हटा))", RegexOption.IGNORE_CASE)
    private val UNIVERSAL_SLEEP_CUE_RX = Regex("(sleep\\s*timer|स्लीप\\s*टाइमर|screen\\s*lock|स्क्रीन\\s*लॉक|sab\\s*band|सब\\s*बंद|(?:platform|प्लेटफॉर्म|spotify|स्पॉटिफाई|youtube|यूट्यूब|युट्यूब|chrome|क्रोम|instagram|इंस्टाग्राम|jiosaavn|saavn|mx\\s*player).*(?:timer|टाइमर|sleep|स्लीप|band|बंद|lock|लॉक)|(?:timer|टाइमर|sleep|स्लीप|band|बंद|lock|लॉक).*(?:platform|प्लेटफॉर्म|spotify|स्पॉटिफाई|youtube|यूट्यूब|युट्यूब|chrome|क्रोम|instagram|इंस्टाग्राम|jiosaavn|saavn|mx\\s*player))", RegexOption.IGNORE_CASE)
    private val LOCAL_FILE_CUE_RX = Regex("(file|files|फाइल|फ़ाइल|local|लोकल|mono|मोनो|random|रैंडम|storage|स्टोरेज|offline|ऑफलाइन)", RegexOption.IGNORE_CASE)

    private val SCREEN_TRANSLATE_RX = Regex("(ise\\s*hindi\\s*(mein|me)\\s*samjhao|screen\\s*translate|is\\s*page\\s*ka\\s*(summary|matlab)|screen\\s*(ka\\s*)?summary|screen\\s*samjhao|hindi\\s*(mein|me)\\s*translate|screen\\s*padh(?:o|\\s*ke\\s*sunao)?|read\\s*(?:this\\s*)?screen|screen\\s*(?:par|pe)\\s*kya\\s*likha|इसे\\s*हिंदी\\s*में\\s*समझाओ|स्क्रीन\\s*ट्रांसलेट|इस\\s*पेज\\s*का\\s*समरी|स्क्रीन\\s*समझाओ|स्क्रीन\\s*पढ़ो|स्क्रीन\\s*पढ़\\s*के\\s*सुनाओ|स्क्रीन\\s*पर\\s*क्या\\s*लिखा)", RegexOption.IGNORE_CASE)
    private val NOTIF_READ_RX = Regex("((upar\\s*(wala|ka)|sabse\\s*upar|status\\s*bar|whatsapp|sms|telegram|naya|new|latest|kiska|koi|unread|ऊपर\\s*(वाला|का)|सबसे\\s*ऊपर|व्हाट्सएप|नया|किसका)\\s*(?:ka\\s*|ke\\s*|par\\s*|pe\\s*|का\\s*|के\\s*|पर\\s*)?(message|msg|notification|मैसेज|नोटिफिकेशन)|(message|msg|notification|मैसेज|नोटिफिकेशन)\\s*(padho|padh\\s*do|read|sunao|aaya|aaye|पढ़ो|पढ़\\s*के\\s*सुनाओ|सुनाओ|आया)|read\\s*notifications?)", RegexOption.IGNORE_CASE)
    private val NOTIF_READ_EXCLUDE_RX = Regex("(whatsapp\\s*(open|kholo)|व्हाट्सएप\\s*(ओपन|खोलो)|message\\s*(bhejo|likho|mein\\s*(bolo|likho|batao))|reply|रिप्लाई|जवाब|मैसेज\\s*(में|मे)\\s*(बोलो|लिखो|बताओ))", RegexOption.IGNORE_CASE)
    private val NOTIF_REPLY_EXPLICIT_CONTEXT_RX = Regex("\\b(?:notification|notif|whatsapp|message|msg|chat|नोटिफिकेशन|व्हाट्सएप|मैसेज|चैट)\\b", RegexOption.IGNORE_CASE)
    private val NOTIF_REPLY_STRICT_START_RX = Regex("^(?:(?:lucy|lusi|luci|hinata|jarvis|ld|hey)[\\s,]+)*(?:(?:isko|usko|is\\s*(?:notification|whatsapp|message|msg|chat)|इसको|उसको)\\s+)?(?:reply\\s+(?:karo|kar|do|de\\s*do|bhejo|bhej\\s*do)|jawab\\s+(?:bhej\\s*do|bhejo|de\\s*do)|रिप्लाई\\s+(?:करो|कर|दो|दे\\s*दो|भेजो)|जवाब\\s+(?:भेज\\s*दो|दे\\s*दो))(?:\\s*(?:karo|kar|do|de|करो|कर|दो|कि|की|:|,|-))*\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val NOTIF_REPLY_RX = Regex("(?:(?:notification|notif|whatsapp|message|msg|chat|नोटिफिकेशन|व्हाट्सएप|मैसेज|चैट)(?:\\s+(?:pe|par|mein|me|ka|ki|ke|ko|पे|पर|में|का|की|के|को))?\\s*(?:reply\\s+(?:karo|kar|do|de\\s*do|bhejo|bhej\\s*do)|jawab\\s+(?:bhej\\s*do|bhejo|do|de\\s*do)|रिप्लाई\\s+(?:करो|कर|दो|दे\\s*दो|भेजो)|जवाब\\s+(?:भेज\\s*दो|दे\\s*दो|दो|भेजो))|(?:message|msg|मैसेज)\\s*(?:reply|mein\\s*(?:bolo|likho|batao|bhejo)|में\\s*(?:बोलो|लिखो|बताओ|भेजो))|(?:reply|jawab|रिप्लाई|जवाब)\\s*(?:karo|kar|do|de\\s*do|bhejo|bhej\\s*do|करो|कर|दो|दे\\s*दो|भेजो)\\s+(?:on|in|to|for|pe|par|mein|me)?\\s*(?:notification|notif|whatsapp|message|msg|chat|नोटिफिकेशन|व्हाट्सएप|मैसेज|चैट))(?:\\s*(?:karo|kar|do|de|करो|कर|दो|कि|की|:|,|-))*(?:\\s*/\\s*(?:reply(?:\\s+(?:karo|do))?|रिप्लाई(?:\\s+(?:करो|दो))?)\\s*)?\\s+(.+)$", RegexOption.IGNORE_CASE)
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
    private val BATTERY_STATUS_RX = Regex("(battery\\s*(kitni|kitna|status|percent|percentage|check|batao)|charge\\s*(kitna|kitni|percentage|percent|batao)|charging\\s*(kitni|kitna|status)|phone\\s*status|device\\s*status|storage\\s*(kitna|bacha|batao|check)|बैटरी\\s*(कितनी|कितना|परसेंट|प्रतिशत|बताओ|स्टेटस)|चार्ज\\s*(कितना|कितनी|परसेंट|प्रतिशत)|फोन\\s*स्टेटस|स्टोरेज\\s*(कितना|बचा|बताओ))", RegexOption.IGNORE_CASE)
    private val BUBBLE_TOGGLE_RX = Regex("(floating\\s*bubble|bubble\\s*(?:ko\\s*)?(?:on|off|chalu|band|start|stop|hide|show|enable|disable)|बबल\\s*(?:ऑन|ऑफ|चालू|बंद|शुरू|दिखाओ|हटाओ))", RegexOption.IGNORE_CASE)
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
    private val WEATHER_RX = Regex("(mausam|weather|temperature|barish|thandi|thanda|garmi|humidity|मौसम|तापमान|बारिश|गर्मी|ठंड|ठंडी)", RegexOption.IGNORE_CASE)
    private val MOOD_RX = Regex("(mera\\s+mood|mood\\s+kaisa|kaisa\\s+mood|मेरा\\s+मूड|मूड\\s+कैसा|कैसा\\s+मूड)", RegexOption.IGNORE_CASE)

    private val MEM_WORD_RX = Regex("(memory|memories|मेमोरी)", RegexOption.IGNORE_CASE)
    private val MEM_DEL_VERB_RX = Regex("(hata\\s*do|hatao|delete|remove|clear|saaf\\s*karo|bhool\\s*jao|हटा\\s*दो|डिलीट|साफ\\s*करो|भूल\\s*जाओ)", RegexOption.IGNORE_CASE)
    private val ALL_WORD_RX = Regex("(saari|saare|sab|sabhi|all|सारी|सारे|सभी|सब)", RegexOption.IGNORE_CASE)
    private val MEM_DEL_STRIP_EN_RX = Regex("(hinata|heena|meri|mere|mera|memory|memories|se|mein|me|wala|wali|hata\\s*do|hatao|delete|remove|clear|saaf\\s*karo|bhool\\s*jao|karo|do|please)", RegexOption.IGNORE_CASE)
    private val MEM_DEL_STRIP_HI_RX = Regex("(हीनता|हिनाता|मेरी|मेरे|मेरा|मेमोरी|से|में|वाला|वाली|हटा\\s*दो|डिलीट|साफ\\s*करो|भूल\\s*जाओ|करो|दो)")
    private val MEM_RECALL_RX = Regex("(kya\\s+yaad\\s+hai|yaad\\s+hai\\s+(?:kya|tumhe|aapko)|tumhe\\s+mere\\s+baare\\s+(?:mein|me)\\s+kya\\s+yaad|mere\\s+baare\\s+(?:mein|me)\\s+kya\\s+yaad|tumko\\s+kya\\s+yaad|memories\\s*(?:dikhao|batao)|meri\\s+memory|mera\\s+(?:favorite|favourite|pasandida|naam|name|birthday|bday|janamdin|goal|dream|plan|city|color|colour|rang|food|khana|game|hobby|subject|school|college|best\\s*friend)\\s+(?:kya|kaun)\\s+hai|maine\\s+kya\\s+save\\s+kar|मेरी\\s+मेमोरी|क्या\\s+याद\\s+है|मेरे\\s+बारे\\s+में\\s+क्या\\s+याद|मेरा\\s+(?:फेवरेट|पसंदीदा|नाम|जन्मदिन|रंग)\\s+क्या\\s+है)", RegexOption.IGNORE_CASE)
    private val MEM_SEARCH_VERB_RX = Regex("(search|dhoondho|dhundho|batao|dikhao|check|सर्च|ढूंढो|बताओ|दिखाओ)", RegexOption.IGNORE_CASE)
    private val MEM_RECALL_STRIP_EN_RX = Regex("(hinata|lucy|jarvis|heena|tumhe|tumko|aapko|mere\\s+baare\\s+mein|mere\\s+bare\\s+me|kya\\s+yaad\\s+hai|yaad\\s+hai\\s+kya|meri|mere|memory|memories|mein|me|se|ke\\s+baare|kya|kaun|hai|search|dhoondho|dhundho|batao|dikhao|check|please|mera)", RegexOption.IGNORE_CASE)
    private val MEM_RECALL_STRIP_HI_RX = Regex("(हीनता|हिनाता|लूसी|तुम्हें|तुमको|आपको|मेरे\\s+बारे\\s+में|क्या\\s+याद\\s+है|मेरी|मेरा|मेमोरी|में|से|सर्च|ढूंढो|बताओ|दिखाओ|क्या|कौन|है)")
    private val MEM_SAVE_RX = Regex("(memory\\s+(?:mein|me)\\s+(?:save|daal|rakh)|save\\s+kar\\s*(?:lo|do|lena)\\s*(?:ki)?|yaad\\s+rakh(?:na|lo|le)|note\\s+rakh(?:na|lo)|remember\\s+(?:this|that)|मेमोरी\\s*(?:में|मे)\\s*(?:सेव|डाल|रख)|सेव\\s*कर\\s*(?:लो|दो)|याद\\s*रख(?:ना|लो)?)", RegexOption.IGNORE_CASE)
    private val REMINDER_TIME_GUARD_RX = Regex("(reminder|remind|yaad\\s*dila|baje|बजे|रिमाइंडर|याद\\s*दिला)", RegexOption.IGNORE_CASE)
    private val MEM_SAVE_LEAD_STRIP_RX = Regex("^(?:(?:hinata|lucy|jarvis|ld|heena|hey|ok|please|tum|aap|apne|apni|meri|mere|is\\s+baat\\s+ko|yeh\\s+baat|ye\\s+baat|हिनाता|हीनता|लूसी|तुम|आप|अपने|अपनी)[\\s,:]+)*(?:memory\\s+(?:mein|me)\\s+)?(?:(?:save|daal|rakh)\\s*(?:kar\\s*(?:lo|do|lena|de)|lo|do)?|yaad\\s+rakh(?:na|lo|le)?|note\\s+rakh(?:na|lo)|remember(?:\\s+this|\\s+that)?|मेमोरी\\s*(?:में|मे)\\s*(?:सेव|डाल|रख)\\s*(?:कर\\s*(?:लो|दो))?|सेव\\s*कर\\s*(?:लो|दो)|याद\\s*रख(?:ना|लो)?)(?:\\s*(?:kar\\s*(?:lo|do)|ki|that|:|,|-|—|कि))?\\s*", RegexOption.IGNORE_CASE)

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
    private val READ_OR_EMAIL_INTENT_RX = Regex("(padh|padho|read|batao|mail|email|gmail|kya\\s+aaya|inbox|message|ईमेल|मेल|पढ़ो|पढ़\\s*के|बताओ|इनबॉक्स|मैसेज)", RegexOption.IGNORE_CASE)
    private val GOOGLE_EXPLICIT_SEARCH_RX = Regex("(google\\s*(?:pe|par|mein|me)\\s*search|गूगल\\s*(?:पर|पे|में)\\s*सर्च)", RegexOption.IGNORE_CASE)
    private val GOOGLE_STRIP_RX = Regex("(lucy|hinata|हिनाता|हीनता|लूसी|google|गूगल|pe|par|पर|mein|में|search|सर्च|karo|करो|kar|do|दो|please)", RegexOption.IGNORE_CASE)
    private val YT_SCREEN_PLAY_CTX_RX = Regex("(samne\\s*wal[aei]|saamne\\s*wal[aei]|ye\\s*wal[aei]|yeh\\s*wal[aei]|is\\s*(?:video|song|gaane)\\s*ko|pehla\\s*(?:video|song|gaana)|first\\s*video|play\\s+(?:the\\s+)?video\\s+on\\s+screen|screen\\s+wal[aei]\\s*(?:video|song|gaana)|सामने\\s*वाल[ाेी]|ये\\s*वाल[ाेी]|यह\\s*वाल[ाेी]|पहला\\s*(?:वीडियो|गाना)|स्क्रीन\\s*वाल[ाेी])", RegexOption.IGNORE_CASE)
    private val YT_EXPLICIT_SCREEN_PLAY_RX = Regex("(?:samne\\s*wal[aei]\\s*(?:video|song|gaana)|saamne\\s*wal[aei]\\s*(?:video|song|gaana)|play\\s+(?:the\\s+)?video\\s+on\\s+screen|pehla\\s*video\\s*(?:play|chalao)|सामने\\s*वाल[ाेी]\\s*(?:वीडियो|गाना|सॉन्ग))", RegexOption.IGNORE_CASE)
    private val YT_PLAY_VERB_SIMPLE_RX = Regex("(play|chalao|chala|open|kholo|start|sunao|लगाओ|चलाओ|प्ले|सुनाओ)", RegexOption.IGNORE_CASE)

    private val WAKE_WORD_RX = Regex("(wake\\s*word|hands\\s*free|auto\\s*listen|बिना\\s*टैप|ऑटो\\s*सुन)", RegexOption.IGNORE_CASE)
    private val SELF_AUDIT_RX = Regex("(apna\\s*(?:system|khud)\\s*(?:scan|check|audit)|khud\\s*ko\\s*scan|\\b(?:self|system)\\s*audit\\b|full\\s*audit|apni\\s*khamiy?an?\\s*batao|diagnostic\\s*report|system\\s*khami|अपना\\s*सिस्टम\\s*(?:स्कैन|ऑडिट)|अपनी\\s*खामियां\\s*बताओ|सिस्टम\\s*ऑडिट)", RegexOption.IGNORE_CASE)
    private val PROTOCOL_STUDY_RX = Regex("(?:\\bprotocol\\s+study\\b|\\bstudy\\s+protocol\\b|प्रोटोकॉल\\s*स्टडी|स्टडी\\s*प्रोटोकॉल)", RegexOption.IGNORE_CASE)
    private val PROTOCOL_GAME_RX = Regex("(?:\\bprotocol\\s+gam(?:e|ing)\\b|\\bgam(?:e|ing)\\s+protocol\\b|प्रोटोकॉल\\s*गेम|गेम\\s*प्रोटोकॉल)", RegexOption.IGNORE_CASE)
    private val PROTOCOL_SLEEP_RX = Regex("(?:\\bprotocol\\s+sleep\\b|\\bsleep\\s+protocol\\b|प्रोटोकॉल\\s*स्लीप|स्लीप\\s*प्रोटोकॉल)", RegexOption.IGNORE_CASE)
    private val JARVIS_HUD_RX = Regex("(?:\\bstatus\\s+report\\b|\\btactical\\s+hud\\b|\\bjarvis\\s+(?:hud|status)\\b|system\\s+status\\s*(?:batao|dikhao|report)?|सिस्टम\\s*स्टेटस|स्टेटस\\s*रिपोर्ट)", RegexOption.IGNORE_CASE)
    private val JARVIS_SCAN_RX = Regex("(?:(?:is\\s+)?screen\\s+(?:ko\\s+)?(?:scan|analyze)\\s*(?:karo|kijiye)?|\\bscan\\s+karo\\b|\\bjarvis\\s+scan\\b|स्क्रीन\\s*स्कैन\\s*करो|स्कैन\\s*करो)", RegexOption.IGNORE_CASE)
    private val EXAM_MASTERED_RX = Regex("(?:100\\s*%\\s*(?:yaad|yad|master|complete)|mujhe\\s+(?:100\\s*%\\s*)?(?:yaad|yad)\\s+ho\\s+gaya|khud\\s+likh\\s+sakt[ae]|पक्का\\s+याद\\s+हो\\s+गया|खुद\\s+लिख\\s+सकता)", RegexOption.IGNORE_CASE)
    private val EXAM_TODAY_REV_RX = Regex("(?:revision|revise|रिवीजन|pdf\\s*(?:se\\s*)?padhao|pdf\\s*(?:se\\s*)?(?:revise|revision|taiyari)|पीडीएफ\\s*(?:से\\s*)?पढ़ाओ|पीडीएफ\\s*(?:से\\s*)?(?:रिवीजन|तैयारी)|notes\\s*(?:se\\s*)?padhao|नोट्स\\s*(?:से\\s*)?पढ़ाओ|exam\\s*ki\\s*taiyari|एग्जाम\\s*की\\s*तैयारी|exam\\s*quiz|test\\s*lo|टेस्ट\\s*लो|quiz\\s*(?:shuru|start|lo|karo)|(?:pdf|exam|chapter|notes|पीडीएफ|एग्जाम|चैप्टर|नोट्स)\\s*(?:se\\s*)?(?:padhao|पढ़ाओ|पढ़ाइए))", RegexOption.IGNORE_CASE)
    private val EXAM_PROGRESS_RX = Regex("(?:exam\\s+(?:coach\\s+)?progress|revision\\s+progress|kitna\\s+(?:yaad|master)\\s+hua|एग्जाम\\s+प्रोग्रेस)", RegexOption.IGNORE_CASE)
    private val EXAM_OPEN_RX = Regex("(?:exam\\s*coach\\s*(?:kholo|open|dikhao|chalu)?|pdf\\s*mastery\\s*coach|एग्जाम\\s*कोच)", RegexOption.IGNORE_CASE)
    private val EXAM_ASK_NEXT_RX = Regex("(?:(?:agla\\s+)?(?:question|sawal|sawāl)\\s*(?:pucho|batao|dikhao)|next\\s+question\\s*(?:please|pucho)?|अगला\\s*(?:सवाल|क्वेश्चन)\\s*(?:पूछो|बताओ)?|सवाल\\s*पूछो|क्वेश्चन\\s*पूछो)", RegexOption.IGNORE_CASE)
    private val EXAM_SUBJ_STUDY_VERB_RX = Regex("(?:padhao|पढ़ाओ|पढ़ाइए|revision|रिवीजन|revise|test\\s*lo|टेस्ट\\s*लो|quiz|practice|taiyari|तैयारी)", RegexOption.IGNORE_CASE)
    private val EXAM_SUBJ_HINT_RX = Regex("(?:^|[\\s,.:;?!'\"()\\-])(social\\s*science|सामाजिक\\s*विज्ञान|सोशल\\s*साइंस|non[-\\s]*hindi|नॉन[-\\s]*हिंदी|history|geography|civics|economics|social|sst|mathematics|maths|math|गणित|मैथ्स|मैथ|physics|chemistry|biology|science|विज्ञान|साइंस|फिजिक्स|केमिस्ट्री|बायोलॉजी|urdu|उर्दू|hindi|हिंदी|english|इंग्लिश|commerce|computer)(?=$|[\\s,.:;?!'\"()\\-])", RegexOption.IGNORE_CASE)
    private val EXAM_ROZ_SCHED_RX = Regex("\\b(?:roz|daily|har\\s+din|रोज|डेली)\\b.*\\b(\\d{1,2})(?:[:.](\\d{2}))?\\s*(?:baje|am|pm|बजे)?", RegexOption.IGNORE_CASE)
    private val TELEPORT_BAT_RX = Regex("(?:battery\\s+(?:usage\\s+|settings\\s+)?(?:kholo|open|pe\\s+jao|teleport)|बैटरी\\s*सेटिंग)", RegexOption.IGNORE_CASE)
    private val TELEPORT_STR_RX = Regex("(?:(?:internal\\s+|phone\\s+)?storage\\s+(?:settings\\s+)?(?:kholo|open|pe\\s+jao|teleport)|स्टोरेज\\s*सेटिंग)", RegexOption.IGNORE_CASE)
    private val TELEPORT_APPINFO_RX = Regex("(?:app\\s+info\\s*(?:kholo|open|pe\\s+jao)?|app\\s+details\\s*(?:kholo|open)?)", RegexOption.IGNORE_CASE)
    private val TELEPORT_WA_CHAT_RX = Regex("(?:whatsapp\\s+(?:par|pe|mein)?\\s*(?:chat|msg)\\s*(?:kholo|open)?|(.+?)\\s+(?:ka|ki)\\s+whatsapp\\s+chat\\s*(?:kholo|open)?)", RegexOption.IGNORE_CASE)
    private val TELEPORT_MAPS_NAV_RX = Regex("(?:(?:google\\s+maps\\s+)?navigation\\s+(?:to\\s+|for\\s+)?(.+)|(.+?)\\s+(?:ka|ke\\s+liye)\\s+(?:rasta|navigation)\\s*(?:chalu|shuru|lagao|dikhao|batao)|navigate\\s+to\\s+(.+))", RegexOption.IGNORE_CASE)
    private val UNDO_LAST_RX = Regex("(?:pichh?la\\s+(?:kaam|action)\\s*(?:wapas|undo)\\s*(?:karo|kijiye)?|\\bundo\\s*(?:karo|kijiye|please)?\\b|\\blast\\s+action\\s*(?:wapas|undo)|पिछला\\s*(?:काम|एक्शन)\\s*वापस|अंडू\\s*करो)", RegexOption.IGNORE_CASE)
    private val COMPANION_ON_RX = Regex("(?:(?:warm\\s+)?companion\\s*mode\\s*(?:on|chalu|start|activate)|girlfriend\\s*mode\\s*(?:on|chalu|start|activate)|कंपैनियन\\s*मोड\\s*(?:ऑन|चालू)|गर्लफ्रेंड\\s*मोड\\s*(?:ऑन|चालू))", RegexOption.IGNORE_CASE)
    private val COMPANION_OFF_RX = Regex("(?:jarvis\\s*(?:pro)?\\s*mode\\s*(?:on|chalu|start|activate)|(?:warm\\s+)?companion\\s*mode\\s*(?:off|band)|girlfriend\\s*mode\\s*(?:off|band)|जार्विस\\s*प्रो\\s*मोड|कंपैनियन\\s*मोड\\s*(?:ऑफ|बंद))", RegexOption.IGNORE_CASE)
    private val CLIPBOARD_SHOW_RX = Regex("(?:clipboard\\s*(?:dikhao|show|list|batao|vault)|क्लिपबोर्ड\\s*(?:दिखाओ|बताओ))", RegexOption.IGNORE_CASE)
    private val CLIPBOARD_LAST_RX = Regex("(?:pichh?la\\s+copy\\s+(?:kya\\s+tha|batao|dikhao)|last\\s+copied\\s*(?:kya|text|batao)?|पिछला\\s*कॉपी\\s*क्या\\s*था)", RegexOption.IGNORE_CASE)
    private val CLIPBOARD_PASTE_NUM_RX = Regex("(?:clipboard\\s*(?:se|mein\\s*se)?\\s*(?:number|item|#)?\\s*(\\d{1,2})\\s*(?:paste|likho|type)?|paste\\s+clipboard\\s*(\\d{1,2}))", RegexOption.IGNORE_CASE)
    private val GMAIL_TRIAGE_RX = Regex("(?:(?:mera\\s+)?(?:e?mail|gmail)\\s*(?:kholo|open|check)\\s*(?:karo|karke)?.*?(?:important|naya|new|unread|batao|summary)|naya\\s+e?mail\\s+check|important\\s+e?mail\\s+batao|gmail\\s*(?:inbox\\s*)?(?:check|triage|scan)|ईमेल\\s*(?:खोलो|चेक)\\s*.*?(?:इंपॉर्टेंट|जरूरी|नया))", RegexOption.IGNORE_CASE)
    private val NAMED_EMAIL_RX = Regex("(.+?)\\s+(?:wala|wali|ka|ki|ke)\\s+(?:e?mail|gmail|mail)\\s*(?:kholo|open|padho|read|batao).*$", RegexOption.IGNORE_CASE)
    private val SOCIAL_READ_RX = Regex("^(?:(?:lucy|lusi|luci|hinata|jarvis|ld|hey)[\\s,]+)*(?:(?:is|yeh|ye|this|the)\\s+(?:post|article|email|mail|page|tweet|news|\\u092A\\u094B\\u0938\\u094D\\u091F)(?:\\s+ko)?\\s+|(?:post|article|tweet|feed|\\u092A\\u094B\\u0938\\u094D\\u091F)(?:\\s+ko)?\\s+|(?:beech|bich|middle|center|centre|\\u092C\\u0940\\u091A)\\s*(?:wala|wali|wale|\\u0935\\u093E\\u0932\\u093E|\\u0935\\u093E\\u0932\\u0940)?(?:\\s*(?:post|article|tweet|feed|\\u092A\\u094B\\u0938\\u094D\\u091F))?(?:\\s+(?:ko|ka|ki))?\\s+|(?:isko|iska|\\u0907\\u0938\\u0915\\u094B|\\u0907\\u0938\\u0915\\u093E)\\s+)?(?:padho|padh\\s*ke\\s*sunao|summary\\s+batao|summarize(?:\\s*(?:it|this|karo))?|read(?:\\s+(?:this|it|karo))?|\\u092A\\u0922\\u093C\\u094B|\\u092A\\u0922\\u093C\\s*\\u0915\\u0947\\s*\\u0938\\u0941\\u0928\\u093E\\u0913|\\u0938\\u092E\\u0930\\u0940\\s*\\u092C\\u0924\\u093E\\u0913|\\u0907\\u0938\\u0915\\u093E\\s*\\u0938\\u092E\\u0930\\u0940\\s*\\u092C\\u0924\\u093E\\u0913)[.!\\s]*$", RegexOption.IGNORE_CASE)
    private val SOCIAL_FEED_EXCLUDE_RX = Regex("(?:email|gmail|mail|message|msg|notification|notif|whatsapp|sms|telegram|pdf|notes?|document|gaana|song|songs|music|video|screen|screenshot|kahani|story|joke|shayari|मैसेज|नोटिफिकेशन|ईमेल|मेल|पीडीएफ|गाना|वीडियो|कहानी|जोक|शायरी)", RegexOption.IGNORE_CASE)
    private val SOCIAL_TOP_RX = Regex("^(?:(?:lucy|lusi|luci|hinata|jarvis|ld|hey)[\\s,]+)*(?:(?:sabse|ekdum)\\s+)?(?:upar|top|first|\\u090A\\u092A\\u0930|\\u092A\\u0939\\u0932\\u093E|\\u092A\\u0939\\u0932\\u0940)\\s*(?:wala|wali|wale|ka|ki|post|article|tweet|news|feed|\\u0935\\u093E\\u0932\\u093E|\\u0935\\u093E\\u0932\\u0940)?(?:\\s*(?:post|article|tweet|news|feed|\\u092A\\u094B\\u0938\\u094D\\u091F))?(?:\\s*(?:ko|ki|ka))?\\s*(?:padho|padh\\s*ke\\s*sunao|read(?:\\s*karo)?|sunao|summary\\s+batao|summarize(?:\\s*(?:it|this|karo))?|\\u092A\\u0922\\u093C\\u094B|\\u092A\\u0922\\u093C\\s*\\u0915\\u0947\\s*\\u0938\\u0941\\u0928\\u093E\\u0913|\\u0938\\u0941\\u0928\\u093E\\u0913|\\u0938\\u092E\\u0930\\u0940\\s*\\u092C\\u0924\\u093E\\u0913)[.!\\s]*$", RegexOption.IGNORE_CASE)
    private val SOCIAL_BOTTOM_RX = Regex("^(?:(?:lucy|lusi|luci|hinata|jarvis|ld|hey)[\\s,]+)*(?:(?:sabse|ekdum)\\s+)?(?:niche|neeche|nichle|bottom|last|\\u0928\\u0940\\u091A\\u0947|\\u0906\\u0916\\u093F\\u0930\\u0940|\\u0928\\u093F\\u091A\\u0932\\u093E|\\u0928\\u093F\\u091A\\u0932\\u0940)\\s*(?:wala|wali|wale|ka|ki|post|article|tweet|news|feed|\\u0935\\u093E\\u0932\\u093E|\\u0935\\u093E\\u0932\\u0940)?(?:\\s*(?:post|article|tweet|news|feed|\\u092A\\u094B\\u0938\\u094D\\u091F))?(?:\\s*(?:ko|ki|ka))?\\s*(?:padho|padh\\s*ke\\s*sunao|read(?:\\s*karo)?|sunao|summary\\s+batao|summarize(?:\\s*(?:it|this|karo))?|\\u092A\\u0922\\u093C\\u094B|\\u092A\\u0922\\u093C\\s*\\u0915\\u0947\\s*\\u0938\\u0941\\u0928\\u093E\\u0913|\\u0938\\u0941\\u0928\\u093E\\u0913|\\u0938\\u092E\\u0930\\u0940\\s*\\u092C\\u0924\\u093E\\u0913)[.!\\s]*$", RegexOption.IGNORE_CASE)
    private val SOCIAL_TOPIC_RX = Regex("^(?:(?:lucy|lusi|luci|hinata|jarvis|ld|hey)[\\s,]+)*(.+?)\\s+(?:(?:wala|wali|wale|\\u0935\\u093E\\u0932\\u093E|\\u0935\\u093E\\u0932\\u0940|\\u0935\\u093E\\u0932\\u0947)(?:\\s+(?:post|article|tweet|feed|news|\\u092A\\u094B\\u0938\\u094D\\u091F))?|(?:post|article|tweet|\\u092A\\u094B\\u0938\\u094D\\u091F))(?:\\s+(?:ko|ka|ki))?\\s+(?:padho|padh\\s*ke\\s*sunao|summary\\s+batao|summarize(?:\\s*(?:it|this|karo))?|read(?:\\s*(?:this|it|karo))?|sunao|\\u092A\\u0922\\u093C\\u094B|\\u092A\\u0922\\u093C\\s*\\u0915\\u0947\\s*\\u0938\\u0941\\u0928\\u093E\\u0913|\\u0938\\u092E\\u0930\\u0940\\s*\\u092C\\u0924\\u093E\\u0913)[.!\\s]*$", RegexOption.IGNORE_CASE)
    private val CLEAN_COMPOSE_RX = Regex("(?:reply\\s+box\\s+(?:kholo|open)|(?:is\\s+)?(?:email|mail|post|tweet|page)\\s+(?:mein|me|par|pe)\\s+(?:reply|comment)|(?:isme|is\\s+mein|is\\s+me)\\s+comment\\s+(?:likho|likh\\s+do|type)|(?:reply|comment)\\s+(?:likho|likh\\s+do|type\\s+karo)(?:\\s+ki|\\s+ke)?\\s+.+)", RegexOption.IGNORE_CASE)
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

    fun normalizeDigitsToEnglish(text: String): String {
        if (text.none { it in '\u0966'..'\u096F' }) return text
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (ch in '\u0966'..'\u096F') {
                sb.append(('0'.code + (ch.code - '\u0966'.code)).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun normalizeHindiDigits(s: String): String = normalizeDigitsToEnglish(s)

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

    private fun normalizeSubjectName(raw: String): String {
        val norm = raw.trim().lowercase().replace(Regex("\\s+"), " ")
        return when (norm) {
            "social science", "social", "sst", "सोशल साइंस", "सामाजिक विज्ञान",
            "history", "geography", "civics", "economics" -> "Social Science"
            "math", "maths", "mathematics", "गणित", "मैथ", "मैथ्स" -> "Maths"
            "science", "physics", "chemistry", "biology",
            "विज्ञान", "साइंस", "फिजिक्स", "केमिस्ट्री", "बायोलॉजी" -> "Science"
            "urdu", "उर्दू" -> "Urdu"
            "non hindi", "non-hindi", "nonhindi", "hindi", "नॉन हिंदी", "नॉन-हिंदी", "हिंदी" -> "Non-Hindi"
            "english", "इंग्लिश" -> "English"
            "computer" -> "Computer"
            "commerce" -> "Commerce"
            else -> raw.trim().replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
        }
    }

    private fun hasNoSplitProtectedIntent(raw: String): Boolean {
        return NO_SPLIT_DICTATION_RX.containsMatchIn(raw) ||
            NO_SPLIT_MEMORY_RX.containsMatchIn(raw) ||
            NO_SPLIT_REMINDER_RX.containsMatchIn(raw) ||
            NO_SPLIT_FIND_REPLACE_RX.containsMatchIn(raw) ||
            CLEAN_COMPOSE_RX.containsMatchIn(raw) ||
            GMAIL_TRIAGE_RX.containsMatchIn(raw) ||
            NAMED_EMAIL_RX.containsMatchIn(raw) ||
            SOCIAL_TOP_RX.containsMatchIn(raw) ||
            SOCIAL_BOTTOM_RX.containsMatchIn(raw) ||
            SOCIAL_TOPIC_RX.containsMatchIn(raw) ||
            EXAM_MASTERED_RX.containsMatchIn(raw) ||
            EXAM_TODAY_REV_RX.containsMatchIn(raw) ||
            EXAM_ASK_NEXT_RX.containsMatchIn(raw) ||
            CAMERA_VISION_RX.containsMatchIn(raw) ||
            (EXPLICIT_SLEEP_LOCK_RX.containsMatchIn(raw) && LOCAL_MUSIC_KEYWORD_RX.containsMatchIn(raw)) ||
            (NOTE_WORD_RX.containsMatchIn(raw) && NOTE_WRITE_VERB_RX.containsMatchIn(raw))
    }

    private fun trySplitCompoundClauses(raw: String, inGame: Boolean): List<String>? {
        if (hasNoSplitProtectedIntent(raw)) return null
        if (!COMPOUND_SPLIT_RX.containsMatchIn(raw)) return null
        val parts = raw.split(COMPOUND_SPLIT_RX)
            .map { it.replace(LEADING_WAKE_STRIP_RX, "").trim(' ', ',', '.', '!', '?') }
            .filter { it.isNotEmpty() }
        if (parts.size !in 2..3) return null
        var actionable = 0
        for (p in parts) {
            if (p.length < 3) return null
            val single = parseSingleClause(p, hasApiKey = false, inGame = inGame)
            if (single !is ParsedCommand.NeedsAiRouter) {
                actionable++
            }
        }
        return if (actionable >= 2) parts else null
    }

    fun parse(raw: String, hasApiKey: Boolean = false, inGame: Boolean = false, foregroundPkg: String = ""): ParsedCommand {
        val normalizedRaw = normalizeHindiDigits(raw)
        val l = normalizedRaw.lowercase().trim()

        // Hard Safety Rule FIRST
        if (isPaymentCommand(l)) {
            return ParsedCommand.SafetyPaymentRefusal
        }

        // Check Find-and-Replace / Delete Last Word BEFORE compound split or single parse
        if (DELETE_LAST_WORD_RX.containsMatchIn(l)) {
            return ParsedCommand.DeleteLastWord
        }
        val frMatch = FIND_REPLACE_PAT_1.find(normalizedRaw) ?: FIND_REPLACE_PAT_2.find(normalizedRaw)
        if (frMatch != null) {
            val oldT = frMatch.groupValues[1].trim('"', '\'', ' ', ',', ':')
            val newT = frMatch.groupValues[2].trim('"', '\'', ' ', ',', ':')
            if (oldT.isNotEmpty() && newT.isNotEmpty()) {
                return ParsedCommand.FindAndReplaceText(oldT, newT)
            }
        }

        // Multi-task compound commands (2-3 direct sequential actions, strictly guarded against dictation/memory/reminder)
        trySplitCompoundClauses(normalizedRaw, inGame)?.let { clauses ->
            return ParsedCommand.CompoundCommands(clauses)
        }

        return parseSingleClause(normalizedRaw, hasApiKey, inGame, foregroundPkg)
    }

    private fun parseSingleClause(raw: String, hasApiKey: Boolean = false, inGame: Boolean = false, foregroundPkg: String = ""): ParsedCommand {
        val normalizedRaw = normalizeHindiDigits(raw)
        val l = normalizedRaw.lowercase().trim()

        // Hard Safety Rule FIRST
        if (isPaymentCommand(l)) {
            return ParsedCommand.SafetyPaymentRefusal
        }

        // Instant Undo
        if (UNDO_LAST_RX.containsMatchIn(l)) {
            return ParsedCommand.UndoLastAction
        }

        // Warm Companion vs Jarvis Pro Mode toggle
        if (COMPANION_ON_RX.containsMatchIn(l)) {
            return ParsedCommand.SetCompanionMode(true)
        }
        if (COMPANION_OFF_RX.containsMatchIn(l)) {
            return ParsedCommand.SetCompanionMode(false)
        }

        // Smart Clipboard Vault
        val pasteNumM = CLIPBOARD_PASTE_NUM_RX.find(l)
        if (pasteNumM != null) {
            val idx = (pasteNumM.groupValues[1].ifEmpty { pasteNumM.groupValues[2] }).toIntOrNull() ?: 1
            return ParsedCommand.ClipboardVaultCommand("paste", idx.coerceIn(1, 10))
        }
        if (CLIPBOARD_LAST_RX.containsMatchIn(l)) {
            return ParsedCommand.ClipboardVaultCommand("last", 1)
        }
        if (CLIPBOARD_SHOW_RX.containsMatchIn(l)) {
            return ParsedCommand.ClipboardVaultCommand("list", 1)
        }

        // Zero-Command Clean Reply Composer ("reply box kholo aur likho ki ...", "is email mein reply likho ki ...", "isme comment likho ki ...")
        if (CLEAN_COMPOSE_RX.containsMatchIn(l)) {
            val hint = when {
                l.contains("comment") -> "comment"
                l.contains("email") || l.contains("mail") -> "email"
                else -> "reply"
            }
            return ParsedCommand.CleanComposeReply(normalizedRaw, hint)
        }

        // Smart Gmail Triage, Named Email Open/Read & Social Article Reader
        if (GMAIL_TRIAGE_RX.containsMatchIn(l)) {
            return ParsedCommand.GmailSmartTriage
        }
        val namedMailMatch = NAMED_EMAIL_RX.find(normalizedRaw)
        if (namedMailMatch != null) {
            val q = namedMailMatch.groupValues[1]
                .replace(LEADING_WAKE_STRIP_RX, "")
                .trim(' ', ',', '"', '\'')
            if (q.length >= 2) return ParsedCommand.ReadNamedEmail(q)
        }
        if (!SOCIAL_FEED_EXCLUDE_RX.containsMatchIn(l)) {
            if (SOCIAL_TOP_RX.containsMatchIn(l)) {
                val sum = l.contains("summary") || l.contains("summarize") || l.contains("समरी")
                return ParsedCommand.ReadSocialOrWebArticle(summarize = sum, zoneHint = "top")
            }
            if (SOCIAL_BOTTOM_RX.containsMatchIn(l)) {
                val sum = l.contains("summary") || l.contains("summarize") || l.contains("समरी")
                return ParsedCommand.ReadSocialOrWebArticle(summarize = sum, zoneHint = "bottom")
            }
            val topicM = SOCIAL_TOPIC_RX.find(normalizedRaw)
            if (topicM != null) {
                val topic = topicM.groupValues[1]
                    .replace(Regex("^(?:hinata|lucy|jarvis|ld|hey|ye|yeh|is|woh|vo|about)[\\s,]+", RegexOption.IGNORE_CASE), "")
                    .trim('"', '\'', ' ', ',', '.', '?', '!')
                val lowT = topic.lowercase()
                val sum = l.contains("summary") || l.contains("summarize") || l.contains("समरी")
                if (lowT == "upar" || lowT == "top" || lowT == "first" || lowT == "\u090A\u092A\u0930") {
                    return ParsedCommand.ReadSocialOrWebArticle(summarize = sum, zoneHint = "top")
                }
                if (lowT == "niche" || lowT == "neeche" || lowT == "bottom" || lowT == "last" || lowT == "\u0928\u0940\u091A\u0947") {
                    return ParsedCommand.ReadSocialOrWebArticle(summarize = sum, zoneHint = "bottom")
                }
                if (lowT in setOf("beech", "bich", "middle", "center", "centre", "is", "ye", "yeh", "\u092C\u0940\u091A")) {
                    return ParsedCommand.ReadSocialOrWebArticle(summarize = sum, zoneHint = "center")
                }
                if (topic.length >= 2 && !SOCIAL_FEED_EXCLUDE_RX.containsMatchIn(lowT)) {
                    return ParsedCommand.ReadSocialOrWebArticle(summarize = sum, zoneHint = "topic", topicHint = topic)
                }
            }
        }
        if (SOCIAL_READ_RX.containsMatchIn(l)) {
            val sum = l.contains("summary") || l.contains("summarize") || l.contains("समरी")
            return ParsedCommand.ReadSocialOrWebArticle(summarize = sum, zoneHint = "center")
        }

        // Jarvis House Party Protocols ("Protocol Study" / "Protocol Game" / "Protocol Sleep")
        when {
            PROTOCOL_STUDY_RX.containsMatchIn(l) -> return ParsedCommand.JarvisProtocol("study")
            PROTOCOL_GAME_RX.containsMatchIn(l) -> return ParsedCommand.JarvisProtocol("game")
            PROTOCOL_SLEEP_RX.containsMatchIn(l) -> return ParsedCommand.JarvisProtocol("sleep")
        }

        // Jarvis Tactical HUD & Screen Scan
        if (JARVIS_HUD_RX.containsMatchIn(l)) {
            return ParsedCommand.JarvisStatusReport
        }
        if (JARVIS_SCAN_RX.containsMatchIn(l)) {
            return ParsedCommand.JarvisScreenScan
        }

        // Board Exam 2027 Subject-Wise PDF Mastery Coach
        if (EXAM_MASTERED_RX.containsMatchIn(l)) {
            return ParsedCommand.ExamCoachCommand(action = "confirm_mastered", detail = normalizedRaw)
        }
        val subjHit = EXAM_SUBJ_HINT_RX.find(normalizedRaw)?.groupValues?.get(1)?.let { normalizeSubjectName(it) }.orEmpty()
        if (subjHit.isNotEmpty()) {
            val rozM = EXAM_ROZ_SCHED_RX.find(l)
            if (rozM != null) {
                var h = rozM.groupValues[1].toIntOrNull() ?: 18
                val m = rozM.groupValues[2].toIntOrNull() ?: 0
                if ((PM_RX.containsMatchIn(l) || h in 4..11 && l.contains("shaam")) && h < 12) h += 12
                if (AM_RX.containsMatchIn(l) && h == 12) h = 0
                return ParsedCommand.ExamCoachCommand(action = "set_schedule", subject = subjHit, detail = normalizedRaw, hour = h.coerceIn(0, 23), minute = m.coerceIn(0, 59))
            }
        }
        if (EXAM_TODAY_REV_RX.containsMatchIn(l) || (subjHit.isNotEmpty() && EXAM_SUBJ_STUDY_VERB_RX.containsMatchIn(l))) {
            return ParsedCommand.ExamCoachCommand(action = "today_revision", subject = subjHit, detail = normalizedRaw)
        }
        if (EXAM_PROGRESS_RX.containsMatchIn(l)) {
            return ParsedCommand.ExamCoachCommand(action = "progress", subject = subjHit, detail = normalizedRaw)
        }
        if (EXAM_ASK_NEXT_RX.containsMatchIn(l)) {
            return ParsedCommand.ExamCoachCommand(action = "ask_next", subject = subjHit, detail = normalizedRaw)
        }
        if (EXAM_OPEN_RX.containsMatchIn(l)) {
            return ParsedCommand.ExamCoachCommand(action = "open_coach", subject = subjHit, detail = normalizedRaw)
        }

        // Deep-Link Teleport (Battery / Storage / App Info / Direct WhatsApp Chat / Maps Navigation)
        if (TELEPORT_BAT_RX.containsMatchIn(l)) return ParsedCommand.DeepLinkTeleport("battery")
        if (TELEPORT_STR_RX.containsMatchIn(l)) return ParsedCommand.DeepLinkTeleport("storage")
        if (TELEPORT_APPINFO_RX.containsMatchIn(l)) {
            val targetApp = l.replace(LEADING_WAKE_STRIP_RX, "")
                .replace(Regex("(app\\s+info|app\\s+details|kholo|open|pe\\s+jao|ka|ki|ke)"), " ")
                .replace(WHITESPACE_RX, " ").trim()
            return ParsedCommand.DeepLinkTeleport("app_info", targetApp)
        }
        val mapsMatch = TELEPORT_MAPS_NAV_RX.find(normalizedRaw)
        if (mapsMatch != null) {
            val dest = (mapsMatch.groupValues[1].ifEmpty { mapsMatch.groupValues[2] }.ifEmpty { mapsMatch.groupValues[3] }).trim(' ', ',', '.')
            if (dest.isNotEmpty()) return ParsedCommand.DeepLinkTeleport("maps_nav", dest)
        }
        val waChatMatch = TELEPORT_WA_CHAT_RX.find(normalizedRaw)
        if (waChatMatch != null) {
            val target = waChatMatch.groupValues[1].ifEmpty {
                normalizedRaw.replace(Regex("(whatsapp|par|pe|mein|chat|msg|kholo|open|ka|ki|hinata|lucy|jarvis)", RegexOption.IGNORE_CASE), " ")
            }.replace(WHITESPACE_RX, " ").trim()
            if (target.length >= 2) return ParsedCommand.DeepLinkTeleport("whatsapp_chat", target)
        }

        // Fast Local Routine Engine (Good Night / Focus Mode / Default Morning Alarm — zero network latency)
        HinataRoutines.parseRoutineCommand(normalizedRaw)?.let { return it }

        // Route compound multi-step commands directly to Gemini Multi-Step Agent Planner when API key exists
        if (hasApiKey && isCompoundMultiStep(l)) {
            return ParsedCommand.NeedsAiRouter
        }

        // Smart Notification Reply (checked before Sleep Timer so reply text like "10 minute mein video band" never triggers a timer; strict command-only matching so conversational "reply" never hijacks chat)
        val replyMatch = if (!NOTIF_REPLY_RECIPIENT_RX.containsMatchIn(l)) {
            if (NOTIF_REPLY_EXPLICIT_CONTEXT_RX.containsMatchIn(l)) {
                NOTIF_REPLY_RX.find(normalizedRaw) ?: NOTIF_REPLY_STRICT_START_RX.find(normalizedRaw)
            } else {
                NOTIF_REPLY_STRICT_START_RX.find(normalizedRaw)
            }
        } else null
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

        // Hands-Free Reel / Shorts Auto-Scroll, YouTube Seek / Next / Prev, Notifications & Quick Settings
        if (AUTO_SCROLL_START_RX.containsMatchIn(l)) {
            return ParsedCommand.AutoScrollReels(enable = true)
        }
        if (AUTO_SCROLL_STOP_RX.containsMatchIn(l)) {
            return ParsedCommand.AutoScrollReels(enable = false)
        }
        if (YT_SEEK_FWD_RX.containsMatchIn(l)) {
            return ParsedCommand.YouTubeSeek(forward = true)
        }
        if (YT_SEEK_BWD_RX.containsMatchIn(l)) {
            return ParsedCommand.YouTubeSeek(forward = false)
        }
        if (YT_NEXT_VIDEO_RX.containsMatchIn(l)) {
            return ParsedCommand.YouTubeNextPrev(next = true)
        }
        if (YT_PREV_VIDEO_RX.containsMatchIn(l)) {
            return ParsedCommand.YouTubeNextPrev(next = false)
        }
        if (OPEN_QUICK_SETTINGS_RX.containsMatchIn(l)) {
            return ParsedCommand.OpenQuickSettings
        }
        if (OPEN_NOTIFS_RX.containsMatchIn(l)) {
            return ParsedCommand.OpenNotifications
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

        // Save Memory (checked cleanly before generic recall/search; preserves dates/tasks too)
        if (MEM_SAVE_RX.containsMatchIn(l) && !REMINDER_TIME_GUARD_RX.containsMatchIn(l)) {
            val fact = normalizedRaw
                .replace(MEM_SAVE_LEAD_STRIP_RX, "")
                .replace(WHITESPACE_RX, " ")
                .trim(' ', '"', '\'', '.', ',')
            if (fact.length >= 3) {
                return ParsedCommand.SaveMemory(fact)
            }
        }

        // Recall / Search Memory
        val wantsRecall = MEM_RECALL_RX.containsMatchIn(l) ||
            (MEM_WORD_RX.containsMatchIn(l) && MEM_SEARCH_VERB_RX.containsMatchIn(l))
        if (wantsRecall) {
            val q = normalizedRaw
                .replace(MEM_RECALL_STRIP_EN_RX, " ")
                .replace(MEM_RECALL_STRIP_HI_RX, " ")
                .replace(WHITESPACE_RX, " ").trim(' ', '?', '!')
            return ParsedCommand.RecallMemory(q)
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

        // Google Search (NEVER hijack Gmail foreground or reading/email intents!)
        val inGmailFg = foregroundPkg.equals("com.google.android.gm", ignoreCase = true)
        val hasReadOrEmailIntent = READ_OR_EMAIL_INTENT_RX.containsMatchIn(l)
        if (GOOGLE_WORD_RX.containsMatchIn(l) &&
            (inGmailFg || (hasReadOrEmailIntent && !GOOGLE_EXPLICIT_SEARCH_RX.containsMatchIn(l)))
        ) {
            val isEmailCue = inGmailFg || l.contains("mail") || l.contains("email") || l.contains("gmail") ||
                l.contains("inbox") || l.contains("ईमेल") || l.contains("मेल") || l.contains("इनबॉक्स")
            return if (isEmailCue) {
                val cleanedSender = normalizedRaw
                    .replace(LEADING_WAKE_STRIP_RX, "")
                    .replace(Regex("(wala|wali|ka|ki|ke|email|e-mail|gmail|mail|kholo|open|padho|read|batao|inbox|mein|me|kya|aaya|hai|message|ईमेल|मेल|पढ़ो|बताओ)", RegexOption.IGNORE_CASE), " ")
                    .replace(WHITESPACE_RX, " ").trim()
                if (cleanedSender.length >= 2) ParsedCommand.ReadNamedEmail(cleanedSender)
                else ParsedCommand.GmailSmartTriage
            } else {
                ParsedCommand.ReadSocialOrWebArticle(summarize = l.contains("summary") || l.contains("summarize"))
            }
        }

        if (GOOGLE_WORD_RX.containsMatchIn(l) && !GOOGLE_EXCLUDE_APPS_RX.containsMatchIn(l) && !hasReadOrEmailIntent && !inGmailFg) {
            val q = raw
                .replace(GOOGLE_STRIP_RX, " ")
                .replace(WHITESPACE_RX, " ").trim()
            if (q.isNotEmpty()) {
                return ParsedCommand.GoogleSearch(q)
            }
        }

        // Floating Bubble ON / OFF
        if (BUBBLE_TOGGLE_RX.containsMatchIn(l)) {
            val turnOff = TURN_OFF_RX.containsMatchIn(l) || l.contains("hide") || l.contains("हटाओ")
            return ParsedCommand.ToggleFloatingBubble(!turnOff)
        }

        // Hands-Free Wake Word Toggle
        if (WAKE_WORD_RX.containsMatchIn(l)) {
            val turnOff = TURN_OFF_RX.containsMatchIn(l)
            return ParsedCommand.ToggleWakeWord(!turnOff)
        }

        // YouTube / Foreground On-Screen Video Click ("samne wala video / song", "ye wala chalao", "pehla video play karo")
        val wantsMiniWindow = MINI_WINDOW_RX.containsMatchIn(l)
        val isYtFg = HinataAccessibilityService.isYouTubeLikePackage(foregroundPkg)
        if (!wantsMiniWindow && (
                (isYtFg && (YT_SCREEN_PLAY_CTX_RX.containsMatchIn(l) || (YT_PLAY_VERB_SIMPLE_RX.containsMatchIn(l) && (l.contains("ye ") || l.contains("yeh ") || l.contains("samne") || l.contains("saamne") || l.contains("pehla") || l.contains("screen"))))) ||
                YT_EXPLICIT_SCREEN_PLAY_RX.containsMatchIn(l)
            )
        ) {
            return ParsedCommand.ClickVisibleScreenVideo(raw)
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

        // Generic Click / Tap by Visible Button Text ("<label> pe click karo", "tap Subscribe")
        val clickMatch = CLICK_BY_TEXT_PAT_1.find(normalizedRaw) ?: CLICK_BY_TEXT_PAT_2.find(normalizedRaw)
        if (clickMatch != null && !isPaymentCommand(l)) {
            val label = clickMatch.groupValues[1].trim('"', '\'', ' ', ',', '.')
            val lowLabel = label.lowercase()
            if (label.length in 2..40 &&
                !isPaymentCommand(lowLabel) &&
                !lowLabel.contains("pay") &&
                !lowLabel.contains("upi") &&
                !lowLabel.contains("transfer") &&
                !lowLabel.contains("pin") &&
                !lowLabel.contains("scroll") &&
                !lowLabel.contains("camera") &&
                !lowLabel.contains("youtube")
            ) {
                return ParsedCommand.ClickByText(label)
            }
        }

        if (OfflineBrain.isOfflineBrainQuery(normalizedRaw)) {
            return ParsedCommand.OfflineMathOrUnit(normalizedRaw)
        }

        return ParsedCommand.NeedsAiRouter
    }
}
