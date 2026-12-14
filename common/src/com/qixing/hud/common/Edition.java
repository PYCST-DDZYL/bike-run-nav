package com.qixing.hud.common;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

/**
 * Which install package this is: the Chinese or the English edition. The build writes
 * <meta-data android:name="qixing.lang" android:value="zh|en"/> into the manifest; the app starts
 * in that language whatever the phone's language is (the language button still switches).
 */
public final class Edition {
    private Edition() {}

    /** "zh", "en", or "auto" (follow the device) when the build did not set one. */
    public static String lang(Context c) {
        try {
            ApplicationInfo ai = c.getPackageManager().getApplicationInfo(c.getPackageName(), PackageManager.GET_META_DATA);
            String v = ai.metaData == null ? null : ai.metaData.getString("qixing.lang");
            if ("zh".equals(v) || "en".equals(v)) return v;
        } catch (Exception ignored) {
        }
        return "auto";
    }
}
