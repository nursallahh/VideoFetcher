# WebView JavaScript köprüsü (MediaSniffer.Bridge) yeniden adlandırılmamalı
-keepclassmembers class io.github.nursallahh.videofetcher.browser.MediaSniffer$Bridge {
    @android.webkit.JavascriptInterface <methods>;
}
