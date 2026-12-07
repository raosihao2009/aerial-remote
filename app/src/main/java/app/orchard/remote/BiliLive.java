package app.orchard.remote;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 手机端直拉直播流的取流解析层(与电视端 BiliLiveApi / 预览解析同口径, 精简移植)。
 * 全部走网络, 只能在后台线程调用。
 *
 * 非 B 站直链原样返回; B 站短链/房号先跟跳转取房号, 再请求 playinfo 解析候选直链;
 * 未开播或解析失败返回空列表。直连(FLV/fmp4)候选排在 HLS 前面, 同组保序。
 */
final class BiliLive {
    private BiliLive() {}

    private static final String UA = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36";
    private static final Pattern ROOM = Pattern.compile("live\\.bilibili\\.com/(\\d+)");
    private static String buvid3;

    /** 是不是 B 站来源(含 b23.tv / bili2233.cn 等短链域名)。 */
    static boolean isBili(String url) {
        if (url == null) return false;
        String h = url.toLowerCase();
        return h.contains("bilibili.com") || h.contains("b23.tv")
                || h.contains("bili2233.cn") || h.contains("bili23.cn");
    }

    private static synchronized String buvid3() {
        if (buvid3 != null) return buvid3;
        String b3 = "buvid3_placeholder";
        try {
            HttpURLConnection c = (HttpURLConnection) new URL("https://api.bilibili.com/x/frontend/finger/spi").openConnection();
            c.setRequestProperty("User-Agent", UA);
            c.setConnectTimeout(8000);
            c.setReadTimeout(8000);
            JSONObject body = new JSONObject(read(c));
            b3 = body.getJSONObject("data").getString("b_3");
            c.disconnect();
        } catch (Exception e) {
            // 拿不到匿名 buvid3 就用占位串, 访客档仍能请求。
        }
        buvid3 = b3;
        return buvid3;
    }

    private static String cookieHeader() {
        return "buvid3=" + buvid3();
    }

    /** B 站流防盗链 Referer; 非 B 站返回 null。 */
    static String refererIfBili(String url) {
        return isBili(url) ? "https://live.bilibili.com/" : null;
    }

    /** B 站流请求 Cookie(匿名 buvid3); 非 B 站返回 null。 */
    static String cookieIfBili(String url) {
        return isBili(url) ? cookieHeader() : null;
    }

    /** 解析出有序候选直链; 无可播内容返回空列表。 */
    static List<String> resolve(String sourceUrl) {
        List<String> out = new ArrayList<>();
        if (sourceUrl == null || sourceUrl.trim().isEmpty()) return out;
        String url = sourceUrl.trim();
        if (url.toLowerCase().endsWith(".m3u8")) {
            out.add(url);
            return out;
        }
        if (!isBili(url)) {
            out.add(url);
            return out;
        }
        Long room = extractRoomId(url);
        if (room == null) return out;
        JSONObject data = playInfo(room, 0);
        if (data == null) return out;
        if (data.optInt("live_status", 1) != 1) return out; // 未开播
        List<StreamItem> all = new ArrayList<>();
        try {
            JSONArray streams = data.getJSONObject("playurl_info").getJSONObject("playurl").getJSONArray("stream");
            for (int i = 0; i < streams.length(); i++) {
                JSONObject s = streams.getJSONObject(i);
                String protocol = s.optString("protocol_name", "");
                boolean direct = protocol.equals("http_stream");
                boolean hls = protocol.equals("http_hls");
                if (!direct && !hls) continue;
                JSONArray fmts = s.getJSONArray("format");
                for (int j = 0; j < fmts.length(); j++) {
                    JSONObject f = fmts.getJSONObject(j);
                    if (hls && !"ts".equals(f.optString("format_name"))) continue;
                    JSONArray codecs = f.getJSONArray("codec");
                    for (int k = 0; k < codecs.length(); k++) {
                        JSONObject codec = codecs.getJSONObject(k);
                        String name = codec.optString("codec_name", "avc");
                        boolean hevc = "hevc".equals(name);
                        // 直连 FLV 内 HEVC(codec id 12)解不出, 一律剔除; HEVC 只留 HLS 兜底。
                        if (direct && hevc) continue;
                        JSONArray uiArr = codec.getJSONArray("url_info");
                        String base = codec.getString("base_url");
                        for (int u = 0; u < uiArr.length(); u++) {
                            JSONObject ui = uiArr.getJSONObject(u);
                            String full = ui.getString("host") + base + ui.getString("extra");
                            all.add(new StreamItem(direct, full));
                        }
                    }
                }
            }
        } catch (Exception e) {
            return out;
        }
        // 直连(FLV/fmp4)延迟更低, 排在 HLS 前面; 同组保持接口返回序。
        List<StreamItem> head = new ArrayList<>();
        List<StreamItem> tail = new ArrayList<>();
        for (StreamItem it : all) {
            (it.direct ? head : tail).add(it);
        }
        for (StreamItem it : head) out.add(it.url);
        for (StreamItem it : tail) out.add(it.url);
        return out;
    }

    private static JSONObject playInfo(long roomId, int qn) {
        try {
            String api = "https://api.live.bilibili.com/xlive/web-room/v2/index/getRoomPlayInfo?room_id=" + roomId
                    + "&protocol=0,1&format=0,1,2&codec=0,1&qn=" + qn + "&platform=web";
            HttpURLConnection c = (HttpURLConnection) new URL(api).openConnection();
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Referer", "https://live.bilibili.com/");
            c.setRequestProperty("Cookie", cookieHeader());
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            JSONObject body = new JSONObject(read(c));
            c.disconnect();
            return body.optJSONObject("data");
        } catch (Exception e) {
            return null;
        }
    }

    private static Long extractRoomId(String url) {
        Long r = matchRoom(url);
        if (r != null) return r;
        String loc = url;
        for (int hops = 0; hops < 4 && loc != null && !loc.isEmpty(); hops++) {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(loc).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                loc = c.getHeaderField("Location");
                c.disconnect();
                r = matchRoom(loc);
                if (r != null) return r;
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static Long matchRoom(String url) {
        if (url == null) return null;
        Matcher m = ROOM.matcher(url);
        if (m.find()) {
            try { return Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }
        return null;
    }

    private static String read(HttpURLConnection c) throws Exception {
        InputStream in = c.getInputStream();
        BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) sb.append(line);
        br.close();
        return sb.toString();
    }

    private static final class StreamItem {
        final boolean direct;
        final String url;
        StreamItem(boolean direct, String url) {
            this.direct = direct;
            this.url = url;
        }
    }
}
