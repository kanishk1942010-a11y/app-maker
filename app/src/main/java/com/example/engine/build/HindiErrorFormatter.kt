package com.example.engine.build

import com.example.model.BuildStage

/**
 * Translates build failures into simple, actionable Hindi explanations (कारण + अगला कदम).
 */
object HindiErrorFormatter {

    data class HindiErrorExplanation(
        val reasonHindi: String,
        val nextStepHindi: String
    )

    fun explain(stage: BuildStage, headline: String, errorMessage: String): HindiErrorExplanation {
        val text = "$headline\n$errorMessage".lowercase()
        return when {
            text.contains("listenablefuture") || text.contains("duplicate class") -> HindiErrorExplanation(
                reasonHindi = "एक ही क्लास (जैसे ListenableFuture) दो अलग-अलग लाइब्रेरी JAR में मिल गई।",
                nextStepHindi = "Auto-Repair या दुबारा Build चलाएँ; बिल्डर डुप्लिकेट listenablefuture-1.0 को अपने-आप हटा देगा। बाकी कॉन्फ़्लिक्ट के लिए पूरा लॉग कॉपी करें।"
            )
            text.contains("no internet") || text.contains("offline") || text.contains("could not download") -> HindiErrorExplanation(
                reasonHindi = "जरूरी लाइब्रेरी (जैसे Play Services या Material) फ़ोन में ऑफ़लाइन नहीं है और इंटरनेट से डाउनलोड नहीं हो पाई।",
                nextStepHindi = "Wi-Fi या मोबाइल डेटा चालू करें और 'Retry with Internet' बटन दबाएँ।"
            )
            text.contains("refused downgrade") || text.contains("incompatible major version") -> HindiErrorExplanation(
                reasonHindi = "प्रोजेक्ट ने नई लाइब्रेरी वर्ज़न माँगी है और पुराना बंडल वर्ज़न इस्तेमाल करना सुरक्षित नहीं था।",
                nextStepHindi = "इंटरनेट चालू करके मांगा गया सही वर्ज़न डाउनलोड करें ताकि बिना डाउनग्रेड के बिल्ड हो।"
            )
            text.contains("character") && (text.contains("gettype") || text.contains("surrogate") || text.contains("isletterordigit")) -> HindiErrorExplanation(
                reasonHindi = "आपके प्रोजेक्ट की 'Character' क्लास java.lang.Character से टकरा रही है।",
                nextStepHindi = "'Auto-Repair से ठीक करें' दबाएँ — यह बिना कोई क्लास हटाए java.lang.Character.* लगा देगा।"
            )
            text.contains("actual type is") && text.contains("display") && text.contains("view") -> HindiErrorExplanation(
                reasonHindi = "'display' नाम Android के View.display / Context.display से टकरा गया है।",
                nextStepHindi = "'Auto-Repair से ठीक करें' दबाएँ — यह सुरक्षित तरीके से display नाम का टकराव हटा देगा।"
            )
            text.contains("unresolved reference") -> HindiErrorExplanation(
                reasonHindi = "कोड में कोई नाम, फ़ंक्शन या लाइब्रेरी (Unresolved reference) नहीं मिल रही है।",
                nextStepHindi = "Settings में Gemini API key डालकर 'Auto-Repair से ठीक करें' आज़माएँ, या पूरा लॉग कॉपी करके देखें कौन-सा import/symbol गायब है।"
            )
            text.contains("out of memory") || text.contains("oom") -> HindiErrorExplanation(
                reasonHindi = "बिल्ड के दौरान फ़ोन की RAM / Heap मेमोरी कम पड़ गई।",
                nextStepHindi = "बाकी ऐप्स बंद करें, R8 shrinking चालू रखें और दुबारा Build चलाएँ।"
            )
            text.contains("aapt2") || stage == BuildStage.RESOURCE_COMPILATION -> HindiErrorExplanation(
                reasonHindi = "XML रिसोर्स या AndroidManifest.xml को कंपाइल करते समय गलती आई।",
                nextStepHindi = "पूरा लॉग कॉपी करके XML टैग, रंग, आइकन या डुप्लिकेट रिसोर्स की जाँच करें।"
            )
            text.contains("sign") || stage == BuildStage.APK_SIGNING || stage == BuildStage.SIGNATURE_VERIFICATION -> HindiErrorExplanation(
                reasonHindi = "APK साइन या वेरिफ़ाई नहीं हो पाई।",
                nextStepHindi = "अगर कस्टम keystore इस्तेमाल कर रहे हैं तो उसका पासवर्ड/alias चेक करें, या ऑटोमैटिक कीस्टोर से दुबारा बिल्ड करें।"
            )
            text.contains("cancelled") -> HindiErrorExplanation(
                reasonHindi = "बिल्ड आपके द्वारा रद्द कर दिया गया।",
                nextStepHindi = "तैयार होने पर दुबारा 'Build APK' दबाएँ।"
            )
            stage == BuildStage.TOOLCHAIN_PREPARATION -> HindiErrorExplanation(
                reasonHindi = "फ़ोन पर मौजूद कंपाइलर टूलचेन (aapt2 / android.jar / kotlinc) पूरा तैयार नहीं है।",
                nextStepHindi = "Diagnostics स्क्रीन पर जाकर Toolchain Pack चेक या इम्पोर्ट करें।"
            )
            text.contains("re-sign") || text.contains("resign") || text.contains("invalid input apk") -> HindiErrorExplanation(
                reasonHindi = "चुनी गई APK/AAB/Bundle फ़ाइल को re-sign या वेरिफ़ाई नहीं किया जा सका।",
                nextStepHindi = "जाँचें कि फ़ाइल खराब या अधूरी न हो और कस्टम keystore पासवर्ड सही हो।"
            )
            stage == BuildStage.ZIP_VALIDATION || stage == BuildStage.EXTRACTION -> HindiErrorExplanation(
                reasonHindi = "चुनी गई फ़ाइल खाली, खराब या पढ़ी नहीं जा सकी।",
                nextStepHindi = "कोई सही फ़ाइल (ZIP, HTML, KT, JAVA, APK, AAB, PDF, Image, Media आदि) दुबारा चुनें।"
            )
            stage == BuildStage.PROJECT_ANALYSIS -> HindiErrorExplanation(
                reasonHindi = "चुनी गई फ़ाइल का विश्लेषण करते समय समस्या आई।",
                nextStepHindi = "पूरा लॉग कॉपी करके जाँचें या दूसरी फ़ाइल चुनकर दुबारा बिल्ड करें।"
            )
            text.contains("d8") || text.contains("r8") || stage == BuildStage.DEX_GENERATION -> HindiErrorExplanation(
                reasonHindi = "बाइटकोड से classes.dex बनाते समय (D8/R8) त्रुटि आई।",
                nextStepHindi = "पूरा लॉग कॉपी करके देखें कि डुप्लिकेट क्लास या कौन-सी लाइब्रेरी में समस्या है।"
            )
            else -> HindiErrorExplanation(
                reasonHindi = "ऑन-डिवाइस बिल्ड ${stage.label} स्टेज पर रुक गया।",
                nextStepHindi = "पूरा लॉग कॉपी करें और Auto-Repair बटन से सुरक्षित फ़िक्स आज़माएँ।"
            )
        }
    }
}
