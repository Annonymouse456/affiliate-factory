package th.car.display;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Opens the head unit's own sound (tone and balance) screen in one tap.
 *
 * The equaliser of a head unit lives in its amplifier chip and is set by the maker's own settings
 * app; another app cannot change it. What it can do is open that screen directly. Its name differs
 * from unit to unit, so the installed apps are searched for a screen that looks like sound settings,
 * and the one that opens is remembered.
 */
final class SoundPanel {

    private static final String[] WORDS = {"sound", "equalizer", "equaliser", "audioeffect", "audio", "dsp", "tone", "eq"};

    /** Opens the sound screen. Returns a line describing what was opened, or why nothing could be. Not for the main thread: it reads the list of installed apps. */
    static String open(Context c) {
        SharedPreferences prefs = App.prefs(c);
        String known = prefs.getString("soundScreen", "");
        if (!known.isEmpty() && start(c, ComponentName.unflattenFromString(known))) return "เปิดหน้าปรับเสียงของจอ";

        final List<Object[]> found = new ArrayList<Object[]>();      // { score, component }
        PackageManager pm = c.getPackageManager();
        List<PackageInfo> apps;
        try { apps = pm.getInstalledPackages(PackageManager.GET_ACTIVITIES); } catch (Throwable e) { apps = new ArrayList<PackageInfo>(); }
        for (PackageInfo app : apps) {
            if (app.activities == null || app.packageName.equals(c.getPackageName())) continue;
            String pkg = app.packageName.toLowerCase();
            for (ActivityInfo a : app.activities) {
                if (!a.exported || !a.enabled) continue;
                String name = a.name.substring(a.name.lastIndexOf('.') + 1).toLowerCase();
                int score = 0;
                for (int i = 0; i < WORDS.length; i++) if (name.contains(WORDS[i])) { score = 20 - i; break; }
                if (score == 0) continue;
                if (pkg.contains("setting")) score += 10;                  // the maker's settings app is the likeliest home for it
                if (pkg.contains("car") || pkg.contains("auto")) score += 4;
                if (pkg.startsWith("com.android.") || pkg.startsWith("com.google.")) score -= 8;      // Android's own sound page has ring tones, not the tone controls
                if (name.contains("record") || name.contains("picker") || name.contains("test")) score -= 12;
                found.add(new Object[]{score, new ComponentName(a.packageName, a.name)});
            }
        }
        Collections.sort(found, new Comparator<Object[]>() { @Override public int compare(Object[] x, Object[] y) { return (Integer) y[0] - (Integer) x[0]; } });
        StringBuilder seen = new StringBuilder();
        for (int i = 0; i < found.size() && i < 6; i++) seen.append(i > 0 ? ", " : "").append(((ComponentName) found.get(i)[1]).flattenToShortString());
        NowPlaying.get().note("เสียง: หน้าที่อาจใช่ " + (seen.length() == 0 ? "ไม่พบ" : seen));
        for (int i = 0; i < found.size() && i < 6; i++) {
            ComponentName screen = (ComponentName) found.get(i)[1];
            if ((Integer) found.get(i)[0] > 0 && start(c, screen)) {
                prefs.edit().putString("soundScreen", screen.flattenToString()).apply();
                NowPlaying.get().note("เสียง: เปิด " + screen.flattenToShortString());
                return "เปิดหน้าปรับเสียงของจอ";
            }
        }
        // No screen of its own could be opened: the maker's settings app as a whole is the next best thing.
        for (PackageInfo app : apps) {
            String pkg = app.packageName.toLowerCase();
            if (!pkg.contains("setting") || pkg.equals("com.android.settings")) continue;
            Intent main = pm.getLaunchIntentForPackage(app.packageName);
            if (main != null) { try { c.startActivity(main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return "เปิดแอปตั้งค่าของจอ แตะ Sound Settings ต่อ"; } catch (Throwable ignored) { } }
        }
        try { c.startActivity(new Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return "เปิดตั้งค่าของจอ แตะ Sound Settings ต่อ"; } catch (Throwable ignored) { }
        return "หาหน้าปรับเสียงของจอไม่เจอ";
    }

    private static boolean start(Context c, ComponentName screen) {
        if (screen == null) return false;
        try { c.startActivity(new Intent().setComponent(screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true; } catch (Throwable e) { return false; }
    }
}
