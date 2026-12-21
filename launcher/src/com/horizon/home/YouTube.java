package com.horizon.home;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.text.TextUtils;
import android.util.Log;
import android.util.Xml;

import org.json.JSONArray;
import org.json.JSONObject;
import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Feeds the YouTube / TizenTube Cobalt row directly under Continue watching.
 *
 * Combines two zero-login sources:
 *  1) Public YouTube channel Atom RSS feeds (for new uploads from subscribed channels),
 *     configurable by channel ID (UC...), @handle, channel URL, or Google Takeout CSV.
 *     Video metadata is checked to exclude Shorts and livestreams and provide runtimes.
 *  2) Android TV PreviewPrograms published by SmartTube, official YouTube TV, or
 *     TizenTube Cobalt (including bridge apps like TubeRows).
 *
 * Clicks are normalized to https://www.youtube.com/watch?v=<id> and routed to
 * TizenTube Cobalt first by default (since Cobalt ignores vnd.youtube: custom schemes).
 */
final class YouTube {
    private static final String TAG = "HorizonYT";
    private static final long RSS_TTL_MS = 5 * 60_000L;
    private static final int MAX_PER_CHANNEL = 6;
    private static final int MAX_TOTAL = 20;

    private static final Pattern P_UC = Pattern.compile("(UC[A-Za-z0-9_-]{22})");
    private static final Pattern P_EXT_ID = Pattern.compile("\"externalId\"\\s*:\\s*\"(UC[A-Za-z0-9_-]{22})\"");
    private static final Pattern P_CANON_CH = Pattern.compile("youtube\\.com/channel/(UC[A-Za-z0-9_-]{22})");
    private static final Pattern P_RSS_ID = Pattern.compile("channel_id=(UC[A-Za-z0-9_-]{22})");
    private static final Pattern P_VID_Q = Pattern.compile("[?&]v=([A-Za-z0-9_-]{11})");
    private static final Pattern P_VID_PATH = Pattern.compile("(?:youtu\\.be/|/shorts/|/embed/|/live/|vnd\\.youtube:)([A-Za-z0-9_-]{11})");

    static final class Video {
        String videoId;
        String title;
        String channel;
        String thumb;
        String art;
        String desc;
        String sourcePkg;
        String intentUri;
        String rowName;
        long publishedMs, durationMs;
        boolean fromRss;

        String key() {
            if (!TextUtils.isEmpty(videoId)) return "yt:" + videoId;
            return "yt:" + sourcePkg + "|" + title + "|" + channel;
        }

        String cardArt() {
            if (!TextUtils.isEmpty(thumb)) return thumb;
            if (!TextUtils.isEmpty(videoId)) return "https://i.ytimg.com/vi/" + videoId + "/mqdefault.jpg";
            return art;
        }

        String heroArt() {
            if (!TextUtils.isEmpty(videoId)) return "https://i.ytimg.com/vi/" + videoId + "/maxresdefault.jpg";
            if (!TextUtils.isEmpty(art)) return art;
            return thumb;
        }

        String subLine() {
            StringBuilder sb = new StringBuilder();
            if (!TextUtils.isEmpty(channel)) sb.append(channel);
            else if (!TextUtils.isEmpty(rowName)) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(rowName);
            }
            String duration = videoDuration(durationMs);
            if (!TextUtils.isEmpty(duration)) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(duration);
            }
            return sb.length() > 0 ? sb.toString() : (fromRss ? "Subscription" : "Recommended");
        }
    }

    private static final class VideoMetadata {
        final boolean isShort;
        final boolean isLive;
        final long durationMs;

        VideoMetadata(boolean isShort, boolean isLive, long durationMs) {
            this.isShort = isShort;
            this.isLive = isLive;
            this.durationMs = durationMs;
        }
    }

    static final class Result {
        final List<Video> videos = new ArrayList<>();
        int rssCount;
        int tvCount;
        int channelsConfigured;
        int channelsFailed;
        int shortsFiltered;
        int livestreamsFiltered;
        int metadataFailed;
    }

    static final class ChannelEntry {
        final String raw;
        final String label;
        ChannelEntry(String raw, String label) { this.raw = raw; this.label = label; }
    }

    private static final String[] SMARTTUBE_PKGS = {U.SMARTTUBE_STABLE, U.SMARTTUBE_BETA, U.SMARTTUBE_LEGACY};

    private YouTube() {}

    static String sourceMode(Context c) {
        return U.prefs(c).getString(U.P_YT_SOURCE, "rss");
    }

    static String playerPref(Context c) {
        return U.prefs(c).getString(U.P_YT_PLAYER, "auto");
    }

    static boolean rowEnabled(Context c) {
        return U.prefs(c).getBoolean(U.P_YT_ROW, true);
    }

    static List<ChannelEntry> channels(Context c) {
        String raw = U.prefs(c).getString(U.P_YT_CHANNELS, "");
        List<ChannelEntry> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String line : raw.split("[\r\n,;]+")) {
            String s = line.trim();
            if (s.isEmpty() || s.startsWith("#")) continue;
            String label = null, target = s;
            int bar = s.indexOf('|');
            if (bar > 0) {
                label = s.substring(0, bar).trim();
                target = s.substring(bar + 1).trim();
            }
            if (target.isEmpty() || !seen.add(target)) continue;
            out.add(new ChannelEntry(target, TextUtils.isEmpty(label) ? target : label));
        }
        return out;
    }

    static void saveChannels(Context c, List<ChannelEntry> list) {
        StringBuilder sb = new StringBuilder();
        for (ChannelEntry e : list) {
            if (sb.length() > 0) sb.append('\n');
            if (!TextUtils.isEmpty(e.label) && !e.label.equals(e.raw)) sb.append(e.label).append(" | ");
            sb.append(e.raw);
        }
        U.prefs(c).edit().putString(U.P_YT_CHANNELS, sb.toString()).apply();
    }

    static boolean addChannel(Context c, String input) {
        if (TextUtils.isEmpty(input)) return false;
        String clean = input.trim();
        if (clean.isEmpty()) return false;
        List<ChannelEntry> list = channels(c);
        for (ChannelEntry e : list) if (e.raw.equalsIgnoreCase(clean)) return false;
        list.add(new ChannelEntry(clean, clean));
        saveChannels(c, list);
        return true;
    }

    static void removeChannel(Context c, String raw) {
        List<ChannelEntry> list = channels(c);
        List<ChannelEntry> keep = new ArrayList<>();
        for (ChannelEntry e : list) if (!e.raw.equals(raw)) keep.add(e);
        saveChannels(c, keep);
    }

    /** Imports channels from a Google Takeout subscriptions.csv or a plain text list of IDs/@handles. */
    static int importFile(Context c, String path) {
        if (TextUtils.isEmpty(path)) return 0;
        File f = new File(path.trim());
        if (!f.exists() || !f.canRead()) {
            Log.w(TAG, "Import file is missing or unreadable: " + path);
            return 0;
        }
        try (InputStream in = new FileInputStream(f)) {
            return importStream(c, in, path);
        } catch (Exception e) {
            Log.w(TAG, "Opening import file: " + path, e);
            return 0;
        }
    }

    static int importFile(Context c, Uri uri) {
        if (uri == null) return 0;
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in == null) {
                Log.w(TAG, "Could not open selected subscriptions file");
                return 0;
            }
            return importStream(c, in, "selected subscriptions file");
        } catch (Exception e) {
            Log.w(TAG, "Opening selected subscriptions file", e);
            return 0;
        }
    }

    private static int importStream(Context c, InputStream in, String source) {
        int added = 0;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
            List<ChannelEntry> list = channels(c);
            Set<String> seen = new HashSet<>();
            for (ChannelEntry e : list) seen.add(e.raw);
            String line;
            boolean first = true;
            while ((line = br.readLine()) != null) {
                String s = line.trim();
                if (first && s.startsWith("\uFEFF")) s = s.substring(1).trim();
                if (s.isEmpty() || s.startsWith("#")) continue;
                String[] parts = s.contains(",") ? parseCsvLine(s) : new String[] {s};
                if (first && parts[0].replace("\"", "").trim().toLowerCase(Locale.ROOT).startsWith("channel id")) {
                    first = false;
                    continue;
                }
                first = false;
                String id = null, title = null;
                Matcher m = P_UC.matcher(s);
                if (m.find()) {
                    id = m.group(1);
                    if (parts.length >= 3 && !TextUtils.isEmpty(parts[2])) title = parts[2].trim();
                } else if (parts.length > 1) {
                    for (String part : parts) {
                        String candidate = part.trim();
                        String lower = candidate.toLowerCase(Locale.ROOT);
                        if (candidate.startsWith("@") || lower.contains("youtube.com/")) {
                            id = candidate;
                            break;
                        }
                    }
                    if (id != null && !TextUtils.isEmpty(parts[parts.length - 1])) {
                        title = parts[parts.length - 1].trim();
                    }
                } else {
                    id = s;
                }
                if (id != null && !id.isEmpty() && seen.add(id)) {
                    list.add(new ChannelEntry(id, TextUtils.isEmpty(title) ? id : title));
                    added++;
                }
            }
            if (added > 0) saveChannels(c, list);
        } catch (Exception e) {
            Log.w(TAG, "Reading " + source, e);
            return 0;
        }
        return added;
    }

    private static String[] parseCsvLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quote = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (ch == '"') {
                if (quote && i + 1 < line.length() && line.charAt(i + 1) == '"') { cur.append('"'); i++; }
                else quote = !quote;
            } else if (ch == ',' && !quote) {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        out.add(cur.toString());
        return out.toArray(new String[0]);
    }

    /** Loads YouTube RSS subscriptions + TV Provider rows using the already-queried Nuvio.Result. */
    static Result load(Context c, Nuvio.Result tvResult, boolean forceRefresh) {
        Result r = new Result();
        String mode = sourceMode(c);
        boolean wantRss = "both".equals(mode) || "rss".equals(mode);
        boolean wantTv = "both".equals(mode) || "tv".equals(mode);

        List<Video> rssVideos = new ArrayList<>();
        if (wantRss) {
            List<ChannelEntry> chs = channels(c);
            r.channelsConfigured = chs.size();
            for (ChannelEntry ch : chs) {
                String cid = resolveChannelId(c, ch.raw);
                if (TextUtils.isEmpty(cid)) { r.channelsFailed++; continue; }
                List<Video> items = fetchFeed(c, cid, ch.label, forceRefresh);
                if (items == null) { r.channelsFailed++; continue; }
                rssVideos.addAll(items);
            }
            Collections.sort(rssVideos, (a, b) -> Long.compare(b.publishedMs, a.publishedMs));
            r.rssCount = rssVideos.size();
        }

        List<Video> tvVideos = new ArrayList<>();
        if (wantTv && tvResult != null) {
            tvVideos = extractTvProvider(tvResult.allPicks);
            r.tvCount = tvVideos.size();
        }

        // Keep subscription uploads ahead of optional TV provider recommendations.
        Map<String, Video> candidates = new LinkedHashMap<>();
        for (Video v : rssVideos) {
            if (!candidates.containsKey(v.key())) candidates.put(v.key(), v);
        }
        for (Video v : tvVideos) {
            if (!candidates.containsKey(v.key())) candidates.put(v.key(), v);
        }

        for (Video v : candidates.values()) {
            if (r.videos.size() >= MAX_TOTAL) break;
            if (TextUtils.isEmpty(v.videoId)) {
                Log.w(TAG, "Skipping video without an ID; unable to verify whether it is a Short");
                r.metadataFailed++;
                continue;
            }
            VideoMetadata metadata = fetchVideoMetadata(c, v.videoId);
            if (metadata == null) {
                Log.w(TAG, "Skipping video with unavailable metadata: " + v.videoId);
                r.metadataFailed++;
                continue;
            }
            if (metadata.isShort) {
                r.shortsFiltered++;
                continue;
            }
            if (metadata.isLive) {
                r.livestreamsFiltered++;
                continue;
            }
            v.durationMs = metadata.durationMs;
            r.videos.add(v);
        }
        return r;
    }

    private static List<Video> extractTvProvider(List<Nuvio.Item> allPicks) {
        List<Video> tt = new ArrayList<>(), st = new ArrayList<>(), yt = new ArrayList<>();
        for (Nuvio.Item it : allPicks) {
            if (it == null || it.pkg == null) continue;
            boolean isTt = U.TIZENTUBE.equals(it.pkg);
            boolean isSt = isSmartTube(it.pkg);
            boolean isYt = U.YOUTUBE.equals(it.pkg);
            if (!isTt && !isSt && !isYt) continue;
            Video v = new Video();
            v.videoId = extractVideoId(it.intentUri);
            v.title = it.title;
            v.channel = !TextUtils.isEmpty(it.desc) && it.desc.length() <= 48 ? it.desc : it.sourceName();
            v.rowName = it.channel;
            v.thumb = it.cardArt();
            v.art = it.art();
            v.desc = it.desc;
            v.sourcePkg = it.pkg;
            v.intentUri = it.intentUri;
            v.fromRss = false;
            v.durationMs = it.durationMs;
            if (isTt) tt.add(v);
            else if (isSt) st.add(v);
            else yt.add(v);
        }
        List<Video> out = new ArrayList<>();
        out.addAll(tt);
        out.addAll(st);
        out.addAll(yt);
        return out;
    }

    private static boolean isSmartTube(String pkg) {
        for (String s : SMARTTUBE_PKGS) if (s.equals(pkg)) return true;
        return false;
    }

    static String extractVideoId(String uri) {
        if (TextUtils.isEmpty(uri)) return null;
        Matcher m = P_VID_Q.matcher(uri);
        if (m.find()) return m.group(1);
        m = P_VID_PATH.matcher(uri);
        if (m.find()) return m.group(1);
        return null;
    }

    private static VideoMetadata fetchVideoMetadata(Context c, String videoId) {
        File cache = null;
        try {
            cache = Img.file(c, "yt_video_meta:" + videoId);
            if (cache.exists()) {
                String[] parts = readFile(cache).trim().split("\\|");
                if (parts.length == 3
                        && ("short".equals(parts[0]) || "video".equals(parts[0]))
                        && ("live".equals(parts[2]) || "regular".equals(parts[2]))) {
                    return new VideoMetadata(
                            "short".equals(parts[0]),
                            "live".equals(parts[2]),
                            parseLong(parts[1]));
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Reading video metadata cache: " + videoId, e);
        }

        String html = httpGet("https://www.youtube.com/watch?v=" + Uri.encode(videoId), 5000, 8000);
        JSONObject response = playerResponseFor(html, videoId);
        if (response == null) return null;
        try {
            JSONObject details = response.optJSONObject("videoDetails");
            if (details == null) return null;
            long seconds = parseLong(details.optString("lengthSeconds"));
            JSONObject microformat = response.optJSONObject("microformat");
            JSONObject overlays = response.optJSONObject("playerOverlays");
            boolean isShort = containsTrueShortsFlag(details)
                    || containsTrueShortsFlag(microformat)
                    || containsShortsPlayer(overlays);
            boolean isLive = containsLiveBroadcast(details) || containsLiveBroadcast(microformat);
            VideoMetadata metadata = new VideoMetadata(isShort, isLive, seconds * 1000L);
            if (cache != null) {
                try (FileOutputStream os = new FileOutputStream(cache)) {
                    os.write(((isShort ? "short" : "video") + "|" + metadata.durationMs
                            + "|" + (isLive ? "live" : "regular")).getBytes("UTF-8"));
                } catch (Exception e) {
                    Log.w(TAG, "Saving video metadata cache: " + videoId, e);
                }
            }
            return metadata;
        } catch (Exception e) {
            Log.w(TAG, "Parsing video metadata: " + videoId, e);
            return null;
        }
    }

    private static JSONObject playerResponseFor(String html, String videoId) {
        if (TextUtils.isEmpty(html)) return null;
        String marker = "ytInitialPlayerResponse";
        int searchAt = 0;
        org.json.JSONException parseFailure = null;
        while (searchAt < html.length()) {
            int markerAt = html.indexOf(marker, searchAt);
            if (markerAt < 0) break;
            String json = jsonObjectAfter(html, markerAt + marker.length());
            if (json != null) {
                try {
                    JSONObject response = new JSONObject(json);
                    JSONObject details = response.optJSONObject("videoDetails");
                    if (details != null && videoId.equals(details.optString("videoId"))) return response;
                } catch (org.json.JSONException e) {
                    parseFailure = e;
                }
            }
            searchAt = markerAt + marker.length();
        }
        if (parseFailure != null) Log.w(TAG, "Parsing YouTube player response: " + videoId, parseFailure);
        return null;
    }

    private static String jsonObjectAfter(String source, int startAt) {
        int start = source.indexOf('{', startAt);
        if (start < 0) return null;
        int depth = 0;
        boolean quoted = false, escaped = false;
        for (int i = start; i < source.length(); i++) {
            char ch = source.charAt(i);
            if (quoted) {
                if (escaped) escaped = false;
                else if (ch == '\\') escaped = true;
                else if (ch == '"') quoted = false;
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == '{') {
                depth++;
            } else if (ch == '}' && --depth == 0) {
                return source.substring(start, i + 1);
            }
        }
        return null;
    }

    private static boolean containsTrueShortsFlag(Object value) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            java.util.Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object child = object.opt(key);
                if ("isShortsEligible".equals(key) && Boolean.TRUE.equals(child)) return true;
                if (containsTrueShortsFlag(child)) return true;
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) {
                if (containsTrueShortsFlag(array.opt(i))) return true;
            }
        }
        return false;
    }

    private static boolean containsLiveBroadcast(Object value) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            java.util.Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                Object child = object.opt(key);
                if ("isLiveContent".equals(key) && Boolean.TRUE.equals(child)) return true;
                if ("isLiveNow".equals(key) && Boolean.TRUE.equals(child)) return true;
                if ("liveBroadcastDetails".equals(key) && child instanceof JSONObject) return true;
                if ("liveBroadcastContent".equals(key) && child instanceof String) {
                    String status = ((String) child).toLowerCase(Locale.ROOT);
                    if ("live".equals(status) || "upcoming".equals(status)) return true;
                }
                if (containsLiveBroadcast(child)) return true;
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) {
                if (containsLiveBroadcast(array.opt(i))) return true;
            }
        }
        return false;
    }

    private static boolean containsShortsPlayer(Object value) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            java.util.Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if ("reelPlayerOverlayRenderer".equals(key) || "reelWatchSequenceRenderer".equals(key)) return true;
                if (containsShortsPlayer(object.opt(key))) return true;
            }
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            for (int i = 0; i < array.length(); i++) {
                if (containsShortsPlayer(array.opt(i))) return true;
            }
        }
        return false;
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (Exception e) {
            return 0L;
        }
    }

    private static String videoDuration(long durationMs) {
        if (durationMs <= 0) return "";
        return Nuvio.duration(durationMs);
    }

    private static String resolveChannelId(Context c, String raw) {
        if (TextUtils.isEmpty(raw)) return null;
        Matcher uc = P_UC.matcher(raw);
        if (uc.find()) return uc.group(1);

        SharedPreferences p = U.prefs(c);
        String cacheKey = "yt_cid_" + raw.toLowerCase(Locale.ROOT);
        String cached = p.getString(cacheKey, null);
        if (!TextUtils.isEmpty(cached)) return cached;

        String url;
        if (raw.startsWith("http://") || raw.startsWith("https://")) {
            url = raw;
        } else if (raw.startsWith("@")) {
            url = "https://www.youtube.com/" + raw;
        } else {
            url = "https://www.youtube.com/@" + raw;
        }
        String html = httpGet(url);
        if (html == null) return null;
        String found = null;
        Matcher m = P_RSS_ID.matcher(html);
        if (m.find()) found = m.group(1);
        if (found == null) { m = P_EXT_ID.matcher(html); if (m.find()) found = m.group(1); }
        if (found == null) { m = P_CANON_CH.matcher(html); if (m.find()) found = m.group(1); }
        if (found != null) p.edit().putString(cacheKey, found).apply();
        return found;
    }

    private static List<Video> fetchFeed(Context c, String channelId, String fallbackLabel, boolean force) {
        try {
            File f = Img.file(c, "yt_rss:" + channelId);
            String xml = null;
            boolean fresh = !force && f.exists() && System.currentTimeMillis() - f.lastModified() < RSS_TTL_MS;
            if (!fresh) {
                xml = httpGet("https://www.youtube.com/feeds/videos.xml?channel_id=" + Uri.encode(channelId));
                if (xml != null && xml.contains("<feed")) {
                    try (FileOutputStream os = new FileOutputStream(f)) { os.write(xml.getBytes("UTF-8")); }
                }
            }
            if (xml == null && f.exists()) xml = readFile(f);
            if (xml == null) return null;
            return parseFeed(xml, fallbackLabel);
        } catch (Throwable t) {
            Log.w(TAG, "feed " + channelId, t);
            return null;
        }
    }

    private static List<Video> parseFeed(String xml, String fallbackLabel) {
        List<Video> out = new ArrayList<>();
        try {
            XmlPullParser xp = Xml.newPullParser();
            xp.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false);
            xp.setInput(new StringReader(xml));
            Video cur = null;
            String feedTitle = null;
            String tag = null;
            int ev = xp.getEventType();
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG) {
                    tag = xp.getName();
                    if ("entry".equals(tag)) cur = new Video();
                    else if (cur != null && "media:thumbnail".equals(tag)) {
                        String u = xp.getAttributeValue(null, "url");
                        if (!TextUtils.isEmpty(u)) cur.thumb = u;
                    }
                } else if (ev == XmlPullParser.TEXT && tag != null) {
                    String txt = xp.getText();
                    if (txt != null) {
                        txt = txt.trim();
                        if (!txt.isEmpty()) {
                            if (cur == null) {
                                if ("title".equals(tag) && feedTitle == null) feedTitle = txt;
                            } else {
                                if ("yt:videoId".equals(tag)) cur.videoId = txt;
                                else if ("title".equals(tag) && cur.title == null) cur.title = txt;
                                else if ("name".equals(tag) && cur.channel == null) cur.channel = txt;
                                else if ("published".equals(tag)) cur.publishedMs = parseIso(txt);
                                else if ("media:description".equals(tag) && cur.desc == null) {
                                    cur.desc = txt.length() > 140 ? txt.substring(0, 140) + "\u2026" : txt;
                                }
                            }
                        }
                    }
                } else if (ev == XmlPullParser.END_TAG) {
                    if ("entry".equals(xp.getName()) && cur != null) {
                        if (!TextUtils.isEmpty(cur.videoId) && !TextUtils.isEmpty(cur.title)) {
                            if (TextUtils.isEmpty(cur.channel)) {
                                cur.channel = !TextUtils.isEmpty(feedTitle) ? feedTitle : fallbackLabel;
                            }
                            cur.thumb = "https://i.ytimg.com/vi/" + cur.videoId + "/mqdefault.jpg";
                            cur.art = "https://i.ytimg.com/vi/" + cur.videoId + "/maxresdefault.jpg";
                            cur.rowName = "Subscription";
                            cur.fromRss = true;
                            out.add(cur);
                            if (out.size() >= MAX_PER_CHANNEL) break;
                        }
                        cur = null;
                    }
                    tag = null;
                }
                ev = xp.next();
            }
        } catch (Throwable t) {
            Log.w(TAG, "parseFeed", t);
        }
        return out;
    }

    private static long parseIso(String s) {
        if (TextUtils.isEmpty(s)) return 0L;
        String clean = s;
        if (clean.endsWith("Z")) clean = clean.substring(0, clean.length() - 1) + "+0000";
        else if (clean.matches(".*[+-]\\d{2}:\\d{2}$")) {
            clean = clean.substring(0, clean.length() - 3) + clean.substring(clean.length() - 2);
        }
        try {
            SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US);
            sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
            return sdf.parse(clean).getTime();
        } catch (Throwable ignored) {}
        return 0L;
    }

    static boolean installed(Context c, String pkg) {
        try {
            c.getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    static String installedSmartTube(Context c) {
        for (String pkg : SMARTTUBE_PKGS) if (installed(c, pkg)) return pkg;
        return null;
    }

    /** Returns the package that will be used by default when opening videos. */
    static String preferredPackage(Context c) {
        String pref = playerPref(c);
        String st = installedSmartTube(c);
        if ("tizentube".equals(pref) && installed(c, U.TIZENTUBE)) return U.TIZENTUBE;
        if ("smarttube".equals(pref) && st != null) return st;
        if ("youtube".equals(pref) && installed(c, U.YOUTUBE)) return U.YOUTUBE;
        if (installed(c, U.TIZENTUBE)) return U.TIZENTUBE;
        if (st != null) return st;
        if (installed(c, U.YOUTUBE)) return U.YOUTUBE;
        return null;
    }

    static String activePlayerLabel(Context c) {
        String pkg = preferredPackage(c);
        if (U.TIZENTUBE.equals(pkg)) return "TizenTube Cobalt";
        if (U.YOUTUBE.equals(pkg)) return "YouTube";
        if (pkg != null && isSmartTube(pkg)) return "SmartTube";
        return "YouTube";
    }

    /** Opens a video in TizenTube Cobalt (preferred) or the chosen/fallback YouTube player. */
    static boolean open(Context c, Video v, String forcedPkg) {
        if (v == null) return false;
        List<String> targets = new ArrayList<>();
        if (!TextUtils.isEmpty(forcedPkg)) {
            targets.add(forcedPkg);
        } else {
            String p = preferredPackage(c);
            if (p != null) targets.add(p);
            if (installed(c, U.TIZENTUBE) && !targets.contains(U.TIZENTUBE)) targets.add(U.TIZENTUBE);
            String st = installedSmartTube(c);
            if (st != null && !targets.contains(st)) targets.add(st);
            if (installed(c, U.YOUTUBE) && !targets.contains(U.YOUTUBE)) targets.add(U.YOUTUBE);
        }

        String watchUrl = !TextUtils.isEmpty(v.videoId)
                ? "https://www.youtube.com/watch?v=" + v.videoId
                : null;

        for (String pkg : targets) {
            if (watchUrl != null) {
                Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)).setPackage(pkg);
                if (Apps.start(c, view)) {
                    Apps.noteLaunch(c, pkg);
                    return true;
                }
            }
            if (!TextUtils.isEmpty(v.intentUri) && (pkg.equals(v.sourcePkg) || watchUrl == null)) {
                try {
                    Intent raw = Intent.parseUri(v.intentUri, Intent.URI_INTENT_SCHEME);
                    raw.setPackage(pkg);
                    if (Apps.start(c, raw)) {
                        Apps.noteLaunch(c, pkg);
                        return true;
                    }
                } catch (Throwable ignored) {}
            }
            // Last resort for TizenTube Cobalt builds that lack a VIEW intent filter: try launcher component directly.
            if (U.TIZENTUBE.equals(pkg) && watchUrl != null) {
                Intent li = c.getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
                if (li == null) li = c.getPackageManager().getLaunchIntentForPackage(pkg);
                if (li != null) {
                    li.setAction(Intent.ACTION_VIEW);
                    li.setData(Uri.parse(watchUrl));
                    if (Apps.start(c, li)) {
                        Apps.noteLaunch(c, pkg);
                        return true;
                    }
                }
            }
        }
        if (!targets.isEmpty() && Apps.launchPackage(c, targets.get(0))) return true;
        if (watchUrl != null) return Apps.start(c, new Intent(Intent.ACTION_VIEW, Uri.parse(watchUrl)));
        return false;
    }

    private static String httpGet(String url) {
        return httpGet(url, 8000, 12000);
    }

    private static String httpGet(String url, int connectTimeoutMs, int readTimeoutMs) {
        HttpURLConnection con = null;
        try {
            URL u = new URL(url);
            for (int hop = 0; hop < 4; hop++) {
                con = (HttpURLConnection) u.openConnection();
                con.setConnectTimeout(connectTimeoutMs);
                con.setReadTimeout(readTimeoutMs);
                con.setInstanceFollowRedirects(true);
                con.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) HorizonHome/3.4");
                con.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
                int code = con.getResponseCode();
                if (code >= 300 && code < 400 && con.getHeaderField("Location") != null) {
                    u = new URL(u, con.getHeaderField("Location"));
                    con.disconnect();
                    continue;
                }
                if (code != 200) return null;
                try (InputStream in = con.getInputStream()) {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    byte[] b = new byte[16384];
                    int n;
                    while ((n = in.read(b)) > 0) bo.write(b, 0, n);
                    return bo.toString("UTF-8");
                }
            }
            return null;
        } catch (Throwable t) {
            return null;
        } finally {
            if (con != null) con.disconnect();
        }
    }

    private static String readFile(File f) throws Exception {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return bo.toString("UTF-8");
        }
    }
}
