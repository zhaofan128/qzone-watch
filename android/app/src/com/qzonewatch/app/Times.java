package com.qzonewatch.app;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/** 时间格式化：统一输出带时区偏移的 ISO 字符串，方便前端 new Date() 解析。 */
public class Times {

    public static String iso(long seconds) {
        if (seconds <= 0) return "";
        TimeZone tz = TimeZone.getDefault();
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
        f.setTimeZone(tz);
        String base = f.format(new Date(seconds * 1000L));
        int offset = tz.getOffset(seconds * 1000L) / 60000;
        String sign = offset >= 0 ? "+" : "-";
        int abs = Math.abs(offset);
        return base + String.format(Locale.US, "%s%02d:%02d", sign, abs / 60, abs % 60);
    }

    public static String nowIso() {
        return iso(System.currentTimeMillis() / 1000L);
    }

    public static String shortTime(String iso) {
        if (iso == null || iso.length() < 16) return "";
        return iso.substring(5, 10).replace("-", "-") + " " + iso.substring(11, 16);
    }
}
