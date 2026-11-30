package th.car.display;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * Opens the head unit's own sound (tone and balance) screen in one tap.
 *
 * The equaliser of a head unit lives in its amplifier chip and is set by the maker's own settings
 * app; another app cannot change it. What it can do is open that app. Android's own "Sound" page
 * (ring tones) has a similar name and is not what is wanted, so anything belonging to Android or
 * Google is left out. The maker's settings app is found by its label among the apps on the home
 * screen; a sound screen inside it is opened directly when it allows that, else its first page.
 */
final class SoundPanel {

    private static final String[] WORDS = {"sound", "equalizer", "equaliser", "audioeffect", "dsp", "tone", "audio", "eq"};

    private static boolean stock(String pkg) { return pkg.startsWith("com.android.") || pkg.startsWith("com.google.") || pkg.equals("android"); }

    /** Opens the sound screen. Returns a line describing what was opened, or why nothing could be. Not for the main thread: it reads the list of installed apps. */
    static String open(Context c) {
        SharedPreferences prefs = App.prefs(c);
        String known = prefs.getString("soundScreen2", "");
        if (!known.isEmpty() && start(c, ComponentName.unflattenFromString(known))) return "เปิดหน้าปรับเสียงของจอ";

        PackageManager pm = c.getPackageManager();
        // the maker's settings app: on the home screen, called something like "Settings", and not Android's own
        List<String> makers = new ArrayList<String>();
        try {
            for (ResolveInfo r : pm.queryIntentActivities(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
                String pkg = r.activityInfo.packageName, label = String.valueOf(r.loadLabel(pm)).toLowerCase();
                if (stock(pkg) || pkg.equals(c.getPackageName()) || makers.contains(pkg)) continue;
                if (label.contains("setting") || label.contains("ตั้งค่า") || label.contains("设置") || pkg.toLowerCase().contains("setting")) makers.add(pkg);
            }
        } catch (Throwable ignored) { }
        NowPlaying.get().note("เสียง: แอปตั้งค่าของจอ " + (makers.isEmpty() ? "ไม่พบ" : makers.toString()));

        // a sound screen that can be opened by itself: first inside the maker's settings app, then in any other app that is not Android's
        List<ComponentName> screens = new ArrayList<ComponentName>();
        List<PackageInfo> apps;
        try { apps = pm.getInstalledPackages(PackageManager.GET_ACTIVITIES); } catch (Throwable e) { apps = new ArrayList<PackageInfo>(); }
        for (int pass = 0; pass < 2; pass++) {
            for (PackageInfo app : apps) {
                if (app.activities == null || stock(app.packageName) || app.packageName.equals(c.getPackageName())) continue;
                if ((pass == 0) != makers.contains(app.packageName)) continue;
                for (ActivityInfo a : app.activities) {
                    if (!a.exported || !a.enabled) continue;
                    String name = a.name.substring(a.name.lastIndexOf('.') + 1).toLowerCase();
                    if (name.contains("record") || name.contains("picker") || name.contains("test") || name.contains("player")) continue;
                    for (int i = 0; i < (pass == 0 ? WORDS.length : 5); i++) if (name.contains(WORDS[i])) { screens.add(new ComponentName(a.packageName, a.name)); break; }
                }
            }
        }
        StringBuilder seen = new StringBuilder();
        for (int i = 0; i < screens.size() && i < 6; i++) seen.append(i > 0 ? ", " : "").append(screens.get(i).flattenToShortString());
        NowPlaying.get().note("เสียง: หน้าที่เปิดตรงได้ " + (seen.length() == 0 ? "ไม่พบ" : seen));
        for (int i = 0; i < screens.size() && i < 6; i++) {
            if (start(c, screens.get(i))) {
                prefs.edit().putString("soundScreen2", screens.get(i).flattenToString()).apply();
                return "เปิดหน้าปรับเสียงของจอ";
            }
        }
        // no screen of its own: open the maker's settings app, where Sound Settings is one tap away
        for (String pkg : makers) {
            Intent main = pm.getLaunchIntentForPackage(pkg);
            if (main != null) { try { c.startActivity(main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return "เปิดตั้งค่าของจอแล้ว แตะ Sound Settings ทางซ้าย"; } catch (Throwable ignored) { } }
        }
        return "หาแอปตั้งค่าของจอไม่เจอ เปิดจาก Settings ของจอเอง";
    }

    private static boolean start(Context c, ComponentName screen) {
        if (screen == null) return false;
        try { c.startActivity(new Intent().setComponent(screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true; } catch (Throwable e) { return false; }
    }
}
