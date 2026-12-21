package com.horizon.home;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.util.Log;

import org.xmlpull.v1.XmlPullParser;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Reads the common appfilter.xml format used by Android icon packs. */
final class IconPacks {
    private static final String TAG = "HorizonIcons";
    static final String PREF_PACK = "icon_pack";
    private static final Map<String, Map<String, String>> CACHE = new HashMap<>();

    static final class Pack {
        final String packageName;
        final String label;

        Pack(String packageName, String label) {
            this.packageName = packageName;
            this.label = label;
        }
    }

    private IconPacks() {}

    static List<Pack> available(Context context) {
        List<Pack> packs = new ArrayList<>();
        PackageManager pm = context.getPackageManager();
        for (ApplicationInfo app : pm.getInstalledApplications(0)) {
            if (context.getPackageName().equals(app.packageName)) continue;
            if (mappings(context, app.packageName).isEmpty()) continue;
            CharSequence label = pm.getApplicationLabel(app);
            packs.add(new Pack(app.packageName, label == null ? app.packageName : label.toString()));
        }
        Collections.sort(packs, (a, b) -> a.label.compareToIgnoreCase(b.label));
        return packs;
    }

    static String selectedLabel(Context context) {
        String selected = U.prefs(context).getString(PREF_PACK, "");
        if (TextUtils.isEmpty(selected)) return "System icons";
        try {
            CharSequence label = context.getPackageManager().getApplicationLabel(
                    context.getPackageManager().getApplicationInfo(selected, 0));
            return label == null ? selected : label.toString();
        } catch (PackageManager.NameNotFoundException e) {
            return "Missing icon pack";
        }
    }

    static boolean supportsPackage(Context context, String packageName) {
        return !TextUtils.isEmpty(packageName) && !mappings(context, packageName).isEmpty();
    }

    static void clearCache(String packageName) {
        synchronized (CACHE) {
            CACHE.remove(packageName);
        }
    }

    static Drawable apply(Context context, ComponentName component, Drawable fallback) {
        String pack = U.prefs(context).getString(PREF_PACK, "");
        if (TextUtils.isEmpty(pack) || component == null) return fallback;
        String drawableName = mappings(context, pack).get(component.flattenToString());
        if (TextUtils.isEmpty(drawableName)) drawableName = mappings(context, pack).get(component.getPackageName());
        if (TextUtils.isEmpty(drawableName)) return fallback;

        try {
            Resources resources = context.getPackageManager().getResourcesForApplication(pack);
            int id = resources.getIdentifier(drawableName, "drawable", pack);
            return id == 0 ? fallback : resources.getDrawable(id, context.getTheme());
        } catch (PackageManager.NameNotFoundException | Resources.NotFoundException e) {
            return fallback;
        }
    }

    private static Map<String, String> mappings(Context context, String packageName) {
        synchronized (CACHE) {
            Map<String, String> cached = CACHE.get(packageName);
            if (cached != null) return cached;
        }

        Map<String, String> result = new HashMap<>();
        try {
            Resources resources = context.getPackageManager().getResourcesForApplication(packageName);
            int id = findAppFilter(resources, packageName);
            if (id != 0) {
                XmlResourceParser parser = resources.getXml(id);
                try {
                    parse(parser, result);
                } finally {
                    parser.close();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Reading icon pack " + packageName, e);
        }

        synchronized (CACHE) {
            CACHE.put(packageName, result);
        }
        return result;
    }

    private static int findAppFilter(Resources resources, String packageName) {
        String[] names = {"appfilter", "app_filter", "appfilter_main"};
        for (String name : names) {
            int id = resources.getIdentifier(name, "xml", packageName);
            if (id != 0) return id;
        }
        return 0;
    }

    private static void parse(XmlPullParser parser, Map<String, String> out) throws Exception {
        int event = parser.getEventType();
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && "item".equals(parser.getName())) {
                String component = parser.getAttributeValue(null, "component");
                String drawable = parser.getAttributeValue(null, "drawable");
                if (!TextUtils.isEmpty(component) && !TextUtils.isEmpty(drawable)) {
                    String normalized = component.trim();
                    if (normalized.startsWith("ComponentInfo{") && normalized.endsWith("}")) {
                        normalized = normalized.substring(14, normalized.length() - 1);
                    }
                    ComponentName name = ComponentName.unflattenFromString(normalized);
                    if (name != null) out.put(name.flattenToString(), drawable);
                }
            }
            event = parser.next();
        }
    }
}
